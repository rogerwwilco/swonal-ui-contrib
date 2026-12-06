import { PrismaClient } from '@prisma/client';
import { ensureSetLogPlanColumns } from '../setPlan';

/**
 * Exercise columns added after the first release, as `prisma db push` creates them from
 * prisma/schema.prisma (same names and SQLite types, all nullable). Older installs that update the
 * server without running `prisma db push` get them here at startup, the way the kiosk adds its
 * columns (ensureColumnUnlocked). Adding them first keeps a later `db push` a no-op.
 */
const EXERCISE_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [
  ['catalogKey', 'TEXT'],
  ['catalogRev', 'INTEGER'],
  ['catalogHash', 'TEXT'],
  ['catalogAppliedAt', 'DATETIME'],
  ['muscleGroups', 'TEXT'],
  ['place', 'TEXT'],
  ['sides', 'TEXT'],
  ['tracking', 'TEXT'],
];

/**
 * Adds any missing Exercise column from [EXERCISE_COLUMNS] (ALTER TABLE ... ADD COLUMN, nullable, so
 * existing rows read as "no value yet"). Never drops or changes a column. Returns the columns added.
 * A database without an Exercise table is left alone (a fresh install gets it from `db push`).
 */
export async function ensureExerciseColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  const columns = await client.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("Exercise")');
  if (columns.length === 0) return [];
  const present = new Set(columns.map((c) => c.name));
  const added: string[] = [];
  for (const [name, sqlType] of EXERCISE_COLUMNS) {
    if (present.has(name)) continue;
    await client.$executeRawUnsafe(`ALTER TABLE "Exercise" ADD COLUMN "${name}" ${sqlType}`);
    added.push(name);
  }
  if (added.length > 0) log(`[schema] added Exercise columns: ${added.join(', ')}`);
  // Whenever it is missing, not only when catalogKey was just added: a start interrupted between the
  // column and its index would otherwise never get the index.
  const index = await client.$queryRawUnsafe<Array<{ name: string }>>(
    `SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'Exercise_catalogKey_idx'`
  );
  if (index.length === 0) {
    await client.$executeRawUnsafe('CREATE INDEX "Exercise_catalogKey_idx" ON "Exercise"("catalogKey")');
    log('[schema] added index Exercise_catalogKey_idx');
  }
  return added;
}

/**
 * Adds each missing nullable column of [columns] to [table]. Never drops or changes a column. Another
 * process starting on the same database may add one between the check and the ALTER (duplicate
 * column): startup only needs the column to exist, so that is checked again before failing. Returns
 * the columns added; a database without [table] is left alone (a fresh install gets it from `db push`).
 */
async function addMissingColumns(
  client: PrismaClient,
  table: string,
  columns: ReadonlyArray<readonly [name: string, sqlType: string]>,
  log: (message: string) => void
): Promise<string[]> {
  const tableInfo = () => client.$queryRawUnsafe<Array<{ name: string }>>(`PRAGMA table_info("${table}")`);
  const existing = await tableInfo();
  if (existing.length === 0) return [];
  const present = new Set(existing.map((c) => c.name));
  const added: string[] = [];
  for (const [name, sqlType] of columns) {
    if (present.has(name)) continue;
    try {
      await client.$executeRawUnsafe(`ALTER TABLE "${table}" ADD COLUMN "${name}" ${sqlType}`);
    } catch (err) {
      if ((await tableInfo()).some((c) => c.name === name)) continue;
      throw err;
    }
    added.push(name);
  }
  if (added.length > 0) log(`[schema] added ${table} columns: ${added.join(', ')}`);
  return added;
}

/**
 * SetLog columns added after the first release, as `prisma db push` creates them (nullable): the
 * set's own lifter (PR 1) and the history edit columns (PR 14b).
 */
const SET_LOG_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [
  ['userId', 'TEXT'],
  ['deletedAtMs', 'REAL'],
  ['revisionMs', 'REAL'],
];

/** Adds any missing SetLog column from [SET_LOG_COLUMNS]. Returns the columns added. */
export async function ensureSetLogColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  return addMissingColumns(client, 'SetLog', SET_LOG_COLUMNS, log);
}

/** WorkoutSession columns added for history edits (PR 14b), nullable. */
const WORKOUT_SESSION_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [
  ['deletedAtMs', 'REAL'],
  ['revisionMs', 'REAL'],
];

/** Adds any missing WorkoutSession column from [WORKOUT_SESSION_COLUMNS]. Returns the columns added. */
export async function ensureWorkoutSessionColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  return addMissingColumns(client, 'WorkoutSession', WORKOUT_SESSION_COLUMNS, log);
}

/** User columns added after the first release, same rules as [EXERCISE_COLUMNS]. */
const USER_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [['weekStart', 'INTEGER']];

