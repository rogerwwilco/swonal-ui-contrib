import { describe, expect, it } from 'vitest';
import {
  DEFAULT_MAX_HR_BPM,
  HEART_RATE_STALE_MS,
  heartRateZoneForBpm,
  heartRateZoneName,
  heartRateZonesFromMaxHr,
  LiveHeartRateStore,
  parseHeartRateSummaryJson,
} from '../src/server/services/heartRate';

describe('heartRate service', () => {
  it('computes 5 training zones from Max HR', () => {
    const zones = heartRateZonesFromMaxHr(DEFAULT_MAX_HR_BPM);
    expect(zones.lowerBounds).toEqual([114, 133, 152, 171]);
    expect(heartRateZoneForBpm(100, zones)).toBe(1);
    expect(heartRateZoneForBpm(114, zones)).toBe(2);
    expect(heartRateZoneForBpm(140, zones)).toBe(3);
    expect(heartRateZoneForBpm(165, zones)).toBe(4);
    expect(heartRateZoneForBpm(180, zones)).toBe(5);
    expect(heartRateZoneName(3)).toBe('Aerobic');
    expect(heartRateZoneName(5)).toBe('Peak');
  });

  it('tracks live BPM with 8-second freshness and validates bounds', () => {
    const store = new LiveHeartRateStore();
    expect(store.record(10)).toBeNull();
    expect(store.record(300)).toBeNull();

    const snap = store.record(142, {
      source: 'ble',
      sensorName: 'Google Pixel Watch',
      userId: 'user-1',
      nowMs: 10_000,
    });
    expect(snap).not.toBeNull();
    expect(snap?.bpm).toBe(142);
    expect(snap?.zone).toBe(3);
    expect(snap?.zoneName).toBe('Aerobic');
    expect(snap?.sensorName).toBe('Google Pixel Watch');

    expect(store.getFresh(10_000 + HEART_RATE_STALE_MS - 1)?.bpm).toBe(142);
    expect(store.getFresh(10_000 + HEART_RATE_STALE_MS - 1)?.expiresInMs).toBe(1);
    expect(store.getFresh(10_000 + HEART_RATE_STALE_MS)).toBeNull();

    // Custom maxHr zones are retained while fresh and reset to defaults once stale
    const customSnap = store.record(142, { maxHr: 160, nowMs: 20_000 });
    expect(customSnap?.zone).toBe(4);
    expect(store.getFreshZones(21_000)).toEqual(heartRateZonesFromMaxHr(160));
    expect(store.getFreshZones(20_000 + HEART_RATE_STALE_MS)).toEqual(heartRateZonesFromMaxHr(DEFAULT_MAX_HR_BPM));

    store.clear();
    expect(store.getFresh(10_000)).toBeNull();
  });

  it('parses valid HeartRateSummary JSON and ignores malformed payloads', () => {
    const valid = parseHeartRateSummaryJson(
      JSON.stringify({
        averageBpm: 138.4,
        peakBpm: 169,
        sampleCount: 120,
        monitoredMs: 600000,
        zoneMs: [60000, 120000, 240000, 150000, 30000],
      })
    );
    expect(valid).toEqual({
      averageBpm: 138,
      peakBpm: 169,
      sampleCount: 120,
      monitoredMs: 600000,
      zoneMs: [60000, 120000, 240000, 150000, 30000],
      zones: null,
    });

    expect(parseHeartRateSummaryJson(null)).toBeNull();
    expect(parseHeartRateSummaryJson('{not json')).toBeNull();
    expect(parseHeartRateSummaryJson(JSON.stringify({ averageBpm: 'bad' }))).toBeNull();
  });
});
