import { useCallback, useEffect, useRef, useState } from 'react';
import {
  AlertTriangle,
  BatteryCharging,
  Camera,
  Car,
  RefreshCw,
  Settings,
  SlidersHorizontal,
} from 'lucide-react';
import type { CarSyncBundle, ConnectionHealth, TabKey, WebPrefs } from './types';
import { formatRelativeAge } from './types';
import {
  carClient,
  loadPrefs,
  parsePairingFromWindowSearch,
  savePrefs,
} from './services/carClient';
import { buildInitialDemoBundle } from './services/demoData';
import { HomeTab } from './components/HomeTab';
import { BatteryTab } from './components/BatteryTab';
import { CamerasTab } from './components/CamerasTab';
import { ControlsTab } from './components/ControlsTab';
import type { ControlFeedback } from './components/ControlsTab';
import { OptionsTab } from './components/OptionsTab';

interface BootState {
  prefs: WebPrefs;
  importedFromUrl: boolean;
}

function initBootState(): BootState {
  const saved = loadPrefs();
  const pairing = parsePairingFromWindowSearch();
  if (!pairing) {
    return { prefs: saved, importedFromUrl: false };
  }
  const merged: WebPrefs = {
    ...saved,
    connectionMode: pairing.mode,
    directUrl: pairing.directUrl || saved.directUrl,
    cloudUrl: pairing.cloudUrl || saved.cloudUrl,
    apiToken: pairing.token || saved.apiToken,
    vehicleName: pairing.vehicleName || saved.vehicleName,
  };
  savePrefs(merged);
  return { prefs: merged, importedFromUrl: true };
}

const NAV_ITEMS: ReadonlyArray<{
  key: TabKey;
  label: string;
  Icon: typeof Car;
}> = [
  { key: 'home', label: 'Início', Icon: Car },
  { key: 'battery', label: 'Bateria', Icon: BatteryCharging },
  { key: 'cameras', label: 'Câmeras', Icon: Camera },
  { key: 'controls', label: 'Controles', Icon: SlidersHorizontal },
  { key: 'options', label: 'Opções', Icon: Settings },
];

function healthLabel(health: ConnectionHealth): string {
  switch (health) {
    case 'LIVE':
      return 'AO VIVO';
    case 'STALE':
      return 'ATRASADO';
    case 'OFFLINE':
      return 'OFFLINE';
    case 'DEMO':
      return 'DEMO';
  }
}

