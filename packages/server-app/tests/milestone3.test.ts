import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import WebSocket from 'ws';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { SYNC_PROTOCOL_VERSION } from '../src/server/routes/syncRoutes';
import { sessionCoordinator } from '../src/server/services/sessionState';

describe('Milestone 3: MCP Server Layer, HTTP SSE, REST API, & Partner Rotation', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let wsUrl: string;
  let createdTemplateId: string | null = null;
  let createdSessionId: string | null = null;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    wsUrl = `ws://127.0.0.1:${srv.port}/ws`;
  });

  afterAll(async () => {
    if (createdSessionId) {
      await prisma.workoutSession.delete({ where: { id: createdSessionId } }).catch(() => {});
    }
    if (createdTemplateId) {
      await prisma.workoutTemplate.delete({ where: { id: createdTemplateId } }).catch(() => {});
    }
    sessionCoordinator.setPartnerMode(false);
    await srv.close();
    await prisma.$disconnect();
  });

  it('connects an MCP client over /mcp/sse, lists/reads all 3 resources, and runs all 5 tools with KG->LB conversion', async () => {
    const client = new Client({ name: 'test-mcp-client', version: '1.0.0' });
    const transport = new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`));
    await client.connect(transport);

    const resources = await client.listResources();
    const uris = resources.resources.map((r) => r.uri);
    expect(uris).toContain('swonal://exercises/catalog');

    const catalogRead = await client.readResource({ uri: 'swonal://exercises/catalog' });
    const catalogJson = JSON.parse((catalogRead.contents[0] as { text: string }).text);
    expect(catalogJson.length).toBeGreaterThanOrEqual(48);

    const profileRead = await client.readResource({
      uri: `swonal://users/${DEFAULT_USERS.USER_ONE_ID}/profile-and-prs`,
    });
    const profileJson = JSON.parse((profileRead.contents[0] as { text: string }).text);
    expect(['Alex', 'Rob']).toContain(profileJson.user.name);
    expect(profileJson.personalRecords.length).toBeGreaterThan(0);

    const workoutsRead = await client.readResource({
      uri: `swonal://users/${DEFAULT_USERS.USER_TWO_ID}/workouts`,
    });
    const workoutsJson = JSON.parse((workoutsRead.contents[0] as { text: string }).text);
    expect(workoutsJson.templates.length).toBeGreaterThan(0);

    // Tool 1: list_exercises
    const listRes = await client.callTool({
      name: 'list_exercises',
      arguments: { accessory: 'HANDLES', muscleGroup: 'Chest' },
    });
    const handlesChest = JSON.parse((listRes.content as Array<{ text: string }>)[0].text);
    expect(handlesChest.some((e: { name: string }) => e.name === 'Bench Press')).toBe(true);
    const benchId = handlesChest.find((e: { name: string }) => e.name === 'Bench Press').id;

    // Tool 2: get_user_strength_history in KG
    const histRes = await client.callTool({
      name: 'get_user_strength_history',
      arguments: {
        userId: DEFAULT_USERS.USER_ONE_ID,
        exerciseId: benchId,
        limit: 5,
        unit: 'KG',
      },
    });
    const histJson = JSON.parse((histRes.content as Array<{ text: string }>)[0].text);
    expect(histJson.unit).toBe('KG');
    expect(histJson.personalRecord.displayUnit).toBeUndefined();
    expect(histJson.personalRecord.displayMaxWeight).toBeGreaterThan(0);

    // Tool 3: create_custom_workout in KG (20 kg -> ~44 lb canonical)
    const createRes = await client.callTool({
      name: 'create_custom_workout',
      arguments: {
        userId: DEFAULT_USERS.USER_ONE_ID,
        name: 'MCP Metric Bench Block',
        description: 'Created over MCP SSE in KG',
        unit: 'KG',
        blocks: [
          {
            blockType: 'STRAIGHT_SET',
            restSeconds: 60,
            items: [
              {
                exerciseId: benchId,
                sets: 3,
                targetReps: 8,
                mode: 'eccentric',
                modifierPct: 25,
                targetWeightLb: 20, // 20 KG -> ~44 LB canonical
              },
            ],
          },
        ],
      },
    });
    const createdInfo = JSON.parse((createRes.content as Array<{ text: string }>)[0].text);
    expect(createdInfo.status).toBe('created');
    createdTemplateId = createdInfo.templateId;

    const stored = await prisma.workoutTemplate.findUnique({
      where: { id: createdTemplateId! },
    });
    const storedBlocks = JSON.parse(stored!.blocksJson);
    expect(storedBlocks[0].items[0].targetWeightLb).toBeCloseTo(44, 0.5);

    // Tool 4: update_workout_template
    const updRes = await client.callTool({
      name: 'update_workout_template',
      arguments: {
        templateId: createdTemplateId!,
        name: 'MCP Updated Bench Block',
      },
    });
    expect(JSON.parse((updRes.content as Array<{ text: string }>)[0].text).status).toBe('updated');

    // Tool 5: queue_workout_for_session -> verify WebSocket client receives workout_queued
    const ws = new WebSocket(wsUrl);
    const queuedEventPromise = new Promise<Record<string, unknown>>((resolve, reject) => {
      const timeout = setTimeout(() => reject(new Error('WS workout_queued timeout')), 3000);
      ws.on('message', (data) => {
        const msg = JSON.parse(data.toString());
        if (msg.type === 'workout_queued') {
          clearTimeout(timeout);
          resolve(msg);
        }
      });
    });

    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    const qRes = await client.callTool({
      name: 'queue_workout_for_session',
      arguments: { userId: DEFAULT_USERS.USER_ONE_ID, templateId: createdTemplateId!, durationMs: 0 },
    });
    expect(JSON.parse((qRes.content as Array<{ text: string }>)[0].text).status).toBe('queued');

    const wsEvent = await queuedEventPromise;
    expect((wsEvent.workout as { templateName: string }).templateName).toBe(
      'MCP Updated Bench Block'
    );

    ws.close();
    await client.close();
  });

  it('handles workout sessions, set logging, and Partner Work-In rotation over REST', async () => {
    const healthResp = await fetch(`${baseUrl}/api/health`);
    expect(healthResp.status).toBe(200);
    const healthJson = (await healthResp.json()) as { status: string; syncProtocolVersion?: number };
    expect(healthJson.status).toBe('ok');
    expect(healthJson.syncProtocolVersion).toBe(SYNC_PROTOCOL_VERSION);
    expect(healthJson.syncProtocolVersion).toBe(1);

    const exResp = await fetch(`${baseUrl}/api/exercises`);
    const exercises = (await exResp.json()) as Array<{ id: string; name: string }>;
    const bench = exercises.find((e) => e.name === 'Bench Press')!;

    // Enable partner mode via WS
    const ws = new WebSocket(wsUrl);
    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    ws.send(
      JSON.stringify({
        type: 'set_partner_mode',
        enabled: true,
        partnerUserIds: [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID],
      })
    );
    await new Promise((r) => setTimeout(r, 80));

    const sessResp = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID }),
    });
    expect(sessResp.status).toBe(201);
    const session = (await sessResp.json()) as { id: string };
    createdSessionId = session.id;

    // Log Alex's set 1 -> should automatically rotate active user to Taylor
    const setResp = await fetch(`${baseUrl}/api/sessions/${session.id}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        exerciseId: bench.id,
        setNumber: 1,
        mode: 'standard',
        weightLb: 55,
        repsCompleted: 10,
        rpe: 8,
        restSeconds: 45,
      }),
    });
    expect(setResp.status).toBe(201);
    const setData = (await setResp.json()) as {
      totalVolume: number;
      partnerRotation: { rotatedToUserId: string; targetWeightLb: number } | null;
    };
    expect(setData.totalVolume).toBe(550);
    expect(setData.partnerRotation?.rotatedToUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
    expect(setData.partnerRotation?.targetWeightLb).toBeGreaterThanOrEqual(100);
    expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);

    // Taylor's turn: the set is stored with Taylor as its lifter, in Alex's session.
    const partnerSetResp = await fetch(`${baseUrl}/api/sessions/${session.id}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ exerciseId: bench.id, setNumber: 1, mode: 'standard', weightLb: 40, repsCompleted: 8 }),
    });
    expect(partnerSetResp.status).toBe(201);
    const partnerSet = (await partnerSetResp.json()) as { setLog: { userId: string | null; sessionId: string } };
    expect(partnerSet.setLog).toMatchObject({ userId: DEFAULT_USERS.USER_TWO_ID, sessionId: session.id });
    const stored = await prisma.setLog.findMany({ where: { sessionId: session.id }, orderBy: { timestamp: 'asc' } });
    expect(stored.map((l) => l.userId)).toEqual([DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID]);

    // Overload history follows the set's lifter, not the session owner (parity with the kiosk).
    const overload = async (userId: string) =>
      ((await (await fetch(`${baseUrl}/api/overload/${userId}/${bench.id}`)).json()) as { lastWeightLb: number | null })
        .lastWeightLb;
    expect(await overload(DEFAULT_USERS.USER_TWO_ID)).toBe(40);
    expect(await overload(DEFAULT_USERS.USER_ONE_ID)).toBe(55);

    // An unknown lifter is refused before anything is written.
    const volumeBefore = (await prisma.workoutSession.findUniqueOrThrow({ where: { id: session.id } })).totalVolume;
    const unknownResp = await fetch(`${baseUrl}/api/sessions/${session.id}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId: '00000000-0000-4000-8000-000000000000',
        exerciseId: bench.id,
        setNumber: 3,
        mode: 'standard',
        weightLb: 50,
        repsCompleted: 5,
      }),
    });
    expect(unknownResp.status).toBe(400);
    expect(await prisma.setLog.count({ where: { sessionId: session.id } })).toBe(2);
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: session.id } })).totalVolume).toBe(volumeBefore);

    // An explicit lifter is checked even when it's the session owner: a deleted owner is refused,
    // while an omitted lifter still falls back to the owner.
    const goneOwner = await prisma.user.create({ data: { name: `Gone owner ${Date.now()}` } });
    const goneSession = await prisma.workoutSession.create({ data: { userId: goneOwner.id } });
    try {
      await prisma.user.update({ where: { id: goneOwner.id }, data: { deletedAt: new Date() } });
      const postToGone = (body: Record<string, unknown>) =>
        fetch(`${baseUrl}/api/sessions/${goneSession.id}/sets`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ exerciseId: bench.id, setNumber: 1, mode: 'standard', weightLb: 45, repsCompleted: 5, ...body }),
        });
      expect((await postToGone({ userId: goneOwner.id })).status).toBe(400);
      expect(await prisma.setLog.count({ where: { sessionId: goneSession.id } })).toBe(0);
      const omitted = await postToGone({});
      expect(omitted.status).toBe(201);
      expect(((await omitted.json()) as { setLog: { userId: string } }).setLog.userId).toBe(goneOwner.id);
    } finally {
      await prisma.setLog.deleteMany({ where: { sessionId: goneSession.id } });
      await prisma.workoutSession.delete({ where: { id: goneSession.id } }).catch(() => {});
      await prisma.user.delete({ where: { id: goneOwner.id } }).catch(() => {});
    }

    // An active user that isn't a live profile (set over the WebSocket) falls back to the session owner.
    sessionCoordinator.setActiveUser('00000000-0000-4000-8000-000000000001');
    const ghostResp = await fetch(`${baseUrl}/api/sessions/${session.id}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ exerciseId: bench.id, setNumber: 3, mode: 'standard', weightLb: 45, repsCompleted: 5 }),
    });
    expect(ghostResp.status).toBe(201);
    expect(((await ghostResp.json()) as { setLog: { userId: string } }).setLog.userId).toBe(DEFAULT_USERS.USER_ONE_ID);

    sessionCoordinator.setPartnerMode(false);
    const postDefault = async (setNumber: number) => {
      const resp = await fetch(`${baseUrl}/api/sessions/${session.id}/sets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ exerciseId: bench.id, setNumber, mode: 'standard', weightLb: 45, repsCompleted: 5 }),
      });
      expect(resp.status).toBe(201);
      return ((await resp.json()) as { setLog: { userId: string } }).setLog.userId;
    };
    // An empty active user falls back to the owner, not an empty lifter.
    sessionCoordinator.setActiveUser('');
    expect(await postDefault(4)).toBe(DEFAULT_USERS.USER_ONE_ID);
    // Taylor queueing their next workout makes them active, but doesn't make them lift in Alex's session.
    sessionCoordinator.queueWorkout({ userId: DEFAULT_USERS.USER_TWO_ID, templateId: 't', templateName: 'Next', blocks: [] });
    try {
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
      expect(await postDefault(5)).toBe(DEFAULT_USERS.USER_ONE_ID);
      // Still Alex's once the queued workout is acknowledged (cleared) and Taylor stays active.
      sessionCoordinator.clearQueuedWorkout();
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
      expect(await postDefault(5)).toBe(DEFAULT_USERS.USER_ONE_ID);
      // Choosing Taylor deliberately makes them the lifter.
      sessionCoordinator.setActiveUser(DEFAULT_USERS.USER_TWO_ID);
      expect(await postDefault(6)).toBe(DEFAULT_USERS.USER_TWO_ID);
      // Taylor active only by queueing, then chosen deliberately while the workout is still queued:
      // the set is Taylor's before the queue is cleared.
      sessionCoordinator.setActiveUser(DEFAULT_USERS.USER_ONE_ID);
      sessionCoordinator.queueWorkout({ userId: DEFAULT_USERS.USER_TWO_ID, templateId: 't', templateName: 'Next', blocks: [] });
      expect(await postDefault(6)).toBe(DEFAULT_USERS.USER_ONE_ID);
      sessionCoordinator.setActiveUser(DEFAULT_USERS.USER_TWO_ID);
      expect(sessionCoordinator.getState().queuedWorkout?.userId).toBe(DEFAULT_USERS.USER_TWO_ID);
      expect(await postDefault(6)).toBe(DEFAULT_USERS.USER_TWO_ID);
      sessionCoordinator.clearQueuedWorkout();
      // Queueing for Taylor while Taylor is already chosen keeps the choice, through acknowledgement.
      sessionCoordinator.queueWorkout({ userId: DEFAULT_USERS.USER_TWO_ID, templateId: 't', templateName: 'Next', blocks: [] });
      sessionCoordinator.clearQueuedWorkout();
      expect(await postDefault(7)).toBe(DEFAULT_USERS.USER_TWO_ID);
      sessionCoordinator.setActiveUser(DEFAULT_USERS.USER_ONE_ID);
    } finally {
      sessionCoordinator.clearQueuedWorkout();
    }

    // A newer session (USER_TWO) becomes the active one; a set posted to Alex's older session
    // without a userId belongs to Alex, not to the coordinator's active user.
    const otherResp = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: DEFAULT_USERS.USER_TWO_ID }),
    });
    const other = (await otherResp.json()) as { id: string };
    try {
      const lateResp = await fetch(`${baseUrl}/api/sessions/${session.id}/sets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ exerciseId: bench.id, setNumber: 2, mode: 'standard', weightLb: 50, repsCompleted: 5 }),
      });
      expect(lateResp.status).toBe(201);
      const late = (await lateResp.json()) as { setLog: { userId: string | null } };
      expect(late.setLog.userId).toBe(DEFAULT_USERS.USER_ONE_ID);
    } finally {
      await prisma.workoutSession.delete({ where: { id: other.id } }).catch(() => {});
    }

    ws.close();
  });

  it('connects an MCP client over Streamable HTTP (POST /mcp, 2025-03-26 spec)', async () => {
    const initResp = await fetch(`${baseUrl}/mcp`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
      },
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 1,
        method: 'initialize',
        params: {
          protocolVersion: '2025-03-26',
          capabilities: {},
          clientInfo: { name: 'vitest-streamable', version: '1.0.0' },
        },
      }),
    });
    expect(initResp.status).toBe(200);
    const sessionId = initResp.headers.get('mcp-session-id');
    expect(sessionId).toBeTruthy();

    const listResp = await fetch(`${baseUrl}/mcp`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        'mcp-session-id': sessionId!,
      },
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 2,
        method: 'tools/list',
        params: {},
      }),
    });
    expect(listResp.status).toBe(200);
    const bodyText = await listResp.text();
    expect(bodyText).toContain('list_exercises');
    expect(bodyText).toContain('queue_workout_for_session');

    // Cleanly close session
    const delResp = await fetch(`${baseUrl}/mcp`, {
      method: 'DELETE',
      headers: { 'mcp-session-id': sessionId! },
    });
    expect([200, 204]).toContain(delResp.status);
  });
});
