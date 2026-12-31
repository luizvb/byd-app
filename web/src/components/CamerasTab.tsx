import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Camera,
  Download,
  Film,
  HardDrive,
  Info,
  Play,
  RefreshCw,
  Shield,
  ShieldCheck,
  Trash,
  Video,
  X,
} from 'lucide-react';
import type { CarSyncBundle, ClipItem, WebPrefs } from '../types';
import {
  formatBytes,
  formatDateTimePt,
  formatPtNum,
  formatRelativeAge,
} from '../types';
import { carClient } from '../services/carClient';

export interface CamerasTabProps {
  bundle: CarSyncBundle;
  prefs: WebPrefs;
  busy: boolean;
  onRefresh: () => void;
  onBundleUpdate: (b: CarSyncBundle) => void;
  onToast: (msg: string, isError?: boolean) => void;
}

type DirectViewMode = 'snapshot' | 'mjpeg';
type ClipFilter = 'ALL' | 'PROTECTED' | 'LOOP';

function drawDemoHudFrame(
  canvas: HTMLCanvasElement,
  bundle: CarSyncBundle,
  tick: number
): void {
  const ctx = canvas.getContext('2d');
  if (!ctx) return;

  const w = canvas.width;
  const h = canvas.height;
  const horizonY = h * 0.43;
  const vanishX = w * 0.5;
  const s = bundle.status;
  const rec = bundle.cameras.dashcamRecording;

  // Sky gradient (night anti-glare)
  const skyGrad = ctx.createLinearGradient(0, 0, 0, horizonY);
  skyGrad.addColorStop(0, '#070b12');
  skyGrad.addColorStop(0.65, '#0e1726');
  skyGrad.addColorStop(1, '#19263a');
  ctx.fillStyle = skyGrad;
  ctx.fillRect(0, 0, w, horizonY);

  // Horizon ambient glow
  const glow = ctx.createRadialGradient(vanishX, horizonY, 10, vanishX, horizonY, w * 0.46);
  glow.addColorStop(0, 'rgba(56, 189, 248, 0.22)');
  glow.addColorStop(0.55, 'rgba(78, 222, 163, 0.06)');
  glow.addColorStop(1, 'rgba(7, 11, 18, 0)');
  ctx.fillStyle = glow;
  ctx.fillRect(0, 0, w, horizonY + 30);

  // Subtle city skyline silhouette on horizon
  ctx.fillStyle = '#0c131f';
  const buildings = [
    [40, 26, 48], [96, 42, 34], [140, 22, 56], [208, 36, 40],
    [270, 18, 62], [650, 28, 52], [712, 46, 36], [760, 24, 58],
    [830, 38, 44], [886, 20, 48],
  ];
  for (const [bx, bh, bw] of buildings) {
    ctx.fillRect(bx, horizonY - bh, bw, bh);
  }

  // Road surface gradient
  const roadGrad = ctx.createLinearGradient(0, horizonY, 0, h);
  roadGrad.addColorStop(0, '#131822');
  roadGrad.addColorStop(0.5, '#10141c');
  roadGrad.addColorStop(1, '#090c11');
  ctx.fillStyle = roadGrad;
  ctx.fillRect(0, horizonY, w, h - horizonY);

  // Horizon line
  ctx.strokeStyle = 'rgba(148, 163, 184, 0.24)';
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(0, horizonY);
  ctx.lineTo(w, horizonY);
  ctx.stroke();

  // Perspective outer lane boundaries
  ctx.strokeStyle = 'rgba(148, 163, 184, 0.22)';
  ctx.lineWidth = 2;
  ctx.beginPath();
  ctx.moveTo(vanishX - 42, horizonY);
  ctx.lineTo(w * 0.08, h - 54);
  ctx.moveTo(vanishX + 42, horizonY);
  ctx.lineTo(w * 0.92, h - 54);
  ctx.stroke();

  // Animated center dashed lane dividers
  const dashPhase = (tick % 12) / 12;
  for (let i = 0; i < 6; i++) {
    const t0 = (i + dashPhase) / 6;
    const t1 = Math.min(1, t0 + 0.08);
    if (t0 >= 1) continue;
    const y0 = horizonY + t0 * t0 * (h - 54 - horizonY);
    const y1 = horizonY + t1 * t1 * (h - 54 - horizonY);
    ctx.strokeStyle = `rgba(225, 226, 233, ${(0.14 + t0 * 0.26).toFixed(2)})`;
    ctx.lineWidth = 1.5 + t0 * 3;
    ctx.beginPath();
    ctx.moveTo(vanishX, y0);
    ctx.lineTo(vanishX, y1);
    ctx.stroke();
  }

  // Automotive AVM 360° perspective guide rails (cyan)
  ctx.strokeStyle = 'rgba(56, 189, 248, 0.72)';
  ctx.lineWidth = 2.5;
  ctx.beginPath();
  ctx.moveTo(vanishX - 96, horizonY + 86);
  ctx.lineTo(w * 0.22, h - 64);
  ctx.moveTo(vanishX + 96, horizonY + 86);
  ctx.lineTo(w * 0.78, h - 64);
  ctx.stroke();

  // Distance reference crossbars (green / amber / cyan)
  const guideBands: readonly [number, string][] = [
    [0.42, 'rgba(78, 222, 163, 0.55)'],
    [0.68, 'rgba(255, 185, 95, 0.55)'],
    [0.88, 'rgba(56, 189, 248, 0.65)'],
  ];
  for (const [f, color] of guideBands) {
    const y = horizonY + 86 + f * (h - 64 - (horizonY + 86));
    const lx = vanishX - 96 + f * (w * 0.22 - (vanishX - 96));
    const rx = vanishX + 96 + f * (w * 0.78 - (vanishX + 96));
    ctx.strokeStyle = color;
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.moveTo(lx, y);
    ctx.lineTo(lx + 26, y);
    ctx.moveTo(rx - 26, y);
    ctx.lineTo(rx, y);
    ctx.stroke();
  }

  // Subtle corner framing brackets
  ctx.strokeStyle = 'rgba(225, 226, 233, 0.22)';
  ctx.lineWidth = 1.5;
  const pad = 18;
  const arm = 18;
  const corners: readonly [number, number, number, number][] = [
    [pad, pad, 1, 1],
    [w - pad, pad, -1, 1],
    [pad, h - 62, 1, -1],
    [w - pad, h - 62, -1, -1],
  ];
  for (const [cx, cy, dx, dy] of corners) {
    ctx.beginPath();
    ctx.moveTo(cx, cy + dy * arm);
    ctx.lineTo(cx, cy);
    ctx.lineTo(cx + dx * arm, cy);
    ctx.stroke();
  }

  // Top-left HUD pill: ● DEMO · AVM 360° + REC status
  ctx.fillStyle = 'rgba(11, 14, 19, 0.84)';
  ctx.beginPath();
  ctx.roundRect(22, 20, 268, 34, 8);
  ctx.fill();
  ctx.strokeStyle = 'rgba(56, 189, 248, 0.4)';
  ctx.lineWidth = 1;
  ctx.stroke();

  const pulseOn = tick % 2 === 0;
  ctx.fillStyle = rec ? (pulseOn ? '#ff6b6b' : '#4edea3') : '#f59e0b';
  ctx.beginPath();
  ctx.arc(38, 37, 5, 0, Math.PI * 2);
  ctx.fill();

  ctx.fillStyle = '#e1e2e9';
  ctx.font = '700 13px "JetBrains Mono", monospace';
  ctx.textBaseline = 'middle';
  ctx.textAlign = 'left';
  ctx.fillText(`DEMO · AVM 360° · ${rec ? 'REC' : 'STANDBY'}`, 52, 37);

  // Top-right HUD pill: live ticking PT-BR timestamp
  const nowStr = new Date().toLocaleString('pt-BR', {
    day: '2-digit',
    month: '2-digit',
    year: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });
  ctx.fillStyle = 'rgba(11, 14, 19, 0.84)';
  ctx.beginPath();
  ctx.roundRect(w - 234, 20, 212, 34, 8);
  ctx.fill();
  ctx.strokeStyle = 'rgba(46, 48, 54, 0.9)';
  ctx.stroke();

  ctx.fillStyle = '#e1e2e9';
  ctx.font = '600 13px "JetBrains Mono", monospace';
  ctx.textAlign = 'right';
  ctx.fillText(nowStr, w - 34, 37);

  // Bottom Car-App Telemetry Strip: GAS / EV / BAT + Gear/Speed
  ctx.fillStyle = 'rgba(11, 14, 19, 0.9)';
  ctx.fillRect(0, h - 50, w, 50);
  ctx.strokeStyle = '#2e3036';
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(0, h - 50);
  ctx.lineTo(w, h - 50);
  ctx.stroke();

  const stripY = h - 25;
  ctx.textAlign = 'left';
  ctx.font = '700 14px "JetBrains Mono", monospace';

  ctx.fillStyle = '#ffb95f';
  ctx.fillText(`GAS ${s.fuelPercent}% (${s.fuelRangeKm} km)`, 24, stripY);

  ctx.fillStyle = '#38bdf8';
  ctx.fillText(`EV ${s.socPercent}% (${s.evRangeKm} km)`, 246, stripY);

  ctx.fillStyle = '#4edea3';
  ctx.fillText(`BAT ${formatPtNum(s.battery12vVolts, 1)}V`, 458, stripY);

  ctx.textAlign = 'right';
  ctx.fillStyle = '#a9abb2';
  ctx.font = '600 13px "JetBrains Mono", monospace';
  ctx.fillText(
    `${bundle.vehicleName} · MARCHA ${s.gear} · ${Math.round(s.speedKmh)} km/h`,
    w - 24,
    stripY
  );
}

