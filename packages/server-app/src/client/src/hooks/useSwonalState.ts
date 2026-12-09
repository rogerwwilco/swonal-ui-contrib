import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AccessoryType,
  DynamicMode,
  Exercise,
  HeartRateLive,
  modeSupportsModifier,
  MusicDevice,
  MusicPlaybackState,
  MusicPlaylist,
  MusicProviderMeta,
  MusicTrack,
  OverloadSuggestion,
  PersonalRecord,
  RoutineStep,
  SafetyEvent,
  SessionPrHit,
  SharedSessionState,
  StepLoadStatus,
  SymmetryMetrics,
  TelemetryFrame,
  UserProfile,
  VbtMetrics,
  WorkoutBlock,
  WorkoutSession,
  WorkoutSummaryData,
  WorkoutTemplate,
} from '../types';
import { resolveAccessory } from '../utils/accessories';
import { soundEngine } from '../utils/soundEngine';
import { dynamicModeDefaultPct, hexToRgba, WeightUnit } from '../utils/units';
import {
  BOOTSTRAP_SLOW_THRESHOLD_MS,
  BOOTSTRAP_TIMEOUT_MS,
  BootstrapState,
  completeBootstrapLoad,
  failBootstrapLoad,
  formatBootstrapError,
  INITIAL_BOOTSTRAP_STATE,
  markBootstrapSlow,
  pickInitialExerciseId,
  startBootstrapLoad,
} from '../utils/bootstrapState';
import { nextFreeLiftExercise } from '../utils/freeLiftNavigation';
import { findMissingExerciseId } from '../utils/missingExercise';
import { endOfSetCueDelayMs, type LoggedSetMark, repCueFor, repCueTarget } from '../utils/repCues';
import { applyCompletedSession } from '../utils/routineList';
import { restFieldForStep, setPlanForStep } from '../utils/setPlan';
import {
  finishFailedNotice,
  FINISH_UNREACHABLE,
  LastLoadWasApp,
  LOAD_NOT_SENT,
  NEXT_LOAD_NOT_SENT,
  NOT_CONNECTED,
  refusalNotice,
  setAccessoryMessage,
  setWeightMessage,
  START_UNREACHABLE,
  startFailedNotice,
  isStepLoadRefusal,
  stepChangeClearsStepLoadRefusal,
  stepLoadMessage,
  stepLoadAnswerEffect,
  WeightLoad,
} from '../utils/motorCommands';
import {
  autoLogReps,
  decideRepsToLog,
  InFlightSlot,
  isLoggedForCurrentSet,
  isRepConfirmForSet,
  isRoutineStillCurrent,
  isWorkoutEnded,
  loggedSetOutcome,
  LogSetResult,
  RepConfirmRequest,
  repCountGuard,
  recordSessionPr,
  resetRepsIfSameSet,
  SessionPrEntry,
  SetRepTracker,
  setKeyOf,
  setLogGuard,
  setLogKey,
  singleFlight,
  takeSessionPrs,
  trackSetReps,
} from '../utils/setReps';

interface SpotifySdkPlayer {
  connect: () => Promise<boolean>;
  disconnect: () => void;
  activateElement?: () => Promise<void>;
  addListener: (event: string, cb: (payload: unknown) => void) => void;
}

declare global {
  interface Window {
    Spotify?: {
      Player: new (options: {
        name: string;
        getOAuthToken: (cb: (token: string) => void) => void;
        volume?: number;
      }) => SpotifySdkPlayer;
    };
    onSpotifyWebPlaybackSDKReady?: () => void;
  }
}

const DEFAULT_TELEMETRY: TelemetryFrame = {
  type: 'telemetry',
  mode: 'CUSTOM',
  weight_enabled: false,
  target_weight_lb: 45,
  applied_resistance_lb: 0,
  profile_mode: 'standard',
  modifier_pct: 0,
  rep_count: 0,
  accessory: 'HANDLES',
  left_cable: { position: 0, velocity: 0, load_lb: 0 },
  right_cable: { position: 0, velocity: 0, load_lb: 0 },
  arm_positions: {
    height: { left: 4, right: 4 },
    rotation: { left: 2, right: 2, left_unlocked: false, right_unlocked: false },
    angle: { left: 1, right: 1 },
  },
};

export function flattenTemplateBlocks(blocks: WorkoutBlock[]): RoutineStep[] {
  const steps: RoutineStep[] = [];
  let stepIndex = 0;

  blocks.forEach((block, blockIndex) => {
    if (!block.items || block.items.length === 0) return;

    if (block.blockType === 'SUPERSET' || block.blockType === 'CIRCUIT') {
      const maxRounds = Math.max(...block.items.map((item) => item.sets));
      for (let round = 1; round <= maxRounds; round += 1) {
        block.items.forEach((item) => {
          if (round <= item.sets) {
            steps.push({
              stepIndex: stepIndex++,
              blockIndex,
              blockType: block.blockType,
              restSeconds: block.restSeconds,
              setNumber: round,
              totalSetsInItem: item.sets,
              targetReps: item.targetReps,
              targetWeightLb: item.targetWeightLb,
              mode: item.mode,
              modifierPct: item.modifierPct,
              exerciseId: item.exerciseId,
              accessory: item.accessory ?? null,
              autoWeight: item.autoWeight === true,
            });
          }
        });
      }
    } else {
      block.items.forEach((item) => {
        for (let setNum = 1; setNum <= item.sets; setNum += 1) {
          steps.push({
            stepIndex: stepIndex++,
            blockIndex,
            blockType: block.blockType,
            restSeconds: block.restSeconds,
            setNumber: setNum,
            totalSetsInItem: item.sets,
            targetReps: item.targetReps,
            targetWeightLb: item.targetWeightLb,
            mode: item.mode,
            modifierPct: item.modifierPct,
            exerciseId: item.exerciseId,
            accessory: item.accessory ?? null,
            autoWeight: item.autoWeight === true,
          });
        }
      });
    }
  });

  return steps;
}

function buildWorkoutSummary(
  session: WorkoutSession,
  prsHit: SessionPrHit[]
): WorkoutSummaryData {
  const logs = session.setLogs ?? [];
  const startedMs = new Date(session.startedAt).getTime();
  const completedIso = session.completedAt ?? new Date().toISOString();
  const completedMs = new Date(completedIso).getTime();
  const durationSeconds = Math.max(0, Math.round((completedMs - startedMs) / 1000));

  const totalReps = logs.reduce((sum, s) => sum + (s.repsCompleted ?? 0), 0);
  const rpeLogs = logs.filter((s) => typeof s.rpe === 'number' && s.rpe !== null);
  const avgRpe =
    rpeLogs.length > 0
      ? Math.round(
          (rpeLogs.reduce((sum, s) => sum + Number(s.rpe), 0) / rpeLogs.length) * 10
        ) / 10
      : null;

  const muscleMap = new Map<string, { volumeLb: number; sets: number }>();
  for (const log of logs) {
    const mg = log.exercise?.muscleGroup || 'Full Body';
    const cur = muscleMap.get(mg) ?? { volumeLb: 0, sets: 0 };
    cur.volumeLb += log.volumeLb ?? 0;
    cur.sets += 1;
    muscleMap.set(mg, cur);
  }
  const totalVol = Math.max(1, session.totalVolume);
  const muscleBreakdown = Array.from(muscleMap.entries())
    .map(([muscleGroup, stats]) => ({
      muscleGroup,
      volumeLb: Math.round(stats.volumeLb),
      sets: stats.sets,
      pct: Math.round((stats.volumeLb / totalVol) * 100),
    }))
    .sort((a, b) => b.volumeLb - a.volumeLb);

  return {
    sessionId: session.id,
    userId: session.userId,
    sessionName: session.template?.name ?? 'Free Lift Session',
    startedAt: session.startedAt,
    completedAt: completedIso,
    durationSeconds,
    totalVolumeLb: Math.round(session.totalVolume),
    totalSets: logs.length,
    totalReps,
    avgRpe,
    prsHit,
    muscleBreakdown,
  };
}

/** How a workout start ended: the server started it, or it didn't (refused or unanswered; the lifter is told). */
export type WorkoutStartOutcome = 'started' | 'failed';

/** A random tag for this page's step_load ids, so two browsers' ids never collide (the counter keeps them apart here). */
const STEP_LOAD_ID_PREFIX = Math.random().toString(36).slice(2, 10);

