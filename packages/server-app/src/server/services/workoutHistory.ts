import { z } from 'zod';
import type { Prisma } from '@prisma/client';
import { prisma } from '../db';
import { effectiveSides } from '../utils/exerciseFields';
import { estimateOneRepMaxLb, formatWeight, WeightUnit } from '../utils/units';
import { LIVE_SESSION, LIVE_SET } from './historyEdits';
import {
  computeOverloadSuggestion,
  OVERLOAD_RECENT_SET_COUNT,
  OVERLOAD_RULE_TEXT,
} from './overloadSuggestion';

/**
 * Recent workouts for AI coaching agents (MCP tool get_workout_history): what was lifted, which
 * personal records each workout set, the app's next-weight hint, and how hard it looks from the data.
 *
 * Nothing here asks the lifter. Effort is inferred from logged reps and weights against the routine's
 * plan. Where the plan comes from, in order of trust:
 *  1. The set's own plan fields (SetLog.targetReps / targetWeightLb / stepIndex).
 *  2. The session's routine (WorkoutSession.templateId), flattened like the kiosk and web do
 *     (supersets and circuits interleave by round) and matched to the sets by exercise and set number.
 *     The routine may have been edited or deleted since; the output says so.
 *  3. Nothing (Free Lift): no targets, only what was lifted.
 *
 * Only live sets in live sessions count. SetLog.userId identifies the lifter, with the session owner
 * as the fallback for legacy null values; a partner's sets can belong to another owner's session.
 * estimateRepsInReserve() is an extension point for a per-set estimate (e.g. from rep speed, if the
 * V1 measures it). When it returns a number, the set gets `rir` and the last-set signal uses it.
 */

export const WORKOUT_HISTORY_DEFAULT_LIMIT = 5;
export const WORKOUT_HISTORY_MAX_LIMIT = 20;

const SINCE_DATE_FORMS =
  'sinceDate must be a calendar date like 2026-12-01 (read as UTC) or a date-time with Z or an offset, ' +
  'like 2026-12-01T06:00:00Z or 2026-12-01T06:00:00-05:00';

const SINCE_DATE_RE =
  /^(\d{4})-(\d{2})-(\d{2})(?:T(\d{2}):(\d{2})(?::(\d{2})(?:\.(\d{1,9}))?)?(Z|([+-])(\d{2}):(\d{2})))?$/i;

/**
 * `sinceDate` as an instant, or null if it isn't one of the accepted forms: a real calendar date
 * (YYYY-MM-DD, read as UTC midnight), or a date-time that ends in Z or an explicit offset. Date.parse
 * alone would roll 2026-02-30 over to March 2 and read an offset-less time in the server's own zone.
 */
export function parseSinceDate(value: string): Date | null {
  const m = SINCE_DATE_RE.exec(value.trim());
  if (!m) return null;
  const [, y, mo, d, h, mi, sec, frac, zone, sign, oh, om] = m;
  const year = Number(y);
  const month = Number(mo);
  const day = Number(d);
  const calendar = new Date(Date.UTC(year, month - 1, day));
  if (calendar.getUTCFullYear() !== year || calendar.getUTCMonth() !== month - 1 || calendar.getUTCDate() !== day) {
    return null;
  }
  if (h === undefined) return calendar;
  if (!zone) return null;
  const hour = Number(h);
  const minute = Number(mi);
  const second = sec === undefined ? 0 : Number(sec);
  if (hour > 23 || minute > 59 || second > 59) return null;
  let offsetMin = 0;
  if (sign) {
    const offH = Number(oh);
    const offM = Number(om);
    if (offH > 23 || offM > 59) return null;
    offsetMin = (sign === '-' ? -1 : 1) * (offH * 60 + offM);
  }
  const ms = frac ? Number(frac.slice(0, 3).padEnd(3, '0')) : 0;
  return new Date(Date.UTC(year, month - 1, day, hour, minute, second, ms) - offsetMin * 60_000);
}

export const WorkoutHistoryArgsSchema = z.object({
  userId: z.string().uuid(),
  limit: z.number().int().min(1).max(WORKOUT_HISTORY_MAX_LIMIT).default(WORKOUT_HISTORY_DEFAULT_LIMIT),
  unit: z.enum(['LB', 'KG']).optional(),
  sinceDate: z
    .string()
    .refine((s) => parseSinceDate(s) !== null, SINCE_DATE_FORMS)
    .optional(),
});

