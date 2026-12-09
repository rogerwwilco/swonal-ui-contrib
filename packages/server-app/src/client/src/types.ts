import { WeightUnit } from './utils/units';

export type ExperimentalDynamicMode =
  | 'bell_eccentric'
  | 'reverse_chains_eccentric'
  | 'chains_eccentric'
  | 'quadratic_eccentric'
  | 'perturbation'
  | 'reverse_chains'
  | 'eccentric_reduction';

export type DynamicMode =
  | 'standard'
  | 'eccentric'
  | 'chains'
  | 'spotter'
  | 'burnout'
  | 'smart_flex'
  | ExperimentalDynamicMode;

export const EXPERIMENTAL_DYNAMIC_MODES: Array<{
  id: ExperimentalDynamicMode;
  label: string;
  defaultPct: number;
  description: string;
}> = [
  { id: 'bell_eccentric', label: 'Bell + Ecc', defaultPct: 25, description: 'Bell curve with eccentric load (ROM 1)' },
  { id: 'reverse_chains_eccentric', label: 'Rev Chains + Ecc', defaultPct: 25, description: 'Reverse chains with eccentric load (ROM 2)' },
  { id: 'chains_eccentric', label: 'Chains + Ecc', defaultPct: 25, description: 'Chains with eccentric load (ROM 3)' },
  { id: 'quadratic_eccentric', label: 'Quad + Ecc', defaultPct: 25, description: 'Quadratic ascending curve with eccentric load (ROM 5)' },
  { id: 'perturbation', label: 'Perturbation', defaultPct: 25, description: 'Oscillating stability perturbation load (ROM 6)' },
  { id: 'reverse_chains', label: 'Rev Chains', defaultPct: 25, description: 'Heavier at bottom, lighter at full extension (ROM 7)' },
  { id: 'eccentric_reduction', label: 'Ecc Reduction', defaultPct: 25, description: 'Reduces resistance during lowering phase (ROM 8)' },
];

const EXPERIMENTAL_MODE_SET = new Set<string>(EXPERIMENTAL_DYNAMIC_MODES.map((m) => m.id));

export function isExperimentalMode(mode: string): boolean {
  return EXPERIMENTAL_MODE_SET.has(mode);
}

export function modeSupportsModifier(mode: string): boolean {
  return mode === 'eccentric' || mode === 'chains' || mode === 'smart_flex' || EXPERIMENTAL_MODE_SET.has(mode);
}
export type AccessoryType = 'HANDLES' | 'BAR' | 'ROPE' | 'ANKLE_STRAPS' | 'BODYWEIGHT';
export type BlockType = 'WARMUP' | 'STRAIGHT_SET' | 'SUPERSET' | 'CIRCUIT';

export interface UserProfile {
  id: string;
  name: string;
  avatarColor: string;
  preferredMusicProvider: string;
  themeMode: 'dark' | 'light' | 'system';
  accentColor: string;
  weightUnit: WeightUnit;
}

export interface Exercise {
  id: string;
  name: string;
  muscleGroup: string;
  accessory: AccessoryType;
  recommendedHeight: number;
  recommendedRotation: number;
  recommendedAngle: number;
  /** Acceptable arm positions; empty/missing = only the recommended value counts. */
  allowedHeights?: number[];
  allowedRotations?: number[];
  allowedAngles?: number[];
  unilateral: boolean;
  notes?: string | null;
  mediaUrl?: string | null;
  /** Every muscle group the move works, main one (muscleGroup) first. Missing from older builds. */
  muscleGroups?: string[];
  /** off-tonal: done away from the machine (e.g. Push-Up). */
  place?: 'tonal' | 'off-tonal';
  /** alternating: one side then the other, rep by rep; one-side: all reps on one side. unilateral = not together. */
  sides?: 'together' | 'alternating' | 'one-side';
  tracking?: 'reps' | 'time';
  /** Built-in catalog key (packages/catalog); null = the user's own exercise. */
  catalogKey?: string | null;
  catalogRev?: number | null;
}

export interface WorkoutBlockItem {
  exerciseId: string;
  sets: number;
  targetReps: number;
  mode: DynamicMode;
  modifierPct: number;
  targetWeightLb: number;
  /** HANDLES / BAR / ROPE for this item; null/absent = the lifter's default, else the exercise's own. */
  accessory?: AccessoryType | null;
  /** Kiosk "AUTO" starting weight; the kiosk picks the lifter's first-time weight. */
  autoWeight?: boolean;
}

export interface WorkoutBlock {
  blockType: BlockType;
  restSeconds: number;
  items: WorkoutBlockItem[];
}

