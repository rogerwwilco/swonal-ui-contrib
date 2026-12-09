import { Router } from 'express';
import { endDeletedActiveSession, sessionCoordinator } from '../services/sessionState';
import { z } from 'zod';
import { prisma } from '../db';
import { SetPlanSchema, setPlanColumns } from '../setPlan';
import { exerciseIdsInBlocks, findUnknownExerciseIds } from '../services/exerciseValidation';
import {
  clearPendingQueuedWorkout,
  getPendingQueuedWorkout,
} from '../mcp/mcpServer';
import { getDemoPipEnabled, setDemoPipEnabled } from '../services/runtimeSettings';
import {
  clampHistoryMs,
  isNewerRevision,
  MAX_HISTORY_MS,
  recomputeSessionVolume,
  sessionRevisionMs,
  setRevisionMs,
} from '../services/historyEdits';
import { normalizeSyncedAllowedPositions, parsePositionSet } from '../utils/armPositions';
import {
  parseMuscleGroups,
  PLACES,
  MAX_MUSCLE_GROUPS,
  resolveMuscleGroupsWrite,
  resolveSidesWrite,
  SIDES,
  TRACKING,
} from '../utils/exerciseFields';

/**
 * Monotonic sync wire protocol version shared with Android Kiosk (`CloudSyncManager.SYNC_PROTOCOL_VERSION`).
 * Additive fields stay backward-compatible within the same version; bump only on breaking wire changes.
 */
export const SYNC_PROTOCOL_VERSION = 1;

type BroadcastFn = (payload: Record<string, unknown>) => void;

const SyncUserSchema = z.object({
  id: z.string().min(1).max(120),
  name: z.string().min(1).max(60),
  avatarColor: z.string().max(24).default('#3B82F6'),
  preferredMusicProvider: z.string().max(40).default('spotify'),
  themeMode: z.string().max(16).default('dark'),
  accentColor: z.string().max(24).default('#00F0FF'),
  weightUnit: z.string().max(8).default('LB'),
  // Optional + nullable: older kiosks omit it, and a missing value never resets the stored one.
  weekStart: z.number().int().min(1).max(7).nullable().optional(),
  nostrPubKeyHex: z.string().nullable().optional(),
  nostrNpub: z.string().nullable().optional(),
  nostrRelays: z.string().nullable().optional(),
  shareWorkouts: z.boolean().default(true),
  demoPipEnabled: z.boolean().default(true),
  createdAt: z.string().optional(),
  updatedAt: z.string().optional(),
  updatedAtMs: z.number().nonnegative().default(0),
  deletedAtMs: z.number().nullable().optional(),
});

const SyncExerciseSchema = z.object({
  id: z.string().min(1).max(120),
  name: z.string().min(1).max(120),
  muscleGroup: z.string().min(1).max(60),
  accessory: z.string().max(32).default('HANDLES'),
  recommendedHeight: z.number().int().default(4),
  recommendedRotation: z.number().int().default(2),
  recommendedAngle: z.number().int().default(1),
  // Lenient on purpose: out-of-range values are dropped and recommended* is added on accept.
  // Omitted (older kiosks) = keep the stored set; new rows default to [].
  allowedHeights: z.array(z.number()).nullish(),
  allowedRotations: z.array(z.number()).nullish(),
  allowedAngles: z.array(z.number()).nullish(),
  unilateral: z.boolean().default(false),
  notes: z.string().nullable().optional(),
  mediaUrl: z.string().nullable().optional(),
  // Catalog fields (optional: older peers omit them). Absent, null or invalid = keep the stored value
  // on update, no value yet on create. muscleGroups also accepts the JSON text a kiosk stores. Entries
  // have muscleGroup's limit: the first one becomes muscleGroup, which a later push must still pass.
  muscleGroups: z
    .preprocess(parseJsonListOrPassThrough, z.array(z.string().max(60)).max(MAX_MUSCLE_GROUPS))
    .nullish()
    .catch(undefined),
  place: z.enum(PLACES).nullish().catch(undefined),
  sides: z.enum(SIDES).nullish().catch(undefined),
  tracking: z.enum(TRACKING).nullish().catch(undefined),
  // Built-in catalog bookkeeping (optional: older peers omit it; absent = keep the stored value).
  // Invalid values are treated as absent rather than failing the push.
  catalogKey: z.string().min(1).max(120).nullish().catch(undefined),
  catalogRev: z.number().int().min(1).nullish().catch(undefined),
  /** managedHash of the content the catalog last wrote to this row; null = none (keeps the stored one). */
  catalogHash: z.string().regex(/^[0-9a-f]{64}$/).nullish().catch(undefined),
  updatedAtMs: z.number().nonnegative().default(0),
  deletedAtMs: z.number().nullable().optional(),
});

type SyncExercise = z.infer<typeof SyncExerciseSchema>;

/** A list, or the JSON text of one. */
function parseJsonListOrPassThrough(v: unknown): unknown {
  if (typeof v !== 'string') return v;
  try {
    return JSON.parse(v);
  } catch {
    return v;
  }
}

/**
 * The newer content fields of a synced exercise write (muscleGroups, place, sides, tracking), kept
 * consistent with muscleGroup and unilateral (exerciseFields.ts). Absent ones keep the stored value;
 * on a create (no stored row) they stay unset.
 */