export function CamerasTab({
  bundle,
  prefs,
  busy,
  onRefresh,
  onBundleUpdate,
  onToast,
}: CamerasTabProps) {
  const [viewMode, setViewMode] = useState<DirectViewMode>('snapshot');
  const [snapshotBlobUrl, setSnapshotBlobUrl] = useState<string | null>(null);
  const [snapshotError, setSnapshotError] = useState<string | null>(null);
  const [snapshotLoading, setSnapshotLoading] = useState<boolean>(false);
  const [mjpegError, setMjpegError] = useState<boolean>(false);
  const [mjpegNonce, setMjpegNonce] = useState<number>(0);
  const [clipFilter, setClipFilter] = useState<ClipFilter>('ALL');
  const [actionBusy, setActionBusy] = useState<boolean>(false);
  const [playingClip, setPlayingClip] = useState<ClipItem | null>(null);

  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const snapshotUrlRef = useRef<string | null>(null);
  const bundleRef = useRef<CarSyncBundle>(bundle);

  useEffect(() => {
    bundleRef.current = bundle;
  }, [bundle]);

  const isDisabled = busy || actionBusy;
  const isDirect = prefs.connectionMode === 'DIRECT_HTTP';
  const isDemo = prefs.connectionMode === 'DEMO';
  const isCloud = prefs.connectionMode === 'CLOUD_RELAY';

  // Close video modal on Escape
  useEffect(() => {
    if (!playingClip) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setPlayingClip(null);
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [playingClip]);

  // Revoke any active object URL on unmount
  useEffect(() => {
    return () => {
      if (snapshotUrlRef.current) {
        URL.revokeObjectURL(snapshotUrlRef.current);
        snapshotUrlRef.current = null;
      }
    };
  }, []);

  // DEMO live HUD canvas ticker
  useEffect(() => {
    if (!isDemo) return;
    let tick = 0;
    const render = () => {
      if (canvasRef.current) {
        drawDemoHudFrame(canvasRef.current, bundleRef.current, tick);
      }
      tick += 1;
    };
    render();
    const timer = window.setInterval(render, 500);
    return () => window.clearInterval(timer);
  }, [isDemo, bundle.status, bundle.cameras.dashcamRecording, bundle.vehicleName]);

  const fetchDirectSnapshot = useCallback(async () => {
    if (!isDirect) return;
    setSnapshotLoading(true);
    setSnapshotError(null);
    try {
      const nextUrl = await carClient.fetchCameraSnapshotBlobUrl(prefs);
      if (snapshotUrlRef.current) {
        URL.revokeObjectURL(snapshotUrlRef.current);
      }
      snapshotUrlRef.current = nextUrl;
      setSnapshotBlobUrl(nextUrl);
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Falha ao carregar snapshot da câmera.';
      setSnapshotError(msg);
    } finally {
      setSnapshotLoading(false);
    }
  }, [isDirect, prefs]);

  useEffect(() => {
    if (!isDirect || viewMode !== 'snapshot') return;
    let cancelled = false;
    const timer = window.setTimeout(() => {
      if (!cancelled) {
        void fetchDirectSnapshot();
      }
    }, 0);
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [isDirect, viewMode, fetchDirectSnapshot]);

  const handleToggleDashcam = async () => {
    if (isDisabled) return;
    setActionBusy(true);
    try {
      const nextEnabled = !bundle.cameras.dashcamRecording;
      const res = await carClient.controlCamera(prefs, 'dashcam', nextEnabled);
      if (res.updatedBundle) onBundleUpdate(res.updatedBundle);
      else onRefresh();
      onToast(res.message);
    } catch (err) {
      onToast(err instanceof Error ? err.message : 'Erro ao alterar gravação contínua.', true);
    } finally {
      setActionBusy(false);
    }
  };

  const handleSaveEvent = async () => {
    if (isDisabled) return;
    setActionBusy(true);
    try {
      const res = await carClient.saveCameraEvent(prefs);
      if (res.updatedBundle) onBundleUpdate(res.updatedBundle);
      else onRefresh();
      onToast(res.message);
    } catch (err) {
      onToast(err instanceof Error ? err.message : 'Erro ao proteger evento.', true);
    } finally {
      setActionBusy(false);
    }
  };

  const handleRefreshFrame = async () => {
    if (isDirect) {
      if (viewMode === 'snapshot') {
        await fetchDirectSnapshot();
      } else {
        setMjpegError(false);
        setMjpegNonce((n) => n + 1);
      }
    }
    onRefresh();
  };

  const handleProtectClip = async (clip: ClipItem) => {
    if (isDisabled) return;
    setActionBusy(true);
    try {
      const res = await carClient.protectClip(prefs, clip.name);
      if (res.updatedBundle) onBundleUpdate(res.updatedBundle);
      else onRefresh();
      onToast(res.message);
    } catch (err) {
      onToast(err instanceof Error ? err.message : 'Erro ao proteger clipe.', true);
    } finally {
      setActionBusy(false);
    }
  };

  const handleDeleteClip = async (clip: ClipItem) => {
    if (isDisabled) return;
    const confirmed = window.confirm(
      `Excluir permanentemente o clipe "${clip.name}"? Esta ação não pode ser desfeita.`
    );
    if (!confirmed) return;
    setActionBusy(true);
    try {
      const res = await carClient.deleteClip(prefs, clip.name);
      if (playingClip?.name === clip.name) setPlayingClip(null);
      if (res.updatedBundle) onBundleUpdate(res.updatedBundle);
      else onRefresh();
      onToast(res.message);
    } catch (err) {
      onToast(err instanceof Error ? err.message : 'Erro ao excluir clipe.', true);
    } finally {
      setActionBusy(false);
    }
  };

  const rawMjpegUrl = isDirect ? carClient.buildMjpegUrl(prefs) : null;
  const mjpegUrl = rawMjpegUrl
    ? `${rawMjpegUrl}${rawMjpegUrl.includes('?') ? '&' : '?'}n=${mjpegNonce}`
    : null;

  const protectedCount = bundle.clips.filter((c) => c.isSentry).length;
  const loopCount = bundle.clips.length - protectedCount;
  const filteredClips = bundle.clips.filter((c) => {
    if (clipFilter === 'PROTECTED') return c.isSentry;
    if (clipFilter === 'LOOP') return !c.isSentry;
    return true;
  });

  const playingStreamUrl = playingClip
    ? carClient.buildClipStreamUrl(prefs, playingClip.name)
    : null;

  return (
    <div className="stack-md">
      {/* Live Camera Stage Card */}
      <section className="card">
        <div className="card-header" style={{ flexWrap: 'wrap' }}>
          <div>
            <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
              <Camera size={12} /> AVM 360° &amp; DASHCAM
            </div>
            <h2 className="card-title" style={{ marginTop: 3 }}>
              Visualização Ao Vivo
            </h2>
            <p className="card-subtitle">{bundle.cameras.cameraStatus}</p>
          </div>

          {isDirect ? (
            <div className="seg-rail">
              <button
                type="button"
                className={`seg-item${viewMode === 'snapshot' ? ' active-cyan' : ''}`}
                onClick={() => setViewMode('snapshot')}
              >
                Snapshot
              </button>
              <button
                type="button"
                className={`seg-item${viewMode === 'mjpeg' ? ' active-cyan' : ''}`}
                onClick={() => {
                  setMjpegError(false);
                  setViewMode('mjpeg');
                }}
              >
                Stream MJPEG
              </button>
            </div>
          ) : (
            <span className={`badge ${isDemo ? 'warm' : 'cyan'}`}>
              {isDemo ? 'DEMO AO VIVO' : 'NUVEM · SNAPSHOT'}
            </span>
          )}
        </div>

        {/* Camera Stage Viewport */}
        <div className="camera-stage">
          {isDemo && (
            <canvas
              ref={canvasRef}
              width={960}
              height={540}
              aria-label="Preview HUD simulado AVM 360°"
            />
          )}

          {isDirect && viewMode === 'snapshot' && (
            <>
              {snapshotBlobUrl ? (
                <img src={snapshotBlobUrl} alt="Snapshot ao vivo da câmera AVM" />
              ) : (
                <div
                  style={{
                    width: '100%',
                    height: '100%',
                    display: 'flex',
                    flexDirection: 'column',
                    alignItems: 'center',
                    justifyContent: 'center',
                    gap: 10,
                    padding: 20,
                    textAlign: 'center',
                    color: 'var(--on-surface-variant)',
                  }}
                >
                  <Camera size={30} color="var(--outline)" />
                  <div style={{ fontSize: '0.86rem', maxWidth: 420 }}>
                    {snapshotLoading
                      ? 'Carregando snapshot do carro...'
                      : snapshotError || 'Snapshot indisponível no momento.'}
                  </div>
                  {!snapshotLoading && (
                    <button
                      type="button"
                      className="ctrl-btn"
                      onClick={() => void fetchDirectSnapshot()}
                    >
                      <RefreshCw size={14} />
                      <span>Tentar novamente</span>
                    </button>
                  )}
                </div>
              )}
            </>
          )}

          {isDirect && viewMode === 'mjpeg' && (
            <>
              {mjpegUrl && !mjpegError ? (
                <img
                  src={mjpegUrl}
                  alt="Stream MJPEG ao vivo da câmera AVM"
                  onError={() => setMjpegError(true)}
                />
              ) : (
                <div
                  style={{
                    width: '100%',
                    height: '100%',
                    display: 'flex',
                    flexDirection: 'column',
                    alignItems: 'center',
                    justifyContent: 'center',
                    gap: 10,
                    padding: 20,
                    textAlign: 'center',
                    color: 'var(--on-surface-variant)',
                  }}
                >
                  <Video size={30} color="var(--outline)" />
                  <div style={{ fontSize: '0.86rem', maxWidth: 420 }}>
                    {!mjpegUrl
                      ? 'URL MJPEG indisponível (verifique URL HTTPS / Túnel em Opções).'
                      : 'Stream MJPEG interrompido ou indisponível no momento.'}
                  </div>
                  <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', justifyContent: 'center' }}>
                    <button
                      type="button"
                      className="ctrl-btn"
                      onClick={() => {
                        setMjpegError(false);
                        setMjpegNonce((n) => n + 1);
                      }}
                    >
                      <RefreshCw size={14} />
                      <span>Reconectar</span>
                    </button>
                    <button
                      type="button"
                      className="ctrl-btn active-cyan"
                      onClick={() => setViewMode('snapshot')}
                    >
                      <span>Usar Snapshot</span>
                    </button>
                  </div>
                </div>
              )}
            </>
          )}

          {isCloud && (
            <>
              {bundle.latestSnapshotDataUrl ? (
                <>
                  <img
                    src={bundle.latestSnapshotDataUrl}
                    alt="Último snapshot sincronizado via nuvem"
                  />
                  {bundle.cameras.snapshotTimestampMs > 0 && (
                    <span
                      className="badge mono"
                      style={{
                        position: 'absolute',
                        top: 10,
                        right: 10,
                        background: 'rgba(11, 14, 19, 0.85)',
                        border: '1px solid var(--outline-variant)',
                      }}
                    >
                      Snapshot {formatRelativeAge(bundle.cameras.snapshotTimestampMs)}
                    </span>
                  )}
                </>
              ) : (
                <div
                  style={{
                    width: '100%',
                    height: '100%',
                    display: 'flex',
                    flexDirection: 'column',
                    alignItems: 'center',
                    justifyContent: 'center',
                    gap: 8,
                    padding: 20,
                    textAlign: 'center',
                    color: 'var(--on-surface-variant)',
                  }}
                >
                  <Camera size={30} color="var(--outline)" />
                  <div style={{ fontSize: '0.88rem', fontWeight: 600, color: 'var(--on-surface)' }}>
                    Nenhum snapshot enviado à nuvem ainda
                  </div>
                  <div style={{ fontSize: '0.78rem', maxWidth: 420 }}>
                    O app no carro publica o último frame automaticamente durante a sincronização.
                    Clique em &ldquo;Atualizar Frame&rdquo; para verificar novamente.
                  </div>
                </div>
              )}
            </>
          )}
        </div>

        {/* Camera Controls Row */}
        <div className="btn-grid-3" style={{ marginTop: 12 }}>
          <button
            type="button"
            className={`ctrl-btn${bundle.cameras.dashcamRecording ? ' active-primary' : ''}`}
            disabled={isDisabled}
            onClick={() => void handleToggleDashcam()}
          >
            <Video size={16} />
            <span>Gravação Contínua (D → P)</span>
          </button>

          <button
            type="button"
            className="ctrl-btn"
            disabled={isDisabled}
            onClick={() => void handleSaveEvent()}
          >
            <Shield size={16} color="var(--secondary)" />
            <span>● Proteger Evento</span>
          </button>

          <button
            type="button"
            className="ctrl-btn"
            disabled={isDisabled || snapshotLoading}
            onClick={() => void handleRefreshFrame()}
          >
            <RefreshCw size={16} />
            <span>Atualizar Frame</span>
          </button>
        </div>

        {/* Continuous Recording v3.4.0 Note */}
        <div
          className="feedback-bar"
          style={{
            marginTop: 12,
            display: 'flex',
            alignItems: 'flex-start',
            gap: 8,
            fontSize: '0.76rem',
            lineHeight: 1.45,
          }}
        >
          <Info size={15} style={{ flexShrink: 0, marginTop: 1, color: 'var(--cyan)' }} />
          <span>
            Gravação contínua da viagem completa (D → P), sem divisão em cortes de 5 min —
            retenção controlada apenas pelo limite máximo de tamanho do arquivo (v3.4.0).
          </span>
        </div>
      </section>

      {/* Saved Clips Card */}
      <section className="card">
        <div className="card-header" style={{ flexWrap: 'wrap' }}>
          <div>
            <h2 className="card-title">Clipes Salvos ({bundle.clips.length})</h2>
            <p
              className="card-subtitle mono"
              style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}
            >
              <HardDrive size={13} />
              Armazenamento usado: {formatBytes(bundle.cameras.storageUsedBytes)}
            </p>
          </div>

          <div className="seg-rail">
            <button
              type="button"
              className={`seg-item${clipFilter === 'ALL' ? ' active' : ''}`}
              onClick={() => setClipFilter('ALL')}
            >
              Todas ({bundle.clips.length})
            </button>
            <button
              type="button"
              className={`seg-item${clipFilter === 'PROTECTED' ? ' active' : ''}`}
              onClick={() => setClipFilter('PROTECTED')}
            >
              Protegidos ({protectedCount})
            </button>
            <button
              type="button"
              className={`seg-item${clipFilter === 'LOOP' ? ' active' : ''}`}
              onClick={() => setClipFilter('LOOP')}
            >
              Loop ({loopCount})
            </button>
          </div>
        </div>

        <div className="list-stack">
          {filteredClips.length === 0 ? (
            <div
              className="card-low"
              style={{
                padding: '22px 14px',
                textAlign: 'center',
                color: 'var(--on-surface-variant)',
                fontSize: '0.84rem',
              }}
            >
              Nenhum clipe encontrado neste filtro.
            </div>
          ) : (
            filteredClips.map((clip) => {
              const directStreamUrl = carClient.buildClipStreamUrl(prefs, clip.name);
              const downloadUrl = directStreamUrl
                ? directStreamUrl.replace('&inline=1', '')
                : null;

              return (
                <div
                  key={clip.name}
                  className="list-item"
                  style={{
                    flexDirection: 'column',
                    alignItems: 'stretch',
                    gap: 10,
                  }}
                >
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'flex-start',
                      justifyContent: 'space-between',
                      gap: 10,
                      flexWrap: 'wrap',
                    }}
                  >
                    <div style={{ minWidth: 0, flex: '1 1 220px' }}>
                      <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                        <span className={`badge ${clip.isSentry ? 'warm' : 'cyan'}`}>
                          {clip.isSentry ? 'PROTEGIDO' : 'VIAGEM'}
                        </span>
                        <span
                          className="mono"
                          style={{
                            fontSize: '0.84rem',
                            fontWeight: 600,
                            wordBreak: 'break-all',
                          }}
                        >
                          {clip.name}
                        </span>
                      </div>
                      <div
                        className="mono"
                        style={{
                          fontSize: '0.75rem',
                          color: 'var(--on-surface-variant)',
                          marginTop: 5,
                        }}
                      >
                        {formatDateTimePt(clip.lastModifiedMs)} · {formatBytes(clip.sizeBytes)}
                      </div>
                    </div>

                    <div
                      style={{
                        display: 'flex',
                        flexWrap: 'wrap',
                        alignItems: 'center',
                        gap: 6,
                      }}
                    >
                      <button
                        type="button"
                        className="ctrl-btn active-cyan"
                        style={{ minHeight: 36, padding: '6px 10px', fontSize: '0.76rem' }}
                        onClick={() => setPlayingClip(clip)}
                      >
                        <Play size={14} />
                        <span>Assistir</span>
                      </button>

                      {!clip.isSentry && (
                        <button
                          type="button"
                          className="ctrl-btn"
                          style={{ minHeight: 36, padding: '6px 10px', fontSize: '0.76rem' }}
                          disabled={isDisabled}
                          onClick={() => void handleProtectClip(clip)}
                        >
                          <ShieldCheck size={14} color="var(--secondary)" />
                          <span>Proteger</span>
                        </button>
                      )}

                      {downloadUrl && (
                        <a
                          href={downloadUrl}
                          download={clip.name}
                          className="ctrl-btn"
                          style={{
                            minHeight: 36,
                            padding: '6px 10px',
                            fontSize: '0.76rem',
                            textDecoration: 'none',
                          }}
                        >
                          <Download size={14} />
                          <span>Baixar</span>
                        </a>
                      )}

                      <button
                        type="button"
                        className="ctrl-btn danger"
                        style={{ minHeight: 36, padding: '6px 10px', fontSize: '0.76rem' }}
                        disabled={isDisabled}
                        onClick={() => void handleDeleteClip(clip)}
                      >
                        <Trash size={14} />
                        <span>Excluir</span>
                      </button>
                    </div>
                  </div>
                </div>
              );
            })
          )}
        </div>
      </section>

      {/* Inline Video Player Modal */}
      {playingClip && (
        <div
          className="modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-label={`Reproduzir ${playingClip.name}`}
          onClick={(e) => {
            if (e.target === e.currentTarget) setPlayingClip(null);
          }}
        >
          <div className="modal-sheet stack-md" style={{ maxWidth: 760 }}>
            <div
              style={{
                display: 'flex',
                alignItems: 'flex-start',
                justifyContent: 'space-between',
                gap: 12,
              }}
            >
              <div style={{ minWidth: 0 }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                  <span className={`badge ${playingClip.isSentry ? 'warm' : 'cyan'}`}>
                    {playingClip.isSentry ? 'PROTEGIDO' : 'VIAGEM'}
                  </span>
                  <span className="mono" style={{ fontSize: '0.76rem', color: 'var(--on-surface-variant)' }}>
                    {formatDateTimePt(playingClip.lastModifiedMs)} · {formatBytes(playingClip.sizeBytes)}
                  </span>
                </div>
                <h3
                  className="card-title mono"
                  style={{ marginTop: 6, fontSize: '0.94rem', wordBreak: 'break-all' }}
                >
                  {playingClip.name}
                </h3>
              </div>

              <button
                type="button"
                className="icon-btn"
                aria-label="Fechar player de vídeo"
                onClick={() => setPlayingClip(null)}
                style={{ color: 'var(--on-surface-variant)' }}
              >
                <X size={18} />
              </button>
            </div>

            <div className="camera-stage">
              {playingStreamUrl ? (
                <video controls autoPlay playsInline src={playingStreamUrl} />
              ) : (
                <div
                  style={{
                    width: '100%',
                    height: '100%',
                    display: 'flex',
                    flexDirection: 'column',
                    alignItems: 'center',
                    justifyContent: 'center',
                    gap: 10,
                    padding: 24,
                    textAlign: 'center',
                    color: 'var(--on-surface-variant)',
                  }}
                >
                  <Film size={32} color="var(--cyan)" />
                  <div style={{ fontSize: '0.92rem', fontWeight: 700, color: 'var(--on-surface)' }}>
                    {isDemo
                      ? 'Pré-visualização indisponível no Modo Demo'
                      : 'Streaming de vídeo requer conexão Direta / Túnel HTTPS'}
                  </div>
                  <div style={{ fontSize: '0.8rem', maxWidth: 460, lineHeight: 1.45 }}>
                    {isDemo
                      ? 'Os clipes listados no Modo Demo simulam a biblioteca da dashcam AVM 360° sem arquivos MP4 reais. Conecte ao carro em Opções para assistir e baixar gravações reais.'
                      : 'O modo Nuvem sincroniza telemetria e snapshots leves. Para reproduzir ou baixar vídeos MP4 completos, configure a URL Direta / Túnel HTTPS em Opções.'}
                  </div>
                </div>
              )}
            </div>

            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8, flexWrap: 'wrap' }}>
              {playingStreamUrl && (
                <a
                  href={playingStreamUrl.replace('&inline=1', '')}
                  download={playingClip.name}
                  className="ctrl-btn"
                  style={{ textDecoration: 'none' }}
                >
                  <Download size={15} />
                  <span>Baixar MP4</span>
                </a>
              )}
              <button
                type="button"
                className="ctrl-btn active-primary"
                onClick={() => setPlayingClip(null)}
              >
                <X size={15} />
                <span>Fechar</span>
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