export const WORKOUT_HISTORY_TOOL_DESCRIPTION =
  "A lifter's recent workouts, newest first (default 5, max 20), for planning the next one. Each has the " +
  'routine name, start/finish, duration, volume, every set (weight, reps, mode, target reps/weight from ' +
  'the routine), new personal records set in that workout (old vs new), the app\'s simple next-weight ' +
  'rule per exercise, extra reps on the last set (the lifter does extra reps when a weight is too easy), ' +
  'and a plain-English effortSummary. Effort is inferred from the data; the lifter does not rate it. ' +
  'Only non-deleted workouts with at least one non-deleted set by this lifter are listed, including ' +
  'work-ins in another lifter\'s workout. Sets, comparisons, and volume are scoped to this lifter; ' +
  'legacy sets without a lifter belong to the workout owner. Weights are in `unit` (the lifter\'s by default).';

const NOTES = {
  effort:
    'No lifter-reported effort rating exists; effort is inferred from reps and weights vs the routine plan. ' +
    'RPE appears only on sets where a client recorded it (none do today).',
  extraReps:
    'A routine set logs the counted reps, including reps past the target. Extra reps on the last set of an ' +
    'exercise are the lifter\'s "this was too easy" signal; short reps mean it was too hard (or the set was cut).',
  records:
    'A new record = a live set (1+ reps) that beat this lifter\'s earlier live sets of that exercise by estimated 1RM ' +
    '(Epley: weight x (1 + reps/30)) and/or by weight; ties don\'t count. "before" includes a stored record ' +
    'only when it predates the lifter\'s first counted set, including deleted rows (e.g. a seeded record). ' +
    'firstTime = first live logged sets of that exercise, not compared with anything.',
  nextWeight: `appRule is the app's simple rule (same as the kiosk "+5 lb ready" hint and GET /api/overload), as of right after that workout: ${OVERLOAD_RULE_TEXT} It is a hint, not a coaching verdict. current=false means the exercise was done again later, so the hint has moved on.`,
  targets:
    'targetReps/targetWeight come from the routine. planSource says how sure that is: set (stored with the set), ' +
    'routine (unchanged since), routine-edited-later or routine-deleted (its last version, may differ), ' +
    'routine-unreadable (the stored routine is not valid or too large to expand), none (Free Lift).',
  timing:
    'medianSecondsBetweenSetLogs is the time from one logged set to the next, so it includes the set itself ' +
    'and any setup, not just rest. plannedRestSeconds is the routine\'s rest.',
  repsInReserve:
    'rir (reps in reserve) is reserved for a future per-set estimate (e.g. from rep speed); absent until one exists.',
  sides:
    'sides appears on alternating and one-side exercises (absent = together). Alternating reps are the total for ' +
    'both sides. A one-side set is one side; swonal does not record which, so a move programmed as two items ' +
    '(one per side) shows as one exercise with each set number twice. A one-side set logged with about twice its ' +
    'target (1.8x or more) likely covers both sides in one step: it carries likelyBothSides: true, its ' +
    'lastSetSignal.reading says so, and it is left out of the too-easy signals (extraReps, repsVsTarget.over and ' +
    'the effortSummary\'s extra-rep notes). Don\'t read it as too easy.',
};

type PlanSource = 'set' | 'routine' | 'routine-edited-later' | 'routine-deleted' | 'routine-unreadable' | 'none';

export interface PlanStep {
  stepIndex: number;
  blockIndex: number;
  blockType: string;
  exerciseId: string;
  setNumber: number;
  targetReps: number | null;
  /** null for a step whose weight is chosen automatically (an `autoWeight` item). */
  targetWeightLb: number | null;
  restSeconds: number | null;
}

interface RawItem {
  exerciseId?: unknown;
  sets?: unknown;
  targetReps?: unknown;
  targetWeightLb?: unknown;
  autoWeight?: unknown;
}
interface RawBlock {
  blockType?: unknown;
  restSeconds?: unknown;
  items?: unknown;
}

const num = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);

/**
 * Most steps a routine may expand to here. Routines the apps build stay far below it (the MCP tools
 * allow 20 sets per item); a stored routine whose set counts add up to more is reported as
 * unreadable instead of being expanded, so one bad `sets` value can't stall the server.
 */
