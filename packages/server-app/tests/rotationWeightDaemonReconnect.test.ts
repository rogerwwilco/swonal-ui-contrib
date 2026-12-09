import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { rotationWeightHold } from '../src/server/services/rotationWeight';
import { sessionCoordinator } from '../src/server/services/sessionState';

// A Work-In rotation weight the daemon refused is held for that daemon link: once the socket closes, the daemon
// that comes back (maybe restarted, maybe set to another weight meanwhile) never gets it.
describe('a held rotation weight across a daemon reconnect', () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
  let connections = 0;
  const toDaemon: Array<Record<string, unknown>> = [];
  let srv: SwonalServerHandle;

  async function until(what: string, condition: () => boolean, timeoutMs = 8000) {
    const deadline = Date.now() + timeoutMs;
    while (!condition()) {
      if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  }

  beforeAll(async () => {
    daemon = new WebSocketServer({ port: 0, host: '127.0.0.1' });
    await new Promise<void>((resolve) => daemon.on('listening', () => resolve()));
    daemon.on('connection', (socket) => {
      daemonSocket = socket;
      connections += 1;
      socket.on('message', (data) => toDaemon.push(JSON.parse(data.toString()) as Record<string, unknown>));
    });
    srv = await createSwonalServer({
      port: 0,
      daemonWsUrl: `ws://127.0.0.1:${(daemon.address() as AddressInfo).port}`,
      daemonHttpUrl: 'http://127.0.0.1:9',
    });
    await until('the daemon link', () => connections === 1);
  });

  afterAll(async () => {
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  it('is dropped when the daemon socket closes, and never sent on the next link', async () => {
    const state = sessionCoordinator.getState();
    const scope = { userId: state.activeUserId, sessionId: state.activeSessionId, partnerUserIds: state.partnerModeEnabled ? state.partnerUserIds : null };
    const rotation = { type: 'set_weight', weight_lb: 70, profile: 'standard', modifier_pct: 0, require_disengaged: true };
    rotationWeightHold.sentRotation(rotation, Date.now(), scope);
    daemonSocket!.send(JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused' }));
    await until('the refusal held', () => rotationWeightHold.isHolding());

    daemonSocket!.terminate();
    await until('the daemon link back', () => connections === 2, 10_000);
    expect(rotationWeightHold.isHolding()).toBe(false);
    toDaemon.length = 0;
    daemonSocket!.send(JSON.stringify({ type: 'telemetry', weight_enabled: false, link_lost: false }));
    await new Promise((r) => setTimeout(r, 300));
    expect(toDaemon.filter((m) => m.type === 'set_weight')).toEqual([]);
    expect(rotationWeightHold.isHolding()).toBe(false);
  }, 15_000);
});
