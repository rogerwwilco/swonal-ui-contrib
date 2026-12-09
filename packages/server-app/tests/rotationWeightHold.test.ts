import { describe, expect, it } from 'vitest';
import {
  RotationScope,
  ROTATION_BASELINE_SETTLE_MS,
  ROTATION_REFUSAL_MATCH_MS,
  RotationWeightHold,
  rotationResendBackoffMs,
} from '../src/server/services/rotationWeight';

// The server's own Work-In rotation weight: a daemon refusal of it holds it, and the first daemon frame reading
// the weight off (link up) resends it, unless something newer came since.
describe('RotationWeightHold', () => {
  const rotation = { type: 'set_weight', weight_lb: 70, profile: 'standard', modifier_pct: 0, require_disengaged: true };
  const engaged = { type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' };
  const on = { weight_enabled: true, link_lost: false, target_weight_lb: 55 };
  const off = { weight_enabled: false, link_lost: false, target_weight_lb: 55 };
  /** The lifter and session the rotation was for, as the server captured it when it rotated. */
  const B: RotationScope = { userId: 'b', sessionId: 's1', partnerUserIds: ['a', 'b'] };

  function setup() {
    const scope: RotationScope = { ...B };
    const hold = new RotationWeightHold(() => ({ ...scope }));
    const sent: Array<Record<string, unknown>> = [];
    const send = (msg: Record<string, unknown>) => {
      sent.push(msg);
      return true;
    };
    return { scope, hold, sent, send };
  }

  it('drops a refused weight after the pair ends and restarts with the same lifters', () => {
    const { hold, scope, sent, send } = setup();
    hold.sentRotation(rotation, 0, B);
    expect(hold.onDaemonError(engaged, 10)).toBe(true);
    scope.partnerUserIds = ['a', 'b'];
    hold.onDaemonTelemetry(off, 20, send);
    expect(sent).toEqual([]);
    expect(hold.isHolding()).toBe(false);
  });

  it('holds a refused rotation weight and resends it on the first live weight-off frame', () => {
    const { hold, sent, send } = setup();
    hold.onDaemonTelemetry(on, 900, send);
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError(engaged, 1_050)).toBe(true);
    hold.onDaemonTelemetry(on, 1_100, send);
    hold.onDaemonTelemetry({ ...off, link_lost: true }, 1_150, send);
    expect(sent).toEqual([]);
    hold.onDaemonTelemetry(off, 1_200, send);
    expect(sent).toEqual([rotation]);
    // Once.
    hold.onDaemonTelemetry(off, 1_250, send);
    expect(sent).toHaveLength(1);
    expect(hold.isHolding()).toBe(false);
  });

  it('holds it again when the resend is refused too (LINK_LOST as well as ENGAGED)', () => {
    const { hold, sent, send } = setup();
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError({ ...engaged, code: 'LINK_LOST' }, 1_050)).toBe(true);
    hold.onDaemonTelemetry(off, 1_200, send);
    expect(hold.onDaemonError(engaged, 1_250)).toBe(true);
    // A refused resend waits out its backoff (1 s) before it goes again.
    hold.onDaemonTelemetry(off, 1_300, send);
    expect(sent).toEqual([rotation]);
    hold.onDaemonTelemetry(off, 1_250 + rotationResendBackoffMs(1), send);
    expect(sent).toEqual([rotation, rotation]);
  });

  it('backs off resending a weight the daemon keeps refusing: 1 s, doubling, up to 30 s', () => {
    // A daemon whose failed disengage left it reading the weight engaged refuses every flagged load at once,
    // while its frames read the weight off.
    const { hold, sent, send } = setup();
    const sendTimes: number[] = [];
    hold.onDaemonTelemetry(off, 0, send);
    hold.sentRotation(rotation, 0, B);
    expect(hold.onDaemonError(engaged, 5)).toBe(true);
    for (let t = 38; t <= 120_000; t += 33) {
      const before = sent.length;
      hold.onDaemonTelemetry(off, t, send);
      if (sent.length > before) {
        sendTimes.push(t);
        expect(hold.onDaemonError(engaged, t + 2)).toBe(true);
      }
    }
    // The first resend is at once; then the waits double and stop growing at 30 s.
    expect(sendTimes[0]).toBe(38);
    const gaps = sendTimes.slice(1).map((t, i) => t - sendTimes[i]);
    const waits = [1_000, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000];
    expect(gaps.length).toBeGreaterThanOrEqual(waits.length);
    waits.forEach((w, i) => {
      expect(gaps[i]).toBeGreaterThanOrEqual(w);
      expect(gaps[i]).toBeLessThan(w + 40);
    });
  });

  it('still drops a held weight during its backoff for a new target or another lifter, and starts over for a new rotation', () => {
    const refusedTwice = () => {
      const s = setup();
      s.hold.onDaemonTelemetry(off, 0, s.send);
      s.hold.sentRotation(rotation, 0, B);
      s.hold.onDaemonError(engaged, 5);
      s.hold.onDaemonTelemetry(off, 38, s.send);
      expect(s.hold.onDaemonError(engaged, 40)).toBe(true);
      return s;
    };
    const target = refusedTwice();
    // Past the settle window, so this frame is compared with the one before the refusal (55), not taken as it.
    target.hold.onDaemonTelemetry({ ...off, target_weight_lb: 60 }, 400, target.send);
    expect(target.hold.isHolding()).toBe(false);
    const lifter = refusedTwice();
    lifter.scope.userId = 'a';
    lifter.hold.onDaemonTelemetry(off, 400, lifter.send);
    expect(lifter.hold.isHolding()).toBe(false);
    // A client's set_weight drops it; a later rotation's refusal resends at once again.
    const fresh = refusedTwice();
    fresh.hold.otherSetWeightSent();
    fresh.hold.beginRotation();
    fresh.hold.sentRotation(rotation, 100, B);
    expect(fresh.hold.onDaemonError(engaged, 105)).toBe(true);
    fresh.hold.onDaemonTelemetry(off, 138, fresh.send);
    expect(fresh.sent).toEqual([rotation, rotation]);
  });

  it("ignores other errors, a refusal that isn't the rotation's last send, and a late one", () => {
    const { hold } = setup();
    expect(hold.onDaemonError(engaged, 1_000)).toBe(false);
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError({ ...engaged, command: 'set_accessory' }, 1_050)).toBe(false);
    expect(hold.onDaemonError({ type: 'error', message: 'Invalid weight_lb' }, 1_050)).toBe(false);
    expect(hold.onDaemonError(engaged, 1_000 + ROTATION_REFUSAL_MATCH_MS + 1)).toBe(false);
    hold.sentRotation(rotation, 2_000, B);
    hold.otherSetWeightSent();
    expect(hold.onDaemonError(engaged, 2_050)).toBe(false);
    expect(hold.isHolding()).toBe(false);
  });

  it('drops a held weight for a newer set_weight, a newer rotation, another lifter or session, or a new target', () => {
    const cases: Array<(c: ReturnType<typeof setup>) => void> = [
      (c) => c.hold.otherSetWeightSent(),
      (c) => {
        c.scope.userId = 'c';
      },
      (c) => {
        c.scope.sessionId = 's2';
      },
      // Someone set a weight the server can't see (the kiosk's own link, the daemon's HTTP API) after the
      // rotation was refused under 55: a frame past the settle window shows it.
      (c) => {
        c.hold.onDaemonTelemetry(on, 1_100, c.send);
        c.hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 1_050 + ROTATION_BASELINE_SETTLE_MS + 1, c.send);
      },
    ];
    for (const change of cases) {
      const c = setup();
      c.hold.onDaemonTelemetry(on, 900, c.send);
      c.hold.sentRotation(rotation, 1_000, B);
      expect(c.hold.onDaemonError(engaged, 1_050)).toBe(true);
      change(c);
      c.hold.onDaemonTelemetry({ ...off, target_weight_lb: 60 }, 1_400, c.send);
      c.hold.onDaemonTelemetry(off, 1_450, c.send);
      expect(c.sent).toEqual([]);
    }
    const c = setup();
    c.hold.sentRotation(rotation, 1_000, B);
    c.hold.onDaemonError(engaged, 1_050);
    const newer = { ...rotation, weight_lb: 90 };
    c.hold.sentRotation(newer, 1_100, B);
    c.hold.onDaemonTelemetry(off, 1_200, c.send);
    expect(c.sent).toEqual([]);
  });

  it('keeps a held weight when the first frames after the refusal show a weight set before the rotation', () => {
    // Lifter A's +/- reached the daemon (applied under load, unflagged) just before the rotation weight, which it
    // refused; no frame had shown A's 60 yet, so the last one read 55.
    const { hold, sent, send } = setup();
    hold.onDaemonTelemetry(on, 900, send);
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError(engaged, 1_010)).toBe(true);
    // The first frames after the refusal, both within the settle window, already show the +/- made before it.
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 1_020, send);
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 1_050, send);
    expect(hold.isHolding()).toBe(true);
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 1_500, send);
    expect(hold.isHolding()).toBe(true);
    hold.onDaemonTelemetry({ ...off, target_weight_lb: 60 }, 1_600, send);
    expect(sent).toEqual([rotation]);
  });

  it('resends over a pick made after the refusal but before its first frame (known limit: same frames as a pick before the rotation)', () => {
    // The lifter's +/- went straight to the daemon over the kiosk's own socket right after the refusal, before the
    // daemon's next frame. This frame sequence is the same as in 'keeps a held weight when the first frames after
    // the refusal show a weight set before the rotation', which is the point: telemetry can't tell the two apart,
    // so the rotation weight goes out over the pick. It is still flagged require_disengaged, so only while off.
    const { hold, sent, send } = setup();
    hold.onDaemonTelemetry(on, 900, send);
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError(engaged, 1_010)).toBe(true);
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 1_040, send);
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 1_300, send);
    expect(hold.isHolding()).toBe(true);
    hold.onDaemonTelemetry({ ...off, target_weight_lb: 60 }, 1_400, send);
    expect(sent).toEqual([rotation]);
    expect(sent[0].require_disengaged).toBe(true);
  });

  it('drops a held weight when a frame within the settle window shows a target changed after the first one', () => {
    // The first frame after the refusal shows the target it was refused under (55); the lifter's +/- after the
    // refusal lands within the window (60). That is a newer pick, so the rotation weight is not resent over it.
    const { hold, sent, send } = setup();
    hold.onDaemonTelemetry(on, 900, send);
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError(engaged, 1_010)).toBe(true);
    hold.onDaemonTelemetry(on, 1_060, send);
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 1_200, send);
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 1_400, send);
    hold.onDaemonTelemetry({ ...off, target_weight_lb: 60 }, 1_600, send);
    expect(sent).toEqual([]);
    expect(hold.isHolding()).toBe(false);
    // The same change on a weight-off frame within the window drops it too, rather than resending at once.
    const offInWindow = setup();
    offInWindow.hold.sentRotation(rotation, 1_000, B);
    expect(offInWindow.hold.onDaemonError(engaged, 1_010)).toBe(true);
    offInWindow.hold.onDaemonTelemetry(on, 1_060, offInWindow.send);
    offInWindow.hold.onDaemonTelemetry({ ...off, target_weight_lb: 60 }, 1_200, offInWindow.send);
    expect(offInWindow.sent).toEqual([]);
    expect(offInWindow.hold.isHolding()).toBe(false);
  });

  it('compares with the frame before the refusal when no frame comes within the settle window', () => {
    // Telemetry stalled past the window: a different target may have been set after the refusal, so it wins.
    const changed = setup();
    changed.hold.onDaemonTelemetry(on, 900, changed.send);
    changed.hold.sentRotation(rotation, 1_000, B);
    expect(changed.hold.onDaemonError(engaged, 1_010)).toBe(true);
    changed.hold.onDaemonTelemetry({ ...on, target_weight_lb: 60 }, 2_000, changed.send);
    expect(changed.hold.isHolding()).toBe(false);
    changed.hold.onDaemonTelemetry({ ...off, target_weight_lb: 60 }, 2_100, changed.send);
    expect(changed.sent).toEqual([]);
    // The same stall with the target unchanged keeps it, and it goes out on weight-off.
    const same = setup();
    same.hold.onDaemonTelemetry(on, 900, same.send);
    same.hold.sentRotation(rotation, 1_000, B);
    expect(same.hold.onDaemonError(engaged, 1_010)).toBe(true);
    same.hold.onDaemonTelemetry(on, 2_000, same.send);
    same.hold.onDaemonTelemetry(off, 2_100, same.send);
    expect(same.sent).toEqual([rotation]);
  });

  it('drops a held weight when no frame came before the refusal or within the settle window', () => {
    const { hold, sent, send } = setup();
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError(engaged, 1_010)).toBe(true);
    // A kiosk pick over its own daemon socket during the stall: nothing to tell it from the target refused under.
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 80 }, 1_010 + ROTATION_BASELINE_SETTLE_MS + 50, send);
    hold.onDaemonTelemetry({ ...off, target_weight_lb: 80 }, 2_000, send);
    expect(sent).toEqual([]);
    expect(hold.isHolding()).toBe(false);
  });

  it("does not use the last link's target as the baseline after a daemon reconnect", () => {
    const { hold, sent, send } = setup();
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 80 }, 900, send);
    hold.daemonDisconnected();
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError(engaged, 1_010)).toBe(true);
    hold.onDaemonTelemetry({ ...on, target_weight_lb: 80 }, 1_500, send);
    hold.onDaemonTelemetry({ ...off, target_weight_lb: 80 }, 1_600, send);
    expect(sent).toEqual([]);
    expect(hold.isHolding()).toBe(false);
  });

  it("drops a held weight for a newer rotation that couldn't be sent, and matches no refusal to the older one", () => {
    const { hold, sent, send } = setup();
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError(engaged, 1_050)).toBe(true);
    hold.unsentRotation();
    expect(hold.isHolding()).toBe(false);
    hold.onDaemonTelemetry(off, 1_200, send);
    expect(sent).toEqual([]);
    hold.sentRotation(rotation, 2_000, B);
    hold.unsentRotation();
    expect(hold.onDaemonError(engaged, 2_050)).toBe(false);
  });

  it('keeps it held while the daemon can not be sent to', () => {
    const { hold, sent, send } = setup();
    hold.sentRotation(rotation, 1_000, B);
    hold.onDaemonError(engaged, 1_050);
    hold.onDaemonTelemetry(off, 1_100, () => false);
    expect(hold.isHolding()).toBe(true);
    hold.onDaemonTelemetry(off, 1_200, send);
    expect(sent).toEqual([rotation]);
  });

  it('holds a refused weight for the lifter it was sent for, not whoever is active when it was sent', () => {
    const c = setup();
    // The server rotated to b, and c was picked before its weight went out.
    c.scope.userId = 'c';
    c.hold.sentRotation(rotation, 1_000, B);
    expect(c.hold.onDaemonError(engaged, 1_050)).toBe(true);
    c.hold.onDaemonTelemetry(off, 1_200, c.send);
    expect(c.sent).toEqual([]);
    expect(c.hold.isHolding()).toBe(false);
  });
  it('drops a held weight as soon as a newer rotation begins, before its own weight is made', () => {
    const { hold, sent, send } = setup();
    hold.sentRotation(rotation, 1_000, B);
    expect(hold.onDaemonError(engaged, 1_050)).toBe(true);
    // The newer rotation's lookup is still pending; the lifter and session are b's and s1 (again).
    hold.beginRotation();
    expect(hold.isHolding()).toBe(false);
    hold.onDaemonTelemetry(off, 1_200, send);
    expect(sent).toEqual([]);
  });

  it('counts only the newest rotation as the latest', () => {
    const { hold } = setup();
    const first = hold.beginRotation();
    expect(hold.isLatestRotation(first)).toBe(true);
    const second = hold.beginRotation();
    expect(hold.isLatestRotation(first)).toBe(false);
    expect(hold.isLatestRotation(second)).toBe(true);
  });

  it('counts a daemon socket close in the link revision, not as a newer rotation', () => {
    // A rotation whose lookup spans the close sends no weight on the new link, but it is still the newest rotation.
    const { hold } = setup();
    const linkBefore = hold.daemonLinkRevision();
    const rotation = hold.beginRotation();
    hold.daemonDisconnected();
    expect(hold.daemonLinkRevision()).not.toBe(linkBefore);
    expect(hold.isLatestRotation(rotation)).toBe(true);
  });
});
