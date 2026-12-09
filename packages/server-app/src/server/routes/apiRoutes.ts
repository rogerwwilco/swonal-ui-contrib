import { Router } from 'express';
import { SYNC_PROTOCOL_VERSION } from './syncRoutes';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { z } from 'zod';
import { Exercise, Prisma } from '@prisma/client';
import { AccessorySchema } from '../accessories';
import { SetPlanSchema, setPlanColumns } from '../setPlan';
import { prisma } from '../db';
import { getServerMode } from '../config';
import {
  createCustomWorkoutTemplate,
  getExercisesCatalog,
  queueWorkoutForSession,
  updateCustomWorkoutTemplate,
  WorkoutBlockSchema,
} from '../mcp/mcpServer';
import { endDeletedActiveSession, sessionCoordinator } from '../services/sessionState';
import {
  lastCompletedByTemplate,
  listWorkoutTemplates,
  parseArchivedFilter,
  parseRoutineSort,
  setTemplateArchived,
} from '../services/routineList';
import { aiCoachService } from '../services/aiCoach';
import { computeOverloadSuggestion, OVERLOAD_RECENT_SET_COUNT } from '../services/overloadSuggestion';
import {
  DEFAULT_MAX_HR_BPM,
  heartRateZonesFromMaxHr,
  LiveHeartRateStore,
  parseHeartRateSummaryJson,
} from '../services/heartRate';
import {
  getDemoPipEnabled,
  getEffectivePublicBaseUrl,
  getExperimentalModesEnabled,
  getPublicUrlOverride,
  setDemoPipEnabled,
  setExperimentalModesEnabled,
  setPublicUrlOverride,
} from '../services/runtimeSettings';
import { homeAssistantBus } from '../integrations/homeAssistantBus';
import { publishWorkout } from '../services/nostrFriendsService';
import { LIVE_SESSION, LIVE_SET, recomputeSessionVolume, workingMaxWeightLb } from '../services/historyEdits';
import { rotationWeightHold } from '../services/rotationWeight';
import {
  estimateOneRepMaxLb,
  formatWeight,
  MAX_WEIGHT_LB,
  MIN_WEIGHT_LB,
  WeightUnit,
} from '../utils/units';
import {
  allowedSetError,
  parsePositionSet,
  positionSetSchema,
  positionValueSchema,
  serializeAllowedPositions,
} from '../utils/armPositions';
import {
  explicitFieldsForCreate,
  fieldsForUpdate,
  MuscleGroupListSchema,
  PLACES,
  SIDES,
  toApiExerciseRow,
  TRACKING,
} from '../utils/exerciseFields';

export interface DaemonCommandSender {
  sendToDaemon: (msg: Record<string, unknown>) => boolean;
  broadcastToClients: (msg: Record<string, unknown>) => void;
  isDaemonConnected: () => boolean;
  isTonalSyncConnected?: () => boolean;
  /** Fail-safe WEIGHT OFF (daemon socket and loopback HTTP), sent before an active workout ends abnormally. */
  disableResistance: () => Promise<boolean>;
  updateExperimentalModes?: (enabled: boolean) => Promise<{ ok: boolean; enabled: boolean }>;
}

const UserBaseSchema = z.object({
  name: z.string().min(1).max(40),
  avatarColor: z.string().regex(/^#[0-9A-Fa-f]{6}$/),
  accentColor: z.string().regex(/^#[0-9A-Fa-f]{6}$/),
  themeMode: z.enum(['dark', 'light', 'system']),
  weightUnit: z.enum(['LB', 'KG']),
  preferredMusicProvider: z.string(),
  // java.util.Calendar day (1 = Sunday, 2 = Monday). On create, left out or null = no stored week
  // start (the region default), as on the kiosk. On update (below), left out or null = keep the
  // stored value: reads return null for a profile with no week start, and the kiosk route and
  // /sync/push treat null the same way.
  weekStart: z.number().int().min(1).max(7).nullish(),
});

const CreateUserSchema = UserBaseSchema.extend({
  avatarColor: UserBaseSchema.shape.avatarColor.default('#3B82F6'),
  accentColor: UserBaseSchema.shape.accentColor.default('#00F0FF'),
  themeMode: UserBaseSchema.shape.themeMode.default('dark'),
  weightUnit: UserBaseSchema.shape.weightUnit.default('LB'),
  preferredMusicProvider: UserBaseSchema.shape.preferredMusicProvider.default('spotify'),
});

const UpdateUserSchema = UserBaseSchema.partial();

const ScheduleDaysSchema = z.array(z.number().int().min(0).max(6)).max(7);

const CreateTemplateSchema = z.object({
  userId: z.string().uuid(),
  name: z.string().min(1),
  description: z.string().optional(),
  unit: z.enum(['LB', 'KG']).optional(),
  blocks: z.array(WorkoutBlockSchema).min(1),
  scheduleDays: ScheduleDaysSchema.optional(),
});

const UpdateTemplateSchema = z.object({
  name: z.string().min(1).optional(),
  description: z.string().optional(),
  unit: z.enum(['LB', 'KG']).optional(),
  blocks: z.array(WorkoutBlockSchema).min(1).optional(),
  scheduleDays: ScheduleDaysSchema.optional(),
});

function parseScheduleDays(raw: string | null | undefined): number[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter((d): d is number => Number.isInteger(d) && d >= 0 && d <= 6);
  } catch {
    return [];
  }
}

const CreateSessionSchema = z.object({
  userId: z.string().uuid(),
  templateId: z.string().uuid().optional().nullable(),
});

const LogSetSchema = z.object({
  userId: z.string().uuid().optional(),
  exerciseId: z.string().uuid(),
  setNumber: z.number().int().min(1),
  mode: z
    .enum([
      'standard',
      'eccentric',
      'chains',
      'spotter',
      'burnout',
      'smart_flex',
      'bell_eccentric',
      'reverse_chains_eccentric',
      'chains_eccentric',
      'quadratic_eccentric',
      'perturbation',
      'reverse_chains',
      'eccentric_reduction',
    ])
    .default('standard'),
  modifierPct: z.number().int().min(0).max(100).default(0),
  weightLb: z.number().min(MIN_WEIGHT_LB).max(MAX_WEIGHT_LB),
  repsCompleted: z.number().int().min(0).max(500),
  rpe: z.number().min(1).max(10).optional().nullable(),
  restSeconds: z.number().int().min(0).max(600).default(60),
}).merge(SetPlanSchema);

/** Whether any string (key or value) anywhere in a parsed JSON value contains `needle`. */
function jsonMentions(value: unknown, needle: string): boolean {
  if (typeof value === 'string') return value.includes(needle);
  if (Array.isArray(value)) return value.some((v) => jsonMentions(v, needle));
  if (typeof value === 'object' && value !== null) {
    return Object.entries(value).some(([k, v]) => k.includes(needle) || jsonMentions(v, needle));
  }
  return false;
}

/**
 * Whether a blocks array (`[{ items: [{ exerciseId }] }]`) uses `exerciseId`, comparing
 * decoded ids (so a JSON escape like `\u0061` can't hide one). Anything that isn't that
 * shape (including an item without a string `exerciseId`) counts as a use if `mentionsIt`
 * says the routine mentions the id anywhere: if we can't rule the reference out we fail closed.
 */
function blocksReferenceExercise(blocks: unknown, exerciseId: string, mentionsIt: () => boolean): boolean {
  if (!Array.isArray(blocks)) return mentionsIt();
  for (const block of blocks) {
    const items = typeof block === 'object' && block !== null ? (block as { items?: unknown }).items : undefined;
    if (!Array.isArray(items)) return mentionsIt();
    for (const item of items) {
      if (typeof item !== 'object' || item === null || Array.isArray(item)) return mentionsIt();
      const id = (item as { exerciseId?: unknown }).exerciseId;
      if (typeof id !== 'string') return mentionsIt();
      if (id === exerciseId) return true;
    }
  }
  return false;
}

/**
 * Whether serialized JSON holding blocks uses `exerciseId`. `pickBlocks` selects
 * the blocks array from the parsed value (default: the value itself). JSON that
 * can't be parsed counts as a use if its raw text mentions the id (fail closed).
 */
function jsonReferencesExercise(
  raw: string,
  exerciseId: string,
  pickBlocks: (parsed: unknown) => unknown = (parsed) => parsed
): boolean {
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return raw.includes(exerciseId);
  }
  let blocks: unknown;
  try {
    blocks = pickBlocks(parsed);
  } catch {
    blocks = undefined;
  }
  return blocksReferenceExercise(blocks, exerciseId, () => jsonMentions(parsed, exerciseId));
}

