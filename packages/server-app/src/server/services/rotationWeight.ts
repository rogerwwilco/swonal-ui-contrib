import { sessionCoordinator } from './sessionState';

/** How long after the server sent its rotation weight a daemon refusal of a set_weight counts as its answer. */
export const ROTATION_REFUSAL_MATCH_MS = 5000;

/**
 * How long after the refusal the first frame's target weight counts as the one the rotation was refused under. A
 * frame that arrives right after the refusal can carry a weight set before the rotation (a kiosk +/- the daemon
 * applied before the rotation weight reached it, but no frame had shown yet), which is not newer than the rotation.
 * Only the first frame in this window sets the baseline: a later one with another target is a weight picked after
 * the refusal, and drops the hold. If no frame comes in this window, the last frame before the refusal is the
 * baseline; if there was none on this daemon link either, the first frame after the window drops the hold. Telemetry can't tell that apart from a stale frame built before such a +/- that
 * arrives after the refusal (the daemon sends frames from a separate task), so that case drops the hold too. That
 * is the safe side: the lifter gets no automatic weight, as when a client overrides it, and nothing wrong is loaded.
 * Known limit: a pick applied after the refusal but before the first frame after it becomes the baseline. That is
 * normally one frame (~33 ms at the daemon's 30 Hz), but a delayed first frame stretches it up to this window's
 * 250 ms. Telemetry shows it the same as a pick applied before the rotation, so the
 * rotation weight is still resent over it, though only while the weight is off (require_disengaged). A pick sent
 * through server-app's /ws always drops the hold ([RotationWeightHold.otherSetWeightSent]); a kiosk pick over its
 * own daemon socket is seen only in telemetry. Telling the two apart would need a target revision from the daemon.
 */
export const ROTATION_BASELINE_SETTLE_MS = 250;

/**
 * The wait before resending a held weight the daemon refused again after a resend: 1 s, doubling per refusal
 * in a row, up to 30 s. The first resend after the rotation weight's own refusal waits for nothing. A daemon that
 * refuses every flagged load at once (a failed disengage leaves it reading the weight engaged) would otherwise get
 * it on every frame.
 */
export function rotationResendBackoffMs(resendStreak: number): number {
  return resendStreak <= 0 ? 0 : Math.min(1000 * 2 ** (resendStreak - 1), 30_000);
}

/** Who and what a rotation weight is for: it is resent only while these are still the active ones. */
export interface RotationScope {
  userId: string | null;
  sessionId: string | null;
  /** Roster identity when this load belongs to a Work-In turn. */
  partnerUserIds: readonly string[] | null;
}

interface SentRotation {
  msg: Record<string, unknown>;
  atMs: number;
  scope: RotationScope;
  /** How many resends of this rotation weight went out before this one (0 for the rotation's own send). */
  resendStreak: number;
}

interface HeldRotation {
  msg: Record<string, unknown>;
  scope: RotationScope;
  /**
   * The daemon's target weight the rotation was refused under: the first frame within
   * [ROTATION_BASELINE_SETTLE_MS] of the refusal sets it. If none came in that window (telemetry stalled), it is the
   * last frame's before the refusal, so a weight set during the stall wins; with no such frame either (none yet on
   * this daemon link), the held weight is dropped. Any later frame with another target, within the window or after
   * it, means someone set a weight since.
   */
  targetAtHoldLb: number | undefined;
  /** The last frame's target before the refusal: the baseline if no frame comes within the settle window. */
  targetBeforeHoldLb: number | undefined;
  /** When the refusal came (the server's clock). */
  heldAtMs: number;
  /** The refused send's [SentRotation.resendStreak]. */
  resendStreak: number;
  /** Not resent before this (the server's clock): see [rotationResendBackoffMs]. */
  notBeforeMs: number;
}

