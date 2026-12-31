import { useState } from 'react';
import {
  BatteryCharging,
  ChevronRight,
  Clock,
  Fuel,
  Gauge,
  MapPin,
  Route,
  Zap,
} from 'lucide-react';
import type {
  CarSyncBundle,
  RoutePointItem,
  RouteSessionItem,
  WebPrefs,
} from '../types';
import {
  battery12vHealth,
  formatBrl,
  formatDateTimePt,
  formatPtNum,
} from '../types';
import { carClient } from '../services/carClient';
import { AutonomyChart } from './AutonomyChart';
import { RouteDetailModal } from './RouteDetailModal';

export interface BatteryTabProps {
  bundle: CarSyncBundle;
  prefs: WebPrefs;
  onToast: (msg: string, isError?: boolean) => void;
}

type HistorySegment = 'trips' | 'charges' | 'routes';

const BLADE_CAPACITY_KWH = 18.3;

export function BatteryTab({ bundle, prefs, onToast }: BatteryTabProps) {
  const [segment, setSegment] = useState<HistorySegment>('trips');
  const [loadingRouteId, setLoadingRouteId] = useState<string | null>(null);
  const [activeRoute, setActiveRoute] = useState<{
    session: RouteSessionItem;
    points: RoutePointItem[];
  } | null>(null);

  const s = bundle.status;
  const { totals, trips, charges } = bundle.history;
  const routes = bundle.routes;

  const socExact =
    s.socExactPercent > 0
      ? Math.max(0, Math.min(100, s.socExactPercent))
      : Math.max(0, Math.min(100, s.socPercent));
  const remainingKwh = (socExact / 100) * BLADE_CAPACITY_KWH;
  const health12v = battery12vHealth(s.battery12vVolts);
  const healthToneColor =
    health12v.tone === 'good'
      ? 'var(--primary)'
      : health12v.tone === 'warn'
        ? 'var(--warning)'
        : 'var(--on-surface-variant)';

  const socTargetLabel = s.socTargetPercent > 0 ? `${s.socTargetPercent}%` : 'Off';

  const handleOpenRoute = async (route: RouteSessionItem) => {
    if (loadingRouteId) return;
    setLoadingRouteId(route.id);
    try {
      const detail = await carClient.fetchRouteDetail(prefs, route.id);
      setActiveRoute(detail);
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Erro ao carregar detalhes da rota.';
      onToast(msg, true);
    } finally {
      setLoadingRouteId(null);
    }
  };

  return (
    <div className="stack-md">
      {/* Blade Battery & Charging Overview (purely informational) */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">BATERIA BLADE LFP · 18,3 KWH</div>
            <h2 className="card-title" style={{ marginTop: 3 }}>
              Autonomia &amp; Carregamento
            </h2>
          </div>
          <span className={`badge ${s.isCharging ? 'mint' : 'cyan'}`}>
            {s.isCharging
              ? `Carregando ${formatPtNum(s.chargingPowerKw, 1)} kW`
              : 'Em espera'}
          </span>
        </div>

        {/* Exact SoC & EV Range Bar */}
        <div className="card-low" style={{ padding: '14px 16px' }}>
          <div
            style={{
              display: 'flex',
              flexWrap: 'wrap',
              alignItems: 'baseline',
              justifyContent: 'space-between',
              gap: 10,
            }}
          >
            <div style={{ display: 'flex', alignItems: 'baseline', gap: 10 }}>
              <span
                className="mono"
                style={{
                  fontSize: '2.1rem',
                  fontWeight: 300,
                  lineHeight: 1,
                  letterSpacing: '-0.03em',
                  color: s.isCharging ? 'var(--primary)' : 'var(--cyan)',
                }}
              >
                {formatPtNum(socExact, 1)}%
              </span>
              <span className="mono" style={{ fontSize: '0.86rem', color: 'var(--on-surface-variant)' }}>
                {formatPtNum(remainingKwh, 1)} / 18,3 kWh
              </span>
            </div>

            <div style={{ textAlign: 'right' }}>
              <div
                className="mono"
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: 5,
                  fontSize: '1.05rem',
                  fontWeight: 700,
                }}
              >
                <Zap size={15} color={s.isCharging ? 'var(--primary)' : 'var(--cyan)'} />
                {s.evRangeKm} km EV
              </div>
              <div className="kpi-sub mono">
                Comb. {s.fuelRangeKm} km · Total {s.totalRangeKm} km
              </div>
            </div>
          </div>

          <div className="energy-track" style={{ height: 9, marginTop: 12 }}>
            <div
              className={`energy-fill-ev${s.isCharging ? ' charging' : ''}`}
              style={{ width: `${socExact}%` }}
            />
          </div>
        </div>

        {/* 4 Informational Battery Detail Tiles */}
        <div className="grid-4" style={{ marginTop: 12 }}>
          <div className="kpi-tile">
            <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
              <BatteryCharging size={12} /> Carregamento
            </div>
            <div
              className="kpi-value mono"
              style={{
                fontSize: '1.04rem',
                color: s.isCharging ? 'var(--primary)' : 'var(--on-surface)',
              }}
            >
              {s.isCharging ? `${formatPtNum(s.chargingPowerKw, 1)} kW` : 'Em espera'}
            </div>
            <div className="kpi-sub mono">
              {s.isCharging
                ? s.chargeEtaMin > 0
                  ? `ETA ${s.chargeEtaMin} min`
                  : 'Carregando em andamento'
                : 'Standby / desconectado'}
            </div>
          </div>

          <div className="kpi-tile">
            <div className="eyebrow">Meta SoC</div>
            <div className="kpi-value mono" style={{ fontSize: '1.04rem' }}>
              {socTargetLabel}
            </div>
            <div className="kpi-sub">
              {s.socTargetPercent > 0 ? 'Preservação HEV ativa' : 'Uso livre EV'}
            </div>
          </div>

          <div className="kpi-tile">
            <div className="eyebrow">SOH Estimado</div>
            <div
              className="kpi-value mono"
              style={{
                fontSize: '1.04rem',
                color: totals.lastSohPercent != null ? 'var(--primary)' : 'var(--on-surface)',
              }}
            >
              {totals.lastSohPercent != null ? `${formatPtNum(totals.lastSohPercent, 1)}%` : 'N/D'}
            </div>
            <div className="kpi-sub">Saúde Blade LFP</div>
          </div>

          <div className="kpi-tile">
            <div className="eyebrow">Bateria 12V</div>
            <div className="kpi-value mono" style={{ fontSize: '1.04rem' }}>
              {formatPtNum(s.battery12vVolts, 1)} V
            </div>
            <div className="kpi-sub" style={{ color: healthToneColor, fontWeight: 600 }}>
              {health12v.label}
            </div>
          </div>
        </div>
      </section>

      {/* Interactive Autonomy Trend Chart */}
      <section className="card">
        <div className="card-header">
          <div>
            <h2 className="card-title">Tendência de Autonomia &amp; Bateria</h2>
            <p className="card-subtitle">
              Arraste sobre o gráfico para inspecionar histórico de carga, alcance e consumo
            </p>
          </div>
        </div>
        <AutonomyChart samples={bundle.autonomySamples} />
      </section>

      {/* 3 Totals KPI Cards */}
      <section className="grid-3">
        <div className="card" style={{ padding: 14 }}>
          <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
            <Route size={12} /> Distância Total
          </div>
          <div className="kpi-value mono">{formatPtNum(totals.totalDistanceKm, 1)} km</div>
          <div className="kpi-sub mono">{totals.tripCount} viagens registradas</div>
        </div>

        <div className="card" style={{ padding: 14 }}>
          <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
            <Gauge size={12} /> Média Geral
          </div>
          <div className="kpi-value mono">
            {totals.overallKmPerL > 0 ? `${formatPtNum(totals.overallKmPerL, 1)} km/L` : '--'}
          </div>
          <div className="kpi-sub mono">
            {formatPtNum(totals.totalElectricKwh, 1)} kWh · {formatPtNum(totals.totalFuelLiters, 1)} L
          </div>
        </div>

        <div className="card" style={{ padding: 14 }}>
          <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
            <Fuel size={12} /> Economia Acumulada
          </div>
          <div className="kpi-value mono" style={{ color: 'var(--primary)' }}>
            {formatBrl(totals.totalSavingsBrl)}
          </div>
          <div className="kpi-sub">vs gasolina pura</div>
        </div>
      </section>

      {/* Segmented History Card */}
      <section className="card">
        <div className="card-header">
          <div>
            <h2 className="card-title">Histórico de Uso</h2>
            <p className="card-subtitle">Viagens, recargas e trajetos GPS com elevação</p>
          </div>
        </div>

        <div className="seg-rail full" style={{ marginBottom: 14 }}>
          <button
            type="button"
            className={`seg-item${segment === 'trips' ? ' active' : ''}`}
            onClick={() => setSegment('trips')}
          >
            Viagens ({trips.length})
          </button>
          <button
            type="button"
            className={`seg-item${segment === 'charges' ? ' active' : ''}`}
            onClick={() => setSegment('charges')}
          >
            Recargas ({charges.length})
          </button>
          <button
            type="button"
            className={`seg-item${segment === 'routes' ? ' active' : ''}`}
            onClick={() => setSegment('routes')}
          >
            Rotas GPS ({routes.length})
          </button>
        </div>

        {/* Trips Segment */}
        {segment === 'trips' && (
          <div className="list-stack">
            {trips.length === 0 ? (
              <div className="card-low" style={{ textAlign: 'center', color: 'var(--on-surface-variant)' }}>
                Nenhuma viagem registrada ainda.
              </div>
            ) : (
              trips.map((t) => {
                const isPureEv = t.fuelLiters <= 0.01 || t.kmPerL == null;
                const modeLabel = t.evHevMode || (isPureEv ? 'EV' : 'HEV');
                return (
                  <div key={t.id} className="list-item" style={{ flexWrap: 'wrap' }}>
                    <div style={{ minWidth: 0, flex: '1 1 200px' }}>
                      <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                        <span className="mono" style={{ fontWeight: 700, fontSize: '0.94rem' }}>
                          {formatPtNum(t.distanceKm, 1)} km
                        </span>
                        <span className="mono" style={{ fontSize: '0.78rem', color: 'var(--on-surface-variant)' }}>
                          · {t.durationMin} min
                        </span>
                        <span className={`badge ${modeLabel === 'EV' ? 'cyan' : 'warm'}`}>
                          {modeLabel}
                          {t.driveMode ? ` · ${t.driveMode}` : ''}
                        </span>
                      </div>

                      <div
                        className="mono"
                        style={{
                          fontSize: '0.76rem',
                          color: 'var(--on-surface-variant)',
                          marginTop: 5,
                        }}
                      >
                        {formatDateTimePt(t.startedAtMs)} · {formatPtNum(t.electricKwh, 1)} kWh
                        {t.fuelLiters > 0.01 ? ` · ${formatPtNum(t.fuelLiters, 2)} L` : ''}
                        {t.startSocPercent != null && t.endSocPercent != null
                          ? ` · SoC ${t.startSocPercent}% → ${t.endSocPercent}%`
                          : ''}
                      </div>
                    </div>

                    <div style={{ textAlign: 'right', flexShrink: 0 }}>
                      <div
                        className="mono"
                        style={{
                          fontWeight: 700,
                          fontSize: '0.92rem',
                          color: isPureEv ? 'var(--cyan)' : 'var(--on-surface)',
                        }}
                      >
                        {isPureEv ? '100% EV' : `${formatPtNum(t.kmPerL ?? 0, 1)} km/L`}
                      </div>
                      <div
                        className="mono"
                        style={{
                          fontSize: '0.76rem',
                          fontWeight: 600,
                          color: t.savingsVsGasBrl > 0 ? 'var(--primary)' : 'var(--on-surface-variant)',
                          marginTop: 2,
                        }}
                      >
                        {t.savingsVsGasBrl > 0 ? `+${formatBrl(t.savingsVsGasBrl)}` : formatBrl(0)}
                      </div>
                    </div>
                  </div>
                );
              })
            )}
          </div>
        )}

        {/* Charges Segment */}
        {segment === 'charges' && (
          <div className="list-stack">
            {charges.length === 0 ? (
              <div className="card-low" style={{ textAlign: 'center', color: 'var(--on-surface-variant)' }}>
                Nenhuma recarga registrada ainda.
              </div>
            ) : (
              charges.map((c) => {
                const isDc = c.type.toUpperCase().includes('DC');
                return (
                  <div key={c.id} className="list-item" style={{ flexWrap: 'wrap' }}>
                    <div style={{ minWidth: 0, flex: '1 1 200px' }}>
                      <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                        <span className={`badge ${isDc ? 'warm' : 'cyan'}`}>
                          {c.type || 'AC'}
                        </span>
                        <span className="mono" style={{ fontWeight: 700, fontSize: '0.94rem' }}>
                          {c.startSocPercent}% → {c.endSocPercent}%
                        </span>
                        {c.sohEstimatePercent != null && (
                          <span className="badge mint mono">
                            SOH {formatPtNum(c.sohEstimatePercent, 1)}%
                          </span>
                        )}
                      </div>

                      <div
                        className="mono"
                        style={{
                          fontSize: '0.76rem',
                          color: 'var(--on-surface-variant)',
                          marginTop: 5,
                        }}
                      >
                        {formatDateTimePt(c.timestampMs)}
                      </div>
                    </div>

                    <div style={{ textAlign: 'right', flexShrink: 0 }}>
                      <div
                        className="mono"
                        style={{ fontWeight: 700, fontSize: '0.94rem', color: 'var(--primary)' }}
                      >
                        +{formatPtNum(c.kwhAdded, 1)} kWh
                      </div>
                      <div className="mono" style={{ fontSize: '0.76rem', color: 'var(--on-surface-variant)', marginTop: 2 }}>
                        {formatBrl(c.costBrl)}
                      </div>
                    </div>
                  </div>
                );
              })
            )}
          </div>
        )}

        {/* GPS Routes Segment */}
        {segment === 'routes' && (
          <div className="list-stack">
            {routes.length === 0 ? (
              <div className="card-low" style={{ textAlign: 'center', color: 'var(--on-surface-variant)' }}>
                Nenhuma rota GPS salva ainda.
              </div>
            ) : (
              routes.map((r) => {
                const isLoading = loadingRouteId === r.id;
                return (
                  <button
                    key={r.id}
                    type="button"
                    className="list-item interactive"
                    disabled={loadingRouteId !== null}
                    onClick={() => handleOpenRoute(r)}
                  >
                    <div style={{ minWidth: 0, flex: 1 }}>
                      <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                        <MapPin size={15} color="var(--cyan)" />
                        <span style={{ fontWeight: 700, fontSize: '0.94rem', color: 'var(--on-surface)' }}>
                          {r.name}
                        </span>
                        <span className="badge mono">
                          {r.avgKmPerL != null ? `${formatPtNum(r.avgKmPerL, 1)} km/L` : '100% EV'}
                        </span>
                      </div>

                      <div
                        className="mono"
                        style={{
                          display: 'flex',
                          flexWrap: 'wrap',
                          alignItems: 'center',
                          gap: 8,
                          fontSize: '0.76rem',
                          color: 'var(--on-surface-variant)',
                          marginTop: 5,
                        }}
                      >
                        <span>{formatDateTimePt(r.startedAtMs)}</span>
                        <span>· {formatPtNum(r.distanceKm, 1)} km</span>
                        <span>· +{Math.round(r.elevationGainM)} m</span>
                        <span>· {formatPtNum(r.avgSpeedKmh, 1)} km/h</span>
                      </div>
                    </div>

                    <div
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 4,
                        fontSize: '0.76rem',
                        fontWeight: 600,
                        color: 'var(--cyan)',
                        flexShrink: 0,
                      }}
                    >
                      {isLoading ? (
                        <>
                          <Clock size={14} />
                          <span>Abrindo...</span>
                        </>
                      ) : (
                        <>
                          <span>Mapa</span>
                          <ChevronRight size={16} />
                        </>
                      )}
                    </div>
                  </button>
                );
              })
            )}
          </div>
        )}
      </section>

      {/* Route Detail Modal */}
      {activeRoute && (
        <RouteDetailModal
          session={activeRoute.session}
          points={activeRoute.points}
          onClose={() => setActiveRoute(null)}
        />
      )}
    </div>
  );
}
