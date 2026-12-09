import fs from 'fs';
import os from 'os';
import path from 'path';
import WebSocket from 'ws';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { SYNC_PROTOCOL_VERSION } from '../src/server/routes/syncRoutes';
import { clearPendingQueuedWorkout, getUserStrengthHistory, queueWorkoutForSession } from '../src/server/mcp/mcpServer';
import { createRotatingSqliteBackup } from '../src/server/services/backupService';
import { invalidateRuntimeSettingsCache } from '../src/server/services/runtimeSettings';
import { sessionCoordinator } from '../src/server/services/sessionState';

describe('Optional Server Sync, Tombstones, 24/7 MCP Queue & Backups', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let wsUrl: string;
  const createdSessionIds: string[] = [];
  const createdTemplateIds: string[] = [];
  let tempBackupDir: string;

  // A pushed profile writes its demo-PiP flag to the runtime settings file: keep it off the real one.
  let settingsFile: string;
  let previousSettingsFile: string | undefined;

  beforeAll(async () => {
    previousSettingsFile = process.env.SWONAL_SETTINGS_FILE;
    settingsFile = path.join(os.tmpdir(), `swonal-sync-test-settings-${Date.now()}.json`);
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    wsUrl = `ws://127.0.0.1:${srv.port}`;
    tempBackupDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-backup-test-'));
  });

  afterAll(async () => {
    for (const sid of createdSessionIds) {
      await prisma.workoutSession.delete({ where: { id: sid } }).catch(() => {});
    }
    for (const tid of createdTemplateIds) {
      await prisma.workoutTemplate.delete({ where: { id: tid } }).catch(() => {});
    }
    await prisma.appSetting.deleteMany({ where: { key: 'pending_queued_workout' } }).catch(() => {});
    await srv.close();
    await prisma.$disconnect();
    if (previousSettingsFile === undefined) delete process.env.SWONAL_SETTINGS_FILE;
    else process.env.SWONAL_SETTINGS_FILE = previousSettingsFile;
    invalidateRuntimeSettingsCache();
    fs.rmSync(settingsFile, { force: true });
    fs.rmSync(tempBackupDir, { recursive: true, force: true });
  });

  it('idempotently pushes offline workouts, remaps colliding exercise names, and enforces PR max-envelope', async () => {
    const seededBench = await prisma.exercise.findUnique({ where: { name: 'Bench Press' } });
    expect(seededBench).not.toBeNull();

    const localExId = 'local-ex-bench-temp-99';
    const sessId = `sync-sess-${Date.now()}`;
    const setId = `sync-set-${Date.now()}`;
    createdSessionIds.push(sessId);

    const pushBody = {
      deviceId: 'tonal-test-1',
      pushedAtMs: Date.now(),
      users: [],
      exercises: [
        {
          id: localExId,
          name: 'Bench Press',
          muscleGroup: 'Chest',
          accessory: 'HANDLES',
          recommendedHeight: 4,
          recommendedRotation: 2,
          recommendedAngle: 1,
          unilateral: false,
          updatedAtMs: 1000, // older than server row -> server canonical metadata wins
        },
      ],
      templates: [],
      sessions: [
        {
          id: sessId,
          userId: DEFAULT_USERS.USER_ONE_ID,
          templateId: null,
          startedAt: new Date(Date.now() - 600_000).toISOString(),
          completedAt: new Date().toISOString(),
          totalVolume: 2000,
          updatedAtMs: Date.now(),
        },
      ],
      setLogs: [
        {
          id: setId,
          sessionId: sessId,
          exerciseId: localExId,
          setNumber: 1,
          mode: 'chains',
          modifierPct: 15,
          weightLb: 200,
          repsCompleted: 10,
          volumeLb: 2000,
          timestamp: new Date().toISOString(),
          updatedAtMs: Date.now(),
        },
      ],
      personalRecords: [
        {
          id: `sync-pr-${Date.now()}`,
          userId: DEFAULT_USERS.USER_ONE_ID,
          exerciseId: localExId,
          oneRepMaxEst: 266.7,
          maxWeightLb: 200,
          updatedAtMs: Date.now(),
        },
        {
          // Stale lower PR attempt should never downgrade max envelope
          id: `sync-pr-stale-${Date.now()}`,
          userId: DEFAULT_USERS.USER_ONE_ID,
          exerciseId: localExId,
          oneRepMaxEst: 90,
          maxWeightLb: 70,
          updatedAtMs: Date.now() - 5000,
        },
      ],
      friends: [],
    };

    const res1 = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(pushBody),
    });
    expect(res1.status).toBe(200);
    const data1 = (await res1.json()) as {
      ok: boolean;
      exerciseIdRemap: Record<string, string>;
      acceptedCounts: Record<string, number>;
    };
    expect(data1.ok).toBe(true);
    expect(data1.exerciseIdRemap[localExId]).toBe(seededBench!.id);

    // Duplicate push must be 100% idempotent (0 duplicate setLogs inserted, volume unchanged)
    const res2 = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(pushBody),
    });
    expect(res2.status).toBe(200);
    const data2 = (await res2.json()) as { acceptedCounts: Record<string, number> };
    expect(data2.acceptedCounts.setLogs).toBe(0);

    const dbSession = await prisma.workoutSession.findUnique({
      where: { id: sessId },
      include: { setLogs: true },
    });
    expect(dbSession?.setLogs.length).toBe(1);
    expect(dbSession?.setLogs[0].exerciseId).toBe(seededBench!.id);
    expect(dbSession?.setLogs[0].modifierPct).toBe(15);
    expect(dbSession?.totalVolume).toBe(2000);

    const pr = await prisma.personalRecord.findUnique({
      where: {
        userId_exerciseId: {
          userId: DEFAULT_USERS.USER_ONE_ID,
          exerciseId: seededBench!.id,
        },
      },
    });
    expect(pr?.maxWeightLb).toBeGreaterThanOrEqual(200);
    expect(pr?.oneRepMaxEst).toBeGreaterThanOrEqual(266.7);
  });

  it("stores a pushed set's own lifter, keeps it null when an older kiosk omits it, and returns it on pull", async () => {
    const bench = await prisma.exercise.findUniqueOrThrow({ where: { name: 'Bench Press' } });
    const stamp = Date.now();
    const sessId = `sync-lifter-sess-${stamp}`;
    createdSessionIds.push(sessId);
    const set = (id: string, extra: Record<string, unknown>) => ({
      id,
      sessionId: sessId,
      exerciseId: bench.id,
      setNumber: 1,
      weightLb: 50,
      repsCompleted: 5,
      volumeLb: 250,
      timestamp: new Date(stamp).toISOString(),
      updatedAtMs: stamp,
      ...extra,
    });
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-lifter',
        sessions: [
          { id: sessId, userId: DEFAULT_USERS.USER_ONE_ID, startedAt: new Date(stamp).toISOString(), updatedAtMs: stamp },
        ],
        setLogs: [
          set(`sync-lifter-partner-${stamp}`, { userId: DEFAULT_USERS.USER_TWO_ID }),
          set(`sync-lifter-old-${stamp}`, {}),
          set(`sync-lifter-null-${stamp}`, { userId: null }),
        ],
      }),
    });
    expect(res.status).toBe(200);
    expect(((await res.json()) as { acceptedCounts: Record<string, number> }).acceptedCounts.setLogs).toBe(3);

    const pull = await fetch(`${baseUrl}/api/sync/pull?since=0`);
    expect(pull.status).toBe(200);
    const pulled = (await pull.json()) as { setLogs: Array<{ id: string; userId?: string | null }> };
    const byId = new Map(pulled.setLogs.map((l) => [l.id, l]));
    expect(byId.get(`sync-lifter-partner-${stamp}`)?.userId).toBe(DEFAULT_USERS.USER_TWO_ID);
    expect(byId.get(`sync-lifter-old-${stamp}`)?.userId).toBeNull();
    expect(byId.get(`sync-lifter-null-${stamp}`)?.userId).toBeNull();

    // A push naming another session doesn't fill the lifter of an existing set.
    const otherSession = `sync-lifter-other-${stamp}`;
    await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-lifter',
        setLogs: [{ ...set(`sync-lifter-old-${stamp}`, { userId: DEFAULT_USERS.USER_ONE_ID }), sessionId: otherSession }],
      }),
    });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: `sync-lifter-old-${stamp}` } })).userId).toBeNull();

    // A re-push fills in a lifter the server never stored, but never replaces a stored one.
    const again = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-lifter',
        setLogs: [
          set(`sync-lifter-old-${stamp}`, { userId: DEFAULT_USERS.USER_TWO_ID }),
          set(`sync-lifter-partner-${stamp}`, { userId: DEFAULT_USERS.USER_ONE_ID }),
        ],
      }),
    });
    expect(again.status).toBe(200);
    const stored = await prisma.setLog.findMany({
      where: { id: { in: [`sync-lifter-old-${stamp}`, `sync-lifter-partner-${stamp}`] } },
      select: { id: true, userId: true },
    });
    const storedById = new Map(stored.map((l) => [l.id, l.userId]));
    expect(storedById.get(`sync-lifter-old-${stamp}`)).toBe(DEFAULT_USERS.USER_TWO_ID);
    expect(storedById.get(`sync-lifter-partner-${stamp}`)).toBe(DEFAULT_USERS.USER_TWO_ID);
  });

  it('stores an unknown pushed lifter as none, so a later push naming a known profile fills it', async () => {
    const bench = await prisma.exercise.findUniqueOrThrow({ where: { name: 'Bench Press' } });
    const stamp = Date.now();
    const sessId = `sync-ghost-sess-${stamp}`;
    createdSessionIds.push(sessId);
    const setId = `sync-ghost-set-${stamp}`;
    const set = (userId: string) => ({
      id: setId,
      sessionId: sessId,
      exerciseId: bench.id,
      setNumber: 1,
      weightLb: 50,
      repsCompleted: 5,
      volumeLb: 250,
      timestamp: new Date(stamp).toISOString(),
      updatedAtMs: stamp,
      userId,
    });
    const push = (body: Record<string, unknown>) =>
      fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ deviceId: 'tonal-test-ghost', ...body }),
      });
    const stored = async () => (await prisma.setLog.findUniqueOrThrow({ where: { id: setId } })).userId;

    const first = await push({
      sessions: [
        { id: sessId, userId: DEFAULT_USERS.USER_ONE_ID, startedAt: new Date(stamp).toISOString(), updatedAtMs: stamp },
      ],
      setLogs: [set('missing-lifter')],
    });
    expect(first.status).toBe(200);
    expect(await stored()).toBeNull();

    // An unknown lifter doesn't fill it either; a known one does.
    expect((await push({ setLogs: [set('still-missing')] })).status).toBe(200);
    expect(await stored()).toBeNull();
    expect((await push({ setLogs: [set(DEFAULT_USERS.USER_TWO_ID)] })).status).toBe(200);
    expect(await stored()).toBe(DEFAULT_USERS.USER_TWO_ID);
  });

  it('stores a lifter whose profile arrives in the same push (users are merged before sets)', async () => {
    const bench = await prisma.exercise.findUniqueOrThrow({ where: { name: 'Bench Press' } });
    const stamp = Date.now();
    const sessId = `sync-newlifter-sess-${stamp}`;
    createdSessionIds.push(sessId);
    const lifterId = `sync-newlifter-user-${stamp}`;
    const setId = `sync-newlifter-set-${stamp}`;
    try {
      const res = await fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          deviceId: 'tonal-test-newlifter',
          users: [{ id: lifterId, name: 'Partner', updatedAtMs: stamp }],
          sessions: [
            { id: sessId, userId: DEFAULT_USERS.USER_ONE_ID, startedAt: new Date(stamp).toISOString(), updatedAtMs: stamp },
          ],
          setLogs: [
            {
              id: setId,
              sessionId: sessId,
              exerciseId: bench.id,
              setNumber: 1,
              weightLb: 40,
              repsCompleted: 5,
              volumeLb: 200,
              timestamp: new Date(stamp).toISOString(),
              updatedAtMs: stamp,
              userId: lifterId,
            },
          ],
        }),
      });
      expect(res.status).toBe(200);
      expect((await prisma.setLog.findUniqueOrThrow({ where: { id: setId } })).userId).toBe(lifterId);
    } finally {
      await prisma.setLog.deleteMany({ where: { id: setId } });
      await prisma.user.delete({ where: { id: lifterId } }).catch(() => {});
    }
  });

  it('creates a missing lifter profile from lifterProfiles, and never merges one over an existing profile', async () => {
    const bench = await prisma.exercise.findUniqueOrThrow({ where: { name: 'Bench Press' } });
    // The snapshot's version, a second back: the sets the push stores (at the server's clock) are newer.
    const stamp = Date.now() - 1000;
    const sessId = `sync-lprof-sess-${stamp}`;
    createdSessionIds.push(sessId);
    const newLifter = `sync-lprof-user-${stamp}`;
    const before = await prisma.user.findUniqueOrThrow({ where: { id: DEFAULT_USERS.USER_TWO_ID } });
    const set = (id: string, userId: string) => ({
      id,
      sessionId: sessId,
      exerciseId: bench.id,
      setNumber: 1,
      weightLb: 40,
      repsCompleted: 5,
      volumeLb: 200,
      timestamp: new Date(stamp).toISOString(),
      updatedAtMs: stamp,
      userId,
    });
    try {
      const res = await fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          deviceId: 'tonal-test-lprof',
          lifterProfiles: [
            { id: newLifter, name: `Partner ${stamp}`, updatedAtMs: stamp },
            // A stale snapshot of an existing profile, stamped newer: it must not overwrite or undelete.
            {
              id: DEFAULT_USERS.USER_TWO_ID,
              name: `Stale ${stamp}`,
              shareWorkouts: !before.shareWorkouts,
              updatedAtMs: stamp + 86_400_000,
            },
          ],
          sessions: [
            { id: sessId, userId: DEFAULT_USERS.USER_ONE_ID, startedAt: new Date(stamp).toISOString(), updatedAtMs: stamp },
          ],
          setLogs: [set(`sync-lprof-new-${stamp}`, newLifter), set(`sync-lprof-two-${stamp}`, DEFAULT_USERS.USER_TWO_ID)],
        }),
      });
      expect(res.status).toBe(200);
      const lifters = await prisma.setLog.findMany({ where: { sessionId: sessId }, select: { id: true, userId: true } });
      expect(new Map(lifters.map((l) => [l.id, l.userId]))).toEqual(
        new Map([
          [`sync-lprof-new-${stamp}`, newLifter],
          [`sync-lprof-two-${stamp}`, DEFAULT_USERS.USER_TWO_ID],
        ])
      );
      // The created profile keeps the snapshot's version (not the insert time), so it never wins
      // last-write-wins over a newer edit on the kiosk. A pull past that version still carries it,
      // because a pulled set names it.
      expect((await prisma.user.findUniqueOrThrow({ where: { id: newLifter } })).updatedAt.getTime()).toBe(stamp);
      // A pull from the set's own version: past the profile's, so only the set brings it.
      const setVersion = (
        await prisma.setLog.findUniqueOrThrow({ where: { id: `sync-lprof-new-${stamp}` } })
      ).updatedAt.getTime();
      expect(setVersion).toBeGreaterThan(stamp);
      const pull = await fetch(`${baseUrl}/api/sync/pull?since=${setVersion}`);
      const pulled = (await pull.json()) as { users: Array<{ id: string; updatedAtMs: number }> };
      expect(pulled.users.find((u) => u.id === newLifter)?.updatedAtMs).toBe(stamp);
      const after = await prisma.user.findUniqueOrThrow({ where: { id: DEFAULT_USERS.USER_TWO_ID } });
      expect({ name: after.name, shareWorkouts: after.shareWorkouts, deletedAt: after.deletedAt }).toEqual({
        name: before.name,
        shareWorkouts: before.shareWorkouts,
        deletedAt: before.deletedAt,
      });
    } finally {
      await prisma.setLog.deleteMany({ where: { sessionId: sessId } });
      await prisma.user.delete({ where: { id: newLifter } }).catch(() => {});
    }
  });

  it('caps a future-dated lifter profile snapshot at the server time', async () => {
    const stamp = Date.now();
    const lifterId = `sync-future-lifter-${stamp}`;
    try {
      const res = await fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          deviceId: 'tonal-test-future',
          // A kiosk whose clock runs a year ahead.
          lifterProfiles: [{ id: lifterId, name: `Future ${stamp}`, updatedAtMs: stamp + 365 * 86_400_000 }],
        }),
      });
      expect(res.status).toBe(200);
      const created = await prisma.user.findUniqueOrThrow({ where: { id: lifterId } });
      expect(created.updatedAt.getTime()).toBeLessThanOrEqual(Date.now());
      expect(created.updatedAt.getTime()).toBeGreaterThanOrEqual(stamp);

      // A real edit stamped now still wins last-write-wins over it.
      const edit = await fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          deviceId: 'tonal-test-future',
          users: [{ id: lifterId, name: `Renamed ${stamp}`, updatedAtMs: Date.now() + 1000 }],
        }),
      });
      expect(edit.status).toBe(200);
      expect((await prisma.user.findUniqueOrThrow({ where: { id: lifterId } })).name).toBe(`Renamed ${stamp}`);
    } finally {
      await prisma.user.delete({ where: { id: lifterId } }).catch(() => {});
    }
  });

  it("MCP strength history lists a set under its own lifter, not the session's owner", async () => {
    const bench = await prisma.exercise.findUniqueOrThrow({ where: { name: 'Bench Press' } });
    const stamp = Date.now();
    const sessId = `mcp-lifter-sess-${stamp}`;
    createdSessionIds.push(sessId);
    const set = (id: string, userId: string | null) => ({
      id,
      sessionId: sessId,
      exerciseId: bench.id,
      setNumber: 1,
      weightLb: 50,
      repsCompleted: 5,
      volumeLb: 250,
      timestamp: new Date(stamp).toISOString(),
      updatedAtMs: stamp,
      userId,
    });
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-mcp-lifter',
        sessions: [
          { id: sessId, userId: DEFAULT_USERS.USER_ONE_ID, startedAt: new Date(stamp).toISOString(), updatedAtMs: stamp },
        ],
        setLogs: [
          set(`mcp-partner-${stamp}`, DEFAULT_USERS.USER_TWO_ID),
          set(`mcp-owner-${stamp}`, DEFAULT_USERS.USER_ONE_ID),
          set(`mcp-old-${stamp}`, null),
        ],
      }),
    });
    expect(res.status).toBe(200);

    const historyIds = async (userId: string) =>
      (await getUserStrengthHistory({ userId, exerciseId: bench.id, limit: 50 })).recentLogs.map((l) => l.id);
    const partner = await historyIds(DEFAULT_USERS.USER_TWO_ID);
    const owner = await historyIds(DEFAULT_USERS.USER_ONE_ID);
    expect(partner).toContain(`mcp-partner-${stamp}`);
    expect(partner).not.toContain(`mcp-old-${stamp}`);
    expect(owner).not.toContain(`mcp-partner-${stamp}`);
    // A set with no recorded lifter belongs to the session's owner.
    expect(owner).toEqual(expect.arrayContaining([`mcp-owner-${stamp}`, `mcp-old-${stamp}`]));
  });

  it('persists MCP queued workouts while Tonal is offline and delivers via pull & /ws/sync', async () => {
    const seededTpl = await prisma.workoutTemplate.findFirst({ where: { deletedAt: null } });
    expect(seededTpl).not.toBeNull();

    // Queue while Tonal is offline
    const queued = await queueWorkoutForSession({
      userId: DEFAULT_USERS.USER_ONE_ID,
      templateId: seededTpl!.id,
    });
    expect(queued.templateId).toBe(seededTpl!.id);

    // Pull returns pendingQueuedWorkout
    const pullRes = await fetch(`${baseUrl}/api/sync/pull?since=0`);
    expect(pullRes.status).toBe(200);
    const pullJson = (await pullRes.json()) as { pendingQueuedWorkout: { templateId: string } | null };
    expect(pullJson.pendingQueuedWorkout?.templateId).toBe(seededTpl!.id);

    // Connecting on /ws/sync also receives workout_queued immediately
    const receivedOnWs = await new Promise<string>((resolve, reject) => {
      const ws = new WebSocket(`${wsUrl}/ws/sync`);
      const t = setTimeout(() => {
        ws.close();
        reject(new Error('Timed out waiting for workout_queued on /ws/sync'));
      }, 4000);
      ws.on('message', (raw) => {
        const str = raw.toString();
        if (str.includes('workout_queued')) {
          clearTimeout(t);
          ws.close();
          resolve(str);
        }
      });
      ws.on('error', (err) => {
        clearTimeout(t);
        reject(err);
      });
    });
    expect(receivedOnWs).toContain(seededTpl!.id);

    // Acknowledge with stale queuedAt must NOT clear a newly queued workout
    const ackStaleRes = await fetch(`${baseUrl}/api/sync/ack-queued-workout`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ queuedAt: '2020-01-01T00:00:00.000Z' }),
    });
    expect(ackStaleRes.status).toBe(200);

    const pullStillQueued = await fetch(`${baseUrl}/api/sync/pull?since=0`);
    const stillJson = (await pullStillQueued.json()) as {
      pendingQueuedWorkout: { templateId: string; queuedAt: string } | null;
    };
    expect(stillJson.pendingQueuedWorkout?.queuedAt).toBe(queued.queuedAt);

    // Matching queuedAt cleanly clears pending queue
    const ackRes = await fetch(`${baseUrl}/api/sync/ack-queued-workout`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ queuedAt: queued.queuedAt }),
    });
    expect(ackRes.status).toBe(200);

    const pullAfter = await fetch(`${baseUrl}/api/sync/pull?since=0`);
    const afterJson = (await pullAfter.json()) as { pendingQueuedWorkout: unknown };
    expect(afterJson.pendingQueuedWorkout).toBeNull();
  });

  it('clears a queued workout on /ws only when clear_queued_workout names it by queuedAt', async () => {
    const seededTpl = await prisma.workoutTemplate.findFirst({ where: { deletedAt: null } });
    expect(seededTpl).not.toBeNull();
    const queue = () =>
      queueWorkoutForSession({ userId: DEFAULT_USERS.USER_ONE_ID, templateId: seededTpl!.id });

    // A starts on the kiosk; B is queued before A's clear reaches the server.
    const a = await queue();
    let b = await queue();
    while (b.queuedAt === a.queuedAt) b = await queue();

    const ws = new WebSocket(`${wsUrl}/ws`);
    await new Promise<void>((resolve, reject) => {
      ws.once('open', () => resolve());
      ws.once('error', reject);
    });
    // The server handles /ws messages in order and answers ping at once, so the pong means the
    // clear before it was handed to the queue lock; the no-op clear after it waits for that lock.
    const send = async (msg: Record<string, unknown>) => {
      const pong = new Promise<void>((resolve) => {
        const onMessage = (raw: WebSocket.RawData) => {
          if (raw.toString().includes('"pong"')) {
            ws.off('message', onMessage);
            resolve();
          }
        };
        ws.on('message', onMessage);
      });
      ws.send(JSON.stringify(msg));
      ws.send(JSON.stringify({ type: 'ping' }));
      await pong;
      await clearPendingQueuedWorkout('1999-01-01T00:00:00.000Z');
    };
    const pendingQueuedAt = async () => {
      const res = await fetch(`${baseUrl}/api/sync/pull?since=0`);
      const json = (await res.json()) as { pendingQueuedWorkout: { queuedAt: string } | null };
      return json.pendingQueuedWorkout?.queuedAt ?? null;
    };

    try {
      // A's clear leaves B queued, in the database and in the session state.
      await send({ type: 'clear_queued_workout', queuedAt: a.queuedAt });
      expect(await pendingQueuedAt()).toBe(b.queuedAt);
      expect(sessionCoordinator.getState().queuedWorkout?.queuedAt).toBe(b.queuedAt);

      // B's own clear clears it.
      await send({ type: 'clear_queued_workout', queuedAt: b.queuedAt });
      expect(await pendingQueuedAt()).toBeNull();
      expect(sessionCoordinator.getState().queuedWorkout).toBeNull();

      // A clear with no queuedAt (a user's dismiss, an older client) clears whatever is queued.
      const c = await queue();
      expect(await pendingQueuedAt()).toBe(c.queuedAt);
      await send({ type: 'clear_queued_workout' });
      expect(await pendingQueuedAt()).toBeNull();
      expect(sessionCoordinator.getState().queuedWorkout).toBeNull();
    } finally {
      ws.close();
    }
  });

  it('gives two workouts queued in the same millisecond different queuedAt, so a clear for one keeps the other', async () => {
    const seededTpl = await prisma.workoutTemplate.findFirst({ where: { deletedAt: null } });
    expect(seededTpl).not.toBeNull();
    const queue = () =>
      queueWorkoutForSession({ userId: DEFAULT_USERS.USER_ONE_ID, templateId: seededTpl!.id });

    // Freeze only Date, at the real now so later queuedAt values stay near the real clock:
    // prisma, sockets and the queue lock still run on real timers.
    const frozenAt = Date.now();
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      vi.setSystemTime(frozenAt);
      const a = await queue();
      const b = await queue();
      expect(b.queuedAt).not.toBe(a.queuedAt);
      expect(Date.parse(b.queuedAt)).toBeGreaterThan(Date.parse(a.queuedAt));

      // A delayed clear for A must not take B with it.
      await clearPendingQueuedWorkout(a.queuedAt);
      expect(sessionCoordinator.getState().queuedWorkout?.queuedAt).toBe(b.queuedAt);
      const row = await prisma.appSetting.findUnique({ where: { key: 'pending_queued_workout' } });
      expect((JSON.parse(row!.value) as { queuedAt: string }).queuedAt).toBe(b.queuedAt);

      // A clear with no queuedAt (a user's dismiss, an older client) still clears whatever is queued.
      await clearPendingQueuedWorkout();
      expect(sessionCoordinator.getState().queuedWorkout).toBeNull();
      expect(await prisma.appSetting.findUnique({ where: { key: 'pending_queued_workout' } })).toBeNull();
    } finally {
      vi.useRealTimers();
    }
  });

  it('after a restart with the clock moved back, queues a later queuedAt than the pending one, so a clear for it keeps the new one', async () => {
    const seededTpl = await prisma.workoutTemplate.findFirst({ where: { deletedAt: null } });
    expect(seededTpl).not.toBeNull();
    const queue = () =>
      queueWorkoutForSession({ userId: DEFAULT_USERS.USER_ONE_ID, templateId: seededTpl!.id });

    // A was queued before a restart at T, later than anything this process has issued. After the
    // restart only the stored row is left: the in-memory queue is empty and the issue counter is
    // below T, as a fresh one is. The clock now reads T, or before it.
    const base = await queue();
    const realNow = Date.now();
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      for (const [hoursAhead, clockBackMs] of [
        [1, 0],
        [2, 5000],
      ]) {
        const t = realNow + hoursAhead * 60 * 60 * 1000;
        const a = { ...base, queuedAt: new Date(t).toISOString() };
        await prisma.appSetting.update({
          where: { key: 'pending_queued_workout' },
          data: { value: JSON.stringify(a) },
        });
        sessionCoordinator.clearQueuedWorkout();

        vi.setSystemTime(t - clockBackMs);
        const b = await queue();
        expect(Date.parse(b.queuedAt)).toBeGreaterThan(Date.parse(a.queuedAt));

        // A delayed clear for A must not take B with it.
        await clearPendingQueuedWorkout(a.queuedAt);
        expect(sessionCoordinator.getState().queuedWorkout?.queuedAt).toBe(b.queuedAt);
        const row = await prisma.appSetting.findUnique({ where: { key: 'pending_queued_workout' } });
        expect((JSON.parse(row!.value) as { queuedAt: string }).queuedAt).toBe(b.queuedAt);
      }
    } finally {
      vi.useRealTimers();
      await clearPendingQueuedWorkout();
    }
  });

  it('propagates soft-delete tombstones via /api/sync/pull and /api/sync/restore-bundle and creates rotating SQLite backups', async () => {
    const tplId = `tombstone-tpl-${Date.now()}`;
    createdTemplateIds.push(tplId);
    const beforeMs = Date.now() - 1000;

    await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-1',
        pushedAtMs: Date.now(),
        templates: [
          {
            id: tplId,
            userId: DEFAULT_USERS.USER_ONE_ID,
            name: 'Temporary Tombstone Test',
            blocksJson: '[]',
            scheduleDays: [1, 3],
            updatedAtMs: Date.now(),
          },
        ],
      }),
    });

    const delRes = await fetch(`${baseUrl}/api/templates/${tplId}`, { method: 'DELETE' });
    expect(delRes.status).toBe(200);

    // Active GET /api/templates hides tombstoned template
    const listRes = await fetch(`${baseUrl}/api/templates`);
    const list = (await listRes.json()) as Array<{ id: string }>;
    expect(list.some((t) => t.id === tplId)).toBe(false);

    // Delta /api/sync/pull?since=... includes deletedAtMs tombstone
    const pullRes = await fetch(`${baseUrl}/api/sync/pull?since=${beforeMs}`);
    const pull = (await pullRes.json()) as {
      templates: Array<{ id: string; deletedAtMs: number | null }>;
    };
    const tomb = pull.templates.find((t) => t.id === tplId);
    expect(tomb).toBeDefined();
    expect(tomb?.deletedAtMs).not.toBeNull();

    // Restore bundle also retains soft-deleted parent tombstones so foreign keys hold on restore
    const restoreRes = await fetch(`${baseUrl}/api/sync/restore-bundle`);
    expect(restoreRes.status).toBe(200);
    const restoreJson = (await restoreRes.json()) as {
      templates: Array<{ id: string; deletedAtMs: number | null }>;
    };
    const restoredTomb = restoreJson.templates.find((t) => t.id === tplId);
    expect(restoredTomb?.deletedAtMs).not.toBeNull();

    // CSWSH check: disallowed external WebSocket Origin is rejected with 403
    await expect(
      new Promise<void>((resolve, reject) => {
        const ws = new WebSocket(`${wsUrl}/ws`, { headers: { Origin: 'https://evil.example' } });
        ws.on('open', () => {
          ws.close();
          reject(new Error('Expected CSWSH upgrade to be rejected'));
        });
        ws.on('unexpected-response', (_req, res) => {
          expect(res.statusCode).toBe(403);
          resolve();
        });
        ws.on('error', () => {
          resolve();
        });
      })
    ).resolves.toBeUndefined();

    // Backup service snapshot check
    const snapPath = await createRotatingSqliteBackup(prisma, tempBackupDir);
    expect(fs.existsSync(snapPath)).toBe(true);
    expect(fs.statSync(snapPath).size).toBeGreaterThan(4096);
  });

  it('exposes syncProtocolVersion on /api/health, /api/sync/status, and /api/sync/pull', async () => {
    const healthRes = await fetch(`${baseUrl}/api/health`);
    expect(healthRes.status).toBe(200);
    const healthJson = (await healthRes.json()) as { syncProtocolVersion?: number };
    expect(healthJson.syncProtocolVersion).toBe(SYNC_PROTOCOL_VERSION);

    const statusRes = await fetch(`${baseUrl}/api/sync/status`);
    expect(statusRes.status).toBe(200);
    const statusJson = (await statusRes.json()) as { ok?: boolean; syncProtocolVersion?: number };
    expect(statusJson.ok).toBe(true);
    expect(statusJson.syncProtocolVersion).toBe(SYNC_PROTOCOL_VERSION);

    const pullRes = await fetch(`${baseUrl}/api/sync/pull?since=0`);
    expect(pullRes.status).toBe(200);
    const pullJson = (await pullRes.json()) as { syncProtocolVersion?: number };
    expect(pullJson.syncProtocolVersion).toBe(SYNC_PROTOCOL_VERSION);
  });
});
