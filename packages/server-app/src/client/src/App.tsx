import React, { Suspense, lazy, useCallback, useEffect, useState } from 'react';
import { AlertTriangle, Lock, RefreshCw } from 'lucide-react';
import { useSwonalState } from './hooks/useSwonalState';
import { BOOTSTRAP_SLOW_THRESHOLD_MS, shouldShowBootstrapScreen } from './utils/bootstrapState';

const CompanionView = lazy(() => import('./components/CompanionView').then(m => ({ default: m.CompanionView })));
const HistoryView = lazy(() => import('./components/HistoryView').then(m => ({ default: m.HistoryView })));
const KioskView = lazy(() => import('./components/KioskView').then(m => ({ default: m.KioskView })));
const SettingsView = lazy(() => import('./components/SettingsView').then(m => ({ default: m.SettingsView })));
const AdminView = lazy(() => import('./components/AdminView').then(m => ({ default: m.AdminView })));

const RouteLoadingFallback = ({ label = 'Loading View...', hint }: { label?: string; hint?: string }) => (
  <div
    role="status"
    aria-live="polite"
    className="swonal-canvas min-h-screen min-h-[100dvh] flex flex-col items-center justify-center gap-3 px-6 text-center"
  >
    <div
      className="w-9 h-9 rounded-full border-2 border-cyan-500/20 border-t-cyan-400 animate-spin"
      style={{ borderTopColor: 'var(--accent-primary)' }}
    />
    <p className="text-sm font-bold opacity-85">{label}</p>
    {hint ? <p className="text-xs opacity-60 max-w-xs">{hint}</p> : null}
  </div>
);

function BootstrapStatusScreen({
  swonal,
}: {
  swonal: ReturnType<typeof useSwonalState>;
}) {
  const { bootstrapState, refreshBootstrap } = swonal;
  const isError = bootstrapState.status === 'error';

  return (
    <div
      role="status"
      aria-live="polite"
      className="swonal-canvas min-h-screen min-h-[100dvh] flex items-center justify-center p-6"
    >
      <div className="surface-card rounded-3xl p-7 max-w-sm w-full text-center space-y-4">
        {isError ? (
          <>
            <div className="w-12 h-12 rounded-2xl mx-auto flex items-center justify-center bg-amber-500/15 border border-amber-500/35 text-amber-400">
              <AlertTriangle size={24} />
            </div>
            <div className="space-y-1">
              <h1 className="text-lg font-black tracking-tight">Couldn&apos;t Connect to Swonal</h1>
              <p className="text-xs opacity-75">
                {bootstrapState.error ?? 'Unable to load gym state from the server.'}
              </p>
            </div>
            <button
              type="button"
              onClick={() => void refreshBootstrap()}
              disabled={bootstrapState.isRefreshing}
              className="w-full py-3 rounded-xl font-black text-sm text-slate-950 inline-flex items-center justify-center gap-2 disabled:opacity-50"
              style={{ backgroundColor: 'var(--accent-primary)' }}
            >
              <RefreshCw size={15} className={bootstrapState.isRefreshing ? 'animate-spin' : ''} />
              <span>{bootstrapState.isRefreshing ? 'Retrying...' : 'Retry Connection'}</span>
            </button>
          </>
        ) : (
          <>
            <div
              className="w-9 h-9 rounded-full mx-auto border-2 border-cyan-500/20 border-t-cyan-400 animate-spin"
              style={{ borderTopColor: 'var(--accent-primary)' }}
            />
            <div className="space-y-1">
              <h1 className="text-base font-black tracking-tight">Loading Swonal...</h1>
              <p className="text-xs opacity-70">
                {bootstrapState.isSlow
                  ? 'Still waiting on the Swonal server. Check that your server is running on the network.'
                  : 'Syncing profiles, routines, and live gym state.'}
              </p>
            </div>
            {bootstrapState.isSlow ? (
              <button
                type="button"
                onClick={() => void refreshBootstrap()}
                className="elevated-pill px-4 py-2 rounded-xl text-xs font-bold inline-flex items-center gap-1.5"
              >
                <RefreshCw size={13} />
                <span>Retry Now</span>
              </button>
            ) : null}
          </>
        )}
      </div>
    </div>
  );
}

