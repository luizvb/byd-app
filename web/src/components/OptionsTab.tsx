import { useCallback, useEffect, useState } from 'react';
import {
  AlertTriangle,
  CheckCircle2,
  Cloud,
  Copy,
  Download,
  Eye,
  EyeOff,
  FileJson,
  FileSpreadsheet,
  FlaskConical,
  Globe,
  KeyRound,
  Link2,
  RefreshCw,
  Send,
  Smartphone,
  Trash2,
  Wifi,
} from 'lucide-react';
import type { CarSyncBundle, ConnectionMode, GeminiKeyStatus, WebPrefs } from '../types';
import {
  carClient,
  DEFAULT_PREFS,
  isMixedContentBlocked,
  parsePairingInput,
} from '../services/carClient';
import {
  buildTextSummary,
  exportAutonomyCsv,
  exportChargesCsv,
  exportFullReportJson,
  exportTripsCsv,
} from '../services/exportUtils';

export interface OptionsTabProps {
  bundle: CarSyncBundle;
  prefs: WebPrefs;
  onSavePrefs: (next: WebPrefs) => void;
  onRefresh: () => void | Promise<void>;
  onToast: (message: string, isError?: boolean) => void;
}

type StatusTone = 'idle' | 'pending' | 'ok' | 'err';

const REFRESH_OPTIONS = [
  { label: 'Manual', sec: 0 },
  { label: '5s', sec: 5 },
  { label: '10s', sec: 10 },
  { label: '30s', sec: 30 },
  { label: '60s', sec: 60 },
] as const;