/**
 * The server's own Work-In rotation weight (flagged require_disengaged), held when the daemon refuses it and
 * resent once the weight is off. One slot: a newer rotation drops it as soon as it begins, and any other set_weight sent to the
 * daemon, a frame showing a target weight other than the first one after the refusal (see
 * [ROTATION_BASELINE_SETTLE_MS]), or the
 * daemon socket closing drops it. The active lifter and session
 * are checked only on a frame reading the weight off with the link up: it is resent then only if they are still the
 * ones it rotated to, and dropped otherwise. The daemon's
 * refusal names no request, so it counts as the rotation's only while the rotation weight is the last set_weight
 * the server sent to the daemon, within [ROTATION_REFUSAL_MATCH_MS].
 */
export class RotationWeightHold {
  private lastSent: SentRotation | null = null;
  private held: HeldRotation | null = null;
  private lastTargetLb: number | undefined;
  /** Counts [otherSetWeightSent]: a rotation whose weight is still being made gives way to a client's sent since. */
  private otherSetWeights = 0;
  /** Counts [beginRotation]: only the newest rotation's weight may go out. */
  private rotations = 0;
  /** Counts [daemonDisconnected]: a rotation whose lookup began on a daemon link that has since closed sends no weight. */
  private daemonLinks = 0;

  constructor(
    private readonly scopeNow: () => RotationScope = () => {
      const state = sessionCoordinator.getState();
      return {
        userId: state.activeUserId,
        sessionId: state.activeSessionId,
        partnerUserIds: state.partnerModeEnabled ? state.partnerUserIds : null,
      };
    }
  ) {}

  /**
   * The server just rotated the Work-In lifter and is about to look up the new one's weight. Any held weight, and
   * the last one sent, are an older rotation's: they are dropped, so neither is resent over this one (a lifter
   * order B, A, B makes an older rotation's scope match again). Returns this rotation's token for
   * [isLatestRotation].
   */
  beginRotation(): number {
    this.held = null;
    this.lastSent = null;
    this.rotations += 1;
    return this.rotations;
  }

  /**
   * Whether [token] (from [beginRotation]) is still the newest rotation: a rotation whose lookup returns after a
   * newer one began sends no weight, even if its lifter and session are the active ones again.
   */
  isLatestRotation(token: number): boolean {
    return token === this.rotations;
  }

  /**
   * The server just sent its rotation weight [msg] for [scope] (the lifter and session it rotated to, captured when
   * it rotated, not read now) to the daemon: it replaces any held one.
   */
  sentRotation(msg: Record<string, unknown>, nowMs: number, scope: RotationScope): void {
    this.held = null;
    this.lastSent = { msg, atMs: nowMs, scope: { ...scope }, resendStreak: 0 };
  }

  /**
   * A newer rotation's weight couldn't be sent to the daemon (no link): it still replaces any held one, which is
   * an older lifter's, and no later refusal can be the older one's.
   */
  unsentRotation(): void {
    this.lastSent = null;
    this.held = null;
  }

  /** Another set_weight went to the daemon (a client's, flagged or not): it wins over the rotation's. */
  otherSetWeightSent(): void {
    this.otherSetWeights += 1;
    this.lastSent = null;
    this.held = null;
  }

  /**
   * How many other set_weights went to the daemon so far ([otherSetWeightSent]): a rotation reads it before it
   * looks up the partner's weight, and sends no rotation weight if it changed meanwhile (the client's is newer).
   */
  otherSetWeightRevision(): number {
    return this.otherSetWeights;
  }

  /**
   * The daemon socket closed: a held weight is dropped, and no refusal can answer the last one sent any more. The
   * daemon that comes back may have restarted, and anyone may have set a weight meanwhile, so a rotation weight
   * from before never goes out on the new link. That includes a rotation still looking up its weight: the close
   * changes [daemonLinkRevision], so it sends no weight even if the link is back by the time the lookup returns.
   * The rotation itself still stands (it is still announced), so clients don't load the next step over it.
   */
  daemonDisconnected(): void {
    this.lastSent = null;
    this.held = null;
    // The old link's last target is no baseline for a refusal on the next link.
    this.lastTargetLb = undefined;
    this.daemonLinks += 1;
  }