function syncedExerciseFields(
  ex: SyncExercise,
  existing?: { muscleGroups: string | null; sides: string | null } | null
) {
  return {
    muscleGroup: ex.muscleGroup,
    ...resolveMuscleGroupsWrite({ muscleGroup: ex.muscleGroup, muscleGroups: ex.muscleGroups }, existing),
    unilateral: ex.unilateral,
    ...resolveSidesWrite({ sides: ex.sides, unilateral: ex.unilateral }, existing),
    ...(ex.place ? { place: ex.place } : {}),
    ...(ex.tracking ? { tracking: ex.tracking } : {}),
  };
}

/**
 * Catalog fields for a synced exercise write. Absent or null fields are left out, so an update keeps
 * the stored value. catalogKey is fill-only: a push can set it on a row where it is null, never change
 * or clear it. catalogRev and catalogHash (when set) travel with the row (last writer wins) unless the
 * row already belongs to another key. A null hash never clears a stored one (a peer whose catalog never
 * wrote the row doesn't undo what this one wrote; the kiosk pull does the same).
 * A row matched by name or key to a different server row takes none of them, unless it already holds
 * this catalog key: then rev and hash follow the content that won, as on an id match (and as in the
 * kiosk pull). So a catalog key never lands on a user's own exercise that shares a move's name.
 */
function syncedCatalogFields(
  ex: SyncExercise,
  existing?: { catalogKey: string | null } | null,
  matchedById = true
) {
  const sameKey = existing?.catalogKey != null && existing.catalogKey === ex.catalogKey;
  if (!matchedById && !sameKey) return {};
  const keyAllowed = !existing || existing.catalogKey === null || existing.catalogKey === ex.catalogKey;
  return {
    ...(ex.catalogKey && keyAllowed ? { catalogKey: ex.catalogKey } : {}),
    ...(ex.catalogRev && keyAllowed ? { catalogRev: ex.catalogRev } : {}),
    ...(ex.catalogHash != null && keyAllowed ? { catalogHash: ex.catalogHash } : {}),
  };
}

const SyncTemplateSchema = z.object({
  id: z.string().min(1).max(120),
  userId: z.string().min(1).max(120),
  name: z.string().min(1).max(120),
  description: z.string().nullable().optional(),
  blocksJson: z.string().default('[]'),
  scheduleDays: z.array(z.number().int().min(0).max(6)).default([]),
  createdAt: z.string().optional(),
  updatedAt: z.string().optional(),
  updatedAtMs: z.number().nonnegative().default(0),
  deletedAtMs: z.number().nullable().optional(),
  // Archived (hidden from the main list, not deleted). null = not archived. Absent = a peer that
  // predates archiving: the stored value is kept, so its edits never un-archive a routine. A
  // negative value (the kiosk's "unknown" marker, never meant to be sent) counts as absent.
  archivedAtMs: z
    .number()
    .nullable()
    .optional()
    .transform((v) => (typeof v === 'number' && v < 0 ? undefined : v)),
});

// History edits (PR 14b). A peer that sends revisionMs knows about edits and deletion marks: its
// deletedAtMs is then authoritative (null = live), and its row wins over the stored one only when
// revisionMs is newer; an omitted deletedAtMs keeps the stored mark. A peer without revisionMs (an
// older kiosk) is append-only as before, so a missing field never resets an edit or a mark.
// Whole milliseconds only (truncated): kiosks decode both as integers (Long), so a fractional value
// stored here would make every kiosk's pull of the bundle fail. A value past the exact JSON integer
// range is refused; any other value past the end of year 9999 saturates to it (MAX_HISTORY_MS), where
// an equal revision still wins (isNewerRevision), so a kiosk's +1 repair of a saturated row applies.
// Pulls apply the same cap.
export { MAX_HISTORY_MS };
const wireMs = clampHistoryMs;
const wholeMs = z.number().nonnegative().max(Number.MAX_SAFE_INTEGER).transform(wireMs);
const historyEditFields = {
  deletedAtMs: wholeMs.nullable().optional(),
  revisionMs: wholeMs.nullable().optional(),
};

const SyncSessionSchema = z.object({
  id: z.string().min(1).max(120),
  userId: z.string().min(1).max(120),
  templateId: z.string().nullable().optional(),
  startedAt: z.string(),
  completedAt: z.string().nullable().optional(),
  totalVolume: z.number().default(0),
  updatedAtMs: z.number().nonnegative().default(0),
  ...historyEditFields,
  heartRateSummaryJson: z.string().max(4096).nullable().optional(),
});

const SyncSetLogSchema = z.object({
  id: z.string().min(1).max(120),
  sessionId: z.string().min(1).max(120),
  exerciseId: z.string().min(1).max(120),
  setNumber: z.number().int().min(1),
  mode: z.string().default('standard'),
  modifierPct: z.number().int().min(0).max(100).default(0),
  weightLb: z.number().min(0).max(500),
  repsCompleted: z.number().int().min(0).max(500),
  volumeLb: z.number().min(0).default(0),
  rpe: z.number().nullable().optional(),
  timestamp: z.string(),
  updatedAtMs: z.number().nonnegative().default(0),
  // The set's own lifter; missing/null from older kiosks (= the session's owner).
  userId: z.string().min(1).max(120).nullable().optional(),
  ...historyEditFields,
}).merge(SetPlanSchema);

const SyncPrSchema = z.object({
  id: z.string().min(1).max(120),
  userId: z.string().min(1).max(120),
  exerciseId: z.string().min(1).max(120),
  oneRepMaxEst: z.number().min(0),
  maxWeightLb: z.number().min(0),
  updatedAt: z.string().optional(),
  updatedAtMs: z.number().nonnegative().default(0),
});