export function OptionsTab({
  bundle,
  prefs,
  onSavePrefs,
  onRefresh,
  onToast,
}: OptionsTabProps) {
  const [draft, setDraft] = useState<WebPrefs>(prefs);
  const [showToken, setShowToken] = useState(false);
  const [pairInput, setPairInput] = useState('');

  const [testingConn, setTestingConn] = useState(false);
  const [connFeedback, setConnFeedback] = useState<{ tone: StatusTone; message: string }>({
    tone: 'idle',
    message: '',
  });

  const [geminiStatus, setGeminiStatus] = useState<GeminiKeyStatus | null>(null);
  const [geminiFeedback, setGeminiFeedback] = useState<{ tone: StatusTone; message: string }>({
    tone: 'idle',
    message: 'Verificando status da chave no carro...',
  });
  const [geminiKeyInput, setGeminiKeyInput] = useState('');
  const [geminiBusy, setGeminiBusy] = useState(false);

  const [prevPrefs, setPrevPrefs] = useState<WebPrefs>(prefs);
  if (prevPrefs !== prefs) {
    setPrevPrefs(prefs);
    setDraft(prefs);
  }

  const loadGeminiStatus = useCallback(
    async (targetPrefs: WebPrefs, notify = false) => {
      if (targetPrefs.connectionMode === 'CLOUD_RELAY') {
        setGeminiStatus(null);
        setGeminiFeedback({
          tone: 'idle',
          message: 'Disponível apenas em conexão Direto / Túnel HTTPS (ou Modo Demo).',
        });
        return;
      }
      if (targetPrefs.connectionMode === 'DIRECT_HTTP') {
        const cleanUrl = targetPrefs.directUrl.trim();
        if (!cleanUrl) {
          setGeminiStatus(null);
          setGeminiFeedback({
            tone: 'idle',
            message: 'Configure e salve a URL Direta / Túnel HTTPS acima para consultar o carro.',
          });
          return;
        }
        if (isMixedContentBlocked(cleanUrl)) {
          setGeminiStatus(null);
          setGeminiFeedback({
            tone: 'err',
            message: 'Bloqueio HTTPS: use um túnel HTTPS (Cloudflare / Tailscale) para acessar o carro.',
          });
          return;
        }
      }

      setGeminiBusy(true);
      setGeminiFeedback({ tone: 'pending', message: 'Consultando chave Gemini no carro...' });
      try {
        const status = await carClient.fetchGeminiKeyStatus(targetPrefs);
        setGeminiStatus(status);
        const label = status.configured ? status.masked : 'Não configurada';
        setGeminiFeedback({ tone: status.configured ? 'ok' : 'idle', message: `Status: ${label}` });
        if (notify) onToast(`Chave Gemini: ${label}`);
      } catch (err) {
        const msg = err instanceof Error ? err.message : 'Não foi possível consultar a chave Gemini.';
        setGeminiStatus(null);
        setGeminiFeedback({ tone: 'err', message: msg });
        if (notify) onToast(msg, true);
      } finally {
        setGeminiBusy(false);
      }
    },
    [onToast]
  );

  useEffect(() => {
    let cancelled = false;
    const keyPrefs: WebPrefs = {
      ...DEFAULT_PREFS,
      connectionMode: prefs.connectionMode,
      directUrl: prefs.directUrl,
      apiToken: prefs.apiToken,
    };
    const timer = window.setTimeout(() => {
      if (!cancelled) {
        void loadGeminiStatus(keyPrefs, false);
      }
    }, 0);
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [prefs.connectionMode, prefs.directUrl, prefs.apiToken, loadGeminiStatus]);

  const mixedContentBlocked =
    draft.connectionMode === 'DIRECT_HTTP' && isMixedContentBlocked(draft.directUrl);

  const currentOrigin =
    typeof window !== 'undefined' && window.location.origin ? window.location.origin : '';

  const setMode = (mode: ConnectionMode) => {
    setDraft((prev) => ({ ...prev, connectionMode: mode }));
    setConnFeedback({ tone: 'idle', message: '' });
  };

  const handleSelectRefreshInterval = (sec: number) => {
    const nextDraft = { ...draft, refreshIntervalSec: sec };
    setDraft(nextDraft);
    const sameConnection =
      draft.connectionMode === prefs.connectionMode &&
      draft.directUrl === prefs.directUrl &&
      draft.cloudUrl === prefs.cloudUrl &&
      draft.apiToken === prefs.apiToken;
    if (sameConnection) {
      onSavePrefs({ ...prefs, refreshIntervalSec: sec });
      onToast(sec === 0 ? 'Atualização automática: Manual' : `Atualização automática: ${sec}s`);
    }
  };

  const handleTestConnection = async () => {
    if (testingConn) return;
    setTestingConn(true);
    setConnFeedback({ tone: 'pending', message: 'Testando conexão com o veículo...' });
    try {
      const result = await carClient.testConnection(draft);
      setConnFeedback({ tone: 'ok', message: result });
      onToast(result);
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Falha ao testar conexão.';
      setConnFeedback({ tone: 'err', message: msg });
      onToast(msg, true);
    } finally {
      setTestingConn(false);
    }
  };

  const handleSaveAndConnect = () => {
    const normalized: WebPrefs = {
      ...draft,
      directUrl: draft.directUrl.trim(),
      cloudUrl: draft.cloudUrl.trim(),
      apiToken: draft.apiToken.trim(),
    };

    if (normalized.connectionMode === 'DIRECT_HTTP' && !normalized.directUrl) {
      const msg = 'Informe a URL Direta / Túnel HTTPS do carro antes de salvar.';
      setConnFeedback({ tone: 'err', message: msg });
      onToast(msg, true);
      return;
    }
    if (normalized.connectionMode === 'CLOUD_RELAY' && !normalized.cloudUrl) {
      const msg = 'Informe a URL da Nuvem (Firebase RTDB ou REST) antes de salvar.';
      setConnFeedback({ tone: 'err', message: msg });
      onToast(msg, true);
      return;
    }

    onSavePrefs(normalized);
    setConnFeedback({ tone: 'pending', message: 'Configurações salvas. Sincronizando...' });
    onToast('Configurações salvas · Sincronizando');
    void onRefresh();
  };

  const handleImportPairing = () => {
    const parsed = parsePairingInput(pairInput);
    if (!parsed) {
      onToast('Link inválido. Cole songplus://pair?... ou uma URL http(s)://.', true);
      return;
    }
    const nextPrefs: WebPrefs = {
      ...draft,
      connectionMode: parsed.mode,
      directUrl: parsed.directUrl || draft.directUrl,
      cloudUrl: parsed.cloudUrl || draft.cloudUrl,
      apiToken: parsed.token || draft.apiToken,
      vehicleName: parsed.vehicleName || draft.vehicleName,
    };
    setDraft(nextPrefs);
    setPairInput('');
    onSavePrefs(nextPrefs);
    setConnFeedback({
      tone: 'ok',
      message: `Pareamento importado (${parsed.mode === 'CLOUD_RELAY' ? 'Nuvem' : 'Direto / Túnel'}). Conectando...`,
    });
    onToast('Pareamento importado com sucesso!');
    void onRefresh();
  };

  const handleSendGeminiKey = async () => {
    if (geminiBusy) return;
    const trimmed = geminiKeyInput.trim();
    if (trimmed.length < 10) {
      const msg = 'Cole uma chave API Gemini válida (mínimo 10 caracteres).';
      setGeminiFeedback({ tone: 'err', message: msg });
      onToast(msg, true);
      return;
    }
    setGeminiBusy(true);
    setGeminiFeedback({ tone: 'pending', message: 'Enviando nova chave Gemini para o carro...' });
    try {
      const msg = await carClient.updateGeminiApiKey(draft, trimmed);
      setGeminiKeyInput('');
      onToast(msg);
      await loadGeminiStatus(draft, false);
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Falha ao enviar chave Gemini.';
      setGeminiFeedback({ tone: 'err', message: msg });
      onToast(msg, true);
    } finally {
      setGeminiBusy(false);
    }
  };

  const handleClearGeminiKey = async () => {
    if (geminiBusy) return;
    setGeminiBusy(true);
    setGeminiFeedback({ tone: 'pending', message: 'Removendo chave antiga do carro...' });
    try {
      const msg = await carClient.clearGeminiApiKey(draft);
      setGeminiKeyInput('');
      onToast(msg);
      await loadGeminiStatus(draft, false);
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Falha ao limpar chave Gemini.';
      setGeminiFeedback({ tone: 'err', message: msg });
      onToast(msg, true);
    } finally {
      setGeminiBusy(false);
    }
  };

  const handleToggleUnits = (showBar: boolean) => {
    setDraft((prev) => ({ ...prev, showBarUnits: showBar }));
    onSavePrefs({ ...prefs, showBarUnits: showBar });
    onToast(`Pressão dos pneus em ${showBar ? 'bar' : 'PSI'}`);
  };

  const handleCopyText = async (text: string, successMessage: string) => {
    try {
      if (!navigator.clipboard) {
        throw new Error('Área de transferência indisponível neste navegador.');
      }
      await navigator.clipboard.writeText(text);
      onToast(successMessage);
    } catch (err) {
      onToast(
        err instanceof Error ? err.message : 'Não foi possível copiar para a área de transferência.',
        true
      );
    }
  };

  const geminiDisabled = geminiBusy || draft.connectionMode === 'CLOUD_RELAY';

  return (
    <div className="stack-md">
      {/* 1. Conexão com o Carro */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">Conectividade &amp; Telemetria</div>
            <h2 className="card-title">Conexão com o Carro</h2>
            <p className="card-subtitle">
              Escolha entre túnel direto HTTPS, nuvem Firebase RTDB ou modo demonstração.
            </p>
          </div>
          <span
            className={`badge ${
              prefs.connectionMode === 'DEMO'
                ? 'warm'
                : prefs.connectionMode === 'DIRECT_HTTP'
                  ? 'cyan'
                  : 'mint'
            }`}
          >
            {prefs.connectionMode === 'DIRECT_HTTP'
              ? 'DIRETO'
              : prefs.connectionMode === 'CLOUD_RELAY'
                ? 'NUVEM'
                : 'DEMO'}
          </span>
        </div>

        <div className="stack-md">
          <div>
            <div className="field-label">Modo de Conexão</div>
            <div className="seg-rail full">
              <button
                type="button"
                className={`seg-item ${draft.connectionMode === 'DIRECT_HTTP' ? 'active-cyan' : ''}`}
                onClick={() => setMode('DIRECT_HTTP')}
              >
                <Wifi size={14} />
                Direto / Túnel
              </button>
              <button
                type="button"
                className={`seg-item ${draft.connectionMode === 'CLOUD_RELAY' ? 'active' : ''}`}
                onClick={() => setMode('CLOUD_RELAY')}
              >
                <Cloud size={14} />
                Nuvem / Internet
              </button>
              <button
                type="button"
                className={`seg-item ${draft.connectionMode === 'DEMO' ? 'active' : ''}`}
                onClick={() => setMode('DEMO')}
              >
                <FlaskConical size={14} />
                Demo
              </button>
            </div>
          </div>

          {draft.connectionMode === 'DIRECT_HTTP' && (
            <div>
              <label className="field-label" htmlFor="opt-direct-url">
                URL Direta / Túnel HTTPS
              </label>
              <input
                id="opt-direct-url"
                type="url"
                className="text-input mono"
                placeholder="https://seu-carro.trycloudflare.com"
                value={draft.directUrl}
                onChange={(e) => setDraft((prev) => ({ ...prev, directUrl: e.target.value }))}
              />
              {mixedContentBlocked && (
                <div
                  className="feedback-bar err"
                  role="alert"
                  style={{
                    marginTop: '8px',
                    display: 'flex',
                    alignItems: 'flex-start',
                    gap: '8px',
                  }}
                >
                  <AlertTriangle size={16} style={{ flexShrink: 0, marginTop: '2px' }} />
                  <span>
                    <strong>Aviso de Mixed Content (HTTPS):</strong> este painel está aberto em
                    HTTPS e navegadores bloqueiam endereços <code>http://</code> locais. Use um
                    túnel HTTPS (Cloudflare Tunnel ou Tailscale HTTPS) ou alterne para{' '}
                    <strong>Nuvem / Internet</strong>.
                  </span>
                </div>
              )}
            </div>
          )}

          {draft.connectionMode === 'CLOUD_RELAY' && (
            <div>
              <label className="field-label" htmlFor="opt-cloud-url">
                URL da Nuvem (Firebase RTDB ou REST)
              </label>
              <input
                id="opt-cloud-url"
                type="url"
                className="text-input mono"
                placeholder="https://seu-projeto-default-rtdb.firebaseio.com/songplus"
                value={draft.cloudUrl}
                onChange={(e) => setDraft((prev) => ({ ...prev, cloudUrl: e.target.value }))}
              />
            </div>
          )}

          {draft.connectionMode !== 'DEMO' && (
            <div>
              <label className="field-label" htmlFor="opt-api-token">
                Token de Acesso (Bearer / Firebase Auth)
              </label>
              <div style={{ display: 'flex', gap: '8px', alignItems: 'center' }}>
                <input
                  id="opt-api-token"
                  type={showToken ? 'text' : 'password'}
                  className="text-input mono"
                  autoComplete="off"
                  placeholder="Cole o token configurado no app do carro"
                  value={draft.apiToken}
                  onChange={(e) => setDraft((prev) => ({ ...prev, apiToken: e.target.value }))}
                />
                <button
                  type="button"
                  className="icon-btn"
                  style={{ width: '44px', height: '44px', flexShrink: 0 }}
                  aria-label={showToken ? 'Ocultar token' : 'Mostrar token'}
                  onClick={() => setShowToken((v) => !v)}
                >
                  {showToken ? <EyeOff size={18} /> : <Eye size={18} />}
                </button>
              </div>
            </div>
          )}

          <div>
            <div className="field-label">Atualização Automática</div>
            <div className="seg-rail full">
              {REFRESH_OPTIONS.map((opt) => (
                <button
                  key={opt.sec}
                  type="button"
                  className={`seg-item mono ${draft.refreshIntervalSec === opt.sec ? 'active' : ''}`}
                  onClick={() => handleSelectRefreshInterval(opt.sec)}
                >
                  {opt.label}
                </button>
              ))}
            </div>
          </div>

          <div className="btn-grid">
            <button
              type="button"
              className="ctrl-btn"
              disabled={testingConn}
              onClick={() => void handleTestConnection()}
            >
              <CheckCircle2 size={15} />
              {testingConn ? 'Testando...' : 'Testar Conexão'}
            </button>
            <button
              type="button"
              className="ctrl-btn active-primary"
              onClick={handleSaveAndConnect}
            >
              <RefreshCw size={15} />
              Salvar &amp; Conectar
            </button>
          </div>

          {connFeedback.message && (
            <div
              className={
                connFeedback.tone === 'idle'
                  ? 'feedback-bar'
                  : `feedback-bar ${connFeedback.tone}`
              }
              role="status"
            >
              {connFeedback.message}
            </div>
          )}

          {/* Pareamento Rápido */}
          <div className="card-low">
            <label
              className="field-label"
              htmlFor="opt-pairing-input"
              style={{ display: 'flex', alignItems: 'center', gap: '6px' }}
            >
              <Link2 size={13} />
              Pareamento Rápido (songplus://pair?...)
            </label>
            <p className="card-subtitle" style={{ marginTop: 0, marginBottom: '8px' }}>
              Cole o link gerado na multimídia do carro para configurar URL e token em 1 toque.
            </p>
            <div style={{ display: 'flex', gap: '8px', flexWrap: 'wrap' }}>
              <input
                id="opt-pairing-input"
                type="text"
                className="text-input mono"
                style={{ flex: '1 1 220px' }}
                placeholder="songplus://pair?mode=CLOUD_RELAY&cloudUrl=...&token=..."
                value={pairInput}
                onChange={(e) => setPairInput(e.target.value)}
              />
              <button
                type="button"
                className="ctrl-btn active-cyan"
                disabled={!pairInput.trim()}
                onClick={handleImportPairing}
              >
                <Link2 size={15} />
                Importar Link
              </button>
            </div>
          </div>
        </div>
      </section>

      {/* 2. Chave API Gemini */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">Assistente de Voz no Carro</div>
            <h2 className="card-title">Chave API Gemini (Carro via Direto / Túnel)</h2>
            <p className="card-subtitle">
              Atualize ou remova remotamente a chave Gemini armazenada na multimídia. Apenas o
              status mascarado é exibido.
            </p>
          </div>
          <KeyRound size={18} style={{ color: 'var(--cyan)' }} />
        </div>

        <div className="stack-md">
          <div
            className={
              geminiFeedback.tone === 'idle'
                ? 'feedback-bar'
                : `feedback-bar ${geminiFeedback.tone}`
            }
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              gap: '8px',
              flexWrap: 'wrap',
            }}
          >
            <span className="mono">{geminiFeedback.message}</span>
            {geminiStatus && (
              <span className={`badge ${geminiStatus.configured ? 'mint' : 'warm'}`}>
                {geminiStatus.configured ? geminiStatus.masked : 'Não configurada'}
              </span>
            )}
          </div>

          <div>
            <label className="field-label" htmlFor="opt-gemini-key">
              Nova Chave API Gemini
            </label>
            <input
              id="opt-gemini-key"
              type="password"
              className="text-input mono"
              autoComplete="off"
              disabled={geminiDisabled}
              placeholder="Cole a nova chave AIza..."
              value={geminiKeyInput}
              onChange={(e) => setGeminiKeyInput(e.target.value)}
            />
          </div>

          <div className="btn-grid-3">
            <button
              type="button"
              className="ctrl-btn active-cyan"
              disabled={geminiDisabled}
              onClick={() => void handleSendGeminiKey()}
            >
              <Send size={15} />
              Enviar p/ Carro
            </button>
            <button
              type="button"
              className="ctrl-btn danger"
              disabled={geminiDisabled}
              onClick={() => void handleClearGeminiKey()}
            >
              <Trash2 size={15} />
              Limpar Antiga
            </button>
            <button
              type="button"
              className="ctrl-btn"
              disabled={geminiBusy}
              onClick={() => void loadGeminiStatus(draft, true)}
            >
              <RefreshCw size={15} />
              Atualizar Status
            </button>
          </div>
        </div>
      </section>

      {/* 3. Unidades & Exibição */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">Preferências &amp; Instalação PWA</div>
            <h2 className="card-title">Unidades &amp; Exibição</h2>
          </div>
          <Smartphone size={18} style={{ color: 'var(--on-surface-variant)' }} />
        </div>

        <div className="stack-md">
          <div className="list-item">
            <div>
              <div style={{ fontWeight: 700, fontSize: '0.88rem' }}>Pressão dos Pneus (TPMS)</div>
              <div className="card-subtitle" style={{ marginTop: '2px' }}>
                Unidade exibida nos cartões de telemetria
              </div>
            </div>
            <div className="seg-rail">
              <button
                type="button"
                className={`seg-item mono ${!prefs.showBarUnits ? 'active' : ''}`}
                onClick={() => handleToggleUnits(false)}
              >
                PSI
              </button>
              <button
                type="button"
                className={`seg-item mono ${prefs.showBarUnits ? 'active' : ''}`}
                onClick={() => handleToggleUnits(true)}
              >
                bar
              </button>
            </div>
          </div>

          <div className="card-low">
            <div
              className="field-label"
              style={{ display: 'flex', alignItems: 'center', gap: '6px' }}
            >
              <Smartphone size={13} />
              Instalar como Aplicativo (PWA)
            </div>
            <p className="card-subtitle" style={{ marginTop: 0 }}>
              <strong>iPhone / iPad (Safari):</strong> toque em <em>Compartilhar → Adicionar à Tela de Início</em>.
              <br />
              <strong>Android (Chrome):</strong> toque no <em>Menu (⋮) → Instalar aplicativo</em>.
            </p>
          </div>

          <div className="card-low">
            <div
              className="field-label"
              style={{ display: 'flex', alignItems: 'center', gap: '6px' }}
            >
              <Globe size={13} />
              CORS para Modo Direto / Túnel (Vercel)
            </div>
            <p className="card-subtitle" style={{ marginTop: 0 }}>
              Ao conectar via <strong>Direto / Túnel HTTPS</strong>, adicione a origem deste painel
              no app do carro em{' '}
              <em>Configurações → Conectividade → Origens Web Permitidas (CORS)</em>.
            </p>
            {currentOrigin && (
              <div
                style={{
                  marginTop: '8px',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: '8px',
                  flexWrap: 'wrap',
                }}
              >
                <span className="badge cyan mono">{currentOrigin}</span>
                <button
                  type="button"
                  className="ctrl-btn"
                  style={{ minHeight: '34px', padding: '4px 10px', fontSize: '0.76rem' }}
                  onClick={() => void handleCopyText(currentOrigin, 'Origem copiada para o CORS!')}
                >
                  <Copy size={13} />
                  Copiar Origem
                </button>
              </div>
            )}
          </div>
        </div>
      </section>

      {/* 4. Central de Exportação */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">Backup &amp; Relatórios</div>
            <h2 className="card-title">Central de Exportação</h2>
            <p className="card-subtitle mono">
              {bundle.history.trips.length} viagens · {bundle.history.charges.length} recargas ·{' '}
              {bundle.autonomySamples.length} amostras de autonomia
            </p>
          </div>
          <Download size={18} style={{ color: 'var(--primary)' }} />
        </div>

        <div className="btn-grid">
          <button
            type="button"
            className="ctrl-btn"
            onClick={() => {
              exportFullReportJson(bundle);
              onToast('Relatório completo JSON baixado.');
            }}
          >
            <FileJson size={15} />
            Relatório Completo (JSON)
          </button>
          <button
            type="button"
            className="ctrl-btn"
            onClick={() => {
              exportTripsCsv(bundle);
              onToast('Histórico de viagens CSV baixado.');
            }}
          >
            <FileSpreadsheet size={15} />
            Viagens (CSV)
          </button>
          <button
            type="button"
            className="ctrl-btn"
            onClick={() => {
              exportChargesCsv(bundle);
              onToast('Histórico de recargas CSV baixado.');
            }}
          >
            <FileSpreadsheet size={15} />
            Recargas (CSV)
          </button>
          <button
            type="button"
            className="ctrl-btn"
            onClick={() => {
              exportAutonomyCsv(bundle);
              onToast('Histórico de autonomia CSV baixado.');
            }}
          >
            <FileSpreadsheet size={15} />
            Histórico de Autonomia (CSV)
          </button>
        </div>

        <button
          type="button"
          className="ctrl-btn active-primary"
          style={{ width: '100%', marginTop: '10px' }}
          onClick={() =>
            void handleCopyText(buildTextSummary(bundle), 'Resumo copiado para a área de transferência!')
          }
        >
          <Copy size={15} />
          Copiar Resumo (Texto)
        </button>
      </section>
    </div>
  );
}
