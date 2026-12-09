import type { PrismaClient } from '@prisma/client';
import { EventEmitter } from 'events';
import { DEFAULT_USERS } from '../../../prisma/seed';

export interface QueuedWorkoutPayload {
  userId: string;
  templateId: string;
  templateName: string;
  description?: string | null;
  blocks: Array<{
    blockType: 'WARMUP' | 'STRAIGHT_SET' | 'SUPERSET' | 'CIRCUIT';
    restSeconds: number;
    items: Array<{
      exerciseId: string;
      sets: number;
      targetReps: number;
      mode:
        | 'standard'
        | 'eccentric'
        | 'chains'
        | 'spotter'
        | 'burnout'
        | 'smart_flex'
        | 'bell_eccentric'
        | 'reverse_chains_eccentric'
        | 'chains_eccentric'
        | 'quadratic_eccentric'
        | 'perturbation'
        | 'reverse_chains'
        | 'eccentric_reduction';
      modifierPct: number;
      targetWeightLb: number;
    }>;
  }>;
  queuedAt: string;
}

export interface SharedSessionState {
  activeUserId: string;
  partnerModeEnabled: boolean;
  partnerUserIds: string[];
  activePartnerIndex: number;
  activeSessionId: string | null;
  activeExerciseId: string | null;
  queuedWorkout: QueuedWorkoutPayload | null;
  restTimerEndsAt: number | null;
}

class SessionCoordinator extends EventEmitter {
  // Order requests by arrival, but only accepted session changes supersede older requests.
  private nextPartnerRequest = 0;
  private lastAppliedPartnerRequest = 0;
  private profileDeletionRevision = 0;
  private state: SharedSessionState = {
    activeUserId: DEFAULT_USERS.USER_ONE_ID,
    partnerModeEnabled: false,
    partnerUserIds: [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID],
    activePartnerIndex: 0,
    activeSessionId: null,
    activeExerciseId: null,
    queuedWorkout: null,
    restTimerEndsAt: null,
  };

  /**
   * True while the active user was set only by queueing their next workout, not chosen (set active,
   * partner mode or rotation). Kept out of the shared state payload. A set logged without a userId
   * doesn't count as that queued lifter's in another owner's active session.
   */
  private activeUserSource: 'selection' | 'queue' | 'fallback' = 'selection';

  /** Workouts recently ended by [clearActiveSessionIf] (deleted elsewhere); newest last, bounded. */
  private readonly endedSessionIds = new Set<string>();

  getState(): SharedSessionState {
    return { ...this.state };
  }

  isActiveUserFromQueue(): boolean {
    return this.activeUserSource === 'queue';
  }

  workInHandoffSince(before: SharedSessionState) {
    const changed = before.partnerModeEnabled && before.activeUserId !== this.state.activeUserId;
    return {
      // A fallback lifter may already be counting. Queueing alone never starts a set.
      resetReps: !changed || this.activeUserSource === 'queue',
      holdNextLoad: changed && this.activeUserSource === 'selection',
    };
  }

  async selectFallbackIfMissing(db: PrismaClient, beforeHandoff?: () => void): Promise<void> {
    const id = this.state.activeUserId;
    const live = await db.user.findFirst({ where: { id, deletedAt: null }, select: { id: true } });
    if (live) return;
    while (this.state.activeUserId === id) {
      const revision = this.profileDeletionRevision;
      const first = await db.user.findFirst({
        where: { deletedAt: null }, orderBy: [{ createdAt: 'asc' }, { id: 'asc' }], select: { id: true },
      });
      if (revision !== this.profileDeletionRevision) continue;
      if (!first || this.state.activeUserId !== id) return;
      this.removeWorkInParticipant(id);
      beforeHandoff?.();
      this.updateActiveUser(first.id);
      this.activeUserSource = 'fallback';
      this.emit('state_changed', this.getState());
      return;
    }
  }

  private endOutgoingWorkInSet(nextUserId: string): void {
    if (this.state.partnerModeEnabled && this.state.activeUserId !== nextUserId) {
      this.emit('work_in_lifter_changing');
    }
  }

