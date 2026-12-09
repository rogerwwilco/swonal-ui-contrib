import fs from 'fs';
import path from 'path';
import { getPublicBaseUrl } from '../config';

export interface PersistedAiCoachConfig {
  provider: 'local' | 'openai' | 'anthropic' | 'gemini' | 'ollama';
  model: string;
  apiKey?: string;
  baseUrl?: string;
}

export interface PersistedHomeAssistantConfig {
  mqttBrokerUrl?: string;
  mqttUsername?: string;
  mqttPassword?: string;
  mqttTopicPrefix?: string;
  mqttDiscoveryEnabled?: boolean;
  webhookUrl?: string;
  webhookToken?: string;
  haUrl?: string;
  haToken?: string;
}

export interface PersistedMusicProvidersConfig {
  plexamp?: {
    plexampUrl?: string;
    plexServerUrl?: string;
    plexToken?: string;
  };
  youtube_music?: {
    apiUrl?: string;
    authToken?: string;
    haEntityId?: string;
  };
  apple_music?: {
    developerToken?: string;
    musicUserToken?: string;
    haEntityId?: string;
  };
  amazon_music?: {
    haEntityId?: string;
  };
}

export interface RuntimeSettingsData {
  publicUrlOverride?: string | null;
  authPasscodeHash?: string | null;
  authTrustLocalhost?: boolean;
  apiToken?: string | null;
  favoritePlaylistsByUser?: Record<string, string[]>;
  demoPipByUser?: Record<string, boolean>;
  experimentalModesEnabled?: boolean;
  aiCoach?: PersistedAiCoachConfig;
  homeAssistant?: PersistedHomeAssistantConfig;
  musicProviders?: PersistedMusicProvidersConfig;
}

function resolveSettingsFilePath(): string {
  if (process.env.SWONAL_SETTINGS_FILE) {
    return process.env.SWONAL_SETTINGS_FILE;
  }
  const baseDir = fs.existsSync('/data')
    ? '/data'
    : path.resolve(__dirname, '../../../data');
  return path.join(baseDir, 'swonal-settings.json');
}

let cachedFilePath: string | null = null;
let cachedSettings: RuntimeSettingsData | null = null;

export function invalidateRuntimeSettingsCache(): void {
  cachedFilePath = null;
  cachedSettings = null;
}

function readSettingsFile(): RuntimeSettingsData {
  const filePath = resolveSettingsFilePath();
  if (cachedSettings !== null && cachedFilePath === filePath) {
    return cachedSettings;
  }
  try {
    if (!fs.existsSync(filePath)) {
      cachedFilePath = filePath;
      cachedSettings = {};
      return cachedSettings;
    }
    const raw = fs.readFileSync(filePath, 'utf8');
    cachedFilePath = filePath;
    cachedSettings = JSON.parse(raw) as RuntimeSettingsData;
    return cachedSettings;
  } catch {
    cachedFilePath = filePath;
    cachedSettings = {};
    return cachedSettings;
  }
}

function writeSettingsFile(data: RuntimeSettingsData): void {
  const filePath = resolveSettingsFilePath();
  const dir = path.dirname(filePath);
  if (!fs.existsSync(dir)) {
    fs.mkdirSync(dir, { recursive: true });
  }
  fs.writeFileSync(filePath, JSON.stringify(data, null, 2), { encoding: 'utf8', mode: 0o600 });
  try {
    fs.chmodSync(filePath, 0o600);
  } catch {
    // Best-effort permission hardening on non-POSIX filesystems
  }
  cachedFilePath = filePath;
  cachedSettings = data;
}

export function getPublicUrlOverride(): string | null {
  const data = readSettingsFile();
  const val = (data.publicUrlOverride ?? '').trim().replace(/\/+$/, '');
  return val || null;
}

export function setPublicUrlOverride(url: string | null): string | null {
  const cleaned = (url ?? '').trim().replace(/\/+$/, '');
  const normalized =
    cleaned && !/^https?:\/\//i.test(cleaned) ? `https://${cleaned}` : cleaned;
  const current = readSettingsFile();
  writeSettingsFile({
    ...current,
    publicUrlOverride: normalized || null,
  });
  return normalized || null;
}

export function getEffectivePublicBaseUrl(): string {
  return getPublicUrlOverride() || getPublicBaseUrl();
}

export function getRuntimeSettings(): RuntimeSettingsData {
  return readSettingsFile();
}

export function updateRuntimeSettings(patch: Partial<RuntimeSettingsData>): RuntimeSettingsData {
  const next = { ...readSettingsFile(), ...patch };
  writeSettingsFile(next);
  return next;
}

export function getFavoritePlaylistIds(userId: string): string[] {
  const data = readSettingsFile();
  return data.favoritePlaylistsByUser?.[userId] ?? [];
}

export function toggleFavoritePlaylistId(userId: string, playlistId: string): string[] {
  const data = readSettingsFile();
  const map = { ...(data.favoritePlaylistsByUser ?? {}) };
  const current = new Set(map[userId] ?? []);
  if (current.has(playlistId)) {
    current.delete(playlistId);
  } else {
    current.add(playlistId);
  }
  const updated = Array.from(current);
  map[userId] = updated;
  writeSettingsFile({ ...data, favoritePlaylistsByUser: map });
  return updated;
}

export function getDemoPipEnabled(userId: string): boolean {
  const data = readSettingsFile();
  return data.demoPipByUser?.[userId] ?? true;
}

export function setDemoPipEnabled(userId: string, enabled: boolean): boolean {
  const data = readSettingsFile();
  const map = { ...(data.demoPipByUser ?? {}), [userId]: enabled };
  writeSettingsFile({ ...data, demoPipByUser: map });
  return enabled;
}

export function getExperimentalModesEnabled(): boolean {
  const data = readSettingsFile();
  return data.experimentalModesEnabled === true;
}

export function setExperimentalModesEnabled(enabled: boolean): boolean {
  const data = readSettingsFile();
  writeSettingsFile({ ...data, experimentalModesEnabled: Boolean(enabled) });
  return Boolean(enabled);
}