export default function App() {
  const [boot] = useState<BootState>(() => initBootState());
  const [prefs, setPrefs] = useState<WebPrefs>(boot.prefs);
  const [bundle, setBundle] = useState<CarSyncBundle>(() => buildInitialDemoBundle());
  const [activeTab, setActiveTab] = useState<TabKey>('home');
  const [refreshing, setRefreshing] = useState(false);
  const [commandBusy, setCommandBusy] = useState(false);
  const [lastError, setLastError] = useState<string | null>(null);
  const [toast, setToast] = useState<{ message: string; isError: boolean } | null>(() =>
    boot.importedFromUrl
      ? { message: 'Pareamento importado da URL! Conectando ao veículo...', isError: false }
      : null
  );
  const [feedback, setFeedback] = useState<ControlFeedback>({ tone: 'idle', message: '' });
  const [nowMs, setNowMs] = useState(() => Date.now());

  const prefsRef = useRef<WebPrefs>(prefs);
  const activeTabRef = useRef<TabKey>(activeTab);
  const refreshInFlightRef = useRef(false);
  const refreshSeqRef = useRef(0);
  const toastTimerRef = useRef<number | null>(null);
  const postCmdTimerRef = useRef<number | null>(null);

  useEffect(() => {
    prefsRef.current = prefs;
  }, [prefs]);

  useEffect(() => {
    activeTabRef.current = activeTab;
  }, [activeTab]);

  const showToast = useCallback((message: string, isError = false) => {
    setToast({ message, isError });
    if (toastTimerRef.current !== null) {
      window.clearTimeout(toastTimerRef.current);
    }
    toastTimerRef.current = window.setTimeout(() => {
      setToast(null);
      toastTimerRef.current = null;
    }, 3600);
  }, []);

  useEffect(() => {
    return () => {
      if (toastTimerRef.current !== null) window.clearTimeout(toastTimerRef.current);
      if (postCmdTimerRef.current !== null) window.clearTimeout(postCmdTimerRef.current);
    };
  }, []);

  // Strip query params after importing a pairing link from window.location.search
  useEffect(() => {
    if (boot.importedFromUrl && typeof window !== 'undefined') {
      const cleanPath = `${window.location.pathname}${window.location.hash}`;
      window.history.replaceState({}, document.title, cleanPath);
      if (toastTimerRef.current !== null) {
        window.clearTimeout(toastTimerRef.current);
      }
      toastTimerRef.current = window.setTimeout(() => {
        setToast(null);
        toastTimerRef.current = null;
      }, 3600);
    }
  }, [boot.importedFromUrl]);

  // Keep relative sync age and LIVE/STALE badge ticking smoothly
  useEffect(() => {
    const id = window.setInterval(() => setNowMs(Date.now()), 10_000);
    return () => window.clearInterval(id);
  }, []);

  const refreshBundle = useCallback(async (includeSnapshot = true, force = true) => {
    if (!force && refreshInFlightRef.current) return;
    const seq = ++refreshSeqRef.current;
    refreshInFlightRef.current = true;
    setRefreshing(true);
    try {
      const next = await carClient.fetchSyncBundle(prefsRef.current, includeSnapshot);
      if (seq !== refreshSeqRef.current) return;
      setBundle(next);
      setLastError(null);
      setNowMs(Date.now());
    } catch (err) {
      if (seq !== refreshSeqRef.current) return;
      const msg = err instanceof Error ? err.message : 'Falha ao sincronizar telemetria.';
      setLastError(msg);
    } finally {
      if (seq === refreshSeqRef.current) {
        refreshInFlightRef.current = false;
        setRefreshing(false);
      }
    }
  }, []);

  // Initial sync on mount
  useEffect(() => {
    void refreshBundle(true, true);
  }, [refreshBundle]);

  // Auto-refresh interval (pauses when tab is hidden)
  useEffect(() => {
    if (prefs.refreshIntervalSec <= 0) return;

    const triggerTick = () => {
      if (document.visibilityState === 'visible') {
        void refreshBundle(activeTabRef.current === 'cameras', false);
      }
    };

    const intervalId = window.setInterval(triggerTick, prefs.refreshIntervalSec * 1000);
    const onVisibility = () => {
      if (document.visibilityState === 'visible' && prefsRef.current.connectionMode !== 'DEMO') {
        void refreshBundle(activeTabRef.current === 'cameras', false);
      }
    };
    document.addEventListener('visibilitychange', onVisibility);

    return () => {
      window.clearInterval(intervalId);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [prefs.refreshIntervalSec, refreshBundle]);

  const handleSavePrefs = useCallback((next: WebPrefs) => {
    prefsRef.current = next;
    savePrefs(next);
    setPrefs(next);
    if (next.connectionMode === 'DEMO') {
      setLastError(null);
    }
  }, []);

  const handleCommand = useCallback(
    async (cmd: string) => {
      if (commandBusy) return;
      setCommandBusy(true);
      setFeedback({ tone: 'pending', message: `Enviando comando ${cmd}...` });
      try {
        const res = await carClient.sendVehicleCommand(prefsRef.current, cmd);
        if (res.updatedBundle) {
          setBundle(res.updatedBundle);
          setNowMs(Date.now());
        }
        setFeedback({ tone: 'ok', message: res.message });
        showToast(res.message);

        if (prefsRef.current.connectionMode !== 'DEMO') {
          if (postCmdTimerRef.current !== null) {
            window.clearTimeout(postCmdTimerRef.current);
          }
          postCmdTimerRef.current = window.setTimeout(() => {
            postCmdTimerRef.current = null;
            void refreshBundle(false);
          }, 700);
        }
      } catch (err) {
        const msg = err instanceof Error ? err.message : 'Falha ao enviar comando ao carro.';
        setFeedback({ tone: 'err', message: msg });
        showToast(msg, true);
      } finally {
        setCommandBusy(false);
      }
    },
    [commandBusy, refreshBundle, showToast]
  );

  const health: ConnectionHealth =
    prefs.connectionMode === 'DEMO'
      ? 'DEMO'
      : lastError
        ? 'OFFLINE'
        : nowMs - bundle.syncedAtMs < 45_000
          ? 'LIVE'
          : 'STALE';

  const s = bundle.status;

  return (
    <div className="app-shell">
      <aside className="side-rail" aria-label="Navegação principal">
        <div className="rail-brand">
          <div className="rail-brand-title">Song Plus Companion</div>
          <div className="rail-brand-sub">BYD DM-i · Painel Web</div>
        </div>
        {NAV_ITEMS.map(({ key, label, Icon }) => (
          <button
            key={key}
            type="button"
            className={`rail-nav-btn ${activeTab === key ? 'active' : ''}`}
            aria-current={activeTab === key ? 'page' : undefined}
            onClick={() => setActiveTab(key)}
          >
            <Icon size={18} />
            <span>{label}</span>
          </button>
        ))}
      </aside>

      <div className="main-column">
        <header className="top-header">
          <div className="top-header-inner">
            <div className="header-brand">
              <h1 className="header-title">{bundle.vehicleName || prefs.vehicleName}</h1>
              <div className="header-meta">
                <span className={`health-chip ${health.toLowerCase()}`}>
                  {healthLabel(health)}
                </span>
                <span className="mono">
                  Marcha {s.gear} · {formatRelativeAge(bundle.syncedAtMs, nowMs)}
                </span>
              </div>
            </div>
            <div className="header-actions">
              <button
                type="button"
                className={`icon-btn ${refreshing ? 'spinning' : ''}`}
                disabled={refreshing}
                aria-label="Atualizar telemetria agora"
                title="Atualizar telemetria agora"
                onClick={() => void refreshBundle(true)}
              >
                <RefreshCw size={18} />
              </button>
            </div>
          </div>
        </header>

        {lastError ? (
          <div className="status-banner error" role="alert">
            <AlertTriangle size={14} style={{ flexShrink: 0 }} />
            <span>{lastError}</span>
            <button
              type="button"
              className="status-banner-btn"
              onClick={() => setActiveTab('options')}
            >
              Opções
            </button>
          </div>
        ) : prefs.connectionMode === 'DEMO' ? (
          <div className="status-banner">
            <span>Modo Demo ativo (dados simulados)</span>
            <button
              type="button"
              className="status-banner-btn"
              onClick={() => setActiveTab('options')}
            >
              Conectar ao carro em Opções
            </button>
          </div>
        ) : null}

        <main className="page-content">
          {activeTab === 'home' && (
            <HomeTab
              bundle={bundle}
              showBarUnits={prefs.showBarUnits}
              busy={commandBusy}
              onCommand={handleCommand}
              onNavigate={setActiveTab}
            />
          )}
          {activeTab === 'battery' && (
            <BatteryTab bundle={bundle} prefs={prefs} onToast={showToast} />
          )}
          {activeTab === 'cameras' && (
            <CamerasTab
              bundle={bundle}
              prefs={prefs}
              busy={commandBusy}
              onRefresh={() => refreshBundle(true)}
              onBundleUpdate={setBundle}
              onToast={showToast}
            />
          )}
          {activeTab === 'controls' && (
            <ControlsTab
              bundle={bundle}
              busy={commandBusy}
              feedback={feedback}
              onCommand={handleCommand}
            />
          )}
          {activeTab === 'options' && (
            <OptionsTab
              bundle={bundle}
              prefs={prefs}
              onSavePrefs={handleSavePrefs}
              onRefresh={() => refreshBundle(true)}
              onToast={showToast}
            />
          )}
        </main>
      </div>

      <nav className="bottom-nav" aria-label="Navegação inferior">
        {NAV_ITEMS.map(({ key, label, Icon }) => (
          <button
            key={key}
            type="button"
            className={`bottom-nav-btn ${activeTab === key ? 'active' : ''}`}
            aria-current={activeTab === key ? 'page' : undefined}
            onClick={() => setActiveTab(key)}
          >
            <Icon size={20} />
            <span>{label}</span>
          </button>
        ))}
      </nav>

      {toast && (
        <div
          className={`toast ${toast.isError ? 'error' : ''}`}
          role="status"
          aria-live="polite"
        >
          {toast.message}
        </div>
      )}
    </div>
  );
}