export const MAX_PLAN_STEPS = 1000;

const setsOf = (item: RawItem) => Math.max(0, Math.floor(num(item.sets) ?? 0));
const itemsOf = (rawBlock: RawBlock): RawItem[] =>
  Array.isArray(rawBlock?.items) ? (rawBlock.items as RawItem[]) : [];

/**
 * A routine's steps in the order the kiosk and web run them (Units.flattenTemplateBlocks /
 * useSwonalState.flattenTemplateBlocks): straight sets item by item, supersets and circuits by round.
 * Throws a RangeError, before expanding anything, if the plan has more than [MAX_PLAN_STEPS] steps.
 */
export function flattenPlanSteps(blocks: unknown): PlanStep[] {
  if (!Array.isArray(blocks)) return [];
  let total = 0;
  for (const rawBlock of blocks as RawBlock[]) {
    for (const item of itemsOf(rawBlock)) {
      total += setsOf(item);
      if (total > MAX_PLAN_STEPS) throw new RangeError(`Routine has more than ${MAX_PLAN_STEPS} sets`);
    }
  }
  const steps: PlanStep[] = [];
  blocks.forEach((rawBlock: RawBlock, blockIndex) => {
    const items = itemsOf(rawBlock);
    if (items.length === 0) return;
    const blockType = typeof rawBlock.blockType === 'string' ? rawBlock.blockType : 'STRAIGHT_SET';
    const restSeconds = num(rawBlock.restSeconds);
    const step = (item: RawItem, setNumber: number): PlanStep => ({
      stepIndex: steps.length,
      blockIndex,
      blockType,
      exerciseId: String(item.exerciseId),
      setNumber,
      targetReps: num(item.targetReps),
      targetWeightLb: item.autoWeight === true ? null : num(item.targetWeightLb),
      restSeconds,
    });
    // Items with no sets add no steps; leaving them out keeps the work within the set count
    // (rounds x items stays small even if a stored block lists thousands of empty items).
    const counted = items.map((item) => ({ item, sets: setsOf(item) })).filter((c) => c.sets > 0);
    if (blockType === 'SUPERSET' || blockType === 'CIRCUIT') {
      const rounds = counted.reduce((most, c) => Math.max(most, c.sets), 0);
      for (let round = 1; round <= rounds; round += 1) {
        for (const c of counted) if (round <= c.sets) steps.push(step(c.item, round));
      }
    } else {
      for (const c of counted) for (let s = 1; s <= c.sets; s += 1) steps.push(step(c.item, s));
    }
  });
  return steps;
}

export interface MatchableSet {
  id: string;
  exerciseId: string;
  setNumber: number;
  /** From SetLog.stepIndex when that column exists. */
  stepIndex?: number | null;
}

/**
 * Pair each logged set (in the order lifted) with the routine step it was most likely logged for.
 * A set's own stepIndex wins when it fits. Otherwise: an unused step with the same exercise and set
 * number, preferring the first one after the previous match (so a move that appears in two blocks
 * pairs in order). Sets with no such step (extra sets, a swapped exercise) stay unpaired.
 */
export function matchSetsToPlan(sets: readonly MatchableSet[], steps: readonly PlanStep[]): Map<string, PlanStep> {
  const used = new Set<number>();
  const result = new Map<string, PlanStep>();
  let cursor = -1;
  for (const set of sets) {
    let chosen: PlanStep | undefined;
    const own = set.stepIndex;
    if (typeof own === 'number' && steps[own] && !used.has(own) && steps[own].exerciseId === set.exerciseId) {
      chosen = steps[own];
    } else {
      const candidates = steps.filter(
        (s) => !used.has(s.stepIndex) && s.exerciseId === set.exerciseId && s.setNumber === set.setNumber
      );
      chosen = candidates.find((s) => s.stepIndex > cursor) ?? candidates[0];
    }
    if (chosen) {
      used.add(chosen.stepIndex);
      result.set(set.id, chosen);
      cursor = chosen.stepIndex;
    }
  }
  return result;
}

/**
 * Extension point for a per-set reps-in-reserve estimate (e.g. from how rep speed drops across the
 * set). Nothing measures it yet, so it returns null and no set carries `rir`.
 */
export function estimateRepsInReserve(_set: { id: string; repsCompleted: number; weightLb: number }): number | null {
  return null;
}