  setActiveUser(userId: string): SharedSessionState {
    this.endOutgoingWorkInSet(userId);
    this.updateActiveUser(userId);
    this.activeUserSource = 'selection';
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  private updateActiveUser(userId: string): void {
    this.lastAppliedPartnerRequest = ++this.nextPartnerRequest;
    this.state.activeUserId = userId;
    const index = this.state.partnerUserIds.indexOf(userId);
    this.state.activePartnerIndex = Math.max(index, 0);
    if (index < 0) this.state.partnerModeEnabled = false;
  }

  removeWorkInParticipant(userId: string): void {
    this.profileDeletionRevision++;
    if (!this.state.partnerUserIds.includes(userId)) return;
    this.state.partnerUserIds = this.state.partnerUserIds.filter(id => id !== userId);
    this.state.activePartnerIndex = 0;
    this.setPartnerMode(false);
  }

  async setPartnerModeFromClient(
    db: PrismaClient, enabled: boolean, partnerUserIds?: string[], expectedActiveUserId?: string
  ): Promise<SharedSessionState | null> {
    if (!enabled) return this.setPartnerMode(false);
    const request = ++this.nextPartnerRequest;
    const ids = partnerUserIds ?? this.state.partnerUserIds;
    if (ids.length < 2 || ids.some(id => typeof id !== 'string') || new Set(ids).size !== ids.length) return null;
    while (request > this.lastAppliedPartnerRequest) {
      const revision = this.profileDeletionRevision;
      const count = await db.user.count({ where: { id: { in: ids }, deletedAt: null } });
      if (request <= this.lastAppliedPartnerRequest) return null;
      if (revision !== this.profileDeletionRevision) continue;
      if (count !== ids.length || (!partnerUserIds && ids !== this.state.partnerUserIds)) return null;
      return this.applyPartnerMode(true, partnerUserIds, expectedActiveUserId, request);
    }
    return null;
  }

  setPartnerMode(enabled: boolean, partnerUserIds?: string[], expectedActiveUserId?: string): SharedSessionState | null {
    return this.applyPartnerMode(enabled, partnerUserIds, expectedActiveUserId, ++this.nextPartnerRequest);
  }

  private applyPartnerMode(enabled: boolean, partnerUserIds: string[] | undefined, expectedActiveUserId: string | undefined,
    request: number): SharedSessionState | null {
    if (enabled && expectedActiveUserId !== undefined &&
        (expectedActiveUserId !== this.state.activeUserId || partnerUserIds?.[0] !== expectedActiveUserId)) {
      return null;
    }
    this.lastAppliedPartnerRequest = request;
    // A re-enabled pair is a new turn even if a legacy client reuses the roster.
    if (enabled && !this.state.partnerModeEnabled && (partnerUserIds?.length ?? 0) < 2) {
      this.state.partnerUserIds = [...this.state.partnerUserIds];
    }
    if (partnerUserIds && partnerUserIds.length >= 2) this.endOutgoingWorkInSet(partnerUserIds[0]);
    this.state.partnerModeEnabled = enabled;
    if (partnerUserIds && partnerUserIds.length >= 2) {
      this.state.partnerUserIds = [...partnerUserIds];
      this.state.activePartnerIndex = 0;
      this.state.activeUserId = partnerUserIds[0];
      this.activeUserSource = 'selection';
    }
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  rotatePartner(): SharedSessionState {
    if (!this.state.partnerModeEnabled || this.state.partnerUserIds.length < 2) {
      return this.getState();
    }
    this.lastAppliedPartnerRequest = ++this.nextPartnerRequest;
    this.state.activePartnerIndex =
      (this.state.activePartnerIndex + 1) % this.state.partnerUserIds.length;
    this.state.activeUserId = this.state.partnerUserIds[this.state.activePartnerIndex];
    this.activeUserSource = 'selection';
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  setActiveSession(sessionId: string | null, exerciseId?: string | null): SharedSessionState {
    this.state.activeSessionId = sessionId;
    if (exerciseId !== undefined) {
      this.state.activeExerciseId = exerciseId;
    }
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  /**
   * Clears the active workout (and its exercise and rest timer) only if it is [sessionId]: e.g. a
   * sync deleted that workout. Sends no completion event; another active workout is left alone.
   */
  clearActiveSessionIf(sessionId: string): boolean {
    if (this.state.activeSessionId !== sessionId) return false;
    this.endedSessionIds.add(sessionId);
    if (this.endedSessionIds.size > 100) {
      this.endedSessionIds.delete(this.endedSessionIds.values().next().value as string);
    }
    this.state.activeSessionId = null;
    this.state.activeExerciseId = null;
    this.state.restTimerEndsAt = null;
    this.emit('state_changed', this.getState());
    return true;
  }

  /**
   * Starts the rest timer for a set just logged in [sessionId], unless that workout was ended here
   * meanwhile because a sync deleted it: a request that logged the set before the deletion must not
   * publish a timer for a workout that no longer owns the session state.
   */
  setRestTimerFor(sessionId: string, endsAt: number): SharedSessionState {
    if (this.endedSessionIds.has(sessionId)) return this.getState();
    return this.setRestTimer(endsAt);
  }

  setRestTimer(endsAt: number | null): SharedSessionState {
    this.state.restTimerEndsAt = endsAt;
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  queueWorkout(payload: QueuedWorkoutPayload): SharedSessionState {
    // Queueing for the lifter already active keeps how they were chosen (a deliberate selection
    // stays deliberate); only a switch made by the queue counts as queue-only.
    if (this.state.activeUserId !== payload.userId) {
      this.updateActiveUser(payload.userId);
      this.activeUserSource = 'queue';
    }
    this.state.queuedWorkout = payload;
    this.emit('workout_queued', payload);
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  clearQueuedWorkout(): SharedSessionState {
    this.state.queuedWorkout = null;
    this.emit('state_changed', this.getState());
    return this.getState();
  }
}

export const sessionCoordinator = new SessionCoordinator();

/**
 * Ends the active workout when [sessionId] (a workout deleted by a sync or found deleted on
 * completion) is still the one advertised as active: WEIGHT OFF first, since a web client may still
 * have resistance engaged for it, then its state is cleared. No completion event. Any other active
 * workout is left alone (and so is its weight).
 */
export function endDeletedActiveSession(sessionId: string, disableResistance: () => Promise<boolean>): boolean {
  if (sessionCoordinator.getState().activeSessionId !== sessionId) return false;
  // Not awaited: the state is cleared either way (the workout is deleted, and a repeated push or
  // completion would not reach here again to retry). A failed attempt is logged by disableResistance.
  void disableResistance();
  return sessionCoordinator.clearActiveSessionIf(sessionId);
}
