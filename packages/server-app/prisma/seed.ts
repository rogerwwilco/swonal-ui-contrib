import { PrismaClient } from '@prisma/client';
import {
  CATALOG_EXERCISES,
  CatalogExercise,
  LEGACY_SEED,
  reconcileExerciseCatalog,
} from '../src/server/services/exerciseCatalog';
import {
  ensureExerciseColumns,
  ensureSetLogColumns,
  ensureUserColumns,
  ensureWorkoutSessionColumns,
} from '../src/server/services/schemaUpgrade';

export const DEFAULT_USERS = {
  USER_ONE_ID: '11111111-1111-4111-8111-111111111111',
  USER_TWO_ID: '22222222-2222-4222-8222-222222222222',
  ALEX_ID: '11111111-1111-4111-8111-111111111111',
  TAYLOR_ID: '22222222-2222-4222-8222-222222222222',
};

/** `entries`: the catalog to apply (tests pass a changed one). */
export async function seedDatabase(
  prisma: PrismaClient,
  entries: readonly CatalogExercise[] = CATALOG_EXERCISES
): Promise<void> {
  // Built-in exercises: the catalog reconcile (packages/catalog), the same one the server runs at
  // every start. It inserts missing moves and updates untouched ones, and leaves rows the owner
  // edited, renamed or deleted alone; existing rows keep their ids.
  await ensureExerciseColumns(prisma);
  await ensureUserColumns(prisma);
  await ensureSetLogColumns(prisma);
  await ensureWorkoutSessionColumns(prisma);
  await reconcileExerciseCatalog(prisma, { entries });
  // Demo data below refers to built-ins by their original seed names (soft-deleted rows included, as
  // before). Each one resolves to the row the reconcile keeps for that move, renamed by the owner or
  // by the catalog: catalog id, then catalogKey (live row first, then the newest, like the reconcile),
  // then the name. A move's current catalog name wins over another move's old name.
  const rows = await prisma.exercise.findMany({
    select: { id: true, name: true, catalogKey: true, deletedAt: true, updatedAt: true },
    orderBy: [{ deletedAt: { sort: 'asc', nulls: 'first' } }, { updatedAt: 'desc' }],
  });
  const exerciseMap = new Map<string, string>();
  for (const ex of rows) exerciseMap.set(ex.name, ex.id);
  const builtIns = entries.flatMap((e) => {
    const row = rows.find((r) => r.id === e.id) ?? rows.find((r) => r.catalogKey === e.key);
    return row ? [{ e, id: row.id }] : [];
  });
  for (const { e, id } of builtIns) {
    for (const v of LEGACY_SEED.find((l) => l.key === e.key)?.values ?? []) exerciseMap.set(v.name, id);
  }
  for (const { e, id } of builtIns) exerciseMap.set(e.name, id);

  // Upsert Household Profiles: Alex & Taylor
  // Stamp demo seed profiles with epoch 0 so any real edit/rename/deletion on a Tonal tablet
  // always wins Last-Write-Wins sync over a freshly seeded server database.
  const seedEpoch = new Date(0);
  const alex = await prisma.user.upsert({
    where: { id: DEFAULT_USERS.USER_ONE_ID },
    update: {},
    create: {
      id: DEFAULT_USERS.USER_ONE_ID,
      name: 'Alex',
      avatarColor: '#FF007A',
      preferredMusicProvider: 'spotify',
      themeMode: 'dark',
      accentColor: '#FF007A',
      weightUnit: 'LB',
      updatedAt: seedEpoch,
    },
  });

  const taylor = await prisma.user.upsert({
    where: { id: DEFAULT_USERS.USER_TWO_ID },
    update: {},
    create: {
      id: DEFAULT_USERS.USER_TWO_ID,
      name: 'Taylor',
      avatarColor: '#00F0FF',
      preferredMusicProvider: 'spotify',
      themeMode: 'dark',
      accentColor: '#00F0FF',
      weightUnit: 'LB',
      updatedAt: seedEpoch,
    },
  });

  // Seed Music Integrations
  for (const user of [alex, taylor]) {
    await prisma.musicIntegration.upsert({
      where: { userId_provider: { userId: user.id, provider: 'spotify' } },
      update: {},
      create: {
        userId: user.id,
        provider: 'spotify',
        preferredDeviceId: 'tonal-librespot-01',
        metadataJson: JSON.stringify({ deviceName: 'Tonal Gym (librespot)' }),
      },
    });
  }

  // Seed Personal Records (canonical pounds)
  const alexPRs: Array<[string, number, number]> = [
    ['Bench Press', 65, 85],
    ['Incline Bench Press', 55, 70],
    ['Cable Fly', 30, 38],
    ['Lat Pulldown', 70, 92],
    ['Seated Cable Row', 65, 84],
    ['Standing Overhead Press', 45, 58],
    ['Bicep Curl', 25, 32],
    ['Tricep Extension', 35, 45],
    ['Goblet Squat', 75, 96],
    ['Romanian Deadlift', 95, 122],
    ['Barbell Hip Thrust', 120, 156],
    ['Pallof Press', 20, 26],
  ];

  const taylorPRs: Array<[string, number, number]> = [
    ['Bench Press', 135, 175],
    ['Incline Bench Press', 110, 142],
    ['Cable Fly', 45, 58],
    ['Lat Pulldown', 125, 160],
    ['Seated Cable Row', 120, 155],
    ['Standing Overhead Press', 85, 108],
    ['Bicep Curl', 45, 57],
    ['Tricep Extension', 60, 78],
    ['Goblet Squat', 115, 148],
    ['Romanian Deadlift', 165, 200],
    ['Barbell Hip Thrust', 180, 200],
    ['Pallof Press', 35, 44],
  ];

  for (const [exName, maxW, est1rm] of alexPRs) {
    const exerciseId = exerciseMap.get(exName);
    if (exerciseId) {
      await prisma.personalRecord.upsert({
        where: { userId_exerciseId: { userId: alex.id, exerciseId } },
        update: {},
        create: { userId: alex.id, exerciseId, maxWeightLb: maxW, oneRepMaxEst: est1rm },
      });
    }
  }

  for (const [exName, maxW, est1rm] of taylorPRs) {
    const exerciseId = exerciseMap.get(exName);
    if (exerciseId) {
      await prisma.personalRecord.upsert({
        where: { userId_exerciseId: { userId: taylor.id, exerciseId } },
        update: {},
        create: { userId: taylor.id, exerciseId, maxWeightLb: maxW, oneRepMaxEst: est1rm },
      });
    }
  }

  // Seed Workout Templates if none exist yet
  const existingTemplates = await prisma.workoutTemplate.count();
  if (existingTemplates === 0) {
    const ex = (name: string) => exerciseMap.get(name)!;

    await prisma.workoutTemplate.createMany({
      data: [
        {
          userId: alex.id,
          name: 'Upper Body Sculpt & Eccentric',
          description: 'Balanced chest, back, and shoulder superset routine with eccentric overload.',
          blocksJson: JSON.stringify([
            {
              blockType: 'WARMUP',
              restSeconds: 30,
              items: [
                { exerciseId: ex('Face Pull'), sets: 2, targetReps: 12, mode: 'standard', modifierPct: 0, targetWeightLb: 20 },
              ],
            },
            {
              blockType: 'SUPERSET',
              restSeconds: 60,
              items: [
                { exerciseId: ex('Incline Bench Press'), sets: 3, targetReps: 10, mode: 'eccentric', modifierPct: 25, targetWeightLb: 45 },
                { exerciseId: ex('Single-Arm Low Row'), sets: 3, targetReps: 10, mode: 'standard', modifierPct: 0, targetWeightLb: 35 },
              ],
            },
            {
              blockType: 'CIRCUIT',
              restSeconds: 45,
              items: [
                { exerciseId: ex('Lateral Raise'), sets: 3, targetReps: 12, mode: 'chains', modifierPct: 20, targetWeightLb: 15 },
                { exerciseId: ex('Tricep Extension'), sets: 3, targetReps: 12, mode: 'burnout', modifierPct: 0, targetWeightLb: 30 },
              ],
            },
          ]),
        },
        {
          userId: alex.id,
          name: 'Glutes & Posterior Power',
          description: 'Lower body strength block with smart bar hinge and split squats.',
          blocksJson: JSON.stringify([
            {
              blockType: 'WARMUP',
              restSeconds: 30,
              items: [
                { exerciseId: ex('Cable Pull-Through'), sets: 2, targetReps: 12, mode: 'standard', modifierPct: 0, targetWeightLb: 35 },
              ],
            },
            {
              blockType: 'STRAIGHT_SET',
              restSeconds: 75,
              items: [
                { exerciseId: ex('Barbell Hip Thrust'), sets: 4, targetReps: 10, mode: 'chains', modifierPct: 25, targetWeightLb: 95 },
              ],
            },
            {
              blockType: 'SUPERSET',
              restSeconds: 60,
              items: [
                { exerciseId: ex('Romanian Deadlift'), sets: 3, targetReps: 10, mode: 'eccentric', modifierPct: 20, targetWeightLb: 75 },
                { exerciseId: ex('Bulgarian Split Squat'), sets: 3, targetReps: 10, mode: 'spotter', modifierPct: 0, targetWeightLb: 30 },
              ],
            },
          ]),
        },
        {
          userId: taylor.id,
          name: 'Heavy Push / Pull Hypertrophy',
          description: 'Smart Bar compound presses paired with heavy lat pulldowns and chains.',
          blocksJson: JSON.stringify([
            {
              blockType: 'WARMUP',
              restSeconds: 30,
              items: [
                { exerciseId: ex('Face Pull'), sets: 2, targetReps: 15, mode: 'standard', modifierPct: 0, targetWeightLb: 30 },
              ],
            },
            {
              blockType: 'STRAIGHT_SET',
              restSeconds: 90,
              items: [
                { exerciseId: ex('Bench Press'), sets: 4, targetReps: 8, mode: 'chains', modifierPct: 25, targetWeightLb: 115 },
              ],
            },
            {
              blockType: 'SUPERSET',
              restSeconds: 75,
              items: [
                { exerciseId: ex('Lat Pulldown'), sets: 4, targetReps: 10, mode: 'eccentric', modifierPct: 25, targetWeightLb: 105 },
                { exerciseId: ex('Standing Overhead Press'), sets: 3, targetReps: 8, mode: 'spotter', modifierPct: 0, targetWeightLb: 70 },
              ],
            },
            {
              blockType: 'CIRCUIT',
              restSeconds: 45,
              items: [
                { exerciseId: ex('Bicep Curl'), sets: 3, targetReps: 12, mode: 'burnout', modifierPct: 0, targetWeightLb: 35 },
                { exerciseId: ex('Tricep Extension'), sets: 3, targetReps: 12, mode: 'standard', modifierPct: 0, targetWeightLb: 50 },
              ],
            },
          ]),
        },
        {
          userId: taylor.id,
          name: 'Athletic Lower & Core',
          description: 'Squats, RDLs, and anti-rotation core work.',
          blocksJson: JSON.stringify([
            {
              blockType: 'STRAIGHT_SET',
              restSeconds: 90,
              items: [
                { exerciseId: ex('Goblet Squat'), sets: 4, targetReps: 10, mode: 'standard', modifierPct: 0, targetWeightLb: 95 },
              ],
            },
            {
              blockType: 'SUPERSET',
              restSeconds: 60,
              items: [
                { exerciseId: ex('Romanian Deadlift'), sets: 3, targetReps: 8, mode: 'eccentric', modifierPct: 25, targetWeightLb: 135 },
                { exerciseId: ex('Pallof Press'), sets: 3, targetReps: 12, mode: 'standard', modifierPct: 0, targetWeightLb: 25 },
              ],
            },
          ]),
        },
      ],
    });
  }

  // Seed initial completed sessions for strength history
  const existingSessions = await prisma.workoutSession.count();
  if (existingSessions === 0) {
    const alexSession = await prisma.workoutSession.create({
      data: {
        userId: alex.id,
        startedAt: new Date(Date.now() - 1000 * 60 * 60 * 48),
        completedAt: new Date(Date.now() - 1000 * 60 * 60 * 47),
        totalVolume: 2150,
        setLogs: {
          create: [
            {
              exerciseId: exerciseMap.get('Bench Press')!,
              setNumber: 1,
              mode: 'standard',
              weightLb: 55,
              repsCompleted: 10,
              volumeLb: 550,
              rpe: 7.5,
            },
            {
              exerciseId: exerciseMap.get('Bench Press')!,
              setNumber: 2,
              mode: 'eccentric',
              weightLb: 60,
              repsCompleted: 10,
              volumeLb: 600,
              rpe: 8.5,
            },
            {
              exerciseId: exerciseMap.get('Lat Pulldown')!,
              setNumber: 1,
              mode: 'standard',
              weightLb: 50,
              repsCompleted: 10,
              volumeLb: 500,
              rpe: 8.0,
            },
            {
              exerciseId: exerciseMap.get('Lat Pulldown')!,
              setNumber: 2,
              mode: 'standard',
              weightLb: 50,
              repsCompleted: 10,
              volumeLb: 500,
              rpe: 8.5,
            },
          ],
        },
      },
    });

    await prisma.workoutSession.create({
      data: {
        userId: taylor.id,
        startedAt: new Date(Date.now() - 1000 * 60 * 60 * 24),
        completedAt: new Date(Date.now() - 1000 * 60 * 60 * 23),
        totalVolume: 4800,
        setLogs: {
          create: [
            {
              exerciseId: exerciseMap.get('Bench Press')!,
              setNumber: 1,
              mode: 'chains',
              weightLb: 120,
              repsCompleted: 10,
              volumeLb: 1200,
              rpe: 8.0,
            },
            {
              exerciseId: exerciseMap.get('Bench Press')!,
              setNumber: 2,
              mode: 'chains',
              weightLb: 125,
              repsCompleted: 8,
              volumeLb: 1000,
              rpe: 9.0,
            },
            {
              exerciseId: exerciseMap.get('Lat Pulldown')!,
              setNumber: 1,
              mode: 'standard',
              weightLb: 110,
              repsCompleted: 12,
              volumeLb: 1320,
              rpe: 8.0,
            },
            {
              exerciseId: exerciseMap.get('Romanian Deadlift')!,
              setNumber: 1,
              mode: 'eccentric',
              weightLb: 160,
              repsCompleted: 8,
              volumeLb: 1280,
              rpe: 8.5,
            },
          ],
        },
      },
    });

    console.log(`Seeded sample workout sessions (including ${alexSession.id}).`);
  }

  console.log('Database seed complete.');
}

// Only when run as a script (`tsx prisma/seed.ts`). esbuild bundles this file into
// dist/server/index.js, where `require.main === module` is also true, so the old check re-ran the
// whole seed (demo users, exercise upserts, sample sessions) on every server start.
if (/(^|[\\/])seed\.[cm]?[jt]s$/.test(process.argv[1] ?? '')) {
  const client = new PrismaClient();
  seedDatabase(client)
    .catch((err) => {
      console.error('Seed failed:', err);
      process.exit(1);
    })
    .finally(async () => {
      await client.$disconnect();
    });
}