/**
 * A set's targets: the set's own plan fields when it has them (SetLog.targetReps / targetWeightLb,
 * from feat/setlog-plan-fields; read by name so this works with or without those columns), else the
 * matched routine step's.
 */
export function targetsForSet(
  row: object,
  step: PlanStep | undefined
): { targetReps: number | null; targetWeightLb: number | null; fromSet: boolean } {
  const ownReps = optionalNumber(row, 'targetReps');
  const ownWeight = optionalNumber(row, 'targetWeightLb');
  if (ownReps !== null || ownWeight !== null) {
    return { targetReps: ownReps, targetWeightLb: ownWeight, fromSet: true };
  }
  return { targetReps: step?.targetReps ?? null, targetWeightLb: step?.targetWeightLb ?? null, fromSet: false };
}

type SetRow = {
  id: string;
  sessionId: string;
  exerciseId: string;
  setNumber: number;
  mode: string;
  modifierPct: number;
  weightLb: number;
  repsCompleted: number;
  rpe: number | null;
  timestamp: Date;
};

/** A nullable number column that may not exist in this schema yet (read by name). */
function optionalNumber(row: object, key: string): number | null {
  return num((row as Record<string, unknown>)[key]);
}

const byTime = (a: SetRow, b: SetRow) =>
  a.timestamp.getTime() - b.timestamp.getTime() || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);

const round1 = (n: number) => Math.round(n * 10) / 10;
const median = (xs: number[]): number | null => {
  if (xs.length === 0) return null;
  const s = [...xs].sort((a, b) => a - b);
  const m = Math.floor(s.length / 2);
  return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2;
};
const plural = (n: number, word: string) => `${n} ${word}${n === 1 ? '' : 's'}`;

function weightText(lb: number, unit: WeightUnit): string {
  return `${formatWeight(lb, unit)} ${unit.toLowerCase()}`;
}

function bumpText(lb: number, unit: WeightUnit): string {
  if (lb === 0) return 'none';
  return unit === 'KG' ? `+${formatWeight(lb, 'KG')} kg (${lb} lb)` : `+${lb} lb`;
}

/** At or above this share of a one-side target, a set likely covers both sides in one step. */
const BOTH_SIDES_RATIO = 1.8;

/**
 * A one-side step is ONE side, so a set logged at about twice its target most likely covers both sides
 * in one step (the count reaches the target halfway). Such a set is not a "too easy" signal.
 */
export function likelyBothSides(sides: string | undefined, reps: number, targetReps: number | null): boolean {
  return sides === 'one-side' && targetReps !== null && targetReps >= 1 && reps >= targetReps * BOTH_SIDES_RATIO;
}

const BOTH_SIDES_READING = 'likely both sides in one step (about twice the one-side target), not too easy';

function extraRepsReading(extra: number): string {
  if (extra >= 2) return 'likely too easy';
  if (extra === 1) return 'a bit easy';
  if (extra === 0) return 'on target';
  return extra === -1 ? 'just short, about right or a bit hard' : 'too hard (or the set was cut short)';
}

interface Best {
  maxWeightLb: number;
  e1rmLb: number;
}

function bestOf(sets: readonly SetRow[]): Best | null {
  let maxWeightLb = 0;
  let e1rmLb = 0;
  let counted = 0;
  for (const s of sets) {
    if (s.repsCompleted < 1) continue;
    counted += 1;
    maxWeightLb = Math.max(maxWeightLb, s.weightLb);
    e1rmLb = Math.max(e1rmLb, estimateOneRepMaxLb(s.weightLb, s.repsCompleted));
  }
  return counted ? { maxWeightLb, e1rmLb } : null;
}

