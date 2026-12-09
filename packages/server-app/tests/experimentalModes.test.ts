import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import fs from 'fs';
import os from 'os';
import path from 'path';
import WebSocket from 'ws';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { invalidateRuntimeSettingsCache } from '../src/server/services/runtimeSettings';

describe('Experimental Resistance Modes Admin Opt-In', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let wsUrl: string;
  let tmpSettingsFile: string;
  const prevSettingsFile = process.env.SWONAL_SETTINGS_FILE;

  beforeAll(async () => {
    tmpSettingsFile = path.join(os.tmpdir(), `swonal-exp-modes-test-${Date.now()}.json`);
    process.env.SWONAL_SETTINGS_FILE = tmpSettingsFile;
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    wsUrl = `ws://127.0.0.1:${srv.port}/ws`;
  });

  afterAll(async () => {
    await srv.close();
    if (prevSettingsFile === undefined) {
      delete process.env.SWONAL_SETTINGS_FILE;
    } else {
      process.env.SWONAL_SETTINGS_FILE = prevSettingsFile;
    }
    invalidateRuntimeSettingsCache();
    fs.rmSync(tmpSettingsFile, { force: true });
  });

  async function sendSetWeight(weightLb: number, profile: string): Promise<Record<string, unknown>> {
    const ws = new WebSocket(wsUrl);
    const reply = new Promise<Record<string, unknown>>((resolve) => {
      ws.on('message', (data) => {
        const msg = JSON.parse(data.toString()) as Record<string, unknown>;
        const forThisSend = msg.type === 'telemetry' && msg.target_weight_lb === weightLb;
        if (msg.type === 'error' || forThisSend) resolve(msg);
      });
    });
    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    ws.send(JSON.stringify({ type: 'set_weight', weight_lb: weightLb, profile, modifier_pct: 25 }));
    const msg = await reply;
    ws.close();
    return msg;
  }

  it('defaults to disabled, blocks experimental WS profiles, and allows them after explicit opt-in', async () => {
    const initialAdmin = await fetch(`${baseUrl}/api/admin/experimental-modes`);
    expect(initialAdmin.status).toBe(200);
    expect(await initialAdmin.json()).toEqual({ enabled: false });

    const initialState = await fetch(`${baseUrl}/api/state`);
    expect(initialState.status).toBe(200);
    const stateBody = (await initialState.json()) as { experimentalModesEnabled: boolean };
    expect(stateBody.experimentalModesEnabled).toBe(false);

    // Refused via WS before opt-in
    const refused = await sendSetWeight(26, 'perturbation');
    expect(refused.type).toBe('error');
    expect(String(refused.message)).toContain('Experimental resistance modes are disabled');

    // Opt in via Admin endpoint
    const enableResp = await fetch(`${baseUrl}/api/admin/experimental-modes`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled: true }),
    });
    expect(enableResp.status).toBe(200);
    expect(await enableResp.json()).toEqual({ ok: true, enabled: true });

    const enabledState = await fetch(`${baseUrl}/api/state`);
    const enabledBody = (await enabledState.json()) as { experimentalModesEnabled: boolean };
    expect(enabledBody.experimentalModesEnabled).toBe(true);

    // Allowed via WS after opt-in
    const accepted = await sendSetWeight(27, 'perturbation');
    expect(accepted.type).toBe('telemetry');
    expect(accepted.profile_mode).toBe('perturbation');

    // Disable again
    const disableResp = await fetch(`${baseUrl}/api/admin/experimental-modes`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled: false }),
    });
    expect(disableResp.status).toBe(200);
    expect(await disableResp.json()).toEqual({ ok: true, enabled: false });

    const refusedAgain = await sendSetWeight(28, 'reverse_chains');
    expect(refusedAgain.type).toBe('error');
    expect(String(refusedAgain.message)).toContain('Experimental resistance modes are disabled');
  });
});