/** Adds any missing User column from [USER_COLUMNS] (nullable). Returns the columns added. */
export async function ensureUserColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  return addMissingColumns(client, 'User', USER_COLUMNS, log);
}

/**
 * The startup column upgrades, shared by the HTTP server and the MCP stdio entry so they fail the
 * same way. A failed Exercise or WorkoutTemplate upgrade is logged and startup continues (the
 * server still runs on the columns it has). A failed SetLog, WorkoutSession or User upgrade is
 * fatal: without the SetLog (lifter, plan, edit) and WorkoutSession columns every set and workout
 * read and write would fail, and without User.weekStart every user read would, until the next
 * restart, so it rethrows and the caller doesn't start.
 */
export async function runStartupSchemaUpgrades(
  client: PrismaClient,
  log: (message: string) => void = console.log,
  logError: (message: string, err: unknown) => void = console.error
): Promise<void> {
  try {
    await ensureExerciseColumns(client, log);
  } catch (err) {
    logError('[schema] adding Exercise columns failed:', err);
  }
  try {
    await ensureTemplateColumns(client, log);
  } catch (err) {
    logError('[schema] adding WorkoutTemplate columns failed:', err);
  }
  try {
    await ensureSetLogColumns(client, log);
    const addedPlanColumns = await ensureSetLogPlanColumns(client);
    if (addedPlanColumns.length > 0) log(`[schema] added SetLog columns: ${addedPlanColumns.join(', ')}`);
  } catch (err) {
    logError('[schema] adding SetLog columns failed; not starting:', err);
    throw err;
  }
  try {
    await ensureWorkoutSessionColumns(client, log);
    await ensureSessionColumns(client, log);
  } catch (err) {
    logError('[schema] adding WorkoutSession columns failed; not starting:', err);
    throw err;
  }
  try {
    await ensureUserColumns(client, log);
  } catch (err) {
    logError('[schema] adding User columns failed; not starting:', err);
    throw err;
  }
}

/** WorkoutTemplate columns added after the first release, as `prisma db push` creates them (nullable). */
const TEMPLATE_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [['archivedAt', 'DATETIME']];

/**
 * Adds any missing WorkoutTemplate column from [TEMPLATE_COLUMNS], like [ensureExerciseColumns]:
 * nullable, so existing routines read as "not archived". Never drops or changes a column. Returns
 * the columns added. A database without the table is left alone.
 */
export async function ensureTemplateColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  const columns = await client.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("WorkoutTemplate")');
  if (columns.length === 0) return [];
  const present = new Set(columns.map((c) => c.name));
  const added: string[] = [];
  for (const [name, sqlType] of TEMPLATE_COLUMNS) {
    if (present.has(name)) continue;
    try {
      // Fixed names from the list above, never user input.
      await client.$executeRawUnsafe(`ALTER TABLE "WorkoutTemplate" ADD COLUMN "${name}" ${sqlType}`);
      added.push(name);
    } catch (err) {
      // The other process (HTTP server or MCP stdio) added it between the check and here.
      if (!/duplicate column/i.test(String(err))) throw err;
    }
  }
  if (added.length > 0) log(`[schema] added WorkoutTemplate columns: ${added.join(', ')}`);
  // The index behind lastCompletedAt (WorkoutSession @@index([templateId, completedAt])), as
  // `db push` names it. IF NOT EXISTS: the other process may add it at the same time.
  const sessions = await client.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("WorkoutSession")');
  const index = await client.$queryRawUnsafe<Array<{ name: string }>>(
    `SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'WorkoutSession_templateId_completedAt_idx'`
  );
  if (sessions.length > 0 && index.length === 0) {
    await client.$executeRawUnsafe(
      'CREATE INDEX IF NOT EXISTS "WorkoutSession_templateId_completedAt_idx" ON "WorkoutSession"("templateId", "completedAt")'
    );
    log('[schema] added index WorkoutSession_templateId_completedAt_idx');
  }
  return added;
}

/** WorkoutSession columns added after the first release (nullable). */
const SESSION_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [
  ['heartRateSummaryJson', 'TEXT'],
];

/**
 * Adds any missing WorkoutSession column from [SESSION_COLUMNS] (nullable, idempotent).
 * Never drops or changes a column. Returns the columns added.
 */
export async function ensureSessionColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  const columns = await client.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("WorkoutSession")');
  if (columns.length === 0) return [];
  const present = new Set(columns.map((c) => c.name));
  const added: string[] = [];
  for (const [name, sqlType] of SESSION_COLUMNS) {
    if (present.has(name)) continue;
    try {
      await client.$executeRawUnsafe(`ALTER TABLE "WorkoutSession" ADD COLUMN "${name}" ${sqlType}`);
      added.push(name);
    } catch (err) {
      if (!/duplicate column/i.test(String(err))) throw err;
    }
  }
  if (added.length > 0) log(`[schema] added WorkoutSession columns: ${added.join(', ')}`);
  return added;
}