function AuthenticatedApp({ onAuthLock }: { onAuthLock: () => void }) {
  const swonal = useSwonalState();
  const [pathname] = useState(() =>
    typeof window !== 'undefined' ? window.location.pathname : '/'
  );
  const [scale, setScale] = useState(1);

  const isCompanion = pathname.startsWith('/companion');
  const isExplicitKiosk = pathname.startsWith('/kiosk');
  const isSettings = pathname.startsWith('/settings');
  const isAdmin = pathname.startsWith('/admin');
  const isHistory = pathname.startsWith('/history');

  useEffect(() => {
    if (isCompanion || isSettings || isAdmin || isHistory) return;
    const updateScale = () => {
      const vw = window.innerWidth;
      const vh = window.innerHeight;
      // On native 1080x1920 Tonal portrait screen, scale = 1. On desktop monitors, fit cleanly.
      const s = Math.min(vw / 1080, vh / 1920, 1);
      setScale(s);
    };
    updateScale();
    window.addEventListener('resize', updateScale);
    return () => window.removeEventListener('resize', updateScale);
  }, [isCompanion, isSettings, isAdmin, isHistory]);

  const showBootstrapGate = shouldShowBootstrapScreen(swonal.bootstrapState);

  let content: React.ReactNode;
  if (showBootstrapGate) {
    content = <BootstrapStatusScreen swonal={swonal} />;
  } else if (isHistory) {
    content = <HistoryView swonal={swonal} />;
  } else if (isAdmin) {
    content = <AdminView swonal={swonal} />;
  } else if (isSettings) {
    content = <SettingsView swonal={swonal} onAuthLock={onAuthLock} />;
  } else if (isCompanion || (swonal.isSyncHub && !isExplicitKiosk)) {
    content = <CompanionView swonal={swonal} />;
  } else {
    content = (
      <div
        className="w-screen h-screen flex items-center justify-center overflow-hidden"
        style={{ backgroundColor: 'var(--bg-canvas)' }}
      >
        <div
          style={{
            width: 1080,
            height: 1920,
            transform: `scale(${scale})`,
            transformOrigin: 'center center',
          }}
        >
          <KioskView swonal={swonal} />
        </div>
      </div>
    );
  }

  return <Suspense fallback={<RouteLoadingFallback />}>{content}</Suspense>;
}

export function App() {
  const [authChecked, setAuthChecked] = useState(false);
  const [authCheckSlow, setAuthCheckSlow] = useState(false);
  const [authenticated, setAuthenticated] = useState(true);
  const [passcode, setPasscode] = useState('');
  const [loginError, setLoginError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  const checkAuth = useCallback(async () => {
    const controller = new AbortController();
    const slowTimer = setTimeout(() => setAuthCheckSlow(true), BOOTSTRAP_SLOW_THRESHOLD_MS);
    const timeoutTimer = setTimeout(() => controller.abort(), 8000);
    try {
      const resp = await fetch('/api/auth/status', { signal: controller.signal });
      if (resp.ok) {
        const data = (await resp.json()) as { enabled?: boolean; authenticated?: boolean };
        setAuthenticated(!data.enabled || Boolean(data.authenticated));
      }
    } catch {
      // ignore network error or timeout during initial boot; bootstrap screen will surface retry if server is unreachable
    } finally {
      clearTimeout(slowTimer);
      clearTimeout(timeoutTimer);
      setAuthChecked(true);
    }
  }, []);

  useEffect(() => {
    void checkAuth();
  }, [checkAuth]);

  const handleLogin = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!passcode.trim()) return;
    setSubmitting(true);
    setLoginError(null);
    try {
      const resp = await fetch('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ passcode: passcode.trim() }),
      });
      if (resp.ok) {
        setPasscode('');
        setAuthenticated(true);
      } else {
        const err = (await resp.json().catch(() => ({}))) as { error?: string };
        setLoginError(err.error || 'Invalid passcode');
      }
    } finally {
      setSubmitting(false);
    }
  };

  if (!authChecked) {
    return (
      <RouteLoadingFallback
        label="Loading Swonal..."
        hint={
          authCheckSlow
            ? 'Checking connection with your Swonal server...'
            : undefined
        }
      />
    );
  }

  if (!authenticated) {
    return (
      <div className="swonal-canvas min-h-screen min-h-[100dvh] flex items-center justify-center p-6">
        <form
          onSubmit={handleLogin}
          className="surface-card rounded-3xl p-8 max-w-sm w-full space-y-5 text-center"
        >
          <div className="w-14 h-14 rounded-2xl mx-auto flex items-center justify-center elevated-pill">
            <Lock size={26} style={{ color: 'var(--accent-primary)' }} />
          </div>
          <div>
            <h1 className="text-2xl font-black tracking-tight">Swonal Gym Locked</h1>
            <p className="text-xs opacity-70 mt-1">
              Enter your gym passcode to control weights, workouts, and settings.
            </p>
          </div>
          <input
            type="password"
            autoFocus
            value={passcode}
            onChange={(e) => setPasscode(e.target.value)}
            placeholder="Enter passcode"
            className="w-full elevated-pill px-4 py-3 rounded-xl text-center text-base font-bold outline-none"
          />
          {loginError && (
            <p className="text-xs font-bold text-red-400">{loginError}</p>
          )}
          <button
            type="submit"
            disabled={submitting}
            className="w-full py-3 rounded-xl font-black text-sm text-slate-950 disabled:opacity-50"
            style={{ backgroundColor: 'var(--accent-primary)' }}
          >
            {submitting ? 'Unlocking...' : 'Unlock Swonal'}
          </button>
        </form>
      </div>
    );
  }

  return <AuthenticatedApp onAuthLock={() => setAuthenticated(false)} />;
}

export default App;