export interface WorkoutTemplate {
  id: string;
  userId: string;
  name: string;
  description?: string | null;
  blocksJson: string;
  blocks: WorkoutBlock[];
  scheduleDays?: number[];
  createdAt: string;
  /** Set when archived: hidden from the main routine list, still startable, restorable. */
  archivedAt?: string | null;
  /** When a session using this routine was last completed (for the "Recently done" sort). */
  lastCompletedAt?: string | null;
}

export interface PersonalRecord {
  id: string;
  userId: string;
  exerciseId: string;
  oneRepMaxEst: number;
  maxWeightLb: number;
  updatedAt: string;
  exercise?: Exercise;
}

export interface SetLogEntry {
  id: string;
  sessionId: string;
  exerciseId: string;
  setNumber: number;
  mode: DynamicMode;
  weightLb: number;
  repsCompleted: number;
  volumeLb: number;
  rpe?: number | null;
  /** The set's own lifter (partner mode); null for an older set = the session's owner. */
  userId?: string | null;
  /** The routine's plan for this set; null for a free lift or a set logged before these existed. */
  targetReps?: number | null;
  targetWeightLb?: number | null;
  /** 0-based block in the routine and position in its flattened steps. */
  blockIndex?: number | null;
  stepIndex?: number | null;
  timestamp: string;
  exercise?: {
    name: string;
    muscleGroup: string;
    accessory: string;
  };
}

export interface HeartRateZones {
  lowerBounds: [number, number, number, number];
}

export interface HeartRateLive {
  bpm: number;
  zone: number;
  zoneName: string;
  source: string;
  sensorName?: string | null;
  userId?: string | null;
  updatedAt: string;
  expiresInMs?: number;
}

export interface HeartRateSummary {
  averageBpm: number;
  peakBpm: number;
  sampleCount: number;
  monitoredMs: number;
  zoneMs: number[];
  zones?: HeartRateZones | null;
}

export interface WorkoutSession {
  id: string;
  userId: string;
  templateId?: string | null;
  startedAt: string;
  completedAt?: string | null;
  totalVolume: number;
  template?: { name: string } | null;
  setLogs?: SetLogEntry[];
  heartRateSummary?: HeartRateSummary | null;
}

export interface CableTelemetry {
  position: number;
  velocity: number;
  load_lb: number;
}

export interface TelemetryFrame {
  type: 'telemetry';
  mode: 'CUSTOM' | 'STOCK';
  weight_enabled: boolean;
  target_weight_lb: number;
  applied_resistance_lb: number;
  profile_mode: DynamicMode;
  modifier_pct: number;
  rep_count: number;
  accessory: AccessoryType;
  left_cable: CableTelemetry;
  right_cable: CableTelemetry;
  arm_positions: {
    height: { left: number; right: number };
    rotation: { left: number; right: number; left_unlocked?: boolean; right_unlocked?: boolean };
    angle: { left: number; right: number };
  };
  /** Set by the server on a frame replayed from its cache rather than just sent by the daemon. */
  snapshot?: boolean;
}

/**
 * A kiosk's answer to this client's step_load (the next step's attachment and weight): sent now, owed until the
 * weight is off, or not loaded (superseded by a newer load, dropped, or refused).
 */
export interface StepLoadStatus {
  type: 'step_load_status';
  id: string | null;
  state: 'sent' | 'owed' | 'superseded' | 'dropped' | 'refused';
  // LOCKED: a locked kiosk sends no load. SET_UNLOGGED: the kiosk holds a step load while the set it shows has
  // reps not logged.
  reason?:
    | 'ENGAGED'
    | 'LINK_LOST'
    | 'NO_MOTOR'
    | 'USER_CHANGED'
    | 'INVALID'
    | 'LOCKED'
    | 'SET_UNLOGGED';
  message: string;
}

export interface SafetyEvent {
  reason: string;
  delta?: number;
  timestamp: number;
}

export interface QueuedWorkout {
  userId: string;
  templateId: string;
  templateName: string;
  description?: string | null;
  blocks: WorkoutBlock[];
  queuedAt: string;
}

export interface SharedSessionState {
  activeUserId: string;
  partnerModeEnabled: boolean;
  partnerUserIds: string[];
  activePartnerIndex: number;
  activeSessionId: string | null;
  activeExerciseId: string | null;
  queuedWorkout: QueuedWorkout | null;
  restTimerEndsAt: number | null;
}

export interface MusicProviderMeta {
  id: string;
  displayName: string;
  configured?: boolean;
  capabilities: {
    supportsConnectDevices: boolean;
    supportsVolumeDucking: boolean;
    supportsPlaylists: boolean;
  };
}

export interface MusicPlaybackState {
  isPlaying: boolean;
  trackName: string;
  artistName: string;
  albumName: string;
  artworkUrl?: string;
  progressMs: number;
  durationMs: number;
  activeDeviceId?: string;
  volumePct?: number;
  isDucked?: boolean;
  isConnected?: boolean;
}