export function useSwonalState() {
  const [users, setUsers] = useState<UserProfile[]>([]);
  const [serverMode, setServerMode] = useState<'sync-hub' | 'kiosk'>('kiosk');
  const [exercises, setExercises] = useState<Exercise[]>([]);
  // False until the first /api/state load, so an empty list can mean "still loading" or "no exercises".
  const [exercisesLoaded, setExercisesLoaded] = useState(false);
  const [bootstrapState, setBootstrapState] = useState<BootstrapState>(INITIAL_BOOTSTRAP_STATE);
  const bootstrapStateRef = useRef<BootstrapState>(INITIAL_BOOTSTRAP_STATE);
  bootstrapStateRef.current = bootstrapState;
  const bootstrapSeqRef = useRef(0);
  const bootstrapAbortRef = useRef<AbortController | null>(null);
  const bootstrapSlowTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const bootstrapTimeoutTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [templates, setTemplates] = useState<WorkoutTemplate[]>([]);
  const [personalRecords, setPersonalRecords] = useState<PersonalRecord[]>([]);
  const [sessions, setSessions] = useState<WorkoutSession[]>([]);

  const [sessionState, setSessionState] = useState<SharedSessionState>({
    activeUserId: '',
    partnerModeEnabled: false,
    partnerUserIds: [],
    activePartnerIndex: 0,
    activeSessionId: null,
    activeExerciseId: null,
    queuedWorkout: null,
    restTimerEndsAt: null,
  });

  const [telemetry, setTelemetry] = useState<TelemetryFrame>(DEFAULT_TELEMETRY);
  const [daemonConnected, setDaemonConnected] = useState(false);
  const [tonalSyncConnected, setTonalSyncConnected] = useState(false);
  const tonalSyncWsSeqRef = useRef(0);
  const serverModeRef = useRef<'kiosk' | 'sync-hub'>('kiosk');
  const [heartRate, setHeartRate] = useState<HeartRateLive | null>(null);
  const heartRateStaleTimerRef = useRef<number | null>(null);
  const heartRateWsSeqRef = useRef(0);

  const applyHeartRate = useCallback((next: HeartRateLive | null, fromWs = false) => {
    if (fromWs) {
      heartRateWsSeqRef.current += 1;
    }
    if (heartRateStaleTimerRef.current !== null) {
      window.clearTimeout(heartRateStaleTimerRef.current);
      heartRateStaleTimerRef.current = null;
    }
    setHeartRate(next);
    if (next) {
      const ttl =
        typeof next.expiresInMs === 'number' && Number.isFinite(next.expiresInMs)
          ? Math.min(8_000, Math.max(250, Math.round(next.expiresInMs)))
          : 8_000;
      heartRateStaleTimerRef.current = window.setTimeout(() => {
        setHeartRate(null);
        heartRateStaleTimerRef.current = null;
      }, ttl);
    }
  }, []);

  useEffect(() => {
    return () => {
      if (heartRateStaleTimerRef.current !== null) {
        window.clearTimeout(heartRateStaleTimerRef.current);
      }
    };
  }, []);
  const [experimentalModesEnabled, setExperimentalModesEnabledState] = useState(false);
  const experimentalModesSeqRef = useRef(0);
  const [wsConnected, setWsConnected] = useState(false);
  const [safetyEvent, setSafetyEvent] = useState<SafetyEvent | null>(null);
  const [lastPrBanner, setLastPrBanner] = useState<string | null>(null);
  const [soundMuted, setSoundMuted] = useState(false);
  const [demoPipMap, setDemoPipMap] = useState<Record<string, boolean>>({});
  const [overloadSuggestion, setOverloadSuggestion] = useState<OverloadSuggestion | null>(null);
  const [vbtMetrics, setVbtMetrics] = useState<VbtMetrics>({
    currentVelocity: 0,
    peakSetVelocity: 0,
    lastRepPeakVelocity: 0,
    velocityDropPct: 0,
    fatigueAlert: false,
  });
  const currentRepPeakVelRef = useRef<number>(0);
  const firstRepPeakVelRef = useRef<number>(0);
  const lastRepPeakVelRef = useRef<number>(0);
  const liveTelemetryListenersRef = useRef<Set<(frame: TelemetryFrame) => void>>(new Set());

  const subscribeLiveTelemetry = useCallback((listener: (frame: TelemetryFrame) => void) => {
    liveTelemetryListenersRef.current.add(listener);
    return () => {
      liveTelemetryListenersRef.current.delete(listener);
    };
  }, []);

  // Active routine & exercise state
  const [selectedExerciseId, setSelectedExerciseId] = useState<string>('');
  const [activeTemplateName, setActiveTemplateName] = useState<string | null>(null);
  const [routineSteps, setRoutineSteps] = useState<RoutineStep[]>([]);
  const [currentStepIdx, setCurrentStepIdx] = useState<number>(0);
  const [restSecondsRemaining, setRestSecondsRemaining] = useState<number>(0);
  const [lastCompletedWorkoutSummary, setLastCompletedWorkoutSummary] =
    useState<WorkoutSummaryData | null>(null);
  const [repConfirm, setRepConfirm] = useState<RepConfirmRequest | null>(null);
  // A workout start or finish whose request is out. It only greys the buttons that would start, finish, move the
  // step or log a set meanwhile; the server decides what the request does.
  const [busy, setBusy] = useState<'start' | 'finish' | null>(null);
  // Finishes waiting on /complete: the routine is still shown, but a set logged or a step taken meanwhile must not
  // move it on and ask for the next step's load (the seq the finish bumped would let it).
  const finishesInFlightRef = useRef(0);
  // Starts waiting on POST /api/sessions: the old routine is still shown, but a set logged (the weight-off auto-log,
  // a voice "complete set") or a step taken meanwhile must not move it on, or the start's reply would find the seq
  // moved and leave the old routine shown over the new workout's session.
  const startsInFlightRef = useRef(0);
  // What the lifter is told about a motor change the kiosk owes or the server refused, or a start or finish that
  // failed.
  const [motorNotice, setMotorNotice] = useState<string | null>(null);
  const motorNoticeTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  // The step_load id a shown notice is about, so the step load going out later clears that notice and no other.
  const motorNoticeStepLoadIdRef = useRef<string | null>(null);
  // The notice kept until the step changes (a step's load that was refused and nothing loads later), or null. A
  // passing notice shown over it gives way to it again when it clears.
  const motorNoticeStickyRef = useRef<string | null>(null);
  // App loads sent flagged so far (appLoadSeqRef), when the kept notice was shown and when the last step change was
  // handled: a step change clears only a kept notice about loads sent before it (stepChangeClearsStepLoadRefusal).
  const appLoadSeqRef = useRef(0);
  const motorNoticeStickySeqRef = useRef(0);
  const appLoadSeqAtStepChangeRef = useRef(0);
  // Whether the server that served this page holds step loads (its daemon_status says stepLoads): a kiosk does.
  // server-app (and an older kiosk) doesn't: the app's loads then go to it as flagged set_accessory and set_weight,
  // refused while the weight is on and never sent later.
  const stepLoadsSupportedRef = useRef(false);
  // Whether the last set_weight and the last set_accessory this client sent were each an app-made one sent flagged
  // (not the lifter's own pick), so a refusal of it says the step's load was not loaded rather than "turn the weight
  // off first". Kept per command: a tap of one kind doesn't take the refusal of the step's load of the other.
  const lastLoadWasAppRef = useRef<LastLoadWasApp>({ set_weight: false, set_accessory: false });
  // The id of this client's newest step_load: only its answers are shown (an older one's are out of date).
  const lastStepLoadIdRef = useRef<string | null>(null);
  const stepLoadCounterRef = useRef(0);
  const sessionPrsRef = useRef<SessionPrEntry[]>([]);
  // Bumped by each startWorkoutTemplate, and whenever the routine moves on (a step change, a free
  // lift, the end), so a start whose session request is still running doesn't apply its first
  // step's attachment and weight over what the lifter has moved on to.
  const workoutStartSeqRef = useRef(0);
  // Bumped by each lifter switch, so a switch whose records are still loading doesn't load its lifter's
  // weight after a newer switch to another lifter.
  const switchUserSeqRef = useRef(0);

  // Music state
  const [musicProviders, setMusicProviders] = useState<MusicProviderMeta[]>([]);
  const [musicState, setMusicState] = useState<MusicPlaybackState>({
    isPlaying: false,
    trackName: 'Music Service Not Connected',
    artistName: 'Connect a music service to play',
    albumName: '',
    progressMs: 0,
    durationMs: 0,
    volumePct: 72,
    isConnected: false,
  });
  const [playlists, setPlaylists] = useState<MusicPlaylist[]>([]);
  const [favoritePlaylistIds, setFavoritePlaylistIds] = useState<string[]>([]);
  const [devices, setDevices] = useState<MusicDevice[]>([]);
  const [musicError, setMusicError] = useState<string | null>(null);
  const [webPlayerEnabled, setWebPlayerEnabledState] = useState<boolean>(() => {
    if (typeof window === 'undefined') return false;
    return window.localStorage.getItem('swonal_web_player_enabled') === '1';
  });
  const [webPlayerReady, setWebPlayerReady] = useState(false);
  const [webPlayerDeviceId, setWebPlayerDeviceId] = useState<string | null>(null);
  const spotifyPlayerRef = useRef<SpotifySdkPlayer | null>(null);

  const setWebPlayerEnabled = useCallback((enabled: boolean) => {
    setWebPlayerEnabledState(enabled);
    if (typeof window !== 'undefined') {
      if (enabled) {
        window.localStorage.setItem('swonal_web_player_enabled', '1');
      } else {
        window.localStorage.removeItem('swonal_web_player_enabled');
      }
    }
  }, []);

  const wsRef = useRef<WebSocket | null>(null);
  const prevRepCountRef = useRef<number>(0);
  const prevWeightEnabledRef = useRef<boolean>(false);
  const prevCountdownTickRef = useRef<number>(0);
  const autoLogCallbackRef = useRef<(reps: number) => void>(() => {});
  const telemetryRef = useRef<TelemetryFrame>(DEFAULT_TELEMETRY);
  const lastTelemetryCommitMsRef = useRef<number>(0);

  const activeUser = useMemo(
    () => users.find((u) => u.id === sessionState.activeUserId) ?? users[0] ?? null,
    [users, sessionState.activeUserId]
  );

  const activeUnit: WeightUnit = activeUser?.weightUnit === 'KG' ? 'KG' : 'LB';
  const activeProviderId = activeUser?.preferredMusicProvider || 'spotify';
  const showDemoPip = activeUser ? (demoPipMap[activeUser.id] ?? true) : true;

  const currentStep: RoutineStep | null = useMemo(() => {
    if (routineSteps.length === 0) return null;
    return routineSteps[Math.min(currentStepIdx, routineSteps.length - 1)] ?? null;
  }, [routineSteps, currentStepIdx]);

  const activeExercise = useMemo(() => {
    const targetId = currentStep?.exerciseId || selectedExerciseId;
    if (targetId) {
      // Never substitute another exercise for a missing/deleted one: sets would be logged against
      // the wrong movement. Returning null blocks logging until a valid exercise is chosen.
      return exercises.find((e) => e.id === targetId) ?? null;
    }
    return exercises[0] ?? null;
  }, [exercises, currentStep, selectedExerciseId]);

  // The step's (or selection's) exercise id when it isn't in the library (deleted, or a routine from
  // another install). Null while exercises are still loading.
  const missingExerciseId = useMemo(
    () => findMissingExerciseId(exercises, currentStep?.exerciseId || selectedExerciseId, exercisesLoaded),
    [exercises, exercisesLoaded, currentStep, selectedExerciseId]
  );
  // The attachment the active exercise uses: the current routine item's pick, else the exercise's own.
  const activeAccessory: AccessoryType | null = useMemo(() => {
    if (!activeExercise) return null;
    const step = currentStep?.exerciseId === activeExercise.id ? currentStep : null;
    return resolveAccessory(activeExercise.accessory, step?.accessory);
  }, [activeExercise, currentStep]);

  const activeExercisePr = useMemo(() => {
    if (!activeExercise) return null;
    return personalRecords.find((pr) => pr.exerciseId === activeExercise.id) ?? null;
  }, [personalRecords, activeExercise]);

  // COMPLETED REPS for the current set. Unlike telemetry.rep_count it is kept after the weight
  // turns off (the V1 board zeroes its counter in that frame) until the set is logged.
  const setRepTrackerRef = useRef(new SetRepTracker());
  const setRepCountRef = useRef(0);
  const [setRepCount, setSetRepCount] = useState(0);
  const setKey = setKeyOf({
    userId: activeUser?.id,
    stepIdx: currentStepIdx,
    exerciseId: activeExercise?.id,
  });
  const setKeyRef = useRef(setKey);
  setKeyRef.current = setKey;
  // The target the rep cues count toward (repCues.ts): the routine step's, as for the weight-off
  // auto-log; none in Free Lift.
  const repCueTargetRef = useRef<number | null>(null);
  repCueTargetRef.current = activeTemplateName && currentStep ? currentStep.targetReps : null;
  // The set a log just used up (this client's, or a matching `set_logged`): until the step advances,
  // reps counted on it get no countdown cues (repCueTarget).
  const loggedSetMarkRef = useRef<LoggedSetMark | null>(null);
  // When (performance.now()) the weight-off cue last played: a set-complete or PR chime right after
  // it waits for it to end (endOfSetCueDelayMs).
  const weightOffCueAtRef = useRef<number | null>(null);
  // For matching `set_logged` broadcasts against the current set (the WS handler is created once).
  const loggedSetMatchRef = useRef({ sessionId: sessionState.activeSessionId, exerciseId: activeExercise?.id });
  loggedSetMatchRef.current = { sessionId: sessionState.activeSessionId, exerciseId: activeExercise?.id };
  const publishSetReps = useCallback((reps: number) => {
    if (reps === setRepCountRef.current) return;
    setRepCountRef.current = reps;
    setSetRepCount(reps);
  }, []);
  /** Start the next set's rep count at 0 (set logged, reps reset, workout ended, exercise changed). */
  const resetSetReps = useCallback(() => {
    setRepTrackerRef.current.reset();
    publishSetReps(setRepTrackerRef.current.setReps);
  }, [publishSetReps]);
  useEffect(() => {
    // New user, routine step or exercise: a new set (the tracker also notices on the next frame).
    // An open "No reps counted" prompt was about the previous set, so close it.
    resetSetReps();
    setRepConfirm(null);
  }, [setKey, resetSetReps]);
  // The step shown, without the lifter: a lifter switch leaves the step, and a refused load of it, as they were.
  const stepKey = `${currentStepIdx}:${activeExercise?.id ?? 'none'}`;
  useEffect(() => {
    // New routine step or exercise: a notice that the previous step's load was refused no longer holds (not one
    // about this step's own loads, refused before this effect ran).
    if (
      motorNoticeStickyRef.current &&
      stepChangeClearsStepLoadRefusal(motorNoticeStickySeqRef.current, appLoadSeqAtStepChangeRef.current)
    ) {
      motorNoticeStickyRef.current = null;
      // A passing notice shown over it clears on its own timer.
      if (!motorNoticeTimerRef.current) setMotorNotice(null);
    }
    appLoadSeqAtStepChangeRef.current = appLoadSeqRef.current;
  }, [stepKey]);
  // The shared session as last reported by the server (bootstrap or `session_state`).
  const sharedSessionIdRef = useRef<string | null>(null);
  /**
   * Apply a new shared session id. A workout completed or replaced, here or by another client, ends
   * the current set: its held reps and any open prompt belong to the old workout. A first Free Lift
   * session appearing keeps them (`isWorkoutEnded`).
   */
  const applySharedSessionId = useCallback(
    (nextSessionId: string | null | undefined) => {
      if (isWorkoutEnded(sharedSessionIdRef.current, nextSessionId)) {
        resetSetReps();
        setRepConfirm(null);
      }
      sharedSessionIdRef.current = nextSessionId ?? null;
    },
    [resetSetReps]
  );

  const symmetryMetrics: SymmetryMetrics = useMemo(() => {
    const leftPos = telemetry.left_cable.position ?? 0;
    const rightPos = telemetry.right_cable.position ?? 0;
    const positionDelta = Math.abs(leftPos - rightPos);
    const signedBalance = rightPos - leftPos;
    const leftLoad = telemetry.left_cable.load_lb ?? 0;
    const rightLoad = telemetry.right_cable.load_lb ?? 0;
    const totalLoad = leftLoad + rightLoad;
    const leftLoadPct = totalLoad > 0 ? Math.round((leftLoad / totalLoad) * 100) : 50;
    const rightLoadPct = totalLoad > 0 ? 100 - leftLoadPct : 50;
    const status =
      positionDelta > 28 ? 'critical' : positionDelta > 12 ? 'drift' : 'balanced';
    return { positionDelta, signedBalance, leftLoadPct, rightLoadPct, status };
  }, [telemetry.left_cable, telemetry.right_cable]);

  useEffect(() => {
    if (!activeUser?.id || !activeExercise?.id) {
      setOverloadSuggestion(null);
      return;
    }
    let cancelled = false;
    void fetch(`/api/overload/${activeUser.id}/${activeExercise.id}`)
      .then((r) => (r.ok ? r.json() : null))
      .then((data) => {
        if (!cancelled && data) setOverloadSuggestion(data as OverloadSuggestion);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [activeUser?.id, activeExercise?.id, personalRecords.length, sessions.length]);

  useEffect(() => {
    const avgVel =
      (Math.abs(telemetry.left_cable.velocity ?? 0) +
        Math.abs(telemetry.right_cable.velocity ?? 0)) /
      2;

    if (!telemetry.weight_enabled || telemetry.rep_count === 0) {
      if (!telemetry.weight_enabled) {
        currentRepPeakVelRef.current = 0;
        firstRepPeakVelRef.current = 0;
        lastRepPeakVelRef.current = 0;
      }
      if (avgVel > currentRepPeakVelRef.current) {
        currentRepPeakVelRef.current = avgVel;
      }
      setVbtMetrics((prev) => {
        const nextPeak = Math.max(telemetry.weight_enabled ? prev.peakSetVelocity : 0, avgVel);
        const nextDrop = telemetry.weight_enabled ? prev.velocityDropPct : 0;
        const nextAlert = telemetry.weight_enabled ? prev.fatigueAlert : false;
        if (
          prev.currentVelocity === avgVel &&
          prev.peakSetVelocity === nextPeak &&
          prev.velocityDropPct === nextDrop &&
          prev.fatigueAlert === nextAlert
        ) {
          return prev;
        }
        return {
          ...prev,
          currentVelocity: avgVel,
          peakSetVelocity: nextPeak,
          velocityDropPct: nextDrop,
          fatigueAlert: nextAlert,
        };
      });
      return;
    }

    if (avgVel > currentRepPeakVelRef.current) {
      currentRepPeakVelRef.current = avgVel;
    }
    setVbtMetrics((prev) => {
      const nextPeak = Math.max(prev.peakSetVelocity, avgVel);
      if (prev.currentVelocity === avgVel && prev.peakSetVelocity === nextPeak) {
        return prev;
      }
      return {
        ...prev,
        currentVelocity: avgVel,
        peakSetVelocity: nextPeak,
      };
    });
  }, [telemetry.weight_enabled, telemetry.rep_count, telemetry.left_cable.velocity, telemetry.right_cable.velocity]);

  // Apply adaptive theme + per-user dynamic accent CSS variables
  useEffect(() => {
    if (!activeUser) return;
    const root = document.documentElement;
    const resolvedTheme =
      activeUser.themeMode === 'system'
        ? window.matchMedia('(prefers-color-scheme: light)').matches
          ? 'light'
          : 'dark'
        : activeUser.themeMode;

    root.setAttribute('data-theme', resolvedTheme);
    root.style.setProperty('--accent-primary', activeUser.accentColor);
    root.style.setProperty('--accent-glow', hexToRgba(activeUser.accentColor, 0.35));
    root.style.setProperty('--accent-muted', hexToRgba(activeUser.accentColor, 0.15));
  }, [activeUser]);

  const sendWs = useCallback((payload: Record<string, unknown>) => {
    if (wsRef.current && wsRef.current.readyState === WebSocket.OPEN) {
      wsRef.current.send(JSON.stringify(payload));
    }
  }, []);

  /**
   * Shows [notice] for a few seconds; [stepLoadId] when it is about that step load (see stepLoadStatusNotice).
   * [untilStepChanges]: kept until the step changes (or another kept notice replaces it) instead; a passing
   * notice shown meanwhile gives way to it again after its few seconds.
   */
  const showMotorNotice = useCallback((notice: string, stepLoadId: string | null = null, untilStepChanges = false) => {
    if (motorNoticeTimerRef.current) clearTimeout(motorNoticeTimerRef.current);
    motorNoticeTimerRef.current = null;
    motorNoticeStepLoadIdRef.current = stepLoadId;
    setMotorNotice(notice);
    if (untilStepChanges) {
      motorNoticeStickyRef.current = notice;
      motorNoticeStickySeqRef.current = appLoadSeqRef.current;
      return;
    }
    motorNoticeTimerRef.current = setTimeout(() => {
      motorNoticeTimerRef.current = null;
      motorNoticeStepLoadIdRef.current = null;
      setMotorNotice(motorNoticeStickyRef.current);
    }, 5000);
  }, []);
  useEffect(
    () => () => {
      if (motorNoticeTimerRef.current) clearTimeout(motorNoticeTimerRef.current);
    },
    []
  );

  /**
   * Asks for a step's attachment and weight (either may be null): the app's own loads all go out this way, and
   * this client never turns the weight off for one. A kiosk sends it while the weight is off and owes it while the
   * weight is on; [userId]: the lifter it is for, so the kiosk drops it if another lifter is active by then.
   * server-app gets the two loads flagged and refuses them while the weight is on: the lifter is told the step's
   * load was not loaded. Either way this client keeps no load of its own: it is never resent (a reconnect sends
   * nothing). False when the socket is closed (nothing was sent).
   */
  const sendStepIntent = useCallback(
    (accessory: AccessoryType | null, load: WeightLoad | null, userId?: string): boolean => {
      const ws = wsRef.current;
      if (!ws || ws.readyState !== WebSocket.OPEN) return false;
      // A Docker Sync Hub has no local motor daemon; workouts are queued for the Tonal kiosk instead,
      // so treat app-made motor loads as an accepted no-op when the socket is open (never LINK_LOST
      // or LOAD_NOT_SENT).
      if (serverModeRef.current === 'sync-hub') return true;
      if (!accessory && !load) return true;
      if (stepLoadsSupportedRef.current) {
        stepLoadCounterRef.current += 1;
        const id = `${STEP_LOAD_ID_PREFIX}-${stepLoadCounterRef.current}`;
        lastStepLoadIdRef.current = id;
        ws.send(JSON.stringify(stepLoadMessage(id, userId, accessory, load)));
        return true;
      }
      // server-app or an older kiosk: flagged, so it refuses them under load instead of turning the weight off.
      lastStepLoadIdRef.current = null;
      if (accessory) lastLoadWasAppRef.current.set_accessory = true;
      if (load) lastLoadWasAppRef.current.set_weight = true;
      appLoadSeqRef.current += 1;
      if (accessory) ws.send(JSON.stringify(setAccessoryMessage(accessory, true)));
      if (load) ws.send(JSON.stringify(setWeightMessage(load.weightLb, load.mode, load.modifierPct, true)));
      return true;
    },
    []
  );

  const refreshBootstrap = useCallback(async () => {
    const seq = ++bootstrapSeqRef.current;
    const wsSeqAtStart = heartRateWsSeqRef.current;
    const tonalSyncSeqAtStart = tonalSyncWsSeqRef.current;
    const expSeqBefore = experimentalModesSeqRef.current;
    bootstrapAbortRef.current?.abort();
    if (bootstrapSlowTimerRef.current) {
      clearTimeout(bootstrapSlowTimerRef.current);
      bootstrapSlowTimerRef.current = null;
    }
    if (bootstrapTimeoutTimerRef.current) {
      clearTimeout(bootstrapTimeoutTimerRef.current);
      bootstrapTimeoutTimerRef.current = null;
    }

    const controller = new AbortController();
    bootstrapAbortRef.current = controller;
    setBootstrapState((prev) => startBootstrapLoad(prev));

    bootstrapSlowTimerRef.current = setTimeout(() => {
      if (bootstrapSeqRef.current === seq) {
        setBootstrapState((prev) => markBootstrapSlow(prev));
      }
    }, BOOTSTRAP_SLOW_THRESHOLD_MS);

    bootstrapTimeoutTimerRef.current = setTimeout(() => {
      if (bootstrapSeqRef.current === seq) {
        controller.abort();
      }
    }, BOOTSTRAP_TIMEOUT_MS);

    try {
      const resp = await fetch('/api/state', { signal: controller.signal });
      if (bootstrapSeqRef.current !== seq) return;
      if (!resp.ok) {
        setBootstrapState((prev) => failBootstrapLoad(prev, formatBootstrapError(null, resp.status)));
        return;
      }
      const data = (await resp.json()) as {
        serverMode?: 'sync-hub' | 'kiosk';
        users: UserProfile[];
        exercises: Exercise[];
        templates: WorkoutTemplate[];
        sessionState: SharedSessionState;
        daemonConnected: boolean;
        tonalSyncConnected?: boolean;
        heartRate?: HeartRateLive | null;
        experimentalModesEnabled?: boolean;
      };
      if (bootstrapSeqRef.current !== seq) return;
      const nextServerMode = data.serverMode === 'sync-hub' ? 'sync-hub' : 'kiosk';
      serverModeRef.current = nextServerMode;
      setServerMode(nextServerMode);
      setUsers(data.users);
      setExercises(data.exercises);
      setExercisesLoaded(true);
      setTemplates(data.templates);
      applySharedSessionId(data.sessionState?.activeSessionId);
      setSessionState(data.sessionState);
      setDaemonConnected(data.daemonConnected);
      if (typeof data.tonalSyncConnected === 'boolean' && tonalSyncWsSeqRef.current === tonalSyncSeqAtStart) {
        setTonalSyncConnected(data.tonalSyncConnected);
      }
      if (data.heartRate !== undefined && heartRateWsSeqRef.current === wsSeqAtStart) {
        applyHeartRate(data.heartRate ?? null, false);
      }
      if (experimentalModesSeqRef.current === expSeqBefore) {
        setExperimentalModesEnabledState(Boolean(data.experimentalModesEnabled));
      }

      if (data.exercises.length > 0) {
        setSelectedExerciseId((prev) => pickInitialExerciseId(prev, data.exercises));
      }
      setBootstrapState((prev) => completeBootstrapLoad(prev));
    } catch (err) {
      if (bootstrapSeqRef.current !== seq) return;
      setBootstrapState((prev) => failBootstrapLoad(prev, formatBootstrapError(err)));
    } finally {
      if (bootstrapSeqRef.current === seq) {
        if (bootstrapSlowTimerRef.current) {
          clearTimeout(bootstrapSlowTimerRef.current);
          bootstrapSlowTimerRef.current = null;
        }
        if (bootstrapTimeoutTimerRef.current) {
          clearTimeout(bootstrapTimeoutTimerRef.current);
          bootstrapTimeoutTimerRef.current = null;
        }
        if (bootstrapAbortRef.current === controller) {
          bootstrapAbortRef.current = null;
        }
      }
    }
  }, [applySharedSessionId, applyHeartRate]);

  const refreshUserHistory = useCallback(async (userId: string) => {
    if (!userId) return;
    const [prsResp, sessResp] = await Promise.all([
      fetch(`/api/prs/${encodeURIComponent(userId)}`),
      fetch(`/api/sessions?userId=${encodeURIComponent(userId)}`),
    ]);
    if (prsResp.ok) setPersonalRecords(await prsResp.json());
    if (sessResp.ok) setSessions(await sessResp.json());
  }, []);

  const refreshMusic = useCallback(async (userId: string, providerId: string) => {
    if (!userId) return;
    const qs = `userId=${encodeURIComponent(userId)}`;
    const [provResp, stateResp, plResp, devResp, favResp] = await Promise.all([
      fetch('/api/music/providers'),
      fetch(`/api/music/${encodeURIComponent(providerId)}/state?${qs}`),
      fetch(`/api/music/${encodeURIComponent(providerId)}/playlists?${qs}`),
      fetch(`/api/music/${encodeURIComponent(providerId)}/devices?${qs}`),
      fetch(`/api/music/favorites?${qs}`),
    ]);
    if (provResp.ok) setMusicProviders(await provResp.json());
    if (stateResp.ok) setMusicState(await stateResp.json());
    if (plResp.ok) setPlaylists(await plResp.json());
    if (devResp.ok) setDevices(await devResp.json());
    if (favResp.ok) {
      const favData = (await favResp.json()) as { playlistIds?: string[] };
      setFavoritePlaylistIds(favData.playlistIds ?? []);
    }
  }, []);

  const refreshMusicNow = useCallback(async () => {
    if (!activeUser?.id) return;
    await refreshMusic(activeUser.id, activeProviderId);
  }, [activeUser?.id, activeProviderId, refreshMusic]);

  const toggleFavoritePlaylist = useCallback(
    async (playlistId: string) => {
      if (!activeUser?.id) return;
      const resp = await fetch('/api/music/favorites/toggle', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: activeUser.id, playlistId }),
      });
      if (resp.ok) {
        const data = (await resp.json()) as { playlistIds?: string[] };
        setFavoritePlaylistIds(data.playlistIds ?? []);
      }
    },
    [activeUser?.id]
  );

  useEffect(() => {
    void refreshBootstrap();
    return () => {
      bootstrapSeqRef.current += 1;
      bootstrapAbortRef.current?.abort();
      bootstrapAbortRef.current = null;
      if (bootstrapSlowTimerRef.current) {
        clearTimeout(bootstrapSlowTimerRef.current);
        bootstrapSlowTimerRef.current = null;
      }
      if (bootstrapTimeoutTimerRef.current) {
        clearTimeout(bootstrapTimeoutTimerRef.current);
        bootstrapTimeoutTimerRef.current = null;
      }
    };
  }, [refreshBootstrap]);

  useEffect(() => {
    if (wsConnected && !exercisesLoaded) {
      void refreshBootstrap();
    }
  }, [wsConnected, exercisesLoaded, refreshBootstrap]);

  useEffect(() => {
    if (activeUser?.id) {
      void refreshUserHistory(activeUser.id);
      void refreshMusic(activeUser.id, activeProviderId);
      const uid = activeUser.id;
      void fetch(`/api/users/${encodeURIComponent(uid)}/demo-pip`)
        .then((r) => (r.ok ? r.json() : null))
        .then((data: { enabled?: boolean } | null) => {
          if (typeof data?.enabled === 'boolean') {
            setDemoPipMap((prev) => ({ ...prev, [uid]: data.enabled! }));
          }
        })
        .catch(() => {});
    }
  }, [activeUser?.id, activeProviderId, refreshUserHistory, refreshMusic]);

  // Live Rest Timer ticker + 3-2-1 audio cue
  useEffect(() => {
    const updateTimer = () => {
      if (!sessionState.restTimerEndsAt) {
        setRestSecondsRemaining(0);
        prevCountdownTickRef.current = 0;
        return;
      }
      const rem = Math.max(0, Math.ceil((sessionState.restTimerEndsAt - Date.now()) / 1000));
      setRestSecondsRemaining(rem);
      if (rem > 0 && rem <= 3 && rem !== prevCountdownTickRef.current) {
        prevCountdownTickRef.current = rem;
        soundEngine.playCountdownTick(false);
      } else if (rem === 0 && prevCountdownTickRef.current > 0) {
        prevCountdownTickRef.current = 0;
        soundEngine.playCountdownTick(true);
        sendWs({ type: 'skip_rest_timer' });
      }
    };
    updateTimer();
    const timer = setInterval(updateTimer, 250);
    return () => clearInterval(timer);
  }, [sessionState.restTimerEndsAt, sendWs]);

  const refreshPlaybackState = useCallback(async (userId: string, providerId: string) => {
    if (!userId) return;
    const qs = `userId=${encodeURIComponent(userId)}`;
    try {
      const resp = await fetch(`/api/music/${encodeURIComponent(providerId)}/state?${qs}`);
      if (resp.ok) {
        setMusicState(await resp.json());
      }
    } catch {
      // Ignore transient network errors during periodic state polling
    }
  }, []);

  // Periodic music progress refresh when playing (only poll playback state, not playlists/devices)
  useEffect(() => {
    if (!musicState.isPlaying || !activeUser?.id) return;
    const iv = setInterval(() => {
      void refreshPlaybackState(activeUser.id, activeProviderId);
    }, 2000);
    return () => clearInterval(iv);
  }, [musicState.isPlaying, activeUser?.id, activeProviderId, refreshPlaybackState]);

  // Keep latest callbacks/IDs in refs so WebSocket stays connected without tearing down on user switch
  const activeUserIdRef = useRef<string | undefined>(activeUser?.id);
  const activeProviderIdRef = useRef<string>(activeProviderId);
  const refreshBootstrapRef = useRef(refreshBootstrap);
  const refreshMusicRef = useRef(refreshMusic);
  const refreshUserHistoryRef = useRef(refreshUserHistory);
  activeUserIdRef.current = activeUser?.id;
  activeProviderIdRef.current = activeProviderId;
  refreshBootstrapRef.current = refreshBootstrap;
  refreshMusicRef.current = refreshMusic;
  refreshUserHistoryRef.current = refreshUserHistory;

  // WebSocket hub connection (connects once on mount)
  useEffect(() => {
    let closed = false;
    let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
    let pingTimer: ReturnType<typeof setInterval> | null = null;

    const connect = () => {
      if (closed) return;
      const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      const ws = new WebSocket(`${proto}//${window.location.host}/ws`);
      wsRef.current = ws;

      ws.onopen = () => {
        setWsConnected(true);
        ws.send(JSON.stringify({ type: 'ping' }));
        if (bootstrapStateRef.current.status === 'error') {
          void refreshBootstrapRef.current();
        }
        pingTimer = setInterval(() => {
          if (ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify({ type: 'ping' }));
          }
        }, 2000);
      };

      ws.onmessage = (event) => {
        try {
          const msg = JSON.parse(event.data);
          if (msg.type === 'telemetry') {
            const frame = msg as TelemetryFrame;
            // A frame the server replays from its cache (snapshot) is shown, but never counts reps,
            // plays cues or triggers the weight-off auto-log: it can be the startup default or out
            // of date (the kiosk treats it the same way).
            const repsBefore = setRepTrackerRef.current.setReps;
            const generationBefore = setRepTrackerRef.current.generation;
            const setReps = trackSetReps(setRepTrackerRef.current, frame, setKeyRef.current);
            publishSetReps(setReps);
            if (!frame.snapshot) {
              if (frame.weight_enabled && !prevWeightEnabledRef.current) {
                soundEngine.playWeightEngage();
              } else if (!frame.weight_enabled && prevWeightEnabledRef.current) {
                soundEngine.playWeightDisengage();
                weightOffCueAtRef.current = performance.now();
                // The V1 board already reads 0 in this disengage frame: use the held set count.
                if (setReps > 0) {
                  autoLogCallbackRef.current(setReps);
                }
              }
              if (frame.rep_count > prevRepCountRef.current) {
                // This frame may have started a new set: then it counts from 0.
                const previousReps =
                  setRepTrackerRef.current.generation === generationBefore ? repsBefore : 0;
                const target = repCueTarget(
                  repCueTargetRef.current,
                  loggedSetMarkRef.current,
                  setKeyRef.current,
                  setRepTrackerRef.current.generation
                );
                const cue = repCueFor(previousReps, setReps, target);
                if (cue === 'target_reached') {
                  soundEngine.playRepTargetReached();
                } else if (cue === 'closing_in') {
                  soundEngine.playRepClosingIn();
                } else {
                  soundEngine.playRepComplete();
                }
                const repPeak = Math.max(
                  currentRepPeakVelRef.current,
                  (Math.abs(frame.left_cable.velocity ?? 0) +
                    Math.abs(frame.right_cable.velocity ?? 0)) /
                    2
                );
                if (firstRepPeakVelRef.current === 0 && repPeak > 0.1) {
                  firstRepPeakVelRef.current = repPeak;
                }
                lastRepPeakVelRef.current = repPeak;
                currentRepPeakVelRef.current = 0;
                const dropPct =
                  firstRepPeakVelRef.current > 0
                    ? Math.max(
                        0,
                        ((firstRepPeakVelRef.current - repPeak) / firstRepPeakVelRef.current) * 100
                      )
                    : 0;
                setVbtMetrics((prev) => ({
                  ...prev,
                  lastRepPeakVelocity: repPeak,
                  velocityDropPct: dropPct,
                  fatigueAlert: dropPct >= 25 && frame.rep_count >= 2,
                }));
              }
              prevWeightEnabledRef.current = frame.weight_enabled;
              prevRepCountRef.current = frame.rep_count;
            }

            const prev = telemetryRef.current;
            const discreteChanged =
              prev.weight_enabled !== frame.weight_enabled ||
              prev.target_weight_lb !== frame.target_weight_lb ||
              prev.applied_resistance_lb !== frame.applied_resistance_lb ||
              prev.profile_mode !== frame.profile_mode ||
              prev.modifier_pct !== frame.modifier_pct ||
              prev.rep_count !== frame.rep_count ||
              prev.accessory !== frame.accessory ||
              prev.arm_positions.height.left !== frame.arm_positions.height.left ||
              prev.arm_positions.height.right !== frame.arm_positions.height.right ||
              prev.arm_positions.rotation.left !== frame.arm_positions.rotation.left ||
              prev.arm_positions.rotation.right !== frame.arm_positions.rotation.right ||
              prev.arm_positions.angle.left !== frame.arm_positions.angle.left ||
              prev.arm_positions.angle.right !== frame.arm_positions.angle.right;

            const cableChanged =
              Math.abs(prev.left_cable.position - frame.left_cable.position) >= 0.5 ||
              Math.abs(prev.right_cable.position - frame.right_cable.position) >= 0.5 ||
              Math.abs(prev.left_cable.load_lb - frame.left_cable.load_lb) >= 0.5 ||
              Math.abs(prev.right_cable.load_lb - frame.right_cable.load_lb) >= 0.5 ||
              Math.abs(prev.left_cable.velocity - frame.left_cable.velocity) >= 0.2 ||
              Math.abs(prev.right_cable.velocity - frame.right_cable.velocity) >= 0.2;

            const now = Date.now();
            liveTelemetryListenersRef.current.forEach((cb) => cb(frame));
            if (discreteChanged || (cableChanged && now - lastTelemetryCommitMsRef.current >= 250)) {
              telemetryRef.current = frame;
              lastTelemetryCommitMsRef.current = now;
              setTelemetry(frame);
            }
          } else if (msg.type === 'daemon_status') {
            setDaemonConnected(Boolean(msg.connected));
            stepLoadsSupportedRef.current = msg.stepLoads === true;
          } else if (msg.type === 'tonal_sync_status') {
            tonalSyncWsSeqRef.current += 1;
            setTonalSyncConnected(Boolean(msg.connected));
          } else if (msg.type === 'heart_rate') {
            applyHeartRate((msg.heartRate as HeartRateLive | null | undefined) ?? null, true);
          } else if (msg.type === 'step_load_status') {
            // Only the answer to this client's newest step load: an older one was replaced by it here.
            const status = msg as StepLoadStatus;
            const effect = stepLoadAnswerEffect(status, lastStepLoadIdRef.current, motorNoticeStepLoadIdRef.current);
            if (effect === 'clear') {
              // The newest load went out: a "loads when you turn the weight off" for it, or for one it replaced,
              // no longer holds.
              if (motorNoticeTimerRef.current) clearTimeout(motorNoticeTimerRef.current);
              motorNoticeTimerRef.current = null;
              motorNoticeStepLoadIdRef.current = null;
              motorNoticeStickyRef.current = null;
              setMotorNotice(null);
            } else if (effect) {
              showMotorNotice(effect.show, status.id);
            }
          } else if (msg.type === 'error') {
            const notice = refusalNotice(msg, lastLoadWasAppRef.current);
            // A step's load refused (under load, or the link down): nothing loads it later, so the lifter is told
            // until the step changes.
            if (notice) showMotorNotice(notice, null, isStepLoadRefusal(notice));
          } else if (msg.type === 'session_state') {
            applySharedSessionId((msg.state as SharedSessionState | undefined)?.activeSessionId);
            setSessionState(msg.state);
          } else if (msg.type === 'workout_queued') {
            setSessionState((prev) => ({ ...prev, queuedWorkout: msg.workout }));
          } else if (msg.type === 'safety_event') {
            setSafetyEvent({
              reason: String(msg.reason || 'SAFETY_CUTOUT'),
              delta: typeof msg.delta === 'number' ? msg.delta : undefined,
              timestamp: Date.now(),
            });
            soundEngine.playSafetyCutout(activeProviderIdRef.current, activeUserIdRef.current);
          } else if (msg.type === 'experimental_modes_updated') {
            if (typeof msg.enabled === 'boolean') {
              experimentalModesSeqRef.current += 1;
              setExperimentalModesEnabledState(msg.enabled);
            } else {
              void refreshBootstrapRef.current();
            }
          } else if (
            msg.type === 'users_updated' ||
            msg.type === 'user_updated' ||
            msg.type === 'templates_updated' ||
            msg.type === 'exercises_updated'
          ) {
            void refreshBootstrapRef.current();
          } else if (msg.type === 'music_updated') {
            if (activeUserIdRef.current) {
              void refreshMusicRef.current(activeUserIdRef.current, activeProviderIdRef.current);
            }
          } else if (msg.type === 'demo_pip_updated' && typeof msg.userId === 'string') {
            setDemoPipMap((prev) => ({
              ...prev,
              [msg.userId as string]: Boolean(msg.enabled),
            }));
          } else if (msg.type === 'set_logged' || msg.type === 'partner_rotated') {
            const current = loggedSetMatchRef.current;
            if (
              msg.type === 'set_logged' &&
              isLoggedForCurrentSet(msg.setLog, current.sessionId, current.exerciseId)
            ) {
              // Another client (or this one) logged the current set: its held reps are used up,
              // and an open "No reps counted" prompt for it would log it a second time.
              resetSetReps();
              loggedSetMarkRef.current = {
                setKey: setKeyRef.current,
                generation: setRepTrackerRef.current.generation,
              };
              setRepConfirm(null);
            }
            if (activeUserIdRef.current) {
              void refreshUserHistoryRef.current(activeUserIdRef.current);
            }
          }
        } catch {
          // Ignore malformed WS message
        }
      };

      ws.onclose = () => {
        setWsConnected(false);
        if (pingTimer) clearInterval(pingTimer);
        if (!closed) {
          reconnectTimer = setTimeout(connect, 2000);
        }
      };
    };

    connect();
    return () => {
      closed = true;
      if (reconnectTimer) clearTimeout(reconnectTimer);
      if (pingTimer) clearInterval(pingTimer);
      wsRef.current?.close();
    };
  }, []);

  // Motor Actions: the lifter's own changes. The server refuses them while the weight is on (the lifter is told).
  const setWeight = useCallback(
    (weightLb: number, profile: DynamicMode = telemetry.profile_mode, modifierPct = telemetry.modifier_pct) => {
      lastLoadWasAppRef.current.set_weight = false;
      sendWs(setWeightMessage(weightLb, profile, modifierPct));
    },
    [sendWs, telemetry.profile_mode, telemetry.modifier_pct]
  );

  const toggleWeight = useCallback(() => {
    setSafetyEvent(null);
    sendWs({ type: 'toggle_weight' });
  }, [sendWs]);

  const setWeightEnabled = useCallback(
    (enabled: boolean) => {
      setSafetyEvent(null);
      sendWs({ type: enabled ? 'enable_weight' : 'disable_weight' });
    },
    [sendWs]
  );

  const setWeightMode = useCallback(
    (mode: DynamicMode, modifierPct?: number) => {
      setWeight(telemetry.target_weight_lb, mode, modifierPct ?? dynamicModeDefaultPct(mode));
    },
    [setWeight, telemetry.target_weight_lb]
  );

  const setAccessory = useCallback(
    (accessory: AccessoryType) => {
      lastLoadWasAppRef.current.set_accessory = false;
      // Flagged: a remote pick changes the attachment only while the weight is off, and is refused under load
      // instead of turning the weight off (only the kiosk touchscreen's own pick does that).
      sendWs(setAccessoryMessage(accessory, true));
    },
    [sendWs]
  );

  const alignMockArmsToExercise = useCallback(
    async (exercise: Exercise) => {
      // Keep the routine item's accessory pick rather than resetting it to the catalog one.
      const step = currentStep?.exerciseId === exercise.id ? currentStep : null;
      await fetch('/api/daemon/mock/arm-positions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          accessory: resolveAccessory(exercise.accessory, step?.accessory),
          height_left: exercise.recommendedHeight,
          height_right: exercise.recommendedHeight,
          rot_left: exercise.recommendedRotation,
          rot_right: exercise.recommendedRotation,
          angle_left: exercise.recommendedAngle,
          angle_right: exercise.recommendedAngle,
        }),
      });
    },
    [currentStep]
  );

  // User, Theme, Accent, Units, & Partner Actions
  const switchUser = useCallback(
    async (userId: string) => {
      // With the socket closed the switch itself can't be sent: change nothing, and say so.
      if (wsRef.current?.readyState !== WebSocket.OPEN) {
        showMotorNotice(NOT_CONNECTED);
        return;
      }
      sendWs({ type: 'set_active_user', userId });
      // A step, exercise or workout change made while the records load moves this on: its weight is for an
      // exercise no longer shown, and as a step load it would replace that change's newer one.
      const seq = workoutStartSeqRef.current;
      const switchSeq = ++switchUserSeqRef.current;
      await refreshUserHistory(userId);
      const target = users.find((u) => u.id === userId);
      if (target && activeExercise) {
        const prsResp = await fetch(`/api/prs/${encodeURIComponent(userId)}`);
        if (prsResp.ok) {
          const prs = (await prsResp.json()) as PersonalRecord[];
          const matchedPr = prs.find((p) => p.exerciseId === activeExercise.id);
          if (matchedPr && seq === workoutStartSeqRef.current && switchSeq === switchUserSeqRef.current) {
            const suggested = Math.max(5, Math.min(200, Math.round((matchedPr.maxWeightLb * 0.85) / 5) * 5));
            // For this lifter only: a kiosk drops it if another lifter is active by the time it arrives.
            const asked = sendStepIntent(
              null,
              { weightLb: suggested, mode: telemetry.profile_mode, modifierPct: telemetry.modifier_pct },
              userId
            );
            // The socket closed while the lifter's records were fetched: the switch went, its weight didn't.
            if (!asked) showMotorNotice(LOAD_NOT_SENT);
          }
        }
      }
    },
    [
      sendWs,
      refreshUserHistory,
      users,
      activeExercise,
      sendStepIntent,
      showMotorNotice,
      telemetry.profile_mode,
      telemetry.modifier_pct,
    ]
  );

  const updateUserPreferences = useCallback(
    async (userId: string, updates: Partial<Pick<UserProfile, 'themeMode' | 'accentColor' | 'avatarColor' | 'weightUnit' | 'preferredMusicProvider' | 'name'>>) => {
      const resp = await fetch(`/api/users/${encodeURIComponent(userId)}`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(updates),
      });
      if (resp.ok) {
        const updated = (await resp.json()) as UserProfile;
        setUsers((prev) => prev.map((u) => (u.id === updated.id ? updated : u)));
      }
    },
    []
  );

  const createUser = useCallback(
    async (name: string, accentColor: string, weightUnit: WeightUnit = 'LB') => {
      const resp = await fetch('/api/users', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name,
          accentColor,
          avatarColor: accentColor,
          themeMode: activeUser?.themeMode ?? 'dark',
          weightUnit,
        }),
      });
      if (resp.ok) {
        const created = (await resp.json()) as UserProfile;
        setUsers((prev) => [...prev, created]);
        await switchUser(created.id);
      }
    },
    [activeUser?.themeMode, switchUser]
  );

  const togglePartnerMode = useCallback(
    (enabled: boolean, partnerIds?: string[]) => {
      sendWs({ type: 'set_partner_mode', enabled, partnerUserIds: partnerIds,
        expectedActiveUserId: enabled ? partnerIds?.[0] : undefined });
    },
    [sendWs]
  );

  // Workout Routine & Logging
  const selectFreeExercise = useCallback(
    (exercise: Exercise) => {
      // With the socket closed the exercise's load can't be asked for: change nothing rather than show an
      // exercise whose attachment and weight never come.
      if (wsRef.current?.readyState !== WebSocket.OPEN) {
        showMotorNotice(NOT_CONNECTED);
        return;
      }
      workoutStartSeqRef.current += 1;
      setActiveTemplateName(null);
      setRoutineSteps([]);
      setCurrentStepIdx(0);
      setSelectedExerciseId(exercise.id);
      const pr = personalRecords.find((p) => p.exerciseId === exercise.id);
      const suggested = pr ? Math.max(5, Math.min(200, Math.round((pr.maxWeightLb * 0.85) / 5) * 5)) : null;
      // For the lifter shown (whose records these are): the kiosk drops it if another lifter is active by then.
      sendStepIntent(
        exercise.accessory,
        suggested !== null ? { weightLb: suggested, mode: 'standard', modifierPct: 0 } : null,
        activeUser?.id
      );
    },
    [activeUser?.id, personalRecords, sendStepIntent, showMotorNotice]
  );

  const startWorkoutTemplate = useCallback(
    async (template: Pick<WorkoutTemplate, 'id' | 'name' | 'blocks'> & { userId?: string }): Promise<WorkoutStartOutcome> => {
      const targetUserId = template.userId || activeUser?.id;
      if (!targetUserId) return 'failed';
      // With the socket closed the first step's load can't be asked for (nothing resends it): start nothing
      // rather than show a workout whose attachment and weight never come.
      if (wsRef.current?.readyState !== WebSocket.OPEN) {
        showMotorNotice(NOT_CONNECTED);
        return 'failed';
      }

      // Moved on before anything is awaited, as main did: a pick made while the start is out (the exercise library,
      // a voice change) is newer, and the start then leaves it alone; a set log already waiting doesn't advance.
      const seq = ++workoutStartSeqRef.current;
      // The queued workout shown when the start was tapped: cleared once the start is accepted, by its queuedAt, so a
      // workout queued while the start was out (by another client or the coach) stays queued.
      const queuedWhenTapped = sessionState.queuedWorkout;
      // The server starts the workout or refuses it (a kiosk refuses while the weight may be on): nothing changes
      // here until it has said yes, and a refusal is shown as the server worded it.
      setBusy('start');
      startsInFlightRef.current += 1;
      let resp: Response | null = null;
      // Read before the buttons come back: nothing between here and the routine change below awaits.
      let body: unknown = null;
      try {
        resp = await fetch('/api/sessions', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: targetUserId, templateId: template.id }),
        });
        body = await resp.json().catch(() => null);
      } catch {
        resp = null;
      } finally {
        startsInFlightRef.current -= 1;
        setBusy(null);
      }
      if (!resp) {
        // No answer: the server may have started it anyway, and its session_state then brings the workout in.
        showMotorNotice(START_UNREACHABLE);
        return 'failed';
      }
      if (!resp.ok) {
        showMotorNotice(startFailedNotice(resp.status, body));
        return 'failed';
      }
      const session = body as WorkoutSession | null;
      // The lifter moved on while it was out: the server started it (its session_state brings the session in), but
      // this client keeps the newer pick and asks for no load.
      if (seq !== workoutStartSeqRef.current) return 'started';
      // Moved on again as the new routine goes in: a set logged on the old routine while the start was out, whose
      // reply comes after this, then doesn't advance the new routine with the old one's step or ask for its load.
      // Sets logged on the new routine read the seq when they start, so they still advance.
      workoutStartSeqRef.current += 1;

      if (queuedWhenTapped) {
        sendWs(
          queuedWhenTapped.queuedAt
            ? { type: 'clear_queued_workout', queuedAt: queuedWhenTapped.queuedAt }
            : { type: 'clear_queued_workout' }
        );
      }
      const steps = flattenTemplateBlocks(template.blocks);
      setActiveTemplateName(template.name);
      setRoutineSteps(steps);
      setCurrentStepIdx(0);
      if (session?.id) setSessionState((prev) => ({ ...prev, activeSessionId: session.id }));
      if (steps[0]) {
        const firstStep = steps[0];
        setSelectedExerciseId(firstStep.exerciseId);
        const ex = exercises.find((e) => e.id === firstStep.exerciseId);
        // For the lifter the workout was started for: dropped if another lifter is active by the time it arrives.
        const asked = sendStepIntent(
          ex ? resolveAccessory(ex.accessory, firstStep.accessory) : null,
          { weightLb: firstStep.targetWeightLb, mode: firstStep.mode, modifierPct: firstStep.modifierPct },
          targetUserId
        );
        // The socket closed while the server started it: the workout stands, its first load wasn't asked for.
        if (!asked) showMotorNotice(LOAD_NOT_SENT);
        sendWs({ type: 'reset_reps' });
        resetSetReps();
      }
      return 'started';
    },
    [activeUser?.id, exercises, sessionState.queuedWorkout, sendWs, sendStepIntent, showMotorNotice, resetSetReps]
  );

  /**
   * Finishes the workout: the server marks [sessionId] completed (finishing one already finished is a no-op
   * there, so a retry is safe), and only then does this client leave the routine and show the summary. A finish
   * that fails keeps the workout, so the lifter can try again. [loadAccessory]: ask for the exercise's own
   * attachment back after a routine (not on a partner rotation, where the next lifter may already be lifting).
   * Nothing here turns the weight off. True when the workout was finished.
   */
  const completeWorkout = useCallback(
    async (sessionId: string | null, loadAccessory: boolean): Promise<boolean> => {
      // Moved on before anything is awaited: a set log already waiting on its reply then doesn't advance the
      // routine and ask for the next step's load after this finish (which would leave this client on that step
      // with no summary). If the finish fails, the workout stays on the step that set was logged at.
      const seq = ++workoutStartSeqRef.current;
      const wasInRoutine = routineSteps.length > 0;
      // The lifter finishing: the kiosk drops the attachment asked for below if another lifter is active by then.
      const lifterId = activeUser?.id;
      // With a session, the server ends its rest timer itself, and only if it takes the finish and that session is
      // still the active one: the skip names no session, so sent here it would clear the timer of a workout that a
      // refused or stale finish leaves running.
      if (!sessionId) sendWs({ type: 'skip_rest_timer' });
      let completed: WorkoutSession | null = null;
      if (sessionId) {
        setBusy('finish');
        finishesInFlightRef.current += 1;
        let resp: Response | null = null;
        // Read before the guards drop: a Next or a set log in between would move the routine on, and the finish
        // the server took would then leave this client on a finished workout with no summary.
        let body: unknown = null;
        try {
          resp = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}/complete`, { method: 'POST' });
          body = await resp.json().catch(() => null);
        } catch {
          resp = null;
        } finally {
          finishesInFlightRef.current -= 1;
          setBusy(null);
        }
        if (!resp) {
          showMotorNotice(FINISH_UNREACHABLE);
          return false;
        }
        if (!resp.ok) {
          showMotorNotice(finishFailedNotice(resp.status, body));
          return false;
        }
        completed = body as WorkoutSession | null;
      }
      // Settled for every finish the server took, also one this client moved on from: its PRs never show in a
      // later workout's summary, and the routine list gets its last-done date. Only this session's PRs: one logged
      // into another session (a set logged while this finish was out, or a workout started after a failed finish)
      // stays for that session's own summary. A failed finish returned above and keeps its PRs for a retry.
      const { prs: sessionPrs, rest: otherSessionsPrs } = takeSessionPrs(sessionPrsRef.current, sessionId);
      sessionPrsRef.current = otherSessionsPrs;
      if (completed) setTemplates((prev) => applyCompletedSession(prev, completed));
      // Finished, but this client moved on meanwhile (another workout or exercise): leave what it shows alone.
      if (seq !== workoutStartSeqRef.current) return true;
      workoutStartSeqRef.current += 1;
      // Back to a free lift: the exercise's own attachment instead of the routine item's pick. A free-lift
      // session keeps whatever attachment the lifter chose. Not once another client started a newer workout while
      // this finish was out (its session_state came first): that workout's first step's load stands.
      const replacedElsewhere =
        sessionId !== null && sharedSessionIdRef.current !== null && sharedSessionIdRef.current !== sessionId;
      if (
        loadAccessory && wasInRoutine && activeExercise && !replacedElsewhere &&
        !sendStepIntent(activeExercise.accessory, null, lifterId)
      ) {
        showMotorNotice(LOAD_NOT_SENT);
      }
      setActiveTemplateName(null);
      setRoutineSteps([]);
      setCurrentStepIdx(0);
      resetSetReps();
      if (completed) setLastCompletedWorkoutSummary(buildWorkoutSummary(completed, sessionPrs));
      return true;
    },
    [routineSteps, activeExercise, activeUser?.id, sendWs, sendStepIntent, showMotorNotice, resetSetReps]
  );

  const logCompletedSet = useCallback(
    async (
      repsOverride?: number,
      rpe?: number | null,
      /** From the "No reps counted" prompt: the set that opened it; only logged while it is current. */
      expected?: { generation: number; workoutSeq: number }
    ): Promise<LogSetResult> => {
      if (!activeUser || !activeExercise) return 'not_logged';
      // A finish is out (the routine is still shown, so a weight-off auto-log or a voice "complete set" can get
      // here): a set posted now could be stored after the server took the finish, in the finished workout but not
      // in its summary. Not logged; its reps stay held, so it can still be logged on this step if the finish fails.
      if (finishesInFlightRef.current > 0) return 'not_logged';
      // Who lifted it, taken before any await: the next step's load is for them only.
      const lifterId = activeUser.id;
      // The set this log is for: the prompt's, or the current one now (taken before any await, and in
      // the same tick as completeSet's single-flight key). If it ends while a request runs (another
      // client logs it, a routine starts, the exercise changes), this log applies nothing.
      const isSameSet = setLogGuard(setRepTrackerRef.current, workoutStartSeqRef, expected);
      // The count this log takes: cleared once it's stored unless the tracker was reset meanwhile.
      const isSameCount = repCountGuard(setRepTrackerRef.current, expected);
      // The routine this set belongs to: if another starts (or this one moves on) while the set is
      // logged, its result mustn't advance or set the attachment and weight over the newer one.
      const routineSeq = workoutStartSeqRef.current;

      // The held set count, not telemetry.rep_count: the V1 board zeroes that when the weight turns off.
      const countedReps = setRepTrackerRef.current.setReps;
      const decision = decideRepsToLog(repsOverride, countedReps, currentStep?.targetReps);
      if (decision.kind === 'confirm') {
        // Nothing counted and no explicit count: never log a guessed rep count; ask instead. The
        // weight stays as it is: the prompt has its own Weight Off button, since it is a modal
        // <dialog> that makes the page's one unreachable.
        setRepConfirm({
          suggestedReps: decision.suggestedReps,
          rpe: rpe ?? null,
          setKey,
          sessionId: sessionState.activeSessionId ?? null,
          generation: setRepTrackerRef.current.generation,
          workoutSeq: workoutStartSeqRef.current,
        });
        return 'needs_reps';
      }
      const repsCompleted = decision.reps;
      let sessionId = sessionState.activeSessionId;

      if (!sessionId) {
        const sResp = await fetch('/api/sessions', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: activeUser.id }),
        });
        if (sResp.ok) {
          const sess = (await sResp.json()) as WorkoutSession;
          // The set ended while the session was created (another client logged it, a routine
          // started): log nothing, and don't put this Free Lift session over the newer workout's on
          // this client. The server's session_state broadcast stays the source of truth.
          if (!isSameSet()) {
            return 'set_changed';
          }
          sessionId = sess.id;
          setSessionState((prev) => ({ ...prev, activeSessionId: sess.id }));
        }
      }
      if (!sessionId) return 'not_logged';
      // Once more right before the write (after any Free Lift session request): narrows the window in
      // which the set can be logged elsewhere. Closing it fully needs the server to reject a duplicate.
      if (!isSameSet()) {
        return 'set_changed';
      }

      const resp = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}/sets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          userId: activeUser.id,
          exerciseId: activeExercise.id,
          setNumber: currentStep?.setNumber ?? 1,
          mode: telemetry.profile_mode,
          modifierPct: telemetry.modifier_pct,
          weightLb: telemetry.target_weight_lb,
          repsCompleted,
          rpe: rpe ?? null,
          // The step's rest; left out in a free lift (the kiosk then uses the lifter's Default Rest).
          ...restFieldForStep(currentStep),
          // The routine's plan for this set (all null in a free lift).
          ...setPlanForStep(currentStep, activeExercise.id),
        }),
      });

      if (!resp.ok) return 'not_logged';
      // Logged (counted, entered or auto-logged): the next set starts at 0, unless it already did (the server's
      // set_logged broadcast came first, or the step, exercise or lifter changed): the count is then the next set's.
      // Also record the logged set key so the logged step's target no longer applies to reps counted before advance.
      resetRepsIfSameSet(isSameCount, resetSetReps);
      loggedSetMarkRef.current = { setKey, generation: setRepTrackerRef.current.generation };
      // The set is stored: a body that can't be read must not report it as not logged (that invites
      // a duplicate retry). It is then treated as no PR and a possible partner rotation.
      const result = loggedSetOutcome(await resp.json().catch(() => null));

      // The end-of-set sound. A log right after the weight turned off (the release auto-log, mostly)
      // would otherwise play it on top of the weight-off cue, where the two blur into one.
      const playEndOfSetCue = (play: () => void) => {
        const wait = endOfSetCueDelayMs(performance.now(), weightOffCueAtRef.current);
        if (wait > 0) setTimeout(play, wait);
        else play();
      };
      if (result.newPr) {
        playEndOfSetCue(() => soundEngine.playPersonalRecord(activeProviderId, activeUser.id));
        setLastPrBanner(`NEW PR! ${activeExercise.name}`);
        setTimeout(() => setLastPrBanner(null), 5000);
        const est1Rm =
          repsCompleted <= 1
            ? telemetry.target_weight_lb
            : Math.round(telemetry.target_weight_lb * (1 + repsCompleted / 30) * 10) / 10;
        const prHit: SessionPrHit = {
          exerciseId: activeExercise.id,
          exerciseName: activeExercise.name,
          oneRepMaxEstLb: est1Rm,
          maxWeightLb: telemetry.target_weight_lb,
        };
        // Kept per session: a workout whose finish failed keeps its PRs out of the next one's summary.
        sessionPrsRef.current = recordSessionPr(sessionPrsRef.current, sessionId, prHit);
      } else {
        playEndOfSetCue(() => soundEngine.playSetComplete(activeProviderId, activeUser.id));
      }

      // Advance routine step if running a structured workout, unless another workout took over
      // while the set was logged (here, or the shared session replaced by another client).
      // Nor while a finish or a start is out: if it fails, the workout stays on the step this set was logged at.
      if (
        routineSteps.length > 0 &&
        finishesInFlightRef.current === 0 &&
        startsInFlightRef.current === 0 &&
        isRoutineStillCurrent(routineSeq, workoutStartSeqRef.current, sessionId, sharedSessionIdRef.current)
      ) {
        const nextIdx = currentStepIdx + 1;
        if (nextIdx < routineSteps.length) {
          workoutStartSeqRef.current += 1;
          setCurrentStepIdx(nextIdx);
          const nextStep = routineSteps[nextIdx];
          setSelectedExerciseId(nextStep.exerciseId);
          // The next step's load is asked for even with the weight on: a kiosk owes it until the weight is off,
          // server-app refuses it (the lifter is told). On a partner rotation nothing is asked for, as on main: the server already set the next lifter's
          // weight. Also when the response body was unreadable: a rotation can't be ruled out then.
          if (!result.partnerRotation) {
            const ex = exercises.find((e) => e.id === nextStep.exerciseId);
            // For the lifter who logged the set: if another lifter became active while it was logged (a switch
            // keeps the session), a kiosk drops it instead of loading this lifter's next step for them. On
            // server-app (or a kiosk without step loads) the two flagged loads name no lifter and go to whoever is
            // active, only with the weight off on a daemon at v2.10.0 or later (known limit 19).
            const asked = sendStepIntent(
              ex ? resolveAccessory(ex.accessory, nextStep.accessory) : null,
              { weightLb: nextStep.targetWeightLb, mode: nextStep.mode, modifierPct: nextStep.modifierPct },
              lifterId
            );
            if (!asked) showMotorNotice(NEXT_LOAD_NOT_SENT);
          }
        } else {
          // Workout finished: the same finish as the Finish Workout button. The set is stored, so a finish that
          // fails (and keeps the workout for a retry) still reports it logged.
          await completeWorkout(sessionId, !result.partnerRotation);
        }
      }

      await refreshUserHistory(activeUser.id).catch(() => undefined);
      return 'logged';
    },
    [
      activeUser,
      activeExercise,
      sessionState.activeSessionId,
      telemetry.profile_mode,
      telemetry.modifier_pct,
      telemetry.target_weight_lb,
      currentStep,
      activeProviderId,
      routineSteps,
      currentStepIdx,
      exercises,
      sendStepIntent,
      showMotorNotice,
      completeWorkout,
      refreshUserHistory,
      resetSetReps,
      setKey,
    ]
  );

  // Every "complete set" (the Log Set buttons, voice and coach actions, the routine auto-log, the
  // prompt's confirmation) goes through one single-flight slot per set: a second request for
  // a set that is still being logged (a double tap, Send then Enter, a tap during the auto-log) gets
  // that log's result instead of posting the set again, since the held count is only reset once the
  // POST returns. Keyed like the log's guard (set, generation, workout sequence when asked): once
  // the first log reset the count, a request for the next set logs that set, even while the first
  // log is still finishing.
  const completeSetInFlightRef = useRef<InFlightSlot<LogSetResult>['current']>(null);
  const logSetOnce = useCallback(
    (log: () => Promise<LogSetResult>) =>
      singleFlight(
        completeSetInFlightRef,
        setLogKey(setKey, setRepTrackerRef.current.generation, workoutStartSeqRef.current),
        log
      ),
    [setKey]
  );
  /** Log the current set (`rpe` from the companion), or open the rep prompt when nothing was counted. */
  const completeSet = useCallback(
    (rpe?: number | null) => logSetOnce(() => logCompletedSet(undefined, rpe)),
    [logSetOnce, logCompletedSet]
  );

  /**
   * "No reps counted" prompt: log the entered count (with any RPE from the original tap), only for
   * the set that opened the prompt. Another client may have changed the user or exercise meanwhile.
   */
  const confirmRepCount = useCallback(
    async (reps: number): Promise<LogSetResult> => {
      const request = repConfirm;
      setRepConfirm(null);
      if (!request) return 'not_logged';
      // The generation comes from the tracker, not React state: a matching `set_logged` broadcast
      // resets it synchronously, before the closed prompt is rendered, so this can't log the set twice.
      const generation = setRepTrackerRef.current.generation;
      if (!isRepConfirmForSet(request, setKey, sessionState.activeSessionId, generation)) {
        return 'set_changed';
      }
      // The weight stays on while the prompt is open, so reps can be counted meanwhile and the routine auto-log
      // can log them as the weight goes off: a Log tapped while that log is still in flight gets its result.
      return logSetOnce(() => logCompletedSet(reps, request.rpe, request));
    },
    [repConfirm, setKey, sessionState.activeSessionId, logSetOnce, logCompletedSet]
  );
  const cancelRepConfirm = useCallback(() => setRepConfirm(null), []);

  const finishActiveWorkout = useCallback(async () => {
    if (!(await completeWorkout(sessionState.activeSessionId, true))) return;
    if (activeUser) {
      await refreshUserHistory(activeUser.id);
    }
  }, [sessionState.activeSessionId, activeUser, completeWorkout, refreshUserHistory]);

  /** Reset the board's rep counter and start the current set's count at 0. */
  const resetReps = useCallback(() => {
    sendWs({ type: 'reset_reps' });
    resetSetReps();
  }, [sendWs, resetSetReps]);

  // Music Controls
  const handleMusicResponse = useCallback(async (resp: Response): Promise<boolean> => {
    if (resp.ok) {
      setMusicError(null);
      setMusicState(await resp.json());
      return true;
    }
    let message = `Music playback failed (${resp.status})`;
    try {
      const errJson = (await resp.json()) as { error?: string };
      if (errJson?.error) message = errJson.error;
    } catch {
      // ignore non-JSON error
    }
    setMusicError(message);
    return false;
  }, []);

  const toggleMusicPlay = useCallback(async () => {
    if (!activeUser) return;
    void spotifyPlayerRef.current?.activateElement?.().catch(() => {});
    const action = musicState.isPlaying ? 'pause' : 'play';
    const resp = await fetch(
      `/api/music/${encodeURIComponent(activeProviderId)}/${action}`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          userId: activeUser.id,
          ...(action === 'play' && webPlayerDeviceId
            ? { fallbackDeviceId: webPlayerDeviceId }
            : {}),
        }),
      }
    );
    await handleMusicResponse(resp);
  }, [activeUser, activeProviderId, musicState.isPlaying, webPlayerDeviceId, handleMusicResponse]);

  const nextTrack = useCallback(async () => {
    if (!activeUser) return;
    void spotifyPlayerRef.current?.activateElement?.().catch(() => {});
    const resp = await fetch(`/api/music/${encodeURIComponent(activeProviderId)}/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: activeUser.id }),
    });
    await handleMusicResponse(resp);
  }, [activeUser, activeProviderId, handleMusicResponse]);

  const previousTrack = useCallback(async () => {
    if (!activeUser) return;
    void spotifyPlayerRef.current?.activateElement?.().catch(() => {});
    const resp = await fetch(
      `/api/music/${encodeURIComponent(activeProviderId)}/previous`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: activeUser.id }),
      }
    );
    await handleMusicResponse(resp);
  }, [activeUser, activeProviderId, handleMusicResponse]);

  const setMusicVolume = useCallback(
    async (volumePct: number) => {
      if (!activeUser) return;
      const resp = await fetch(
        `/api/music/${encodeURIComponent(activeProviderId)}/volume`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: activeUser.id, volumePct }),
        }
      );
      await handleMusicResponse(resp);
    },
    [activeUser, activeProviderId, handleMusicResponse]
  );

  const playPlaylist = useCallback(
    async (contextUri: string) => {
      if (!activeUser) return;
      void spotifyPlayerRef.current?.activateElement?.().catch(() => {});
      const resp = await fetch(
        `/api/music/${encodeURIComponent(activeProviderId)}/play`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            userId: activeUser.id,
            contextUri,
            ...(webPlayerDeviceId ? { fallbackDeviceId: webPlayerDeviceId } : {}),
          }),
        }
      );
      await handleMusicResponse(resp);
    },
    [activeUser, activeProviderId, webPlayerDeviceId, handleMusicResponse]
  );

  const fetchPlaylistTracks = useCallback(
    async (playlistId: string): Promise<MusicTrack[]> => {
      if (!activeUser) return [];
      const resp = await fetch(
        `/api/music/${encodeURIComponent(activeProviderId)}/playlists/${encodeURIComponent(
          playlistId
        )}/tracks?userId=${encodeURIComponent(activeUser.id)}`
      );
      if (!resp.ok) {
        let message = `Unable to load playlist tracks (${resp.status})`;
        try {
          const errJson = (await resp.json()) as { error?: string };
          if (errJson?.error) message = errJson.error;
        } catch {
          // ignore
        }
        setMusicError(message);
        return [];
      }
      return (await resp.json()) as MusicTrack[];
    },
    [activeUser, activeProviderId]
  );

  const transferMusicDevice = useCallback(
    async (deviceId: string) => {
      if (!activeUser) return;
      const resp = await fetch(
        `/api/music/${encodeURIComponent(activeProviderId)}/transfer`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: activeUser.id, deviceId }),
        }
      );
      if (await handleMusicResponse(resp)) {
        await refreshMusic(activeUser.id, activeProviderId);
      }
    },
    [activeUser, activeProviderId, refreshMusic, handleMusicResponse]
  );

  const stepRoutine = useCallback(
    (delta: number) => {
      // With the socket closed the step's load can't be asked for: keep the step rather than show one whose
      // attachment and weight never come.
      const socketOpen = wsRef.current?.readyState === WebSocket.OPEN;
      if (routineSteps.length > 0) {
        // A finish or start is out (a voice "next" during it): stay put, or the finish would leave this client on
        // that step, and the start would leave the old routine shown over the new workout's session.
        if (finishesInFlightRef.current > 0 || startsInFlightRef.current > 0) return;
        const nextIdx = Math.max(0, Math.min(routineSteps.length - 1, currentStepIdx + delta));
        // A press at either end changes nothing, so it leaves a pending start alone.
        if (nextIdx === currentStepIdx) return;
        if (!socketOpen) {
          showMotorNotice(NOT_CONNECTED);
          return;
        }
        workoutStartSeqRef.current += 1;
        setCurrentStepIdx(nextIdx);
        const step = routineSteps[nextIdx];
        setSelectedExerciseId(step.exerciseId);
        // Asked for even with the weight on: a kiosk owes it until the weight is off, server-app refuses it (the
        // lifter is told, and taps again once the weight is off). For the lifter shown, so
        // a lifter switch this client hasn't heard of yet drops it rather than loading this step for another.
        const ex = exercises.find((e) => e.id === step.exerciseId);
        sendStepIntent(
          ex ? resolveAccessory(ex.accessory, step.accessory) : null,
          { weightLb: step.targetWeightLb, mode: step.mode, modifierPct: step.modifierPct },
          activeUser?.id
        );
        return;
      }
      // Also works when the selected exercise is gone: it then picks one from the library.
      const nextEx = nextFreeLiftExercise(exercises, activeExercise?.id ?? null, delta);
      if (nextEx) {
        if (!socketOpen) {
          showMotorNotice(NOT_CONNECTED);
          return;
        }
        workoutStartSeqRef.current += 1;
        setSelectedExerciseId(nextEx.id);
        sendStepIntent(nextEx.accessory, null, activeUser?.id);
      }
    },
    [routineSteps, currentStepIdx, exercises, activeExercise, activeUser?.id, sendStepIntent, showMotorNotice]
  );

  const toggleSoundMuted = useCallback(() => {
    const next = !soundMuted;
    soundEngine.setMuted(next);
    setSoundMuted(next);
  }, [soundMuted]);

  const setShowDemoPip = useCallback(
    (enabled: boolean) => {
      if (!activeUser?.id) return;
      const uid = activeUser.id;
      setDemoPipMap((prev) => ({ ...prev, [uid]: enabled }));
      void fetch(`/api/users/${encodeURIComponent(uid)}/demo-pip`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled }),
      }).catch(() => {});
    },
    [activeUser?.id]
  );

  const deleteUser = useCallback(
    async (userId: string): Promise<{ ok: boolean; error?: string }> => {
      const resp = await fetch(`/api/users/${encodeURIComponent(userId)}`, {
        method: 'DELETE',
      });
      if (!resp.ok) {
        const err = (await resp.json().catch(() => ({}))) as { error?: string };
        return { ok: false, error: err.error || 'Failed to delete user' };
      }
      await refreshBootstrap();
      return { ok: true };
    },
    [refreshBootstrap]
  );

  const switchMusicProvider = useCallback(
    async (providerId: string) => {
      if (!activeUser) return;
      await fetch(`/api/users/${activeUser.id}`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ preferredMusicProvider: providerId }),
      });
      setUsers((prev) =>
        prev.map((u) => (u.id === activeUser.id ? { ...u, preferredMusicProvider: providerId } : u))
      );
      await refreshMusic(activeUser.id, providerId);
    },
    [activeUser, refreshMusic]
  );

  useEffect(() => {
    autoLogCallbackRef.current = (setReps: number) => {
      if (!activeTemplateName || !currentStep) return;
      const reps = autoLogReps(setReps, currentStep.targetReps);
      if (reps != null) void logSetOnce(() => logCompletedSet(reps));
    };
  }, [activeTemplateName, currentStep, logSetOnce, logCompletedSet]);

  // Spotify Web Playback SDK (opt-in) — registers this browser as "Swonal Web Player"
  // when enabled. librespot ("Tonal Gym") remains the default without loading third-party DRM.
  useEffect(() => {
    if (
      typeof window === 'undefined' ||
      !webPlayerEnabled ||
      activeProviderId !== 'spotify' ||
      !musicState.isConnected ||
      !activeUser?.id
    ) {
      setWebPlayerReady(false);
      setWebPlayerDeviceId(null);
      return;
    }

    let cancelled = false;
    let player: SpotifySdkPlayer | null = null;
    const userId = activeUser.id;

    const initPlayer = () => {
      if (cancelled || !window.Spotify) return;
      player = new window.Spotify.Player({
        name: 'Swonal Web Player',
        getOAuthToken: (cb) => {
          void fetch(`/api/spotify/token?userId=${encodeURIComponent(userId)}`)
            .then((r) => (r.ok ? r.json() : null))
            .then((data: { accessToken?: string } | null) => {
              if (data?.accessToken) cb(data.accessToken);
            })
            .catch(() => {});
        },
        volume: 0.72,
      });
      spotifyPlayerRef.current = player;

      player.addListener('ready', (payload) => {
        if (cancelled) return;
        const { device_id } = (payload as { device_id?: string }) ?? {};
        setWebPlayerReady(true);
        if (device_id) setWebPlayerDeviceId(device_id);
        void refreshMusic(userId, 'spotify');
      });

      player.addListener('not_ready', () => {
        if (!cancelled) setWebPlayerReady(false);
      });

      player.addListener('player_state_changed', (payload) => {
        if (cancelled || !payload) return;
        const state = payload as {
          paused?: boolean;
          position?: number;
          duration?: number;
          track_window?: {
            current_track?: {
              name?: string;
              artists?: Array<{ name: string }>;
              album?: { name?: string; images?: Array<{ url: string }> };
            };
          };
        };
        const track = state.track_window?.current_track;
        if (!track?.name) return;
        setMusicState((prev) => ({
          ...prev,
          isConnected: true,
          isPlaying: !state.paused,
          trackName: track.name || prev.trackName,
          artistName: (track.artists ?? []).map((a) => a.name).join(', ') || prev.artistName,
          albumName: track.album?.name ?? prev.albumName,
          artworkUrl: track.album?.images?.[0]?.url ?? prev.artworkUrl,
          progressMs: state.position ?? prev.progressMs,
          durationMs: state.duration ?? prev.durationMs,
        }));
      });

      const handleSdkError = (payload: unknown) => {
        if (cancelled) return;
        const msg = (payload as { message?: string })?.message;
        if (msg) setMusicError(`Web Player: ${msg}`);
      };
      player.addListener('initialization_error', handleSdkError);
      player.addListener('authentication_error', (payload) => {
        if (cancelled) return;
        setWebPlayerReady(false);
        setWebPlayerEnabled(false);
        const msg = (payload as { message?: string })?.message || 'Authentication failed';
        setMusicError(
          `Web Player: ${msg}. Your browser is likely blocking Spotify DRM or third-party requests (sdk.scdn.co / dealer.g2.spotify.com) — disable tracking protection & enable DRM for this site, or use Tonal Speakers / the Spotify app.`
        );
      });
      player.addListener('account_error', handleSdkError);
      player.addListener('playback_error', handleSdkError);

      void player.connect();
    };

    if (window.Spotify) {
      initPlayer();
    } else {
      window.onSpotifyWebPlaybackSDKReady = initPlayer;
      if (!document.getElementById('spotify-web-playback-sdk')) {
        const script = document.createElement('script');
        script.id = 'spotify-web-playback-sdk';
        script.src = 'https://sdk.scdn.co/spotify-player.js';
        script.async = true;
        document.body.appendChild(script);
      }
    }

    return () => {
      cancelled = true;
      if (player) {
        player.disconnect();
      }
      if (spotifyPlayerRef.current === player) {
        spotifyPlayerRef.current = null;
      }
    };
  }, [webPlayerEnabled, activeProviderId, musicState.isConnected, activeUser?.id, refreshMusic]);

  const setExperimentalModesEnabled = useCallback(async (enabled: boolean) => {
    const reqSeq = ++experimentalModesSeqRef.current;
    try {
      const resp = await fetch('/api/admin/experimental-modes', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled }),
      });
      if (!resp.ok) {
        void refreshBootstrap();
        throw new Error('Failed to update experimental modes setting');
      }
      if (experimentalModesSeqRef.current === reqSeq) {
        setExperimentalModesEnabledState(enabled);
      }
    } catch (err) {
      void refreshBootstrap();
      throw err;
    }
  }, [refreshBootstrap]);

  return {
    bootstrapState,
    bootstrapLoading: bootstrapState.status === 'loading',
    bootstrapReady: bootstrapState.hasLoadedOnce,
    bootstrapSlow: bootstrapState.isSlow,
    bootstrapError: bootstrapState.error,
    users,
    activeUser,
    activeUnit,
    activeProviderId,
    exercises,
    templates,
    personalRecords,
    sessions,
    sessionState,
    telemetry,
    heartRate:
      heartRate && (!heartRate.userId || !activeUser?.id || heartRate.userId === activeUser.id)
        ? heartRate
        : null,
    daemonConnected,
    wsConnected,
    safetyEvent,
    clearSafetyEvent: () => setSafetyEvent(null),
    lastPrBanner,
    soundMuted,
    toggleSoundMuted,
    showDemoPip,
    setShowDemoPip,
    activeExercise,
    missingExerciseId,
    activeExercisePr,
    overloadSuggestion,
    vbtMetrics,
    symmetryMetrics,
    activeTemplateName,
    routineSteps,
    currentStep,
    currentStepIdx,
    restSecondsRemaining,
    musicProviders,
    musicConfigured:
      musicProviders.some((p) => p.configured) || Boolean(musicState.isConnected),
    musicState,
    musicError,
    clearMusicError: () => setMusicError(null),
    webPlayerEnabled,
    setWebPlayerEnabled,
    webPlayerReady,
    webPlayerDeviceId,
    playlists,
    favoritePlaylistIds,
    devices,
    sendWs,
    setWeight,
    setTargetWeight: setWeight,
    toggleWeight,
    setWeightEnabled,
    setWeightMode,
    setAccessory,
    activeAccessory,
    alignMockArmsToExercise,
    switchUser,
    updateUserPreferences,
    createUser,
    deleteUser,
    togglePartnerMode,
    selectFreeExercise,
    selectExercise: selectFreeExercise,
    startWorkoutTemplate,
    stepRoutine,
    logCompletedSet,
    completeSet,
    setRepCount,
    resetReps,
    repConfirm,
    confirmRepCount,
    cancelRepConfirm,
    finishActiveWorkout,
    lastCompletedWorkoutSummary,
    motorNotice,
    busy,
    dismissWorkoutSummary: () => setLastCompletedWorkoutSummary(null),
    skipRestTimer: () => sendWs({ type: 'skip_rest_timer' }),
    skipRest: () => sendWs({ type: 'skip_rest_timer' }),
    extendRestTimer: (sec = 15) =>
      sendWs({ type: 'start_rest_timer', seconds: restSecondsRemaining + sec }),
    toggleMusicPlay,
    nextTrack,
    previousTrack,
    setMusicVolume,
    playPlaylist,
    fetchPlaylistTracks,
    transferMusicDevice,
    toggleFavoritePlaylist,
    refreshMusicNow,
    switchMusicProvider,
    refreshBootstrap,
    refreshUserHistory,
    subscribeLiveTelemetry,
    exercisesLoaded,
    serverMode,
    isSyncHub: serverMode === 'sync-hub',
    tonalSyncConnected,
    experimentalModesEnabled,
    setExperimentalModesEnabled,
  };
}
