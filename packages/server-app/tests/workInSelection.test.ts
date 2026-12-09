import { beforeEach, describe, expect, it, vi } from 'vitest';
import WebSocket from 'ws';
import { prisma } from '../src/server/db';
import { createSwonalServer } from '../src/server/index';
import { sessionCoordinator } from '../src/server/services/sessionState';

describe('Work In selection', () => {
  beforeEach(() => {
    sessionCoordinator.setPartnerMode(false);
    sessionCoordinator.setActiveUser('alex');
  });

  it('keeps the active lifter first and rotates to the selected partner', () => {
    sessionCoordinator.setPartnerMode(true, ['alex', 'taylor'], 'alex');
    expect(sessionCoordinator.getState().activeUserId).toBe('alex');
    expect(sessionCoordinator.rotatePartner().activeUserId).toBe('taylor');
  });

  it('ignores an enable request after another client switches lifters', () => {
    sessionCoordinator.setActiveUser('sam');
    sessionCoordinator.setPartnerMode(true, ['alex', 'taylor'], 'alex');
    expect(sessionCoordinator.getState()).toMatchObject({
      activeUserId: 'sam',
      partnerModeEnabled: false,
    });
  });

  it('resets outgoing reps at explicit handoff and preserves the incoming count at log completion', () => {
    sessionCoordinator.setPartnerMode(true, ['alex', 'taylor'], 'alex');
    const outgoing = sessionCoordinator.getState();
    let reps = 8;
    const resetReps = vi.fn(() => { reps = 0; });
    sessionCoordinator.on('work_in_lifter_changing', resetReps);
    try {
      sessionCoordinator.setActiveUser('alex');
      expect(reps).toBe(8);
      sessionCoordinator.setActiveUser('taylor');
      expect(reps).toBe(0);
      reps++;
      if (sessionCoordinator.workInHandoffSince(outgoing).resetReps) resetReps();
      expect(reps).toBe(1);
      expect(resetReps).toHaveBeenCalledTimes(1);
    } finally {
      sessionCoordinator.off('work_in_lifter_changing', resetReps);
    }
  });

  it('ends Work In when a profile outside the pair becomes active', () => {
    sessionCoordinator.setPartnerMode(true, ['alex', 'taylor'], 'alex');
    sessionCoordinator.setActiveUser('sam');
    expect(sessionCoordinator.rotatePartner()).toMatchObject({
      activeUserId: 'sam',
      partnerModeEnabled: false,
    });
  });

  it('sends the live fallback profile on startup and again when a socket requests a stale pair', async () => {
    const live = await prisma.user.findFirstOrThrow({
      where: { deletedAt: null }, orderBy: [{ createdAt: 'asc' }, { id: 'asc' }],
    });
    sessionCoordinator.setPartnerMode(true, ['missing-profile', live.id]);
    const before = sessionCoordinator.getState();
    const server = await createSwonalServer({ port: 0, connectDaemonWs: false });
    const socket = new WebSocket(`ws://127.0.0.1:${server.port}/ws`);
    try {
      const states = await new Promise<string[]>((resolve, reject) => {
        const lifters: string[] = [];
        socket.on('error', reject);
        socket.on('message', raw => {
          const msg = JSON.parse(raw.toString());
          if (msg.type !== 'session_state') return;
          lifters.push(msg.state.activeUserId);
          if (lifters.length === 2) resolve(lifters);
          else socket.send(JSON.stringify({
            type: 'set_partner_mode', enabled: true,
            partnerUserIds: ['missing-profile', live.id], expectedActiveUserId: 'missing-profile',
          }));
        });
      });
      expect(states).toEqual([live.id, live.id]);
      expect(sessionCoordinator.getState().partnerModeEnabled).toBe(false);
      expect(sessionCoordinator.workInHandoffSince(before)).toEqual({ resetReps: false, holdNextLoad: false });
      sessionCoordinator.setActiveUser('another-lifter');
      expect(sessionCoordinator.workInHandoffSince(before)).toEqual({ resetReps: false, holdNextLoad: true });
    } finally {
      socket.terminate();
      await server.close();
    }
  });

  it('retries fallback selection if its candidate is deleted before the handoff', async () => {
    const survivor = await prisma.user.findFirstOrThrow({
      where: { deletedAt: null }, orderBy: [{ createdAt: 'asc' }, { id: 'asc' }],
    });
    const candidate = await prisma.user.create({ data: { name: 'Fallback candidate' } });
    const lookup = vi.spyOn(prisma.user, 'findFirst')
      .mockResolvedValueOnce(null)
      .mockImplementationOnce(async () => {
        await prisma.user.update({ where: { id: candidate.id }, data: { deletedAt: new Date() } });
        sessionCoordinator.removeWorkInParticipant(candidate.id);
        return candidate;
      });
    const handoff = vi.fn();
    try {
      await sessionCoordinator.selectFallbackIfMissing(prisma, handoff);
      expect(lookup).toHaveBeenCalledTimes(3);
      expect(handoff).toHaveBeenCalledTimes(1);
      expect(sessionCoordinator.getState().activeUserId).toBe(survivor.id);
    } finally {
      lookup.mockRestore();
      await prisma.user.delete({ where: { id: candidate.id } });
    }
  });

  it('allows a completed set to reset reps and load the next step after queueing for an outsider', () => {
    sessionCoordinator.setPartnerMode(true, ['alex', 'taylor']);
    const before = sessionCoordinator.getState();
    sessionCoordinator.queueWorkout({ userId: 'sam', templateId: 't', templateName: 'Routine', blocks: [], queuedAt: 'now' });
    expect(sessionCoordinator.workInHandoffSince(before)).toEqual({ resetReps: true, holdNextLoad: false });
  });

  it('rejects a picker selection when its partner was deleted after the roster loaded', async () => {
    const active = await prisma.user.findFirstOrThrow({ where: { deletedAt: null } });
    const partner = await prisma.user.create({ data: { name: 'Partner from stale picker' } });
    try {
      const ids = [active.id, partner.id];
      sessionCoordinator.setActiveUser(active.id);
      expect(await sessionCoordinator.setPartnerModeFromClient(prisma, true, ids, active.id)).toBeTruthy();
      await prisma.user.update({ where: { id: partner.id }, data: { deletedAt: new Date() } });
      sessionCoordinator.removeWorkInParticipant(partner.id);
      expect(await sessionCoordinator.setPartnerModeFromClient(prisma, true, ids, active.id)).toBeNull();
      expect(sessionCoordinator.rotatePartner()).toMatchObject({ activeUserId: active.id, partnerModeEnabled: false });
    } finally {
      await prisma.user.delete({ where: { id: partner.id } });
    }
  });

  it('keeps a newer lifter selection when an older client is starting Work In', async () => {
    const users = await prisma.user.findMany({ where: { deletedAt: null }, take: 2 });
    const ids = users.map(user => user.id);
    expect(ids).toHaveLength(2);
    sessionCoordinator.setActiveUser(ids[0]);
    const pending = sessionCoordinator.setPartnerModeFromClient(prisma, true, ids);
    sessionCoordinator.setActiveUser(ids[1]);
    expect(await pending).toBeNull();
    expect(sessionCoordinator.getState()).toMatchObject({ activeUserId: ids[1], partnerModeEnabled: false });
    expect(await sessionCoordinator.setPartnerModeFromClient(prisma, true, ids))
      .toMatchObject({ activeUserId: ids[0], partnerModeEnabled: true });
  });

  it.each(['missing partner', 'wrong active lifter', 'duplicate partner'])(
    'keeps a valid pending selection when another client submits a %s', async invalid => {
      const users = await prisma.user.findMany({ where: { deletedAt: null }, take: 2 });
      const ids = users.map(user => user.id);
      sessionCoordinator.setActiveUser(ids[0]);
      const valid = sessionCoordinator.setPartnerModeFromClient(prisma, true, ids, ids[0]);
      const partner = invalid === 'missing partner' ? 'deleted-id' : invalid === 'duplicate partner' ? ids[0] : ids[1];
      const stale = sessionCoordinator.setPartnerModeFromClient(prisma, true, [ids[0], partner],
        invalid === 'wrong active lifter' ? ids[1] : ids[0]);
      expect(await stale).toBeNull();
      expect(await valid).toMatchObject({ partnerModeEnabled: true, partnerUserIds: ids });
    }
  );

  it('keeps the newest valid pair when database checks finish in reverse order', async () => {
    let finishFirst!: (count: number) => void;
    const firstCount = new Promise<number>(resolve => { finishFirst = resolve; });
    const lookup = vi.spyOn(prisma.user, 'count')
      .mockImplementationOnce(() => firstCount)
      .mockResolvedValueOnce(2);
    try {
      const earlier = sessionCoordinator.setPartnerModeFromClient(prisma, true, ['alex', 'sam'], 'alex');
      const later = sessionCoordinator.setPartnerModeFromClient(prisma, true, ['alex', 'taylor'], 'alex');
      expect(await later).toMatchObject({ partnerUserIds: ['alex', 'taylor'] });
      finishFirst(2);
      expect(await earlier).toBeNull();
      expect(sessionCoordinator.getState().partnerUserIds).toEqual(['alex', 'taylor']);
    } finally {
      lookup.mockRestore();
    }
  });

  it('a later stop cancels a pending partner lookup', async () => {
    const users = await prisma.user.findMany({ where: { deletedAt: null }, take: 2 });
    const ids = users.map(user => user.id);
    expect(ids).toHaveLength(2);
    sessionCoordinator.setActiveUser(ids[0]);
    const pending = sessionCoordinator.setPartnerModeFromClient(prisma, true, ids, ids[0]);
    await sessionCoordinator.setPartnerModeFromClient(prisma, false);
    expect(await pending).toBeNull();
    expect(sessionCoordinator.getState().partnerModeEnabled).toBe(false);
  });

  it('clears a deleted partner from the rotation', () => {
    sessionCoordinator.setPartnerMode(true, ['alex', 'taylor'], 'alex');
    sessionCoordinator.removeWorkInParticipant('taylor');
    expect(sessionCoordinator.rotatePartner()).toMatchObject({
      activeUserId: 'alex',
      partnerModeEnabled: false,
      partnerUserIds: ['alex'],
    });
  });
});