export interface MusicPlaylist {
  id: string;
  name: string;
  uri: string;
  artworkUrl?: string;
  trackCount: number;
}

export interface MusicTrack {
  id: string;
  name: string;
  uri: string;
  artistName: string;
  albumName: string;
  durationMs: number;
  artworkUrl?: string;
}

export interface MusicDevice {
  id: string;
  name: string;
  type: string;
  isActive: boolean;
  volumePct: number;
}

export interface RoutineStep {
  stepIndex: number;
  blockIndex: number;
  blockType: BlockType;
  restSeconds: number;
  setNumber: number;
  totalSetsInItem: number;
  targetReps: number;
  targetWeightLb: number;
  mode: DynamicMode;
  modifierPct: number;
  exerciseId: string;
  /** The routine item's accessory pick, if any. */
  accessory?: AccessoryType | null;
  /** An AUTO item: the weight depends on the lifter (Auto-Adjust), so targetWeightLb is not a fixed plan. */
  autoWeight?: boolean;
}

export interface HomeAssistantEventRecord {
  id: string;
  topic: string;
  payload: Record<string, unknown>;
  mqttDelivered: boolean;
  webhookDelivered: boolean;
  timestamp: string;
}

export interface HomeAssistantBusStatus {
  mqttConfigured: boolean;
  mqttConnected: boolean;
  mqttBrokerUrl?: string;
  mqttUsername?: string;
  hasMqttPassword?: boolean;
  mqttTopicPrefix: string;
  mqttDiscoveryEnabled?: boolean;
  discoveryPublished?: boolean;
  lastMqttError: string | null;
  webhookConfigured: boolean;
  webhookUrl?: string;
  hasWebhookToken?: boolean;
  haRestConfigured?: boolean;
  haUrl?: string;
  hasHaToken?: boolean;
  recentEvents: HomeAssistantEventRecord[];
}

export interface HomeAssistantMediaPlayer {
  entityId: string;
  friendlyName: string;
  state: string;
  volumePct: number | null;
}

export interface MusicProviderConfigs {
  plexamp: {
    plexampUrl: string;
    plexServerUrl: string;
    hasPlexToken: boolean;
    configured: boolean;
  };
  youtube_music: {
    apiUrl: string;
    hasAuthToken: boolean;
    haEntityId: string;
    configured: boolean;
  };
  apple_music: {
    hasDeveloperToken: boolean;
    hasMusicUserToken: boolean;
    haEntityId: string;
    configured: boolean;
  };
  amazon_music: {
    haEntityId: string;
    configured: boolean;
  };
}

export interface OverloadSuggestion {
  ready: boolean;
  recommendedBumpLb: number;
  recommendedWeightLb: number;
  lastWeightLb: number | null;
  lastReps: number | null;
  reason: string;
}

export interface VbtMetrics {
  currentVelocity: number;
  peakSetVelocity: number;
  lastRepPeakVelocity: number;
  velocityDropPct: number;
  fatigueAlert: boolean;
}

export interface SymmetryMetrics {
  positionDelta: number;
  signedBalance: number;
  leftLoadPct: number;
  rightLoadPct: number;
  status: 'balanced' | 'drift' | 'critical';
}

export type CoachVoiceMode = 'STANDARD' | 'ECCENTRIC' | 'CHAINS' | 'SPOTTER' | 'BURNOUT';

export interface CoachSuggestedAction {
  type:
    | 'set_weight_delta'
    | 'set_weight_target'
    | 'set_mode'
    | 'next_exercise'
    | 'prev_exercise'
    | 'select_exercise'
    | 'skip_rest'
    | 'complete_set'
    | 'set_weight_enabled'
    | 'toggle_weight';
  deltaLb?: number;
  targetLb?: number;
  mode?: CoachVoiceMode;
  exerciseQuery?: string;
  enabled?: boolean;
  label: string;
}

export interface AiCoachPublicConfig {
  provider: 'local' | 'openai' | 'anthropic' | 'gemini' | 'ollama';
  model: string;
  hasApiKey: boolean;
  keyHint: string | null;
  baseUrl: string | null;
  defaultModels?: Record<string, string>;
  supportedProviders: Array<{ id: string; label: string }>;
}

export interface SessionPrHit {
  exerciseId: string;
  exerciseName: string;
  oneRepMaxEstLb: number;
  maxWeightLb: number;
}

export interface MuscleGroupVolumeItem {
  muscleGroup: string;
  volumeLb: number;
  sets: number;
  pct: number;
}

export interface WorkoutSummaryData {
  sessionId: string;
  userId: string;
  sessionName: string;
  startedAt: string;
  completedAt: string;
  durationSeconds: number;
  totalVolumeLb: number;
  totalSets: number;
  totalReps: number;
  avgRpe: number | null;
  prsHit: SessionPrHit[];
  muscleBreakdown: MuscleGroupVolumeItem[];
}