const SyncFriendSchema = z.object({
  id: z.string().min(1).max(120),
  userId: z.string().min(1).max(120),
  npub: z.string().min(1).max(128),
  pubkeyHex: z.string().min(1).max(128),
  displayName: z.string().min(1).max(80),
  avatarUrl: z.string().nullable().optional(),
  relaysJson: z.string().nullable().optional(),
  lastSeenAt: z.string().nullable().optional(),
  createdAt: z.string().optional(),
  updatedAt: z.string().optional(),
  updatedAtMs: z.number().nonnegative().default(0),
  deletedAtMs: z.number().nullable().optional(),
});

const SyncPushSchema = z.object({
  deviceId: z.string().max(120).default('tonal-kiosk'),
  pushedAtMs: z.number().nonnegative().default(0),
  users: z.array(SyncUserSchema).default([]),
  // Unchanged profiles of lifters the pushed sets record: created when missing, never merged.
  lifterProfiles: z.array(SyncUserSchema).default([]),
  exercises: z.array(SyncExerciseSchema).default([]),
  templates: z.array(SyncTemplateSchema).default([]),
  sessions: z.array(SyncSessionSchema).default([]),
  setLogs: z.array(SyncSetLogSchema).default([]),
  personalRecords: z.array(SyncPrSchema).default([]),
  friends: z.array(SyncFriendSchema).default([]),
});

function parseScheduleDays(raw: string | null | undefined): number[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed)
      ? parsed.filter((d): d is number => Number.isInteger(d) && d >= 0 && d <= 6)
      : [];
  } catch {
    return [];
  }
}

function rewriteBlocksExerciseIds(
  blocksJson: string,
  remap: Record<string, string>
): string {
  if (Object.keys(remap).length === 0) return blocksJson;
  try {
    const parsed = JSON.parse(blocksJson);
    if (!Array.isArray(parsed)) return blocksJson;
    const mapped = parsed.map((blk: Record<string, unknown>) => {
      if (!Array.isArray(blk.items)) return blk;
      return {
        ...blk,
        items: blk.items.map((item: Record<string, unknown>) => {
          const oldId = typeof item.exerciseId === 'string' ? item.exerciseId : '';
          return {
            ...item,
            exerciseId: remap[oldId] ?? oldId,
          };
        }),
      };
    });
    return JSON.stringify(mapped);
  } catch {
    return blocksJson;
  }
}