  /**
   * How many times the daemon socket closed so far ([daemonDisconnected]): a rotation reads it before it looks up
   * the partner's weight, and sends no weight if it changed meanwhile (the weight was made for a link that's gone).
   */
  daemonLinkRevision(): number {
    return this.daemonLinks;
  }

  /** A daemon error frame. Returns whether it refused the rotation weight, which is then held. */
  onDaemonError(msg: Record<string, unknown>, nowMs: number): boolean {
    if (msg.type !== 'error' || msg.command !== 'set_weight') return false;
    if (msg.code !== 'ENGAGED' && msg.code !== 'LINK_LOST') return false;
    const last = this.lastSent;
    if (!last || nowMs - last.atMs < 0 || nowMs - last.atMs > ROTATION_REFUSAL_MATCH_MS) return false;
    this.lastSent = null;
    // The last frame may be older than a weight the daemon applied before the rotation weight reached it, so the
    // baseline is taken from the frames right after the refusal when there are any.
    this.held = {
      msg: last.msg,
      scope: last.scope,
      targetAtHoldLb: undefined,
      targetBeforeHoldLb: this.lastTargetLb,
      heldAtMs: nowMs,
      resendStreak: last.resendStreak,
      notBeforeMs: nowMs + rotationResendBackoffMs(last.resendStreak),
    };
    return true;
  }

  /**
   * A telemetry frame from the daemon. The held weight goes out on the first one that reads the weight off with
   * the board link up, while its lifter and session are still the active ones, once its resend backoff is over
   * ([rotationResendBackoffMs]); [send] reports whether it went.
   */
  onDaemonTelemetry(
    frame: { weight_enabled?: unknown; link_lost?: unknown; target_weight_lb?: unknown },
    nowMs: number,
    send: (msg: Record<string, unknown>) => boolean
  ): void {
    const target = typeof frame.target_weight_lb === 'number' ? frame.target_weight_lb : undefined;
    this.lastTargetLb = target;
    const held = this.held;
    if (!held) return;
    if (target !== undefined) {
      const sinceRefusalMs = nowMs - held.heldAtMs;
      if (sinceRefusalMs >= 0 && sinceRefusalMs <= ROTATION_BASELINE_SETTLE_MS && held.targetAtHoldLb === undefined) {
        // The first frame after the refusal: its target may include a +/- applied just before the rotation.
        held.targetAtHoldLb = target;
      } else {
        // Compare with the first frame after the refusal, or with the one before it if none came within the window.
        if (held.targetAtHoldLb === undefined) {
          // No frame before the refusal on this link either: a weight set since can't be told apart, so drop it.
          if (held.targetBeforeHoldLb === undefined) {
            this.held = null;
            return;
          }
          held.targetAtHoldLb = held.targetBeforeHoldLb;
        }
        if (target !== held.targetAtHoldLb) {
          this.held = null;
          return;
        }
      }
    }
    if (frame.weight_enabled === true || frame.link_lost === true) return;
    const scope = this.scopeNow();
    if (scope.userId !== held.scope.userId || scope.sessionId !== held.scope.sessionId ||
        scope.partnerUserIds !== held.scope.partnerUserIds) {
      this.held = null;
      return;
    }
    if (nowMs < held.notBeforeMs) return;
    if (!send(held.msg)) return;
    this.held = null;
    // A refusal of the resend holds it again, and the next resend waits longer.
    this.lastSent = { msg: held.msg, atMs: nowMs, scope: held.scope, resendStreak: held.resendStreak + 1 };
  }

  /** Whether a refused rotation weight is waiting to be resent. */
  isHolding(): boolean {
    return this.held !== null;
  }
}

export const rotationWeightHold = new RotationWeightHold();