export async function getWorkoutHistory(params: {
  userId: string;
  limit?: number;
  unit?: WeightUnit;
  sinceDate?: string;
}) {
  const user = await prisma.user.findFirst({ where: { id: params.userId, deletedAt: null } });
  if (!user) throw new Error(`User not found: ${params.userId}`);
  const unit: WeightUnit = params.unit ?? (user.weightUnit === 'KG' ? 'KG' : 'LB');
  const limit = Math.min(WORKOUT_HISTORY_MAX_LIMIT, Math.max(1, params.limit ?? WORKOUT_HISTORY_DEFAULT_LIMIT));
  // Only an absent sinceDate means "no filter": an empty or blank string is invalid, as in the schema.
  const since = params.sinceDate !== undefined ? parseSinceDate(params.sinceDate) : null;
  if (params.sinceDate !== undefined && !since) throw new Error(`Invalid sinceDate "${params.sinceDate}": ${SINCE_DATE_FORMS}`);

  const lifterSets = {
    OR: [{ userId: user.id }, { userId: null, session: { userId: user.id } }],
  } satisfies Prisma.SetLogWhereInput;
  const liveLifterSets = { ...lifterSets, ...LIVE_SET };
  const sessions = (await prisma.workoutSession.findMany({
    where: {
      ...LIVE_SESSION,
      // Filter before `take`: a deleted or partner-only workout must not consume the limit.
      setLogs: { some: liveLifterSets },
      ...(since ? { startedAt: { gte: since } } : {}),
    },
    orderBy: { startedAt: 'desc' },
    take: limit,
    include: {
      template: true,
      setLogs: {
        where: liveLifterSets,
        include: { exercise: { select: { name: true, sides: true, unilateral: true } } },
      },
    },
  })).filter((session) => session.setLogs.length > 0);

  const exerciseIds = Array.from(new Set(sessions.flatMap((s) => s.setLogs.map((l) => l.exerciseId))));
  // Every earlier set of these exercises: records need "best before", the next-weight rule the latest sets.
  const history = exerciseIds.length
    ? await prisma.setLog.findMany({
        where: { exerciseId: { in: exerciseIds }, ...liveLifterSets },
      })
    : [];
  const historyByExercise = new Map<string, SetRow[]>();
  for (const row of history.sort(byTime)) {
    const list = historyByExercise.get(row.exerciseId) ?? [];
    list.push(row);
    historyByExercise.set(row.exerciseId, list);
  }
  // PersonalRecord is max-only and may still describe an edited/deleted set. Only an older seeded
  // record is independent of logged history. Include tombstones when finding that first counted set
  // so deleting its source cannot make a stale record look like a seed again.
  const firstCountedSets = exerciseIds.length
    ? await prisma.setLog.groupBy({
        by: ['exerciseId'],
        where: { exerciseId: { in: exerciseIds }, ...lifterSets, repsCompleted: { gte: 1 } },
        _min: { timestamp: true },
      })
    : [];
  const firstCountedByExercise = new Map(firstCountedSets.map((s) => [s.exerciseId, s._min.timestamp]));
  const storedRecords = new Map(
    (
      await prisma.personalRecord.findMany({
        where: { userId: user.id, exerciseId: { in: exerciseIds } },
      })
    ).filter((pr) => {
      const first = firstCountedByExercise.get(pr.exerciseId);
      return !first || pr.updatedAt.getTime() < first.getTime();
    }).map((pr) => [pr.exerciseId, pr])
  );

  const w = (lb: number) => formatWeight(lb, unit);
  const e = (lb: number) => formatWeight(lb, unit, true);

  const out = sessions.map((session) => {
    const sets = session.setLogs.sort(byTime);
    const setIds = new Set(sets.map((s) => s.id));
    const nameOf = new Map(session.setLogs.map((l) => [l.exerciseId, l.exercise.name]));
    const sidesOf = new Map(session.setLogs.map((l) => [l.exerciseId, effectiveSides(l.exercise)]));

    // ---- Plan ----
    let routinePlanSource: PlanSource = 'none';
    let steps: PlanStep[] = [];
    const template = session.template;
    if (session.templateId && template) {
      try {
        steps = flattenPlanSteps(JSON.parse(template.blocksJson));
        routinePlanSource = template.deletedAt
          ? 'routine-deleted'
          : template.updatedAt.getTime() > session.startedAt.getTime()
            ? 'routine-edited-later'
            : 'routine';
      } catch {
        routinePlanSource = 'routine-unreadable';
      }
    }
    const matches = matchSetsToPlan(
      sets.map((s) => ({ ...s, stepIndex: optionalNumber(s, 'stepIndex') })),
      steps
    );
    const planSources = new Set<PlanSource>();

    // ---- Per set ----
    type SetOut = {
      set: number;
      weight: number;
      reps: number;
      mode: string;
      modifierPct?: number;
      targetReps?: number;
      targetWeight?: number;
      planned?: false;
      rpe?: number;
      rir?: number;
      likelyBothSides?: true;
    };
    const perSet = sets.map((s) => {
      const step = matches.get(s.id);
      const { targetReps, targetWeightLb, fromSet } = targetsForSet(s, step);
      if (fromSet) planSources.add('set');
      else if (step) planSources.add(routinePlanSource);
      const rir = estimateRepsInReserve(s);
      const o: SetOut = { set: s.setNumber, weight: w(s.weightLb), reps: s.repsCompleted, mode: s.mode };
      if (s.modifierPct) o.modifierPct = s.modifierPct;
      if (targetReps !== null) o.targetReps = targetReps;
      if (targetWeightLb !== null) o.targetWeight = w(targetWeightLb);
      if (!fromSet && !step && steps.length > 0) o.planned = false;
      if (s.rpe !== null) o.rpe = s.rpe;
      if (rir !== null) o.rir = rir;
      const bothSides = likelyBothSides(sidesOf.get(s.exerciseId), s.repsCompleted, targetReps);
      if (bothSides) o.likelyBothSides = true;
      return { row: s, step, targetReps, targetWeightLb, bothSides, out: o };
    });
    const planSource: PlanSource | 'mixed' =
      planSources.size === 0
        ? steps.length > 0 || routinePlanSource === 'routine-unreadable'
          ? routinePlanSource
          : 'none'
        : planSources.size === 1
          ? Array.from(planSources)[0]
          : 'mixed';

    // ---- Per exercise ----
    const exerciseOrder: string[] = [];
    for (const s of sets) if (!exerciseOrder.includes(s.exerciseId)) exerciseOrder.push(s.exerciseId);

    const newRecords: string[] = [];
    const lastSetNotes: string[] = [];
    const weightDrops: string[] = [];

    const exercises = exerciseOrder.map((exerciseId) => {
      const mine = perSet.filter((p) => p.row.exerciseId === exerciseId);
      const rows = mine.map((p) => p.row);
      const name = nameOf.get(exerciseId) ?? exerciseId;
      const all = historyByExercise.get(exerciseId) ?? [];
      const firstTs = rows[0].timestamp.getTime();
      const last = rows[rows.length - 1];

      // Records: best of this workout vs every earlier set (and a stored record older than it).
      const earlier = all.filter((r) => !setIds.has(r.id) && r.timestamp.getTime() < firstTs);
      let before = bestOf(earlier);
      const stored = storedRecords.get(exerciseId);
      if (stored && stored.updatedAt.getTime() < firstTs) {
        before = {
          maxWeightLb: Math.max(before?.maxWeightLb ?? 0, stored.maxWeightLb),
          e1rmLb: Math.max(before?.e1rmLb ?? 0, stored.oneRepMaxEst),
        };
      }
      const now = bestOf(rows);
      let record: Record<string, unknown> | undefined;
      if (now) {
        if (!before) {
          record = { newPr: false, firstTime: true, e1rm: { now: e(now.e1rmLb) }, maxWeight: { now: w(now.maxWeightLb) } };
        } else {
          const beat: string[] = [];
          if (now.e1rmLb > before.e1rmLb) beat.push('e1rm');
          if (now.maxWeightLb > before.maxWeightLb) beat.push('maxWeight');
          record = {
            newPr: beat.length > 0,
            ...(beat.length ? { beat } : {}),
            e1rm: { before: e(before.e1rmLb), now: e(now.e1rmLb) },
            maxWeight: { before: w(before.maxWeightLb), now: w(now.maxWeightLb) },
          };
          if (beat.includes('e1rm')) {
            newRecords.push(`${name}: est. 1RM ${weightText(before.e1rmLb, unit)} → ${weightText(now.e1rmLb, unit)}`);
          } else if (beat.includes('maxWeight')) {
            newRecords.push(`${name}: top weight ${weightText(before.maxWeightLb, unit)} → ${weightText(now.maxWeightLb, unit)}`);
          }
        }
      }

      // The app's next-weight rule, as of right after this workout (parity with GET /api/overload).
      const lastIdx = all.findIndex((r) => r.id === last.id);
      const upTo = lastIdx >= 0 ? all.slice(0, lastIdx + 1) : rows;
      const recent = upTo.slice(-OVERLOAD_RECENT_SET_COUNT).reverse();
      const rule = computeOverloadSuggestion(recent, stored ?? null);

      // Extra reps on the last set: the lifter's own "too easy" signal.
      const lastPlan = mine[mine.length - 1];
      let lastSetSignal: Record<string, unknown> | null = null;
      if (lastPlan.targetReps !== null) {
        const extra = last.repsCompleted - lastPlan.targetReps;
        const reading = lastPlan.bothSides ? BOTH_SIDES_READING : extraRepsReading(extra);
        lastSetSignal = {
          reps: last.repsCompleted,
          targetReps: lastPlan.targetReps,
          extraReps: extra,
          reading,
          ...(lastPlan.bothSides ? { likelyBothSides: true } : {}),
          ...(lastPlan.out.rir !== undefined ? { rir: lastPlan.out.rir } : {}),
        };
        if (extra > 0 && !lastPlan.bothSides) {
          lastSetNotes.push(
            `${name} last set ${last.repsCompleted}/${lastPlan.targetReps}: ${plural(extra, 'extra rep')}, ${reading}`
          );
        }
      }
      const over = mine.filter((p) => !p.bothSides && p.targetReps !== null && p.row.repsCompleted > p.targetReps);

      for (let i = 1; i < rows.length; i += 1) {
        if (rows[i].weightLb < rows[i - 1].weightLb - 0.25 && rows[i].repsCompleted > 0) {
          weightDrops.push(`${name} ${weightText(rows[i - 1].weightLb, unit)} → ${weightText(rows[i].weightLb, unit)}`);
          break;
        }
      }

      const plannedForExercise = steps.filter((s) => s.exerciseId === exerciseId).length;
      const sides = sidesOf.get(exerciseId);
      return {
        name,
        exerciseId,
        ...(sides && sides !== 'together' ? { sides } : {}),
        setsDone: rows.length,
        ...(plannedForExercise ? { setsPlanned: plannedForExercise } : {}),
        sets: mine.map((p) => p.out),
        ...(over.length
          ? { extraReps: { sets: over.length, total: over.reduce((a, p) => a + p.row.repsCompleted - (p.targetReps ?? 0), 0) } }
          : {}),
        lastSetSignal,
        record,
        nextWeight: {
          appRule: {
            ready: rule.ready,
            weight: w(rule.recommendedWeightLb),
            change: bumpText(rule.recommendedBumpLb, unit),
            basedOn: rule.lastWeightLb !== null ? `${weightText(rule.lastWeightLb, unit)} x ${rule.lastReps}` : null,
          },
          current: lastIdx < 0 || lastIdx === all.length - 1,
        },
      };
    });

    // ---- Effort ----
    const compared = perSet.filter((p) => p.targetReps !== null);
    const hit = compared.filter((p) => p.row.repsCompleted >= (p.targetReps as number));
    const short = compared.filter((p) => p.row.repsCompleted < (p.targetReps as number));
    const bothSidesSets = compared.filter((p) => p.bothSides);
    const overSets = compared.filter((p) => !p.bothSides && p.row.repsCompleted > (p.targetReps as number));
    const weighed = perSet.filter((p) => p.targetWeightLb !== null);
    const lighter = weighed.filter((p) => p.row.weightLb < (p.targetWeightLb as number) - 0.25);
    const heavier = weighed.filter((p) => p.row.weightLb > (p.targetWeightLb as number) + 0.25);
    const unplanned = perSet.filter((p) => p.out.planned === false).length;
    const zeroRep = sets.filter((s) => s.repsCompleted < 1).length;
    const rpes = sets.map((s) => s.rpe).filter((r): r is number => r !== null);

    const lastSetTs = sets[sets.length - 1].timestamp.getTime();
    const endMs = session.completedAt ? session.completedAt.getTime() : lastSetTs;
    const durationMin = Math.max(0, Math.round((endMs - session.startedAt.getTime()) / 60000));
    const gaps: number[] = [];
    for (let i = 1; i < sets.length; i += 1) {
      gaps.push((sets[i].timestamp.getTime() - sets[i - 1].timestamp.getTime()) / 1000);
    }
    const gapMedian = median(gaps);
    const plannedRest = median(
      perSet.map((p) => p.step?.restSeconds).filter((r): r is number => typeof r === 'number')
    );

    const shortText = short
      .slice(0, 3)
      .map((p) => `${nameOf.get(p.row.exerciseId)} set ${p.row.setNumber}: ${p.row.repsCompleted}/${p.targetReps}`);

    const parts: string[] = [];
    if (compared.length > 0) {
      parts.push(`hit target reps on ${hit.length}/${compared.length} sets`);
      if (short.length) {
        const missed = short.reduce((a, p) => a + (p.targetReps as number) - p.row.repsCompleted, 0);
        parts.push(
          `${plural(short.length, 'set')} fell short by ${plural(missed, 'rep')} in total (${shortText.join('; ')}${short.length > 3 ? '; …' : ''})`
        );
      }
      if (overSets.length) {
        const extra = overSets.reduce((a, p) => a + p.row.repsCompleted - (p.targetReps as number), 0);
        parts.push(`${plural(overSets.length, 'set')} went past target (+${plural(extra, 'rep')})`);
      }
      if (bothSidesSets.length) {
        const which = bothSidesSets
          .slice(0, 3)
          .map((p) => `${nameOf.get(p.row.exerciseId)} set ${p.row.setNumber}: ${p.row.repsCompleted}/${p.targetReps}`);
        parts.push(
          `${plural(bothSidesSets.length, 'one-side set')} logged at about twice target, likely both sides in one step, not too easy (${which.join('; ')}${bothSidesSets.length > 3 ? '; …' : ''})`
        );
      }
      if (lastSetNotes.length) parts.push(lastSetNotes.join('; '));
    } else {
      parts.push(planSource === 'none' ? 'no routine targets (Free Lift)' : 'no targets matched these sets');
    }
    if (steps.length > 0 && planSource !== 'set') {
      const done = perSet.length - unplanned;
      parts.push(`${done}/${steps.length} planned sets done${unplanned ? `, ${unplanned} unplanned` : ''}`);
    }
    if (weighed.length > 0) {
      parts.push(
        lighter.length || heavier.length
          ? [
              lighter.length ? `${plural(lighter.length, 'set')} lighter than planned` : '',
              heavier.length ? `${plural(heavier.length, 'set')} heavier than planned` : '',
            ]
              .filter(Boolean)
              .join(', ')
          : 'weights as planned'
      );
    }
    if (weightDrops.length) parts.push(`weight lowered mid-exercise: ${weightDrops.join('; ')}`);
    if (zeroRep) parts.push(`${plural(zeroRep, 'set')} logged with 0 reps`);
    if (planSource === 'routine-edited-later' || planSource === 'routine-deleted' || planSource === 'mixed') {
      parts.push('targets are uncertain (routine changed or deleted after this workout)');
    }
    parts.push(`${durationMin} min`);
    parts.push(
      rpes.length
        ? `RPE ${round1(rpes.reduce((a, b) => a + b, 0) / rpes.length)} average on ${plural(rpes.length, 'set')}`
        : 'no RPE recorded'
    );
    const summary = parts.join('; ');

    return {
      id: session.id,
      routine: template ? { id: template.id, name: template.name, ...(template.deletedAt ? { deleted: true } : {}) } : null,
      startedAt: session.startedAt.toISOString(),
      finishedAt: session.completedAt?.toISOString() ?? null,
      durationMin,
      durationBasis: session.completedAt ? 'start to finish' : 'start to last set (not marked finished)',
      totalVolume: formatWeight(sets.reduce((total, set) => total + set.volumeLb, 0), unit, true),
      effortSummary: summary.charAt(0).toUpperCase() + summary.slice(1) + '.',
      newRecords,
      effort: {
        planSource,
        setsDone: sets.length,
        setsPlanned: steps.length || null,
        unplannedSets: unplanned,
        repsVsTarget: compared.length
          ? {
              compared: compared.length,
              hit: hit.length,
              short: short.length,
              over: overSets.length,
              ...(bothSidesSets.length ? { likelyBothSides: bothSidesSets.length } : {}),
            }
          : null,
        weightVsPlan: weighed.length
          ? { compared: weighed.length, lighter: lighter.length, heavier: heavier.length }
          : null,
        zeroRepSets: zeroRep,
        medianSecondsBetweenSetLogs: gapMedian === null ? null : Math.round(gapMedian),
        plannedRestSeconds: plannedRest,
        rpe: rpes.length ? { sets: rpes.length, average: round1(rpes.reduce((a, b) => a + b, 0) / rpes.length) } : null,
        lifterRating: null,
      },
      exercises,
    };
  });

  return {
    user: { id: user.id, name: user.name },
    unit,
    sessions: out,
    notes: NOTES,
  };
}