function parseJsonOrNull(raw: string): unknown {
  try {
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

function toSafeDate(ms: number | null | undefined, fallback?: string): Date {
  if (typeof ms === 'number' && Number.isFinite(ms) && ms > 0) {
    return new Date(ms);
  }
  if (fallback) {
    const d = new Date(fallback);
    if (!Number.isNaN(d.getTime())) return d;
  }
  return new Date();
}

export interface SyncRouterDeps {
  broadcastToClients: BroadcastFn;
  notifyTonalSyncPoke?: (originDeviceId?: string) => void;
  isTonalSyncConnected?: () => boolean;
  /** Fail-safe WEIGHT OFF, sent when a pushed deletion ends the active workout. */
  disableResistance: () => Promise<boolean>;
}

export function createSyncRouter(deps: SyncRouterDeps): Router {
  const router = Router();

  router.get('/status', async (_req, res, next) => {
    try {
      const pending = await getPendingQueuedWorkout();
      res.json({
        ok: true,
        syncProtocolVersion: SYNC_PROTOCOL_VERSION,
        serverTimeMs: Date.now(),
        tonalSyncConnected: deps.isTonalSyncConnected?.() ?? false,
        hasPendingQueuedWorkout: pending !== null,
      });
    } catch (err) {
      next(err);
    }
  });

  router.post('/push', async (req, res, next) => {
    try {
      const bundle = SyncPushSchema.parse(req.body ?? {});
      const exerciseIdRemap: Record<string, string> = {};
      const acceptedCounts: Record<string, number> = {
        users: 0,
        exercises: 0,
        templates: 0,
        sessions: 0,
        setLogs: 0,
        personalRecords: 0,
        friends: 0,
      };
      const rejectedTemplates: Array<{ id: string; name: string; unknownExerciseIds: string[] }> = [];

      await prisma.$transaction(async (tx) => {
        // 1. Users (LWW)
        // keepVersion: store the snapshot's own version instead of the insert time, so it never wins
        // last-write-wins over a newer edit on the kiosk that sent it.
        const createUser = async (u: (typeof bundle.users)[number], keepVersion = false) => {
          await tx.user.create({
            data: {
              // Capped at the server's now: a snapshot from a kiosk whose clock runs ahead must not
              // set a future version that later real edits and deletions lose to.
              ...(keepVersion ? { updatedAt: new Date(Math.min(u.updatedAtMs, Date.now())) } : {}),
              id: u.id,
              name: u.name,
              avatarColor: u.avatarColor,
              preferredMusicProvider: u.preferredMusicProvider,
              themeMode: u.themeMode,
              accentColor: u.accentColor,
              weightUnit: u.weightUnit,
              weekStart: u.weekStart ?? null,
              nostrPubKeyHex: u.nostrPubKeyHex ?? null,
              nostrNpub: u.nostrNpub ?? null,
              nostrRelays: u.nostrRelays ?? null,
              shareWorkouts: u.shareWorkouts,
              createdAt: toSafeDate(null, u.createdAt),
              deletedAt: u.deletedAtMs ? new Date(u.deletedAtMs) : null,
            },
          });
          // Demo-PiP lives in the runtime settings file. Written inside the transaction on purpose: if
          // the write fails, the push rolls back and the kiosk's retry creates the profile and its
          // setting together (after a commit, a retry would find the profile and skip it).
          setDemoPipEnabled(u.id, u.demoPipEnabled);
          acceptedCounts.users += 1;
        };
        for (const u of bundle.users) {
          const existing = await tx.user.findUnique({ where: { id: u.id } });
          const deletedAt = u.deletedAtMs ? new Date(u.deletedAtMs) : null;
          if (!existing) {
            await createUser(u);
          } else if (u.updatedAtMs >= existing.updatedAt.getTime()) {
            await tx.user.update({
              where: { id: u.id },
              data: {
                name: u.name,
                avatarColor: u.avatarColor,
                preferredMusicProvider: u.preferredMusicProvider,
                themeMode: u.themeMode,
                accentColor: u.accentColor,
                weightUnit: u.weightUnit,
                ...(u.weekStart != null ? { weekStart: u.weekStart } : {}),
                ...(u.nostrPubKeyHex ? { nostrPubKeyHex: u.nostrPubKeyHex } : {}),
                ...(u.nostrNpub ? { nostrNpub: u.nostrNpub } : {}),
                ...(u.nostrRelays ? { nostrRelays: u.nostrRelays } : {}),
                shareWorkouts: u.shareWorkouts,
                deletedAt,
              },
            });
            setDemoPipEnabled(u.id, u.demoPipEnabled);
            acceptedCounts.users += 1;
          }
        }
        // Lifter profiles: only a missing one is created (deleted ones included), at its own version,
        // so a set can store its lifter; an unchanged snapshot never overwrites a profile the server
        // has. Peers get it with the sets that name it (pull adds profiles its sets reference).
        for (const u of bundle.lifterProfiles) {
          if (!(await tx.user.findUnique({ where: { id: u.id }, select: { id: true } }))) await createUser(u, true);
        }

        // 2. Exercises (match by id, then unique name, then catalog key; build canonical remap)
        for (const ex of bundle.exercises) {
          const byId = await tx.exercise.findUnique({ where: { id: ex.id } });
          const byName = !byId
            ? await tx.exercise.findUnique({ where: { name: ex.name } })
            : null;
          // A built-in this server holds under another id (older installs keep their own ids, or the
          // owner renamed it) is the same move: merge into it instead of adding a second row with that
          // key. Live row first, then the newest.
          const byKey = !byId && !byName && ex.catalogKey
            ? await tx.exercise.findFirst({
                where: { catalogKey: ex.catalogKey },
                orderBy: [{ deletedAt: { sort: 'asc', nulls: 'first' } }, { updatedAt: 'desc' }],
              })
            : null;
          const matched = byName ?? byKey;
          const existing = byId ?? matched;
          const deletedAt = ex.deletedAtMs ? new Date(ex.deletedAtMs) : null;

          if (matched && matched.id !== ex.id) {
            exerciseIdRemap[ex.id] = matched.id;
          }

          if (!existing) {
            await tx.exercise.create({
              data: {
                id: ex.id,
                name: ex.name,
                accessory: ex.accessory,
                recommendedHeight: ex.recommendedHeight,
                recommendedRotation: ex.recommendedRotation,
                recommendedAngle: ex.recommendedAngle,
                ...normalizeSyncedAllowedPositions(ex),
                ...syncedExerciseFields(ex),
                notes: ex.notes ?? null,
                mediaUrl: ex.mediaUrl ?? null,
                ...syncedCatalogFields(ex),
                deletedAt,
              },
            });
            acceptedCounts.exercises += 1;
          } else if (ex.updatedAtMs >= existing.updatedAt.getTime()) {
            const nameConflict = existing.name !== ex.name
              ? await tx.exercise.findFirst({ where: { name: ex.name, NOT: { id: existing.id } } })
              : null;
            await tx.exercise.update({
              where: { id: existing.id },
              data: {
                ...(nameConflict ? {} : { name: ex.name }),
                accessory: ex.accessory,
                recommendedHeight: ex.recommendedHeight,
                recommendedRotation: ex.recommendedRotation,
                recommendedAngle: ex.recommendedAngle,
                ...normalizeSyncedAllowedPositions(ex, existing),
                ...syncedExerciseFields(ex, existing),
                notes: ex.notes ?? null,
                mediaUrl: ex.mediaUrl ?? null,
                ...syncedCatalogFields(ex, existing, existing.id === ex.id),
                deletedAt,
              },
            });
            acceptedCounts.exercises += 1;
          }
        }

        // 3. Templates (LWW + rewrite remapped exercise IDs).
        // A live template that references an exercise this server has never seen is skipped and
        // reported in rejectedTemplates, instead of failing the push (which would also drop its
        // sessions and sets). Soft-deleted exercises still count as known: sync mirrors the
        // device's state, and a routine whose exercise was deleted later is handled at run time.
        // Indexed by position, not template id: a push may repeat an id, and each entry is checked
        // against its own blocks.
        const templateExerciseIds = bundle.templates.map((tpl) =>
          tpl.deletedAtMs
            ? []
            : exerciseIdsInBlocks(parseJsonOrNull(rewriteBlocksExerciseIds(tpl.blocksJson, exerciseIdRemap)))
        );
        const unknownExerciseIds = new Set(
          await findUnknownExerciseIds(Array.from(new Set(templateExerciseIds.flat())), {
            db: tx,
            includeDeleted: true,
          })
        );
        for (const [tplIdx, tpl] of bundle.templates.entries()) {
          const existing = await tx.workoutTemplate.findUnique({ where: { id: tpl.id } });
          const cleanBlocks = rewriteBlocksExerciseIds(tpl.blocksJson, exerciseIdRemap);
          const scheduleStr = JSON.stringify(tpl.scheduleDays);
          const deletedAt = tpl.deletedAtMs ? new Date(tpl.deletedAtMs) : null;
          const archivedAt =
            tpl.archivedAtMs === undefined ? undefined : tpl.archivedAtMs === null ? null : new Date(tpl.archivedAtMs);
          const missing = templateExerciseIds[tplIdx].filter((id) => unknownExerciseIds.has(id));
          const wouldWrite = !existing || tpl.updatedAtMs >= existing.updatedAt.getTime();
          if (wouldWrite && missing.length > 0) {
            rejectedTemplates.push({ id: tpl.id, name: tpl.name, unknownExerciseIds: missing });
            continue;
          }
          if (!existing) {
            await tx.workoutTemplate.create({
              data: {
                id: tpl.id,
                userId: tpl.userId,
                name: tpl.name,
                description: tpl.description ?? null,
                blocksJson: cleanBlocks,
                scheduleDays: scheduleStr,
                createdAt: toSafeDate(null, tpl.createdAt),
                deletedAt,
                archivedAt: archivedAt ?? null,
              },
            });
            acceptedCounts.templates += 1;
          } else if (tpl.updatedAtMs >= existing.updatedAt.getTime()) {
            await tx.workoutTemplate.update({
              where: { id: tpl.id },
              data: {
                userId: tpl.userId,
                name: tpl.name,
                description: tpl.description ?? null,
                blocksJson: cleanBlocks,
                scheduleDays: scheduleStr,
                deletedAt,
                ...(archivedAt !== undefined ? { archivedAt } : {}),
              },
            });
            acceptedCounts.templates += 1;
          }
        }

        // 4. Sessions (idempotent upsert, preserve completedAt; the deletion mark is update-if-newer)
        const volumeSessions = new Set<string>();
        for (const s of bundle.sessions) {
          const editAware = s.revisionMs != null;
          const existing = await tx.workoutSession.findUnique({ where: { id: s.id } });
          const validTemplate = s.templateId
            ? await tx.workoutTemplate.findUnique({ where: { id: s.templateId }, select: { id: true } })
            : null;
          if (!existing) {
            await tx.workoutSession.create({
              data: {
                id: s.id,
                userId: s.userId,
                templateId: validTemplate ? s.templateId : null,
                startedAt: toSafeDate(null, s.startedAt),
                completedAt: s.completedAt ? toSafeDate(null, s.completedAt) : null,
                totalVolume: s.totalVolume,
                deletedAtMs: editAware ? (s.deletedAtMs ?? null) : null,
                revisionMs: editAware ? s.revisionMs : null,
                heartRateSummaryJson: s.heartRateSummaryJson ?? null,
              },
            });
            acceptedCounts.sessions += 1;
          } else {
            const newer = editAware && isNewerRevision(s.revisionMs, sessionRevisionMs(existing));
            await tx.workoutSession.update({
              where: { id: s.id },
              data: {
                completedAt:
                  existing.completedAt ??
                  (s.completedAt ? toSafeDate(null, s.completedAt) : null),
                // Recomputed from the live sets below when the workout has any.
                totalVolume: Math.max(existing.totalVolume, s.totalVolume),
                // An omitted mark is no change; only an explicit null is an Undo.
                ...(newer
                  ? { ...(s.deletedAtMs !== undefined ? { deletedAtMs: s.deletedAtMs } : {}), revisionMs: s.revisionMs }
                  : {}),
                heartRateSummaryJson: existing.heartRateSummaryJson ?? s.heartRateSummaryJson ?? null,
              },
            });
            acceptedCounts.sessions += 1;
          }
          volumeSessions.add(s.id);
        }

        // 5. SetLogs: new ones are inserted (idempotent on UUID). An existing one takes an edit-aware
        // peer's weight, reps, volume and deletion mark when its revision is newer; an older peer's
        // push changes nothing but a missing lifter. Touched workouts get their volume recomputed.
        // A lifter is stored only if the server has that profile (soft-deleted ones count, so old
        // attribution stays valid). An unknown one is stored as none: reads fall back to the session
        // owner, and since a stored lifter is final, a later push naming a known profile can still fill it.
        const knownLifters = new Map<string, boolean>();
        const knownLifter = async (id: string | null | undefined): Promise<string | null> => {
          if (!id) return null;
          let known = knownLifters.get(id);
          if (known === undefined) {
            known = (await tx.user.findUnique({ where: { id }, select: { id: true } })) != null;
            knownLifters.set(id, known);
          }
          return known ? id : null;
        };
        for (const log of bundle.setLogs) {
          const editAware = log.revisionMs != null;
          const exists = await tx.setLog.findUnique({
            where: { id: log.id },
            select: { id: true, userId: true, sessionId: true, revisionMs: true, timestamp: true },
          });
          if (exists) {
            if (
              editAware &&
              exists.sessionId === log.sessionId &&
              isNewerRevision(log.revisionMs, setRevisionMs(exists))
            ) {
              await tx.setLog.update({
                where: { id: log.id },
                data: {
                  weightLb: log.weightLb,
                  repsCompleted: log.repsCompleted,
                  volumeLb: log.volumeLb,
                  ...(log.deletedAtMs !== undefined ? { deletedAtMs: log.deletedAtMs } : {}),
                  revisionMs: log.revisionMs,
                },
              });
              volumeSessions.add(log.sessionId);
              acceptedCounts.setLogs += 1;
            }
            // Sets are append-only, except a lifter the server never stored (e.g. the set came
            // through a server without the column): fill it in, never replace a stored one, and only
            // from a push that describes the same set (same session).
            const lifter = exists.userId == null && exists.sessionId === log.sessionId
              ? await knownLifter(log.userId)
              : null;
            if (lifter) {
              await tx.setLog.updateMany({
                where: { id: log.id, userId: null, sessionId: log.sessionId },
                data: { userId: lifter },
              });
            }
            continue;
          }
          const mappedExId = exerciseIdRemap[log.exerciseId] ?? log.exerciseId;
          const sessionExists = await tx.workoutSession.findUnique({
            where: { id: log.sessionId },
            select: { id: true },
          });
          if (!sessionExists) continue;
          await tx.setLog.create({
            data: {
              id: log.id,
              sessionId: log.sessionId,
              exerciseId: mappedExId,
              setNumber: log.setNumber,
              mode: log.mode,
              modifierPct: log.modifierPct,
              weightLb: log.weightLb,
              repsCompleted: log.repsCompleted,
              volumeLb: log.volumeLb,
              rpe: log.rpe ?? null,
              ...setPlanColumns(log),
              timestamp: toSafeDate(null, log.timestamp),
              userId: await knownLifter(log.userId),
              deletedAtMs: editAware ? (log.deletedAtMs ?? null) : null,
              revisionMs: editAware ? log.revisionMs : null,
            },
          });
          volumeSessions.add(log.sessionId);
          acceptedCounts.setLogs += 1;
        }
        // A workout's volume is the sum of its live sets, so neither a stale pushed total (MAX
        // above) nor a deleted set's volume survives. A workout with no set rows here keeps its total.
        for (const sid of volumeSessions) {
          await recomputeSessionVolume(tx, sid);
        }

        // 6. PersonalRecords (max envelope). A PR with no estimated 1RM came from a set with
        // no completed reps: skip that row (not the whole push, so its sessions and set logs
        // still land) so an unpatched peer can't sync a 0-rep "record" back in.
        for (const pr of bundle.personalRecords) {
          if (!(pr.oneRepMaxEst > 0)) continue;
          const mappedExId = exerciseIdRemap[pr.exerciseId] ?? pr.exerciseId;
          const existing = await tx.personalRecord.findUnique({
            where: {
              userId_exerciseId: {
                userId: pr.userId,
                exerciseId: mappedExId,
              },
            },
          });
          if (!existing) {
            await tx.personalRecord.create({
              data: {
                id: pr.id,
                userId: pr.userId,
                exerciseId: mappedExId,
                oneRepMaxEst: pr.oneRepMaxEst,
                maxWeightLb: pr.maxWeightLb,
              },
            });
          } else {
            await tx.personalRecord.update({
              where: { id: existing.id },
              data: {
                oneRepMaxEst: Math.max(existing.oneRepMaxEst, pr.oneRepMaxEst),
                maxWeightLb: Math.max(existing.maxWeightLb, pr.maxWeightLb),
              },
            });
          }
          acceptedCounts.personalRecords += 1;
        }

        // 7. Friends (LWW on unique [userId, pubkeyHex])
        for (const fr of bundle.friends) {
          const existing = await tx.friend.findUnique({
            where: {
              userId_pubkeyHex: {
                userId: fr.userId,
                pubkeyHex: fr.pubkeyHex,
              },
            },
          });
          const deletedAt = fr.deletedAtMs ? new Date(fr.deletedAtMs) : null;
          if (!existing) {
            await tx.friend.create({
              data: {
                id: fr.id,
                userId: fr.userId,
                npub: fr.npub,
                pubkeyHex: fr.pubkeyHex,
                displayName: fr.displayName,
                avatarUrl: fr.avatarUrl ?? null,
                relaysJson: fr.relaysJson ?? null,
                lastSeenAt: fr.lastSeenAt ? toSafeDate(null, fr.lastSeenAt) : null,
                createdAt: toSafeDate(null, fr.createdAt),
                deletedAt,
              },
            });
            acceptedCounts.friends += 1;
          } else if (fr.updatedAtMs >= existing.updatedAt.getTime()) {
            await tx.friend.update({
              where: { id: existing.id },
              data: {
                npub: fr.npub,
                displayName: fr.displayName,
                avatarUrl: fr.avatarUrl ?? null,
                relaysJson: fr.relaysJson ?? null,
                lastSeenAt: fr.lastSeenAt ? toSafeDate(null, fr.lastSeenAt) : existing.lastSeenAt,
                deletedAt,
              },
            });
            acceptedCounts.friends += 1;
          }
        }
      });

      // A pushed deletion of the workout this server advertises as active ends it here too, without a
      // completion event (a kiosk never deletes its own workout in progress, so this one is another
      // client's, deleted from a kiosk's History).
      const activeSessionId = sessionCoordinator.getState().activeSessionId;
      if (activeSessionId && bundle.sessions.some((s) => s.id === activeSessionId && s.deletedAtMs != null)) {
        const active = await prisma.workoutSession.findUnique({
          where: { id: activeSessionId },
          select: { deletedAtMs: true },
        });
        if (active?.deletedAtMs != null) endDeletedActiveSession(activeSessionId, deps.disableResistance);
      }

      if (acceptedCounts.users > 0) deps.broadcastToClients({ type: 'users_updated' });
      if (acceptedCounts.exercises > 0) deps.broadcastToClients({ type: 'exercises_updated' });
      if (acceptedCounts.templates > 0) deps.broadcastToClients({ type: 'templates_updated' });
      if (
        acceptedCounts.users + acceptedCounts.exercises + acceptedCounts.templates + acceptedCounts.sessions >
        0
      ) {
        deps.notifyTonalSyncPoke?.(bundle.deviceId);
      }

      res.json({
        ok: true,
        syncProtocolVersion: SYNC_PROTOCOL_VERSION,
        serverTimeMs: Date.now(),
        exerciseIdRemap,
        acceptedCounts,
        rejectedTemplates,
        // Tells an edit-aware kiosk that this server stores edits and deletion marks (PR 14b).
        historyEditSync: true,
      });
    } catch (err) {
      next(err);
    }
  });

  async function buildPullPayload(sinceMs: number, includeParentTombstones: boolean) {
    const sinceDate = sinceMs > 0 ? new Date(sinceMs) : null;
    const serverTimeMs = Date.now();
    // Always include parent tombstones on full pulls/restore bundles so foreign-key integrity
    // never breaks when historical sessions/logs reference soft-deleted users, exercises, or routines.
    const includeDeleted = includeParentTombstones || sinceMs === 0;

    const [users, exercises, templates, sessions, setLogs, prs, friends, pendingQueuedWorkout] =
      await Promise.all([
        prisma.user.findMany({
          where: {
            ...(includeDeleted ? {} : { deletedAt: null }),
            ...(sinceDate ? { updatedAt: { gte: sinceDate } } : {}),
          },
          orderBy: { createdAt: 'asc' },
        }),
        prisma.exercise.findMany({
          where: {
            ...(includeDeleted ? {} : { deletedAt: null }),
            // Catalog reconcile writes keep last-writer-wins stamps (often far in the past), so
            // catalogAppliedAt brings them into delta pulls.
            ...(sinceDate
              ? { OR: [{ updatedAt: { gte: sinceDate } }, { catalogAppliedAt: { gte: sinceDate } }] }
              : {}),
          },
          orderBy: { name: 'asc' },
        }),
        prisma.workoutTemplate.findMany({
          where: {
            ...(includeDeleted ? {} : { deletedAt: null }),
            ...(sinceDate ? { updatedAt: { gte: sinceDate } } : {}),
          },
          orderBy: { createdAt: 'desc' },
        }),
        prisma.workoutSession.findMany({
          where: sinceDate ? { updatedAt: { gte: sinceDate } } : undefined,
          orderBy: { startedAt: 'desc' },
        }),
        prisma.setLog.findMany({
          where: sinceDate ? { updatedAt: { gte: sinceDate } } : undefined,
          orderBy: { timestamp: 'asc' },
        }),
        // Never hand out a PR with no estimated 1RM (a 0-rep set's leftover), on pull or restore.
        prisma.personalRecord.findMany({
          where: {
            oneRepMaxEst: { gt: 0 },
            ...(sinceDate ? { updatedAt: { gte: sinceDate } } : {}),
          },
        }),
        prisma.friend.findMany({
          where: {
            ...(includeDeleted ? {} : { deletedAt: null }),
            ...(sinceDate ? { updatedAt: { gte: sinceDate } } : {}),
          },
        }),
        getPendingQueuedWorkout(),
      ]);
    // A profile created from a set push or epoch-0 demo seed can have updatedAt older than this
    // cursor: include every profile referenced by pulled sets, templates, or sessions so foreign
    // keys on the tablet always resolve cleanly on incremental pulls.
    const pulledUserIds = new Set(users.map((u) => u.id));
    const missingLifterIds = [
      ...new Set(
        [
          ...setLogs.map((l) => l.userId),
          ...templates.map((t) => t.userId),
          ...sessions.map((s) => s.userId),
        ].filter((id): id is string => !!id && !pulledUserIds.has(id))
      ),
    ];
    const lifterUsers = missingLifterIds.length > 0
      ? await prisma.user.findMany({ where: { id: { in: missingLifterIds } } })
      : [];

    return {
      syncProtocolVersion: SYNC_PROTOCOL_VERSION,
      serverTimeMs,
      users: [...users, ...lifterUsers].map((u) => ({
        id: u.id,
        name: u.name,
        avatarColor: u.avatarColor,
        preferredMusicProvider: u.preferredMusicProvider,
        themeMode: u.themeMode,
        accentColor: u.accentColor,
        weightUnit: u.weightUnit,
        weekStart: u.weekStart,
        nostrPubKeyHex: u.nostrPubKeyHex,
        nostrNpub: u.nostrNpub,
        nostrRelays: u.nostrRelays,
        shareWorkouts: u.shareWorkouts,
        demoPipEnabled: getDemoPipEnabled(u.id),
        createdAt: u.createdAt.toISOString(),
        updatedAt: u.updatedAt.toISOString(),
        updatedAtMs: u.updatedAt.getTime(),
        deletedAtMs: u.deletedAt ? u.deletedAt.getTime() : null,
      })),
      exercises: exercises.map((e) => ({
        id: e.id,
        name: e.name,
        muscleGroup: e.muscleGroup,
        accessory: e.accessory,
        recommendedHeight: e.recommendedHeight,
        recommendedRotation: e.recommendedRotation,
        recommendedAngle: e.recommendedAngle,
        allowedHeights: parsePositionSet(e.allowedHeights),
        allowedRotations: parsePositionSet(e.allowedRotations),
        allowedAngles: parsePositionSet(e.allowedAngles),
        unilateral: e.unilateral,
        notes: e.notes,
        mediaUrl: e.mediaUrl,
        // Stored values: null = no value yet (the receiver keeps its own, or leaves a new row unset).
        muscleGroups: parseMuscleGroups(e.muscleGroups).length > 0 ? parseMuscleGroups(e.muscleGroups) : null,
        place: e.place,
        sides: e.sides,
        tracking: e.tracking,
        catalogKey: e.catalogKey,
        catalogRev: e.catalogRev,
        catalogHash: e.catalogHash,
        updatedAtMs: e.updatedAt.getTime(),
        deletedAtMs: e.deletedAt ? e.deletedAt.getTime() : null,
      })),
      templates: templates.map((t) => ({
        id: t.id,
        userId: t.userId,
        name: t.name,
        description: t.description,
        blocksJson: t.blocksJson,
        scheduleDays: parseScheduleDays(t.scheduleDays),
        createdAt: t.createdAt.toISOString(),
        updatedAt: t.updatedAt.toISOString(),
        updatedAtMs: t.updatedAt.getTime(),
        deletedAtMs: t.deletedAt ? t.deletedAt.getTime() : null,
        archivedAtMs: t.archivedAt ? t.archivedAt.getTime() : null,
      })),
      sessions: sessions.map((s) => ({
        id: s.id,
        userId: s.userId,
        templateId: s.templateId,
        startedAt: s.startedAt.toISOString(),
        completedAt: s.completedAt ? s.completedAt.toISOString() : null,
        totalVolume: s.totalVolume,
        updatedAtMs: Math.max(s.updatedAt.getTime(), (s.completedAt ?? s.startedAt).getTime()),
        deletedAtMs: s.deletedAtMs == null ? null : wireMs(s.deletedAtMs),
        revisionMs: wireMs(sessionRevisionMs(s)),
        heartRateSummaryJson: s.heartRateSummaryJson ?? null,
      })),
      setLogs: setLogs.map((l) => ({
        id: l.id,
        sessionId: l.sessionId,
        exerciseId: l.exerciseId,
        setNumber: l.setNumber,
        mode: l.mode,
        modifierPct: l.modifierPct,
        weightLb: l.weightLb,
        repsCompleted: l.repsCompleted,
        volumeLb: l.volumeLb,
        rpe: l.rpe,
        targetReps: l.targetReps,
        targetWeightLb: l.targetWeightLb,
        blockIndex: l.blockIndex,
        stepIndex: l.stepIndex,
        timestamp: l.timestamp.toISOString(),
        updatedAtMs: Math.max(l.updatedAt.getTime(), l.timestamp.getTime()),
        userId: l.userId,
        deletedAtMs: l.deletedAtMs == null ? null : wireMs(l.deletedAtMs),
        revisionMs: wireMs(setRevisionMs(l)),
      })),
      personalRecords: prs.map((p) => ({
        id: p.id,
        userId: p.userId,
        exerciseId: p.exerciseId,
        oneRepMaxEst: p.oneRepMaxEst,
        maxWeightLb: p.maxWeightLb,
        updatedAt: p.updatedAt.toISOString(),
        updatedAtMs: p.updatedAt.getTime(),
      })),
      friends: friends.map((f) => ({
        id: f.id,
        userId: f.userId,
        npub: f.npub,
        pubkeyHex: f.pubkeyHex,
        displayName: f.displayName,
        avatarUrl: f.avatarUrl,
        relaysJson: f.relaysJson,
        lastSeenAt: f.lastSeenAt ? f.lastSeenAt.toISOString() : null,
        createdAt: f.createdAt.toISOString(),
        updatedAt: f.updatedAt.toISOString(),
        updatedAtMs: f.updatedAt.getTime(),
        deletedAtMs: f.deletedAt ? f.deletedAt.getTime() : null,
      })),
      pendingQueuedWorkout,
    };
  }

  router.get('/pull', async (req, res, next) => {
    try {
      const sinceRaw = typeof req.query.since === 'string' ? Number(req.query.since) : 0;
      const sinceMs = Number.isFinite(sinceRaw) && sinceRaw > 0 ? sinceRaw : 0;
      const payload = await buildPullPayload(sinceMs, sinceMs > 0);
      res.json(payload);
    } catch (err) {
      next(err);
    }
  });

  router.post('/ack-queued-workout', async (req, res, next) => {
    try {
      const body = req.body as { queuedAt?: unknown } | undefined;
      const queuedAt = typeof body?.queuedAt === 'string' ? body.queuedAt : undefined;
      await clearPendingQueuedWorkout(queuedAt);
      res.json({ ok: true });
    } catch (err) {
      next(err);
    }
  });

  const handleRestoreBundle = async (_req: unknown, res: { json: (v: unknown) => void }, next: (e: unknown) => void) => {
    try {
      const bundle = await buildPullPayload(0, true);
      res.json({
        version: 1,
        exportedAt: new Date().toISOString(),
        ...bundle,
      });
    } catch (err) {
      next(err);
    }
  };
  router.get('/restore-bundle', handleRestoreBundle);
  router.post('/restore-bundle', handleRestoreBundle);

  return router;
}
