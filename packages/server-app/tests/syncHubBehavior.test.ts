import { afterEach, describe, expect, it } from 'vitest';
import WebSocket from 'ws';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { DEFAULT_USERS, seedDatabase } from '../prisma/seed';

describe('Docker Sync Hub startup seeding and Tonal sync status', () => {
  let srv: SwonalServerHandle | null = null;
  const origMode = process.env.SWONAL_SERVER_MODE;

  afterEach(async () => {
    if (srv) {
      await srv.close();
      srv = null;
    }
    if (origMode === undefined) delete process.env.SWONAL_SERVER_MODE;
    else process.env.SWONAL_SERVER_MODE = origMode;
  });

  it('sync-hub mode does not seed demo Alex/Taylor profiles on an empty DB and broadcasts tonal_sync_status', async () => {
    // Wipe users/templates/sessions/PRs to simulate a fresh Docker SQLite database
    await prisma.setLog.deleteMany();
    await prisma.workoutSession.deleteMany();
    await prisma.personalRecord.deleteMany();
    await prisma.workoutTemplate.deleteMany();
    await prisma.musicIntegration.deleteMany();
    await prisma.friend.deleteMany();
    await prisma.user.deleteMany();

    process.env.SWONAL_SERVER_MODE = 'sync-hub';
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });

    const stateBefore = (await (await fetch(`http://127.0.0.1:${srv.port}/api/state`)).json()) as {
      serverMode: string;
      tonalSyncConnected: boolean;
      users: unknown[];
      exercises: unknown[];
    };
    expect(stateBefore.serverMode).toBe('sync-hub');
    expect(stateBefore.users).toHaveLength(0);
    expect(stateBefore.exercises.length).toBeGreaterThanOrEqual(100);
    expect(stateBefore.tonalSyncConnected).toBe(false);

    // Connect a browser WS client and collect tonal_sync_status updates
    const statuses: boolean[] = [];
    const browserWs = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    await new Promise<void>((resolve, reject) => {
      browserWs.once('open', () => resolve());
      browserWs.once('error', reject);
    });
    browserWs.on('message', (raw) => {
      try {
        const msg = JSON.parse(raw.toString()) as { type?: string; connected?: boolean };
        if (msg.type === 'tonal_sync_status' && typeof msg.connected === 'boolean') {
          statuses.push(msg.connected);
        }
      } catch {
        // ignore
      }
    });

    // Connect a Tonal tablet over /ws/sync
    const syncWs = new WebSocket(`ws://127.0.0.1:${srv.port}/ws/sync`);
    await new Promise<void>((resolve, reject) => {
      syncWs.once('open', () => resolve());
      syncWs.once('error', reject);
    });
    await new Promise((r) => setTimeout(r, 80));

    const stateConnected = (await (await fetch(`http://127.0.0.1:${srv.port}/api/state`)).json()) as {
      tonalSyncConnected: boolean;
    };
    expect(stateConnected.tonalSyncConnected).toBe(true);
    expect(statuses).toContain(true);

    // Disconnect the Tonal tablet and verify status flips back to false
    syncWs.close();
    await new Promise((r) => setTimeout(r, 80));

    const stateDisconnected = (await (await fetch(`http://127.0.0.1:${srv.port}/api/state`)).json()) as {
      tonalSyncConnected: boolean;
    };
    expect(stateDisconnected.tonalSyncConnected).toBe(false);
    expect(statuses[statuses.length - 1]).toBe(false);

    browserWs.close();
  });

  it('seedDatabase stamps demo Alex and Taylor profiles at epoch 0 so real Tonal edits win LWW', async () => {
    await prisma.setLog.deleteMany();
    await prisma.workoutSession.deleteMany();
    await prisma.personalRecord.deleteMany();
    await prisma.workoutTemplate.deleteMany();
    await prisma.musicIntegration.deleteMany();
    await prisma.friend.deleteMany();
    await prisma.user.deleteMany();

    await seedDatabase(prisma);
    const alex = await prisma.user.findUniqueOrThrow({ where: { id: DEFAULT_USERS.ALEX_ID } });
    const taylor = await prisma.user.findUniqueOrThrow({ where: { id: DEFAULT_USERS.TAYLOR_ID } });
    expect(alex.updatedAt.getTime()).toBe(0);
    expect(taylor.updatedAt.getTime()).toBe(0);
  });
});
