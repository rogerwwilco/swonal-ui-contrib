import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { CLIENT_REFUSAL_MATCH_MS, createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { ROTATION_REFUSAL_MATCH_MS, rotationWeightHold } from '../src/server/services/rotationWeight';
import { sessionCoordinator } from '../src/server/services/sessionState';

// A remote set_weight must never change the resistance while the weight is engaged. The server's own check
// uses its last telemetry frame, which can still read the weight off just after a kiosk Weight On the daemon
// already ran, so every set_weight a /ws client sends goes to the daemon flagged require_disengaged: the
// daemon, which checks weight_enabled when the command runs, refuses it, and the refusal reaches the client.
describe('remote set_weight forwarded to the daemon', () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
  const toDaemon: Array<Record<string, unknown>> = [];
  // The motor's real state, which the server's cached frame doesn't show yet (a kiosk Weight On just ran).
  let motorEngaged = false;
  let srv: SwonalServerHandle;
  let client: WebSocket;
  const received: Array<Record<string, unknown>> = [];

  async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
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
      socket.on('message', (data) => {
        const msg = JSON.parse(data.toString()) as Record<string, unknown>;
        toDaemon.push(msg);
        // As the daemon: a flagged load is refused while the weight is engaged, and nothing changes.
        if (msg.type === 'set_weight' && msg.require_disengaged === true && motorEngaged) {
          socket.send(
            JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' })
          );
        }
      });
    });
    const daemonPort = (daemon.address() as AddressInfo).port;
    srv = await createSwonalServer({
      port: 0,
      daemonWsUrl: `ws://127.0.0.1:${daemonPort}`,
      daemonHttpUrl: 'http://127.0.0.1:9',
    });
    await until('the daemon link', () => daemonSocket !== null);
    client = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    client.on('message', (data) => received.push(JSON.parse(data.toString()) as Record<string, unknown>));
    await new Promise<void>((resolve) => client.on('open', () => resolve()));
    // The server's last frame reads the weight off.
    daemonSocket!.send(JSON.stringify({ type: 'telemetry', weight_enabled: false, target_weight_lb: 40 }));
    await until('the weight-off frame relayed', () =>
      received.some((m) => m.type === 'telemetry' && m.weight_enabled === false && m.snapshot !== true)
    );
  });

  afterAll(async () => {
    client?.close();
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  beforeEach(() => {
    toDaemon.length = 0;
    received.length = 0;
    motorEngaged = false;
  });

  it("flags a client's unflagged set_weight require_disengaged", async () => {
    client.send(JSON.stringify({ type: 'set_weight', weight_lb: 60, profile: 'standard' }));
    await until('the forward', () => toDaemon.some((m) => m.type === 'set_weight'));
    expect(toDaemon.find((m) => m.type === 'set_weight')).toMatchObject({ weight_lb: 60, require_disengaged: true });
  });

  it('flags one whose require_disengaged is anything but true', async () => {
    client.send(JSON.stringify({ type: 'set_weight', weight_lb: 55, require_disengaged: false }));
    await until('the forward', () => toDaemon.some((m) => m.type === 'set_weight'));
    expect(toDaemon.find((m) => m.type === 'set_weight')).toMatchObject({ weight_lb: 55, require_disengaged: true });
  });

  it('relays the daemon refusing it while engaged, though the cached frame still reads the weight off', async () => {
    motorEngaged = true;
    client.send(JSON.stringify({ type: 'set_weight', weight_lb: 70 }));
    await until('the refusal', () => received.some((m) => m.type === 'error'));
    const err = received.find((m) => m.type === 'error')!;
    expect(err).toMatchObject({ code: 'ENGAGED', command: 'set_weight' });
    // Relayed as it came.
    expect(err.origin).toBeUndefined();
  });

  it("refuses any one at once with LINK_LOST while the daemon's frames report the board link down", async () => {
    daemonSocket!.send(JSON.stringify({ type: 'telemetry', weight_enabled: false, link_lost: true, target_weight_lb: 40 }));
    await until('the link-lost frame relayed', () => received.some((m) => m.type === 'telemetry' && m.link_lost === true));
    try {
      client.send(JSON.stringify({ type: 'set_weight', weight_lb: 62 }));
      await until('the refusal', () => received.some((m) => m.type === 'error'));
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'LINK_LOST', command: 'set_weight' });
      expect(received.find((m) => m.type === 'error')!.origin).toBeUndefined();
      // A flagged one too (a daemon older than the flag would queue it behind the reconnect), and a
      // flagged set_accessory: refused to the sender only, nothing forwarded.
      received.length = 0;
      client.send(JSON.stringify({ type: 'set_weight', weight_lb: 64, require_disengaged: true }));
      await until('the flagged refusal', () => received.some((m) => m.type === 'error'));
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'LINK_LOST', command: 'set_weight' });
      expect(received.find((m) => m.type === 'error')!.origin).toBeUndefined();
      received.length = 0;
      client.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true }));
      await until('the flagged attachment refusal', () => received.some((m) => m.type === 'error'));
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'LINK_LOST', command: 'set_accessory' });
      expect(received.find((m) => m.type === 'error')!.origin).toBeUndefined();
      await new Promise((r) => setTimeout(r, 100));
      expect(toDaemon.filter((m) => m.type === 'set_weight' || m.type === 'set_accessory')).toHaveLength(0);
    } finally {
      daemonSocket!.send(JSON.stringify({ type: 'telemetry', weight_enabled: false, link_lost: false, target_weight_lb: 40 }));
      await until('the link-back frame relayed', () =>
        received.some((m) => m.type === 'telemetry' && m.link_lost === false)
      );
    }
  });

  /** Another /ws client of the server, with what it receives. */
  async function openClient() {
    const ws = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    const got: Array<Record<string, unknown>> = [];
    ws.on('message', (data) => got.push(JSON.parse(data.toString()) as Record<string, unknown>));
    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    return { ws, got };
  }

  it("relays the refusal as it came to its sender only, and marked as another client's to the others", async () => {
    const other = await openClient();
    try {
      motorEngaged = true;
      client.send(JSON.stringify({ type: 'set_weight', weight_lb: 75, require_disengaged: true }));
      await until('the refusal', () => received.some((m) => m.type === 'error'));
      await until("the other client's copy", () => other.got.some((m) => m.type === 'error'));
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'ENGAGED', command: 'set_weight' });
      expect(received.find((m) => m.type === 'error')!.origin).toBeUndefined();
      expect(other.got.find((m) => m.type === 'error')).toMatchObject({
        code: 'ENGAGED',
        command: 'set_weight',
        origin: 'other-client',
      });
    } finally {
      other.ws.close();
    }
  });

  it('attributes a refusal to the client whose set_weight went out last', async () => {
    const other = await openClient();
    try {
      motorEngaged = true;
      // The first client's set_weight is answered first; the other's goes out after that answer.
      client.send(JSON.stringify({ type: 'set_weight', weight_lb: 75 }));
      await until('the first refusal', () => received.some((m) => m.type === 'error'));
      await until("the other client's copy", () => other.got.some((m) => m.type === 'error'));
      received.length = 0;
      other.got.length = 0;
      other.ws.send(JSON.stringify({ type: 'set_weight', weight_lb: 80 }));
      await until('the second refusal', () => other.got.some((m) => m.type === 'error'));
      await until("the first client's copy", () => received.some((m) => m.type === 'error'));
      expect(other.got.find((m) => m.type === 'error')!.origin).toBeUndefined();
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'ENGAGED', origin: 'other-client' });
    } finally {
      other.ws.close();
    }
  });

  it('attributes only the first refusal after a set_weight: a second goes as it came to every client with a recent one', async () => {
    // K (as the kiosk) and W (a web client) each send a set_weight; the daemon refuses both only once both have
    // gone out. The first refusal is attributed to W, whose set_weight went out last; the second is attributed
    // to no one, so it goes as it came to every client whose set_weight was forwarded within
    // CLIENT_REFUSAL_MATCH_MS. Both just sent one, so it reaches K unmarked: a kiosk whose own load was refused
    // still hears a refusal it takes as its own.
    const web = await openClient();
    const refuseBoth = (data: WebSocket.RawData) => {
      const msg = JSON.parse(data.toString()) as Record<string, unknown>;
      if (msg.type !== 'set_weight' || toDaemon.filter((m) => m.type === 'set_weight').length < 2) return;
      for (let i = 0; i < 2; i++) {
        daemonSocket!.send(
          JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' })
        );
      }
    };
    daemonSocket!.on('message', refuseBoth);
    try {
      client.send(JSON.stringify({ type: 'set_weight', weight_lb: 70, require_disengaged: true }));
      await until("K's set_weight forwarded", () => toDaemon.some((m) => m.type === 'set_weight' && m.weight_lb === 70));
      web.ws.send(JSON.stringify({ type: 'set_weight', weight_lb: 90, require_disengaged: true }));
      await until('both refusals at K', () => received.filter((m) => m.type === 'error').length === 2);
      await until('both refusals at W', () => web.got.filter((m) => m.type === 'error').length === 2);
      const atK = received.filter((m) => m.type === 'error');
      const atW = web.got.filter((m) => m.type === 'error');
      expect(atK[0]).toMatchObject({ code: 'ENGAGED', command: 'set_weight', origin: 'other-client' });
      expect(atW[0].origin).toBeUndefined();
      expect(atK[1]).toMatchObject({ code: 'ENGAGED', command: 'set_weight' });
      expect(atK[1].origin).toBeUndefined();
      expect(atW[1].origin).toBeUndefined();
    } finally {
      daemonSocket!.off('message', refuseBoth);
      web.ws.close();
    }
  });

  it('marks an unattributed refusal for a client whose own set_weight went out over 10 s ago', async () => {
    // K's (a kiosk's) set_weight went in long ago. P1 and P2 each send one; the daemon refuses both. The second
    // refusal is attributed to no one: it may be P1's, so P1 gets it as it came, but not K's, so K gets it marked
    // (an idle kiosk taking it as its own would owe its old weight and put it back over P1's newer pick).
    const p1 = await openClient();
    const p2 = await openClient();
    // Attribution reads the monotonic clock, so that is the one moved.
    const realPerf = performance.now.bind(performance);
    let offsetMs = 0;
    const clock = vi.spyOn(performance, 'now').mockImplementation(() => realPerf() + offsetMs);
    const refuseBoth = (data: WebSocket.RawData) => {
      const msg = JSON.parse(data.toString()) as Record<string, unknown>;
      if (msg.type !== 'set_weight' || msg.weight_lb !== 65) return;
      for (let i = 0; i < 2; i++) {
        daemonSocket!.send(
          JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' })
        );
      }
    };
    try {
      client.send(JSON.stringify({ type: 'set_weight', weight_lb: 50, require_disengaged: true }));
      await until("K's set_weight forwarded", () => toDaemon.some((m) => m.type === 'set_weight' && m.weight_lb === 50));
      offsetMs = CLIENT_REFUSAL_MATCH_MS + 1000;
      daemonSocket!.on('message', refuseBoth);
      p1.ws.send(JSON.stringify({ type: 'set_weight', weight_lb: 60 }));
      await until("P1's set_weight forwarded", () => toDaemon.some((m) => m.type === 'set_weight' && m.weight_lb === 60));
      p2.ws.send(JSON.stringify({ type: 'set_weight', weight_lb: 65 }));
      for (const [who, got] of [
        ['K', received],
        ['P1', p1.got],
        ['P2', p2.got],
      ] as const) {
        await until(`both refusals at ${who}`, () => got.filter((m) => m.type === 'error').length === 2);
      }
      const second = (got: Array<Record<string, unknown>>) => got.filter((m) => m.type === 'error')[1];
      expect(second(received)).toMatchObject({ code: 'ENGAGED', command: 'set_weight', origin: 'other-client' });
      expect(second(p1.got).origin).toBeUndefined();
      expect(second(p2.got).origin).toBeUndefined();
    } finally {
      daemonSocket!.off('message', refuseBoth);
      clock.mockRestore();
      p1.ws.close();
      p2.ws.close();
    }
  });

  it("relays a refusal that comes over 5 s after a client's set_weight as it came to that client", async () => {
    // The daemon answers K's (a kiosk's) set_weight late: it waited on its command lock through a board-link
    // reconnect, then refused it with LINK_LOST. That is past the first refusal's 5 s window, but within the
    // kiosk's own 10 s, so K still gets it unmarked (and owes its load); an idle client gets it marked.
    const idle = await openClient();
    // Attribution reads the monotonic clock, so that is the one moved.
    const realPerf = performance.now.bind(performance);
    let offsetMs = 0;
    const clock = vi.spyOn(performance, 'now').mockImplementation(() => realPerf() + offsetMs);
    try {
      client.send(JSON.stringify({ type: 'set_weight', weight_lb: 55, require_disengaged: true }));
      await until("K's set_weight forwarded", () => toDaemon.some((m) => m.type === 'set_weight' && m.weight_lb === 55));
      offsetMs = ROTATION_REFUSAL_MATCH_MS + 1000;
      expect(ROTATION_REFUSAL_MATCH_MS + 1000).toBeLessThan(CLIENT_REFUSAL_MATCH_MS);
      daemonSocket!.send(
        JSON.stringify({ type: 'error', code: 'LINK_LOST', command: 'set_weight', message: 'Refused: link lost' })
      );
      await until('the refusal at K', () => received.some((m) => m.type === 'error'));
      await until('the refusal at the idle client', () => idle.got.some((m) => m.type === 'error'));
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'LINK_LOST', command: 'set_weight' });
      expect(received.find((m) => m.type === 'error')!.origin).toBeUndefined();
      expect(idle.got.find((m) => m.type === 'error')).toMatchObject({ code: 'LINK_LOST', origin: 'other-client' });
    } finally {
      clock.mockRestore();
      idle.ws.close();
    }
  });

  for (const [step, stepMs] of [
    ['back', -60_000],
    ['forward', 60_000],
  ] as const) {
    it(`relays a client's refusal to it as it came when the wall clock steps ${step} before the refusal`, async () => {
      // An NTP sync or a manual clock set moves Date.now between the forward and the daemon's refusal. The refusal
      // is still K's (a kiosk's) own: it must not reach K marked, or K drops it and never owes its refused load.
      const idle = await openClient();
      const realNow = Date.now.bind(Date);
      let offsetMs = 0;
      const clock = vi.spyOn(Date, 'now').mockImplementation(() => realNow() + offsetMs);
      try {
        client.send(JSON.stringify({ type: 'set_weight', weight_lb: 55, require_disengaged: true }));
        await until("K's set_weight forwarded", () => toDaemon.some((m) => m.type === 'set_weight' && m.weight_lb === 55));
        offsetMs = stepMs;
        daemonSocket!.send(
          JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' })
        );
        await until('the refusal at K', () => received.some((m) => m.type === 'error'));
        await until('the refusal at the idle client', () => idle.got.some((m) => m.type === 'error'));
        expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'ENGAGED', command: 'set_weight' });
        expect(received.find((m) => m.type === 'error')!.origin).toBeUndefined();
        expect(idle.got.find((m) => m.type === 'error')).toMatchObject({ code: 'ENGAGED', origin: 'other-client' });
      } finally {
        clock.mockRestore();
        idle.ws.close();
      }
    });
  }

  it("marks a refusal of a client that has since disconnected as another client's to everyone left", async () => {
    const gone = await openClient();
    // The daemon answers only once the sender has gone. The listener stays until the set_weight itself arrives:
    // the server's JSON heartbeat ping can reach the daemon first, and a one-shot listener would be used up by it.
    const held: { refuse?: () => void } = {};
    let onMsg: ((data: WebSocket.RawData) => void) | undefined;
    const forwarded = new Promise<void>((resolve) => {
      onMsg = (data) => {
        const msg = JSON.parse(data.toString()) as Record<string, unknown>;
        if (msg.type !== 'set_weight') return;
        daemonSocket!.off('message', onMsg!);
        held.refuse = () =>
          daemonSocket!.send(
            JSON.stringify({ type: 'error', code: 'LINK_LOST', command: 'set_weight', message: 'Refused: link lost' })
          );
        resolve();
      };
      daemonSocket!.on('message', onMsg);
    });
    try {
      // A heartbeat that reaches the daemon ahead of the set_weight, as the server's 2 s ping can.
      daemonSocket!.emit('message', Buffer.from(JSON.stringify({ type: 'ping' })), false);
      gone.ws.send(JSON.stringify({ type: 'set_weight', weight_lb: 65 }));
      await forwarded;
      await new Promise<void>((resolve) => {
        gone.ws.on('close', () => resolve());
        gone.ws.close();
      });
      // The server has handled the close: only this suite's own client is left.
      await until('the server dropped the closed client', () => srv.browserClientCount() === 1);
      held.refuse!();
      await until('the refusal', () => received.some((m) => m.type === 'error'));
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'LINK_LOST', origin: 'other-client' });
    } finally {
      daemonSocket!.off('message', onMsg!);
    }
  });

  it("a client's set_weight drops a held rotation weight; its refusal goes to that client and the rotation weight is not resent", async () => {
    const other = await openClient();
    try {
      motorEngaged = true;
      // The server's rotation weight went out (as POST /sets does) and the daemon refused it: it is held.
      const state = sessionCoordinator.getState();
      rotationWeightHold.beginRotation();
      rotationWeightHold.sentRotation(
        { type: 'set_weight', weight_lb: 100, profile: 'standard', require_disengaged: true },
        Date.now(),
        { userId: state.activeUserId, sessionId: state.activeSessionId, partnerUserIds: state.partnerUserIds }
      );
      daemonSocket!.send(
        JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' })
      );
      await until("the rotation weight's refusal", () => received.some((m) => m.type === 'error'));
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'ENGAGED', origin: 'server' });
      expect(rotationWeightHold.isHolding()).toBe(true);
      await until("the other client's copy", () => other.got.some((m) => m.type === 'error'));
      received.length = 0;
      other.got.length = 0;

      // A client picks a weight: it is the newer choice, so the held one is dropped. The daemon refuses it too.
      client.send(JSON.stringify({ type: 'set_weight', weight_lb: 60 }));
      await until("the client's refusal", () => received.some((m) => m.type === 'error'));
      await until("the other client's copy", () => other.got.some((m) => m.type === 'error'));
      expect(rotationWeightHold.isHolding()).toBe(false);
      // Its refusal is that client's own, so it can show (and a kiosk owe) it; the others don't take it as theirs.
      expect(received.find((m) => m.type === 'error')).toMatchObject({ code: 'ENGAGED', command: 'set_weight' });
      expect(received.find((m) => m.type === 'error')!.origin).toBeUndefined();
      expect(other.got.find((m) => m.type === 'error')).toMatchObject({ code: 'ENGAGED', origin: 'other-client' });

      // The weight goes off with the target unchanged: the rotation weight the client overrode is not resent.
      motorEngaged = false;
      daemonSocket!.send(JSON.stringify({ type: 'telemetry', weight_enabled: false, link_lost: false, target_weight_lb: 40 }));
      await until('the weight-off frame relayed', () =>
        received.some((m) => m.type === 'telemetry' && m.weight_enabled === false && m.snapshot !== true)
      );
      expect(toDaemon.filter((m) => m.type === 'set_weight').map((m) => m.weight_lb)).toEqual([60]);
    } finally {
      // Leave no rotation weight held or claimable for the other tests.
      rotationWeightHold.unsentRotation();
      other.ws.close();
    }
  });
});