export function createApiRouter(
  bridge: DaemonCommandSender,
  liveHeartRateStore?: LiveHeartRateStore
): Router {
  const router = Router();
  const liveHeartRate = liveHeartRateStore ?? new LiveHeartRateStore();

  router.get('/health', (_req, res) => {
    res.json({
      status: 'ok',
      syncProtocolVersion: SYNC_PROTOCOL_VERSION,
      serverMode: getServerMode(),
      daemonConnected: bridge.isDaemonConnected(),
      sessionState: sessionCoordinator.getState(),
      timestamp: new Date().toISOString(),
    });
  });

const PUBLIC_USER_SELECT = {
  id: true,
  name: true,
  avatarColor: true,
  preferredMusicProvider: true,
  themeMode: true,
  accentColor: true,
  weightUnit: true,
  weekStart: true,
  nostrPubKeyHex: true,
  nostrNpub: true,
  nostrRelays: true,
  shareWorkouts: true,
  createdAt: true,
  updatedAt: true,
} as const;

  router.get('/state', async (_req, res, next) => {
    try {
      const [users, exercises, templates] = await Promise.all([
        prisma.user.findMany({
          where: { deletedAt: null },
          select: PUBLIC_USER_SELECT,
          orderBy: { createdAt: 'asc' },
        }),
        getExercisesCatalog(),
        // Archived routines included (each has archivedAt): clients built before archiving keep
        // seeing them, and newer ones filter. lastCompletedAt feeds the "Recently done" sort.
        listWorkoutTemplates({ archived: 'include', sort: 'newest' }),
      ]);
      res.json({
        serverMode: getServerMode(),
        sessionState: sessionCoordinator.getState(),
        daemonConnected: bridge.isDaemonConnected(),
        tonalSyncConnected: bridge.isTonalSyncConnected?.() ?? false,
        experimentalModesEnabled: getExperimentalModesEnabled(),
        users,
        exercises,
        templates: templates.map((t) => ({
          ...t,
          blocks: JSON.parse(t.blocksJson),
          scheduleDays: parseScheduleDays(t.scheduleDays),
        })),
        heartRate: liveHeartRate.getFresh(),
      });
    } catch (err) {
      next(err);
    }
  });

  // Live Heart Rate Ingest & Query (for wearables / companion bridges)
  const HeartRateIngestSchema = z.object({
    bpm: z.number().min(25).max(250),
    source: z.string().trim().max(32).optional(),
    sensorName: z.string().trim().max(80).nullable().optional(),
    userId: z.string().trim().max(120).nullable().optional(),
    maxHr: z.number().int().min(110).max(230).optional(),
  });

  router.get('/heart-rate', (_req, res) => {
    res.json({
      heartRate: liveHeartRate.getFresh(),
      zones: liveHeartRate.getFreshZones(),
    });
  });

  router.post('/heart-rate', (req, res, next) => {
    try {
      const parsed = HeartRateIngestSchema.parse(req.body);
      const snapshot = liveHeartRate.record(parsed.bpm, {
        source: parsed.source ?? 'api',
        sensorName: parsed.sensorName ?? null,
        userId: parsed.userId ?? sessionCoordinator.getState().activeUserId ?? null,
        maxHr: parsed.maxHr,
      });
      if (!snapshot) {
        return res.status(400).json({ error: 'Invalid bpm (must be 25..250)' });
      }
      bridge.broadcastToClients({ type: 'heart_rate', heartRate: snapshot });
      res.json({ ok: true, heartRate: snapshot });
    } catch (err) {
      next(err);
    }
  });

  router.delete('/heart-rate', (_req, res) => {
    liveHeartRate.clear();
    bridge.broadcastToClients({ type: 'heart_rate', heartRate: null });
    res.json({ ok: true });
  });

  // Users
  router.get('/users', async (_req, res, next) => {
    try {
      const users = await prisma.user.findMany({
        where: { deletedAt: null },
        select: PUBLIC_USER_SELECT,
        orderBy: { createdAt: 'asc' },
      });
      res.json(users);
    } catch (err) {
      next(err);
    }
  });

  router.post('/users', async (req, res, next) => {
    try {
      const parsed = CreateUserSchema.parse(req.body);
      const user = await prisma.user.create({
        data: { ...parsed, weekStart: parsed.weekStart ?? undefined },
        select: PUBLIC_USER_SELECT,
      });
      bridge.broadcastToClients({ type: 'users_updated' });
      res.status(201).json(user);
    } catch (err) {
      next(err);
    }
  });

  router.patch('/users/:id', async (req, res, next) => {
    try {
      const parsed = UpdateUserSchema.parse(req.body);
      const existing = await prisma.user.findFirst({
        where: { id: req.params.id, deletedAt: null },
        select: { id: true },
      });
      if (!existing) {
        res.status(404).json({ error: 'User not found' });
        return;
      }
      const user = await prisma.user.update({
        where: { id: req.params.id },
        data: { ...parsed, weekStart: parsed.weekStart ?? undefined },
        select: PUBLIC_USER_SELECT,
      });
      bridge.broadcastToClients({ type: 'user_updated', user });
      res.json(user);
    } catch (err) {
      next(err);
    }
  });

  router.delete('/users/:id', async (req, res, next) => {
    try {
      const existing = await prisma.user.findFirst({
        where: { id: req.params.id, deletedAt: null },
        select: { id: true },
      });
      if (!existing) {
        res.status(404).json({ error: 'User not found' });
        return;
      }
      const total = await prisma.user.count({ where: { deletedAt: null } });
      if (total <= 1) {
        res.status(400).json({ error: 'Cannot delete the last user profile' });
        return;
      }
      const now = new Date();
      await prisma.$transaction([
        prisma.user.update({
          where: { id: req.params.id },
          data: { deletedAt: now },
        }),
        prisma.workoutTemplate.updateMany({
          where: { userId: req.params.id, deletedAt: null },
          data: { deletedAt: now },
        }),
        prisma.friend.updateMany({
          where: { userId: req.params.id, deletedAt: null },
          data: { deletedAt: now },
        }),
      ]);
      const deletingWorkInLifter = sessionCoordinator.getState().partnerModeEnabled;
      sessionCoordinator.removeWorkInParticipant(req.params.id);
      if (sessionCoordinator.getState().activeUserId === req.params.id) {
        await sessionCoordinator.selectFallbackIfMissing(prisma, () => {
          if (deletingWorkInLifter) bridge.sendToDaemon({ type: 'reset_reps' });
        });
      }
      bridge.broadcastToClients({ type: 'users_updated' });
      res.json({ ok: true });
    } catch (err) {
      next(err);
    }
  });

  router.get('/users/:id/demo-pip', (req, res) => {
    res.json({ enabled: getDemoPipEnabled(req.params.id) });
  });

  router.patch('/users/:id/demo-pip', (req, res, next) => {
    try {
      const schema = z.object({ enabled: z.boolean() });
      const { enabled } = schema.parse(req.body ?? {});
      const saved = setDemoPipEnabled(req.params.id, enabled);
      bridge.broadcastToClients({
        type: 'demo_pip_updated',
        userId: req.params.id,
        enabled: saved,
      });
      res.json({ enabled: saved });
    } catch (err) {
      next(err);
    }
  });

  // Exercises
  router.get('/exercises', async (req, res, next) => {
    try {
      const muscleGroup =
        typeof req.query.muscleGroup === 'string' ? req.query.muscleGroup : undefined;
      const accessory =
        typeof req.query.accessory === 'string' ? req.query.accessory : undefined;
      const unilateral =
        req.query.unilateral === 'true'
          ? true
          : req.query.unilateral === 'false'
            ? false
            : undefined;
      const exercises = await getExercisesCatalog({ muscleGroup, accessory, unilateral });
      res.json(exercises);
    } catch (err) {
      next(err);
    }
  });

  const SafeMediaUrlSchema = z
    .string()
    .max(500)
    .refine(
      (v) => v.startsWith('/media/') || /^https?:\/\//i.test(v),
      'mediaUrl must be a /media/ path or http(s) URL'
    );

  router.patch('/exercises/:id/media', async (req, res, next) => {
    try {
      const schema = z.object({
        mediaUrl: SafeMediaUrlSchema.nullable(),
      });
      const { mediaUrl } = schema.parse(req.body);
      const updated = await prisma.exercise.update({
        where: { id: req.params.id },
        data: { mediaUrl },
      });
      bridge.broadcastToClients({ type: 'exercises_updated' });
      res.json(toApiExerciseRow(updated));
    } catch (err) {
      next(err);
    }
  });

  const ExerciseBaseSchema = z.object({
    name: z.string().min(1).max(80),
    // Short coaching cue shown during the set. Trimmed; null or "" clears it, leaving it out keeps it.
    notes: z
      .string()
      .trim()
      .max(500)
      .nullable()
      .optional()
      .transform((v) => (v === '' ? null : v)),
    // Required on create unless muscleGroups gives it (its first entry).
    muscleGroup: z.string().min(1).max(40).optional(),
    accessory: AccessorySchema,
    unilateral: z.boolean().optional(),
    isUnilateral: z.boolean().optional(),
    recommendedHeight: positionValueSchema('height'),
    recommendedRotation: positionValueSchema('rotation'),
    recommendedAngle: positionValueSchema('angle'),
    allowedHeights: positionSetSchema('height'),
    allowedRotations: positionSetSchema('rotation'),
    allowedAngles: positionSetSchema('angle'),
    mediaUrl: SafeMediaUrlSchema.nullable().optional(),
    // Optional; left out on update = keep. muscleGroups (main one first) also sets muscleGroup, and
    // sides also sets unilateral.
    muscleGroups: MuscleGroupListSchema.optional(),
    place: z.enum(PLACES).optional(),
    sides: z.enum(SIDES).optional(),
    tracking: z.enum(TRACKING).optional(),
  });

  const ExerciseSchema = ExerciseBaseSchema.extend({
    accessory: ExerciseBaseSchema.shape.accessory.default('HANDLES'),
    recommendedHeight: ExerciseBaseSchema.shape.recommendedHeight.default(4),
    recommendedRotation: ExerciseBaseSchema.shape.recommendedRotation.default(2),
    recommendedAngle: ExerciseBaseSchema.shape.recommendedAngle.default(1),
    allowedHeights: ExerciseBaseSchema.shape.allowedHeights.default([]),
    allowedRotations: ExerciseBaseSchema.shape.allowedRotations.default([]),
    allowedAngles: ExerciseBaseSchema.shape.allowedAngles.default([]),
  });

  const UpdateExerciseSchema = ExerciseBaseSchema.partial();

  router.post('/exercises', async (req, res, next) => {
    try {
      const parsed = ExerciseSchema.parse(req.body);
      const positionError = allowedSetError(parsed);
      if (positionError) {
        res.status(400).json({ error: positionError });
        return;
      }
      const {
        isUnilateral,
        unilateral,
        allowedHeights,
        allowedRotations,
        allowedAngles,
        muscleGroups,
        place,
        sides,
        tracking,
        ...rest
      } = parsed;
      const muscleGroup = rest.muscleGroup ?? muscleGroups?.[0];
      if (!muscleGroup) {
        res.status(400).json({ error: 'muscleGroup or muscleGroups is required' });
        return;
      }
      const allowed = serializeAllowedPositions({ allowedHeights, allowedRotations, allowedAngles });
      const given = {
        muscleGroup,
        muscleGroups,
        unilateral: unilateral ?? isUnilateral ?? false,
        place,
        sides,
        tracking,
      };
      // A POST for a name that exists replaces that row (as before), except the newer fields and
      // unilateral: there it is an update, so a client that doesn't send them (an older one) keeps the
      // stored values instead of resetting them to the defaults. The write only goes through while the
      // row still has that name and the stored list and sides it was worked out from, and reads again
      // otherwise (a concurrent rename then sends it down the create path).
      let created: Exercise | null = null;
      for (let attempt = 1; created === null; attempt++) {
        if (attempt > 5) {
          res.status(409).json({ error: 'The exercise kept changing during this update; try again.' });
          return;
        }
        const existing = await prisma.exercise.findUnique({ where: { name: rest.name } });
        if (!existing) {
          try {
            created = await prisma.exercise.create({
              data: { ...rest, ...allowed, ...explicitFieldsForCreate(given), mediaUrl: rest.mediaUrl || null },
            });
          } catch (err) {
            // Created by a concurrent request in between: update that one instead.
            if (!(err instanceof Prisma.PrismaClientKnownRequestError && err.code === 'P2002')) throw err;
          }
          continue;
        }
        const { count } = await prisma.exercise.updateMany({
          where: {
            id: existing.id,
            name: rest.name,
            muscleGroups: existing.muscleGroups,
            sides: existing.sides,
          },
          data: {
            ...rest,
            ...allowed,
            ...fieldsForUpdate({ ...given, unilateral: unilateral ?? isUnilateral }, existing),
            mediaUrl: rest.mediaUrl || null,
            deletedAt: null,
          },
        });
        if (count === 1) created = await prisma.exercise.findUniqueOrThrow({ where: { id: existing.id } });
      }
      bridge.broadcastToClients({ type: 'exercises_updated' });
      res.status(201).json(toApiExerciseRow(created));
    } catch (err) {
      next(err);
    }
  });

  router.patch('/exercises/:id', async (req, res, next) => {
    try {
      const parsed = UpdateExerciseSchema.parse(req.body);
      const {
        isUnilateral,
        unilateral,
        allowedHeights,
        allowedRotations,
        allowedAngles,
        muscleGroups,
        place,
        sides,
        tracking,
        ...rest
      } = parsed;
      // The write is worked out from the row it read (a muscleGroup alone moves to the front of the stored
      // list, unilateral alone keeps a one-sided sides, the positions are checked merged). So it only goes
      // through while the columns it read are unchanged; a PATCH committed in between makes it read again
      // instead of writing over that change with values derived from older ones.
      for (let attempt = 1; ; attempt++) {
        const existing = await prisma.exercise.findFirst({
          where: { id: req.params.id, deletedAt: null },
        });
        if (!existing) {
          res.status(404).json({ error: 'Exercise not found' });
          return;
        }
        // Validate the merged result so a partial update can't strand recommended* outside its set.
        const positionError = allowedSetError({
          recommendedHeight: parsed.recommendedHeight ?? existing.recommendedHeight,
          recommendedRotation: parsed.recommendedRotation ?? existing.recommendedRotation,
          recommendedAngle: parsed.recommendedAngle ?? existing.recommendedAngle,
          allowedHeights: allowedHeights ?? parsePositionSet(existing.allowedHeights),
          allowedRotations: allowedRotations ?? parsePositionSet(existing.allowedRotations),
          allowedAngles: allowedAngles ?? parsePositionSet(existing.allowedAngles),
        });
        if (positionError) {
          res.status(400).json({ error: positionError });
          return;
        }
        const { count } = await prisma.exercise.updateMany({
          where: {
            id: existing.id,
            deletedAt: null,
            muscleGroup: existing.muscleGroup,
            muscleGroups: existing.muscleGroups,
            unilateral: existing.unilateral,
            place: existing.place,
            sides: existing.sides,
            tracking: existing.tracking,
            recommendedHeight: existing.recommendedHeight,
            recommendedRotation: existing.recommendedRotation,
            recommendedAngle: existing.recommendedAngle,
            allowedHeights: existing.allowedHeights,
            allowedRotations: existing.allowedRotations,
            allowedAngles: existing.allowedAngles,
          },
          data: {
            ...rest,
            ...serializeAllowedPositions({ allowedHeights, allowedRotations, allowedAngles }),
            ...fieldsForUpdate(
              { muscleGroup: rest.muscleGroup, muscleGroups, unilateral: unilateral ?? isUnilateral, place, sides, tracking },
              existing
            ),
          },
        });
        if (count === 1) break;
        if (attempt === 5) {
          res.status(409).json({ error: 'The exercise kept changing during this update; try again.' });
          return;
        }
      }
      const updated = await prisma.exercise.findUniqueOrThrow({ where: { id: req.params.id } });
      bridge.broadcastToClients({ type: 'exercises_updated' });
      res.json(toApiExerciseRow(updated));
    } catch (err) {
      next(err);
    }
  });

  router.delete('/exercises/:id', async (req, res, next) => {
    try {
      const exerciseId = req.params.id;
      // Checks and soft-delete share one transaction so a routine saved
      // concurrently can't land between the check and the write. (Prisma opens
      // SQLite interactive transactions with BEGIN IMMEDIATE, so other writers
      // wait until this one commits.)
      const refusal = await prisma.$transaction(
        async (tx): Promise<{ status: number; body: Record<string, unknown> } | null> => {
          const existing = await tx.exercise.findFirst({
            where: { id: exerciseId, deletedAt: null },
            select: { id: true },
          });
          if (!existing) {
            return { status: 404, body: { error: 'Exercise not found' } };
          }
          const usageCount = await tx.setLog.count({ where: { exerciseId } });
          if (usageCount > 0) {
            return { status: 409, body: { error: `Cannot delete exercise with ${usageCount} logged sets.` } };
          }
          // Routines reference exercises by id inside blocksJson; deleting one would
          // silently drop that step from every routine that uses it. Every live routine is
          // parsed (no text pre-filter): a JSON-escaped id wouldn't match a substring search.
          const candidates = await tx.workoutTemplate.findMany({
            where: { deletedAt: null },
            select: { id: true, name: true, blocksJson: true },
            orderBy: { name: 'asc' },
          });
          const usedBy = candidates
            .filter((t) => jsonReferencesExercise(t.blocksJson, exerciseId))
            .map((t) => ({ id: t.id, name: t.name }));
          if (usedBy.length > 0) {
            const one = usedBy.length === 1;
            return {
              status: 409,
              body: {
                error: `Cannot delete exercise: used by ${one ? 'routine' : 'routines'} ${usedBy
                  .map((t) => `"${t.name}"`)
                  .join(', ')}. Remove it from ${one ? 'that routine' : 'those routines'} first.`,
                templates: usedBy,
              },
            };
          }
          // A queued workout (e.g. from MCP) carries its own copy of the blocks, so it
          // still uses the exercise after its routine changes. It lives in memory and,
          // until the kiosk acknowledges it, in AppSetting; check both.
          const queuedRow = await tx.appSetting.findUnique({
            where: { key: 'pending_queued_workout' },
            select: { value: true },
          });
          const inMemoryQueued = sessionCoordinator.getState().queuedWorkout;
          const queuedRaw = [queuedRow?.value, inMemoryQueued ? JSON.stringify(inMemoryQueued) : undefined].find(
            (raw): raw is string =>
              raw !== undefined &&
              jsonReferencesExercise(raw, exerciseId, (parsed) => (parsed as { blocks?: unknown }).blocks)
          );
          if (queuedRaw !== undefined) {
            let queued: { templateId?: unknown; templateName?: unknown } = {};
            try {
              queued = JSON.parse(queuedRaw) ?? {};
            } catch {
              // Unreadable payload: still refuse, just without a name.
            }
            const name = typeof queued.templateName === 'string' ? queued.templateName : null;
            return {
              status: 409,
              body: {
                error: `Cannot delete exercise: used by the queued workout${name ? ` "${name}"` : ''}. Start or dismiss it first.`,
                queuedWorkout: {
                  templateId: typeof queued.templateId === 'string' ? queued.templateId : null,
                  templateName: name,
                },
              },
            };
          }
          await tx.exercise.update({
            where: { id: exerciseId },
            data: { deletedAt: new Date() },
          });
          return null;
        }
      );
      if (refusal) {
        res.status(refusal.status).json(refusal.body);
        return;
      }
      bridge.broadcastToClients({ type: 'exercises_updated' });
      res.json({ ok: true });
    } catch (err) {
      next(err);
    }
  });

  // Templates
  // ?archived=exclude|only|include (default include, as before archiving existed: older clients
  // still list every routine) and ?sort=newest|recent|name (default newest = created, newest first).
  router.get('/templates', async (req, res, next) => {
    try {
      const userId = typeof req.query.userId === 'string' ? req.query.userId : undefined;
      const archived = parseArchivedFilter(req.query.archived, 'include');
      const sort = parseRoutineSort(req.query.sort);
      if (!archived || !sort) {
        res.status(400).json({
          error: 'Invalid query: archived must be exclude, only or include; sort must be newest, recent or name',
        });
        return;
      }
      const templates = await listWorkoutTemplates({ userId, archived, sort });
      res.json(
        templates.map((t) => ({
          ...t,
          blocks: JSON.parse(t.blocksJson),
          scheduleDays: parseScheduleDays(t.scheduleDays),
        }))
      );
    } catch (err) {
      next(err);
    }
  });

  router.post('/templates', async (req, res, next) => {
    try {
      const parsed = CreateTemplateSchema.parse(req.body);
      const created = await createCustomWorkoutTemplate(parsed);
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.status(201).json({
        ...created,
        blocks: JSON.parse(created.blocksJson),
        scheduleDays: parseScheduleDays(created.scheduleDays),
      });
    } catch (err) {
      next(err);
    }
  });

  router.put('/templates/:id', async (req, res, next) => {
    try {
      const parsed = UpdateTemplateSchema.parse(req.body);
      const updated = await updateCustomWorkoutTemplate({
        templateId: req.params.id,
        ...parsed,
      });
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.json({
        ...updated,
        blocks: JSON.parse(updated.blocksJson),
        scheduleDays: parseScheduleDays(updated.scheduleDays),
      });
    } catch (err) {
      next(err);
    }
  });

  router.delete('/templates/:id', async (req, res, next) => {
    try {
      const existing = await prisma.workoutTemplate.findFirst({
        where: { id: req.params.id, deletedAt: null },
        select: { id: true },
      });
      if (!existing) {
        res.status(404).json({ error: 'Template not found' });
        return;
      }
      await prisma.workoutTemplate.update({
        where: { id: req.params.id },
        data: { deletedAt: new Date() },
      });
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.json({ status: 'deleted', id: req.params.id });
    } catch (err) {
      next(err);
    }
  });

  // Archive hides a routine from the main list without deleting it; unarchive brings it back.
  for (const [action, archived] of [
    ['archive', true],
    ['unarchive', false],
  ] as const) {
    router.post(`/templates/:id/${action}`, async (req, res, next) => {
      try {
        const updated = await setTemplateArchived(req.params.id, archived);
        if (!updated) {
          res.status(404).json({ error: 'Template not found' });
          return;
        }
        bridge.broadcastToClients({ type: 'templates_updated' });
        // With lastCompletedAt, like the list and the kiosk's embedded API.
        const lastCompleted = await lastCompletedByTemplate([updated.id]);
        res.json({
          ...updated,
          blocks: JSON.parse(updated.blocksJson),
          scheduleDays: parseScheduleDays(updated.scheduleDays),
          lastCompletedAt: lastCompleted.get(updated.id) ?? null,
        });
      } catch (err) {
        next(err);
      }
    });
  }

  // Queueing an archived routine works and leaves it archived (it is still reachable from the
  // Archived view); the queue carries its own copy of the blocks.
  router.post('/templates/:id/queue', async (req, res, next) => {
    try {
      const template = await prisma.workoutTemplate.findFirst({
        where: { id: req.params.id, deletedAt: null },
      });
      if (!template) {
        res.status(404).json({ error: 'Template not found' });
        return;
      }
      const userId =
        typeof req.body?.userId === 'string' ? req.body.userId : template.userId;
      const queued = await queueWorkoutForSession({ userId, templateId: template.id });
      res.json({ status: 'queued', ...queued });
    } catch (err) {
      next(err);
    }
  });

  // Sessions & Set Logging
  router.get('/sessions', async (req, res, next) => {
    try {
      const userId = typeof req.query.userId === 'string' ? req.query.userId : undefined;
      const sessions = await prisma.workoutSession.findMany({
        where: { ...LIVE_SESSION, ...(userId ? { userId } : {}) },
        orderBy: { startedAt: 'desc' },
        take: 25,
        include: {
          template: { select: { name: true } },
          setLogs: {
            where: { deletedAtMs: null },
            include: { exercise: { select: { name: true, muscleGroup: true, accessory: true } } },
            orderBy: { timestamp: 'asc' },
          },
        },
      });
      res.json(
        sessions.map((s) => ({
          ...s,
          heartRateSummary: parseHeartRateSummaryJson(s.heartRateSummaryJson),
        }))
      );
    } catch (err) {
      next(err);
    }
  });

  router.post('/sessions', async (req, res, next) => {
    try {
      const parsed = CreateSessionSchema.parse(req.body);
      const session = await prisma.workoutSession.create({
        data: {
          userId: parsed.userId,
          templateId: parsed.templateId ?? null,
        },
      });
      sessionCoordinator.setActiveUser(parsed.userId);
      sessionCoordinator.setActiveSession(session.id);
      res.status(201).json(session);
    } catch (err) {
      next(err);
    }
  });

  router.post('/sessions/:id/sets', async (req, res, next) => {
    try {
      const parsed = LogSetSchema.parse(req.body);
      const session = await prisma.workoutSession.findFirst({
        where: { id: req.params.id, ...LIVE_SESSION },
      });
      if (!session) {
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      // SetLog.userId has no foreign key, so every explicitly supplied lifter (the session owner
      // included) must be a live profile before anything is written. An omitted one falls back below.
      const isLiveUser = async (id: string) =>
        (await prisma.user.findFirst({ where: { id, deletedAt: null }, select: { id: true } })) !== null;
      if (parsed.userId && !(await isLiveUser(parsed.userId))) {
        res.status(400).json({ error: 'Unknown userId for this set' });
        return;
      }

      const activeState = sessionCoordinator.getState();
      // The coordinator's active user only lifts in the coordinator's active session; a set posted
      // to any other session without a userId belongs to that session's owner. So does one whose
      // active user (set over the WebSocket, unchecked) is empty or isn't a live profile, and one
      // whose active user only became active by queueing their next workout (queueWorkout switches
      // the active user; the kiosk's queue doesn't), unless they're a work-in partner. A lifter
      // chosen deliberately (set active, partner mode) does lift in the active session.
      let coordinatorUserId =
        activeState.activeSessionId === session.id && activeState.activeUserId ? activeState.activeUserId : null;
      if (
        coordinatorUserId &&
        coordinatorUserId !== session.userId &&
        sessionCoordinator.isActiveUserFromQueue() &&
        !(activeState.partnerModeEnabled && activeState.partnerUserIds.includes(coordinatorUserId))
      ) {
        coordinatorUserId = null;
      }
      if (coordinatorUserId && coordinatorUserId !== session.userId && !(await isLiveUser(coordinatorUserId))) {
        coordinatorUserId = null;
      }
      const effectiveUserId = parsed.userId || coordinatorUserId || session.userId;
      const volumeLb = Math.round(parsed.weightLb * parsed.repsCompleted * 10) / 10;

      // The set and the workout total in one transaction, the total summed from the live sets: a
      // sync push that re-totals the workout can't land between them and count the set twice, and a
      // workout deleted meanwhile takes no set.
      const written = await prisma.$transaction(async (tx) => {
        const live = await tx.workoutSession.findFirst({ where: { id: session.id, ...LIVE_SESSION }, select: { id: true } });
        if (!live) return null;
        const created = await tx.setLog.create({
          data: {
            sessionId: session.id,
            exerciseId: parsed.exerciseId,
            setNumber: parsed.setNumber,
            mode: parsed.mode,
            modifierPct: parsed.modifierPct,
            weightLb: parsed.weightLb,
            repsCompleted: parsed.repsCompleted,
            volumeLb,
            rpe: parsed.rpe ?? null,
            ...setPlanColumns(parsed),
            userId: effectiveUserId,
          },
        });
        await recomputeSessionVolume(tx, session.id);
        return { setLog: created, updatedSession: await tx.workoutSession.findUniqueOrThrow({ where: { id: session.id } }) };
      });
      if (!written) {
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      const { setLog, updatedSession } = written;

      // Evaluate PR (a set with no completed reps can't set a record)
      let newPr = false;
      const oneRepMaxEst = estimateOneRepMaxLb(parsed.weightLb, parsed.repsCompleted);
      const existingPr = await prisma.personalRecord.findUnique({
        where: {
          userId_exerciseId: {
            userId: effectiveUserId,
            exerciseId: parsed.exerciseId,
          },
        },
      });

      if (
        parsed.repsCompleted >= 1 &&
        (!existingPr ||
          parsed.weightLb > existingPr.maxWeightLb ||
          oneRepMaxEst > existingPr.oneRepMaxEst)
      ) {
        newPr = true;
        await prisma.personalRecord.upsert({
          where: {
            userId_exerciseId: {
              userId: effectiveUserId,
              exerciseId: parsed.exerciseId,
            },
          },
          update: {
            maxWeightLb: Math.max(parsed.weightLb, existingPr?.maxWeightLb ?? 0),
            oneRepMaxEst: Math.max(oneRepMaxEst, existingPr?.oneRepMaxEst ?? 0),
          },
          create: {
            userId: effectiveUserId,
            exerciseId: parsed.exerciseId,
            maxWeightLb: parsed.weightLb,
            oneRepMaxEst,
          },
        });
      }

      if (parsed.restSeconds > 0) {
        sessionCoordinator.setRestTimerFor(session.id, Date.now() + parsed.restSeconds * 1000);
      }

      // Partner "Work In" rotation: swap active lifter and load their working weight
      let partnerRotation: {
        rotatedToUserId: string;
        targetWeightLb: number;
      } | null = null;
      // A rotation this set made that was overtaken while the partner's best was looked up (see below): no
      // weight went out for it, but it still stands, so the logging client must not load the next step either.
      let partnerRotationSuperseded = false;
      // A set that makes no rotation while Work-In is on (a duplicate log of a set that already rotated, another
      // lifter's, or one logged to another session): the partner's turn may already be loaded, so the logging
      // client must not load its next step over it.
      let partnerTurnHeld = false;

      // Rotate only for the active lifter's set in the active session, read now, after the writes above yielded:
      // a set logged to another or an older session, or by a lifter who isn't (or is no longer) the active one,
      // must not rotate the shared lifter or load a weight for them.
      const rotationState = sessionCoordinator.getState();
      if (
        rotationState.partnerModeEnabled &&
        rotationState.partnerUserIds.length >= 2 &&
        rotationState.activeSessionId === session.id &&
        effectiveUserId === rotationState.activeUserId
      ) {
        // End the outgoing set before the load lookup yields to the next lifter.
        bridge.sendToDaemon({ type: 'reset_reps' });
        const nextState = sessionCoordinator.rotatePartner();
        // This rotation supersedes any older one's weight, held or still being looked up.
        const rotationToken = rotationWeightHold.beginRotation();
        const nextUserId = nextState.activeUserId;
        // Who and what this rotation's weight is for, captured before the lookup yields: another client can pick a
        // lifter, or another log rotate again or a finish end the session, before it returns.
        const rotationScope = {
          userId: nextState.activeUserId ?? null,
          sessionId: nextState.activeSessionId ?? null,
          partnerUserIds: nextState.partnerUserIds,
        };
        // A client's set_weight forwarded to the daemon during the lookup is newer than this rotation's weight.
        const otherSetWeightsAtRotation = rotationWeightHold.otherSetWeightRevision();
        // A daemon socket close during the lookup: the weight was made for a link that's gone.
        const daemonLinkAtRotation = rotationWeightHold.daemonLinkRevision();
        // From the partner's live sets, so an edited or deleted set (History, sync) can't raise it.
        const partnerMaxLb = await workingMaxWeightLb(prisma, nextUserId, parsed.exerciseId);
        const rawTarget = partnerMaxLb != null
          ? Math.round((partnerMaxLb * 0.85) / 5) * 5
          : parsed.weightLb;
        const partnerTargetLb = Math.min(
          MAX_WEIGHT_LB,
          Math.max(MIN_WEIGHT_LB, rawTarget)
        );

        // The server's own load: flagged, so the daemon refuses it while the weight is engaged (or its board
        // link is down) instead of changing the weight mid-lift. A refused rotation weight is held and resent
        // once the daemon's telemetry reads the weight off (see RotationWeightHold).
        const rotationWeight = {
          type: 'set_weight',
          weight_lb: partnerTargetLb,
          profile: parsed.mode,
          modifier_pct: parsed.modifierPct,
          require_disengaged: true,
        };
        const announceRotation = () =>
          bridge.broadcastToClients({
            type: 'partner_rotated',
            userId: nextUserId,
            targetWeightLb: partnerTargetLb,
            exerciseId: parsed.exerciseId,
          });
        const stateNow = sessionCoordinator.getState();
        const stillThisRotation =
          (stateNow.activeUserId ?? null) === rotationScope.userId &&
          (stateNow.activeSessionId ?? null) === rotationScope.sessionId &&
          rotationWeightHold.isLatestRotation(rotationToken);
        if (!stateNow.partnerModeEnabled || stateNow.partnerUserIds !== rotationScope.partnerUserIds) {
          // The pair ended during the lookup. Its weight and announcement are no longer due.
          // The handoff already happened. The outgoing client's next step no longer owns the motor.
          partnerRotationSuperseded = true;
        } else if (!stillThisRotation || rotationWeightHold.otherSetWeightRevision() !== otherSetWeightsAtRotation) {
          // The active lifter or session changed during the lookup, a client set a weight meanwhile, or a newer
          // rotation began: this weight is no longer the active lifter's (or is older than the client's or the
          // newer rotation's, even if the lifter and session match again), so it isn't sent (or held), and whatever
          // changed it owns the weight and any held one. The rotation itself stands (it was made above), so the
          // response still says so, and the logging client loads no next step over that weight.
          partnerRotationSuperseded = true;
          if (stillThisRotation) {
            // Only a client's set_weight came in between: the partner is still the active lifter of this
            // rotation, so it is announced as usual. Clients only refresh on partner_rotated (the web client its
            // history, the kiosk its app state); none loads or shows its targetWeightLb, which here is the weight
            // this rotation would have made, not the client's that is on the motor. A changed lifter or session
            // announces itself (state_changed), and a newer rotation announces its own, so an older broadcast
            // after it would name a stale lifter out of order: those stay silent.
            announceRotation();
          }
        } else {
          if (rotationWeightHold.daemonLinkRevision() !== daemonLinkAtRotation) {
            // The daemon socket closed during the lookup. The daemon that came back may have restarted, or anyone
            // may have set a weight while the link was down, so this weight never goes out on the new link. The
            // rotation still stands and is still announced below, so no client loads the next step on the
            // partner's turn; it is the same as a rotation weight with no link to send it on.
            rotationWeightHold.unsentRotation();
          } else if (bridge.sendToDaemon(rotationWeight)) {
            rotationWeightHold.sentRotation(rotationWeight, Date.now(), rotationScope);
          } else {
            rotationWeightHold.unsentRotation();
          }

          partnerRotation = {
            rotatedToUserId: nextUserId,
            targetWeightLb: partnerTargetLb,
          };
          announceRotation();
        }
      } else {
        const handoff = sessionCoordinator.workInHandoffSince(activeState);
        if (handoff.resetReps) bridge.sendToDaemon({ type: 'reset_reps' });
        partnerTurnHeld = handoff.holdNextLoad ||
          (rotationState.partnerModeEnabled && rotationState.partnerUserIds.length >= 2);
      }

      bridge.broadcastToClients({
        type: 'set_logged',
        // Who lifted (a SetLog row carries no lifter: a Work-In partner logs into the owner's session), so no
        // client takes another lifter's set as its own lifter's.
        setLog: { ...setLog, userId: effectiveUserId },
        newPr,
        totalVolume: updatedSession.totalVolume,
      });

      void homeAssistantBus.publishSessionEvent('set_logged', {
        userId: session.userId,
        sessionId: session.id,
        exerciseId: parsed.exerciseId,
        weightLb: parsed.weightLb,
        repsCompleted: parsed.repsCompleted,
        volumeLb: parsed.weightLb * parsed.repsCompleted,
        newPr,
      });

      res.status(201).json({
        setLog,
        newPr,
        totalVolume: updatedSession.totalVolume,
        partnerRotation,
        partnerRotationSuperseded,
        partnerTurnHeld,
      });
    } catch (err) {
      next(err);
    }
  });

  router.post('/sessions/:id/complete', async (req, res, next) => {
    try {
      const include = {
        template: { select: { name: true } },
        setLogs: {
          where: { deletedAtMs: null },
          include: {
            exercise: { select: { name: true, muscleGroup: true, accessory: true } },
          },
          orderBy: { timestamp: 'asc' as const },
        },
      };
      // Only an unfinished session is marked finished. A Finish retried after a lost reply (or a second
      // browser's Finish) then does not post the finished workout to Home Assistant and Nostr a second time.
      // One conditional write also settles two Finishes that arrive together, so exactly one of them does the work,
      // and a sync deletion landing between a liveness check and the update can't complete a deleted workout (or
      // send its completion events).
      // Mark, then read, in one transaction: the workout posted is the row as it stands once marked, so a set
      // logged before the mark is in it (Prisma opens SQLite transactions with BEGIN IMMEDIATE, so a set written
      // meanwhile waits for the commit). A read that fails rolls the mark back, so a retry still posts the workout.
      const completedAt = new Date();
      const finished = await prisma.$transaction(async (tx) => {
        const marked = await tx.workoutSession.updateMany({
          where: { id: req.params.id, completedAt: null, ...LIVE_SESSION },
          data: { completedAt },
        });
        const completed = await tx.workoutSession.findFirst({ where: { id: req.params.id, ...LIVE_SESSION }, include });
        return completed ? { marked, completed } : null;
      });
      if (!finished) {
        // A workout a sync deleted may still be the active one here: stop advertising it (no
        // completion event), as a sync push does when it deletes the active workout.
        const deleted = await prisma.workoutSession.findFirst({
          where: { id: req.params.id, NOT: LIVE_SESSION },
          select: { id: true },
        });
        if (deleted) endDeletedActiveSession(deleted.id, bridge.disableResistance);
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      const { marked, completed } = finished;
      // The workout shown ends only if it is the one finished, whether this call marked it or it was already
      // marked (a kiosk sync can mark it without ending it here). Finishing an older, unfinished workout leaves
      // a workout started since active, with its rest timer.
      if (sessionCoordinator.getState().activeSessionId === req.params.id) {
        sessionCoordinator.setActiveSession(null, null);
        sessionCoordinator.setRestTimer(null);
      }
      if (marked.count === 0) {
        res.json(completed);
        return;
      }
      void homeAssistantBus.publishSessionEvent('workout_completed', {
        userId: completed.userId,
        sessionId: completed.id,
        routineName: completed.template?.name ?? 'Free Lift',
        totalVolumeLb: completed.totalVolume,
        setsCount: completed.setLogs.length,
      });
      // The starter's shared workout counts only their own sets, not a work-in partner's
      // (a set with no recorded lifter is the starter's), matching the kiosk's Nostr share.
      const starterSets = completed.setLogs.filter((s) => s.userId == null || s.userId === completed.userId);
      void publishWorkout(completed.userId, {
        sessionId: completed.id,
        routineName: completed.template?.name ?? 'Free Lift',
        totalVolumeLb:
          starterSets.length === completed.setLogs.length
            ? completed.totalVolume
            : starterSets.reduce((sum, s) => sum + s.volumeLb, 0),
        durationSec: completed.startedAt
          ? Math.round((Date.now() - completed.startedAt.getTime()) / 1000)
          : 0,
        setLogs: starterSets,
      }).catch((err) => {
        console.warn('[Nostr] Auto-publish failed:', err);
      });
      res.json(completed);
    } catch (err) {
      next(err);
    }
  });

  router.get('/prs/:userId', async (req, res, next) => {
    try {
      const prs = await prisma.personalRecord.findMany({
        where: { userId: req.params.userId },
        include: { exercise: true },
        orderBy: { updatedAt: 'desc' },
      });
      // The stored record only goes up, so a deleted or lowered set would still drive the browser's
      // weight preset: report the working max from live sets (stored record only without counted sets).
      const live = await Promise.all(
        prs.map(async (pr) => {
          const maxWeightLb = await workingMaxWeightLb(prisma, pr.userId, pr.exerciseId);
          return maxWeightLb == null ? null : { ...pr, maxWeightLb, exercise: toApiExerciseRow(pr.exercise) };
        }),
      );
      res.json(live.filter((pr) => pr != null));
    } catch (err) {
      next(err);
    }
  });

  // Home Assistant / MQTT Event Bus Diagnostics & Configuration
  router.get('/integrations/ha/status', (_req, res) => {
    res.json(homeAssistantBus.getStatus());
  });

  router.post('/integrations/ha/config', async (req, res, next) => {
    try {
      const schema = z.object({
        mqttBrokerUrl: z.string().max(300).optional(),
        mqttUsername: z.string().max(120).optional(),
        mqttPassword: z.string().max(200).optional(),
        mqttTopicPrefix: z.string().max(120).optional(),
        mqttDiscoveryEnabled: z.boolean().optional(),
        webhookUrl: z.string().max(400).optional(),
        webhookToken: z.string().max(300).optional(),
        haUrl: z.string().max(300).optional(),
        haToken: z.string().max(500).optional(),
      });
      const parsed = schema.parse(req.body ?? {});
      await homeAssistantBus.setConfig(parsed);
      res.json(homeAssistantBus.getStatus());
    } catch (err) {
      next(err);
    }
  });

  router.get('/integrations/ha/media-players', async (_req, res) => {
    try {
      const players = await homeAssistantBus.listMediaPlayers();
      res.json({ players });
    } catch (err) {
      res.status(502).json({
        players: [],
        error: err instanceof Error ? err.message : String(err),
      });
    }
  });

  router.post('/integrations/ha/test', async (req, res, next) => {
    try {
      const activeUserId = sessionCoordinator.getState().activeUserId;
      const user = await prisma.user.findUnique({ where: { id: activeUserId } });
      const record = await homeAssistantBus.publishSessionEvent('test_ping', {
        userId: activeUserId,
        userName: user?.name ?? 'Unknown',
        accentColor: user?.accentColor ?? '#00F0FF',
        note: typeof req.body?.note === 'string' ? req.body.note : 'Manual Home Assistant test trigger',
      });
      res.json({ status: 'published', event: record, bus: homeAssistantBus.getStatus() });
    } catch (err) {
      next(err);
    }
  });

  // Smart Progressive Overload Recommendation
  router.get('/overload/:userId/:exerciseId', async (req, res, next) => {
    try {
      const { userId, exerciseId } = req.params;
      const recentSets = await prisma.setLog.findMany({
        // The set's own lifter (partner mode); an older set without one belongs to its session's owner.
        where: {
          ...LIVE_SET,
          exerciseId,
          OR: [{ userId }, { userId: null, session: { userId } }],
        },
        orderBy: { timestamp: 'desc' },
        take: OVERLOAD_RECENT_SET_COUNT,
      });
      // From the lifter's live sets, so an edited or deleted set (History, sync) can't raise it.
      const prMaxLb = await workingMaxWeightLb(prisma, userId, exerciseId);
      res.json(computeOverloadSuggestion(recentSets, prMaxLb != null ? { maxWeightLb: prMaxLb } : null));
    } catch (err) {
      next(err);
    }
  });

  // Workout History Export (CSV & Apple Health / Strava-compatible JSON)
  router.get('/export/sessions.csv', async (req, res, next) => {
    try {
      const userId = typeof req.query.userId === 'string' ? req.query.userId : sessionCoordinator.getState().activeUserId;
      const user = await prisma.user.findUnique({ where: { id: userId } });
      const unit: WeightUnit = user?.weightUnit === 'KG' ? 'KG' : 'LB';
      const sessions = await prisma.workoutSession.findMany({
        where: { userId, ...LIVE_SESSION },
        orderBy: { startedAt: 'desc' },
        include: {
          template: { select: { name: true } },
          setLogs: {
            where: { deletedAtMs: null },
            include: { exercise: { select: { name: true, muscleGroup: true, accessory: true } } },
            orderBy: { timestamp: 'asc' },
          },
        },
      });

      const escapeCsvCell = (value: string | number): string => {
        const str = String(value);
        const safe = /^[=+\-@\t\r]/.test(str) ? `'${str}` : str;
        return `"${safe.replace(/"/g, '""')}"`;
      };

      const header = ['SessionId', 'Routine', 'StartedAt', 'Exercise', 'MuscleGroup', 'Set', 'Mode', `Weight(${unit})`, 'Reps', `Volume(${unit})`, 'Timestamp'];
      const rows = [header.join(',')];
      for (const s of sessions) {
        const routineName = s.template?.name ?? 'Free Lift';
        for (const log of s.setLogs) {
          rows.push([
            escapeCsvCell(s.id),
            escapeCsvCell(routineName),
            escapeCsvCell(s.startedAt.toISOString()),
            escapeCsvCell(log.exercise.name),
            escapeCsvCell(log.exercise.muscleGroup),
            String(log.setNumber),
            escapeCsvCell(log.mode),
            String(formatWeight(log.weightLb, unit)),
            String(log.repsCompleted),
            String(formatWeight(log.volumeLb, unit)),
            escapeCsvCell(log.timestamp.toISOString()),
          ].join(','));
        }
      }

      res.setHeader('Content-Type', 'text/csv; charset=utf-8');
      res.setHeader('Content-Disposition', `attachment; filename="swonal-workouts-${new Date().toISOString().slice(0, 10)}.csv"`);
      res.send(rows.join('\n'));
    } catch (err) {
      next(err);
    }
  });

  router.get('/export/sessions.json', async (req, res, next) => {
    try {
      const userId = typeof req.query.userId === 'string' ? req.query.userId : sessionCoordinator.getState().activeUserId;
      const user = await prisma.user.findUnique({ where: { id: userId } });
      const unit: WeightUnit = user?.weightUnit === 'KG' ? 'KG' : 'LB';
      const sessions = await prisma.workoutSession.findMany({
        where: { userId, ...LIVE_SESSION },
        orderBy: { startedAt: 'desc' },
        include: {
          template: { select: { name: true } },
          setLogs: {
            where: { deletedAtMs: null },
            include: { exercise: { select: { name: true, muscleGroup: true, accessory: true } } },
            orderBy: { timestamp: 'asc' },
          },
        },
      });

      res.setHeader('Content-Type', 'application/json; charset=utf-8');
      res.setHeader('Content-Disposition', `attachment; filename="swonal-workouts-${new Date().toISOString().slice(0, 10)}.json"`);
      res.json({
        exportedAt: new Date().toISOString(),
        source: 'swonal-ui',
        activityType: 'TraditionalStrengthTraining',
        athlete: user?.name ?? 'Athlete',
        unit,
        sessions: sessions.map((s) => ({
          id: s.id,
          routine: s.template?.name ?? 'Free Lift',
          startedAt: s.startedAt,
          completedAt: s.completedAt,
          totalVolume: formatWeight(s.totalVolume, unit),
          unit,
          sets: s.setLogs.map((l) => ({
            exercise: l.exercise.name,
            muscleGroup: l.exercise.muscleGroup,
            accessory: l.exercise.accessory,
            setNumber: l.setNumber,
            mode: l.mode,
            weight: formatWeight(l.weightLb, unit),
            reps: l.repsCompleted,
            volume: formatWeight(l.volumeLb, unit),
            timestamp: l.timestamp,
          })),
        })),
      });
    } catch (err) {
      next(err);
    }
  });

  // Experimental Tonal V1 Firmware ROM Modes opt-in
  router.get('/admin/experimental-modes', (_req, res) => {
    res.json({ enabled: getExperimentalModesEnabled() });
  });

  router.post('/admin/experimental-modes', async (req, res, next) => {
    try {
      const parsed = z.object({ enabled: z.boolean() }).parse(req.body);
      if (bridge.updateExperimentalModes) {
        const result = await bridge.updateExperimentalModes(parsed.enabled);
        if (!result.ok) {
          return res.status(502).json({
            ok: false,
            enabled: result.enabled,
            error: 'Motor daemon did not accept the experimental modes update',
          });
        }
        return res.json({ ok: true, enabled: result.enabled });
      }
      const enabled = setExperimentalModesEnabled(parsed.enabled);
      bridge.broadcastToClients({ type: 'experimental_modes_updated', enabled });
      res.json({ ok: true, enabled });
    } catch (err) {
      next(err);
    }
  });

  // SQLite Database Snapshot Backup
  router.get('/admin/backup/db', async (_req, res, next) => {
    const tmpPath = path.join(os.tmpdir(), `swonal-backup-${crypto.randomUUID()}.db`);
    const cleanup = () => {
      fs.promises.unlink(tmpPath).catch(() => {});
    };
    try {
      await prisma.$executeRaw`VACUUM INTO ${tmpPath}`;
      res.setHeader('Content-Type', 'application/octet-stream');
      res.setHeader('Content-Disposition', `attachment; filename="swonal-backup-${new Date().toISOString().slice(0, 10)}.db"`);
      const stream = fs.createReadStream(tmpPath);
      res.on('close', cleanup);
      stream.on('error', (streamErr) => {
        cleanup();
        if (!res.headersSent) {
          next(streamErr);
        } else {
          res.destroy(streamErr);
        }
      });
      stream.pipe(res);
    } catch (err) {
      cleanup();
      next(err);
    }
  });

  // BYOK AI Voice Coach
  router.get('/coach/config', (_req, res) => {
    res.json(aiCoachService.getPublicConfig());
  });

  router.post('/coach/config', (req, res, next) => {
    try {
      const schema = z.object({
        provider: z.enum(['local', 'openai', 'anthropic', 'gemini', 'ollama']).optional(),
        model: z.string().max(120).optional(),
        apiKey: z.string().max(300).optional(),
        baseUrl: z.string().max(300).optional(),
        clearApiKey: z.boolean().optional(),
      });
      const parsed = schema.parse(req.body);
      aiCoachService.setConfig(parsed);
      res.json(aiCoachService.getPublicConfig());
    } catch (err) {
      next(err);
    }
  });

  router.post('/coach/test', async (_req, res, next) => {
    try {
      const result = await aiCoachService.testConnection();
      res.json(result);
    } catch (err) {
      next(err);
    }
  });

  router.post('/coach/ask', async (req, res, next) => {
    try {
      const schema = z.object({
        userId: z.string().min(1).optional(),
        prompt: z.string().min(1).max(600),
        exerciseName: z.string().optional(),
        currentWeightLb: z.number().optional(),
        repCount: z.number().optional(),
        meanVelocity: z.number().optional(),
        velocityDropPct: z.number().optional(),
      });
      const parsed = schema.parse(req.body);
      const userId = parsed.userId ?? sessionCoordinator.getState().activeUserId;
      const result = await aiCoachService.ask({ ...parsed, userId });
      res.json(result);
    } catch (err) {
      next(err);
    }
  });

  // Network IP discovery for phone Companion QR code
  router.get('/network-info', (req, res) => {
    const ifaces = os.networkInterfaces();
    const candidates: Array<{ iface: string; address: string; score: number }> = [];

    const isVirtualOrCgnat = (ifaceName: string, addr: string): boolean => {
      const lower = ifaceName.toLowerCase();
      if (/^(docker|veth|br-|virbr|tun|tap|utun|tailscale|wg)/.test(lower)) return true;
      if (/^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(addr)) return true;
      if (/^172\.(1[6-9]|2\d|3[0-1])\./.test(addr)) return true;
      return false;
    };

    for (const [iface, entries] of Object.entries(ifaces)) {
      if (!entries) continue;
      for (const entry of entries) {
        if (entry.family !== 'IPv4' || entry.internal) continue;
        if (isVirtualOrCgnat(iface, entry.address)) continue;
        const lower = iface.toLowerCase();
        let score = 10;
        if (/^(wl|wlan|en|eth|enp)/.test(lower)) {
          score = 20;
        }
        if (entry.address.startsWith('192.168.') || entry.address.startsWith('10.')) {
          score += 5;
        }
        candidates.push({ iface, address: entry.address, score });
      }
    }

    candidates.sort((a, b) => b.score - a.score);
    const ips = Array.from(new Set(candidates.map((c) => c.address)));
    const primaryIp = ips[0] ?? null;

    const hostHeader = req.get('host') || '';
    const portMatch = hostHeader.match(/:(\d+)$/);
    const port = portMatch ? Number(portMatch[1]) : Number(process.env.PORT || 3000);
    const overrideBase = getEffectivePublicBaseUrl();
    const companionBaseUrl =
      overrideBase || (primaryIp ? `${req.protocol}://${primaryIp}:${port}` : null);

    const distSibling = path.resolve(__dirname, 'mcp/stdio.js');
    const mcpStdioPath = fs.existsSync(distSibling)
      ? distSibling
      : path.resolve(__dirname, '../../../dist/server/mcp/stdio.js');

    res.json({
      primaryIp,
      ips,
      port,
      publicUrl: overrideBase || null,
      publicUrlOverride: getPublicUrlOverride(),
      companionBaseUrl,
      mcpStdioPath,
    });
  });

  router.post('/network-info/public-url', (req, res, next) => {
    try {
      const schema = z.object({
        publicUrl: z.string().max(300).nullable().optional(),
      });
      const parsed = schema.parse(req.body ?? {});
      const saved = setPublicUrlOverride(parsed.publicUrl ?? null);
      res.json({
        publicUrl: getEffectivePublicBaseUrl() || null,
        publicUrlOverride: saved,
      });
    } catch (err) {
      next(err);
    }
  });

  return router;
}
