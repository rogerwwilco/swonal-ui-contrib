import { afterEach, describe, expect, it } from 'vitest';
import { getServerMode } from '../src/server/config';

describe('SWONAL_SERVER_MODE configuration', () => {
  const originalMode = process.env.SWONAL_SERVER_MODE;

  afterEach(() => {
    if (originalMode === undefined) {
      delete process.env.SWONAL_SERVER_MODE;
    } else {
      process.env.SWONAL_SERVER_MODE = originalMode;
    }
  });

  it('defaults to kiosk when SWONAL_SERVER_MODE is unset', () => {
    delete process.env.SWONAL_SERVER_MODE;
    expect(getServerMode()).toBe('kiosk');
  });

  it('returns sync-hub when SWONAL_SERVER_MODE=sync-hub', () => {
    process.env.SWONAL_SERVER_MODE = 'sync-hub';
    expect(getServerMode()).toBe('sync-hub');
  });

  it('rejects unknown server modes', () => {
    process.env.SWONAL_SERVER_MODE = 'invalid-mode';
    expect(() => getServerMode()).toThrow(/SWONAL_SERVER_MODE/);
  });
});
