import {
  BatteryCharging,
  Camera,
  Car,
  ChevronRight,
  Fan,
  Fuel,
  Gauge,
  Lock,
  LockOpen,
  Power,
  Route,
  Snowflake,
  Thermometer,
  TriangleExclamationPoint,
  Volume2,
  Zap,
} from 'lucide-react';
import type { CarSyncBundle, TabKey } from '../types';
import {
  battery12vHealth,
  climateSummary,
  formatPsiOrBar,
  formatPtNum,
  sunroofLabelPt,
  windowsLabelPt,
} from '../types';

export interface HomeTabProps {
  bundle: CarSyncBundle;
  showBarUnits: boolean;
  busy: boolean;
  onCommand: (cmd: string) => void;
  onNavigate: (tab: TabKey) => void;
}

const BLADE_CAPACITY_KWH = 18.3;
const TANK_CAPACITY_LITERS = 60;
const TPMS_WARN_PSI = 31;

const TIRE_SLOTS = [
  { code: 'DE', label: 'Diant. Esq.' },
  { code: 'DD', label: 'Diant. Dir.' },
  { code: 'TE', label: 'Tras. Esq.' },
  { code: 'TD', label: 'Tras. Dir.' },
] as const;

export function HomeTab({ bundle, showBarUnits, busy, onCommand, onNavigate }: HomeTabProps) {
  const s = bundle.status;

  const socPct = Math.max(0, Math.min(100, s.socPercent));
  const socExact = s.socExactPercent > 0 ? Math.max(0, Math.min(100, s.socExactPercent)) : socPct;
  const remainingKwh = (socExact / 100) * BLADE_CAPACITY_KWH;

  const fuelPct = Math.max(0, Math.min(100, s.fuelPercent));
  const remainingLiters = (fuelPct / 100) * TANK_CAPACITY_LITERS;

  const health12v = battery12vHealth(s.battery12vVolts);
  const healthToneColor =
    health12v.tone === 'good'
      ? 'var(--primary)'
      : health12v.tone === 'warn'
        ? 'var(--warning)'
        : 'var(--on-surface-variant)';

  const tires = TIRE_SLOTS.map((slot, idx) => {
    const psi = s.tpmsPsi[idx] ?? 36;
    const low = psi > 0 && psi < TPMS_WARN_PSI;
    return { ...slot, psi, low };
  });
  const hasLowTire = tires.some((t) => t.low);

  return (
    <div className="stack-md">
      {/* Hero Card */}
      <section className="hero-card">
        <div className="hero-grid">
          <div>
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                flexWrap: 'wrap',
                gap: 8,
              }}
            >
              <span className="eyebrow">AUTONOMIA COMBINADA</span>
              <span className="badge mono">Marcha {s.gear}</span>
              <span className={`badge ${s.evHevMode === 'EV' ? 'cyan' : 'warm'}`}>
                {s.evHevMode} · {s.driveMode}
              </span>
              {s.isCharging && (
                <span className="badge mint">
                  Carregando {formatPtNum(s.chargingPowerKw, 1)} kW
                </span>
              )}
            </div>

            <div className="hero-range-row">
              <span className="hero-range-value mono">{s.totalRangeKm}</span>
              <span className="hero-range-unit">km</span>
            </div>

            <div className="energy-bars">
              {/* Blade LFP EV */}
              <div>
                <div className="energy-row-head">
                  <span
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: 5,
                      fontWeight: 600,
                      color: 'var(--on-surface)',
                    }}
                  >
                    {s.isCharging ? (
                      <BatteryCharging size={14} color="var(--primary)" />
                    ) : (
                      <Zap size={14} color="var(--cyan)" />
                    )}
                    Blade LFP EV
                  </span>
                  <span
                    className="mono"
                    style={{
                      fontWeight: 700,
                      color: s.isCharging ? 'var(--primary)' : 'var(--cyan)',
                    }}
                  >
                    {s.socPercent}%
                  </span>
                </div>
                <div className="energy-track">
                  <div
                    className={`energy-fill-ev${s.isCharging ? ' charging' : ''}`}
                    style={{ width: `${socPct}%` }}
                  />
                </div>
                <div className="kpi-sub mono" style={{ marginTop: 5 }}>
                  {s.evRangeKm} km · {formatPtNum(remainingKwh, 1)} / 18,3 kWh
                </div>
              </div>

              {/* Fuel Tank 60 L */}
              <div>
                <div className="energy-row-head">
                  <span
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: 5,
                      fontWeight: 600,
                      color: 'var(--on-surface)',
                    }}
                  >
                    <Fuel size={14} color="var(--secondary)" />
                    Tanque 60 L
                  </span>
                  <span className="mono" style={{ fontWeight: 700, color: 'var(--secondary)' }}>
                    {s.fuelPercent}%
                  </span>
                </div>
                <div className="energy-track">
                  <div className="energy-fill-fuel" style={{ width: `${fuelPct}%` }} />
                </div>
                <div className="kpi-sub mono" style={{ marginTop: 5 }}>
                  {s.fuelRangeKm} km · {formatPtNum(remainingLiters, 1)} / 60 L
                </div>
              </div>
            </div>
          </div>

          <div className="hero-car-wrap">
            <img
              src="/byd_song_plus_2024_white.png"
              alt="BYD Song Plus DM-i 2024"
              className="hero-car-img"
            />
          </div>
        </div>
      </section>

      {/* 4 KPI Tiles */}
      <section className="grid-4">
        <div className="kpi-tile">
          <div
            className="eyebrow"
            style={{ display: 'flex', alignItems: 'center', gap: 5 }}
          >
            <Gauge size={13} />
            Consumo 50 km
          </div>
          <div className="kpi-value mono">{formatPtNum(s.avg50KmPerL, 1)} km/L</div>
          <div className="kpi-sub mono">
            {formatPtNum(s.consumptionKwhPer100, 1)} kWh/100km
          </div>
        </div>

        <div className="kpi-tile">
          <div
            className="eyebrow"
            style={{ display: 'flex', alignItems: 'center', gap: 5 }}
          >
            <BatteryCharging size={13} />
            Bateria 12V
          </div>
          <div className="kpi-value mono">{formatPtNum(s.battery12vVolts, 1)} V</div>
          <div className="kpi-sub" style={{ color: healthToneColor, fontWeight: 600 }}>
            {health12v.label}
          </div>
        </div>

        <div className="kpi-tile">
          <div
            className="eyebrow"
            style={{ display: 'flex', alignItems: 'center', gap: 5 }}
          >
            <Thermometer size={13} />
            Clima &amp; Cabine
          </div>
          <div className="kpi-value mono" style={{ fontSize: '1.05rem', lineHeight: 1.25 }}>
            {s.outsideTempC}°C ext · {s.cabinTempC}°C cab
          </div>
          <div className="kpi-sub">{climateSummary(s)}</div>
        </div>

        <div className="kpi-tile">
          <div
            className="eyebrow"
            style={{ display: 'flex', alignItems: 'center', gap: 5 }}
          >
            <Car size={13} />
            Carroceria
          </div>
          <div
            className="kpi-value"
            style={{
              fontSize: '1.05rem',
              lineHeight: 1.25,
              color: s.doorsLocked ? 'var(--primary)' : 'var(--warning)',
            }}
          >
            {s.doorsLocked ? 'Portas Travadas' : 'Portas Destravadas'}
          </div>
          <div className="kpi-sub">
            Vidros {windowsLabelPt(s.windowsState)} · Teto {sunroofLabelPt(s.sunroofState)} · Malas{' '}
            {s.trunkOpen ? 'Aberto' : 'Fechado'}
          </div>
        </div>
      </section>

      {/* Quick Actions Card */}
      <section className="card">
        <div className="card-header">
          <div>
            <h2 className="card-title">Ações Rápidas</h2>
            <p className="card-subtitle">Comandos diretos de acesso, clima e localização</p>
          </div>
        </div>

        <div className="btn-grid-3">
          <button
            type="button"
            className={`ctrl-btn${s.doorsLocked ? ' active-primary' : ''}`}
            disabled={busy}
            onClick={() => onCommand('DOORS_LOCK')}
          >
            <Lock size={16} />
            <span>Travar</span>
          </button>

          <button
            type="button"
            className="ctrl-btn"
            disabled={busy}
            onClick={() => onCommand('DOORS_UNLOCK')}
          >
            <LockOpen size={16} />
            <span>Destravar</span>
          </button>

          <button
            type="button"
            className={`ctrl-btn${s.acMaxCool ? ' active-cyan' : ''}`}
            disabled={busy}
            onClick={() => onCommand('AC_MAX_COOL')}
          >
            <Snowflake size={16} />
            <span>Max Cool + Bancos</span>
          </button>

          <button
            type="button"
            className={`ctrl-btn${s.acOn && !s.acMaxCool ? ' active-cyan' : ''}`}
            disabled={busy}
            onClick={() => onCommand(s.acOn ? 'AC_OFF' : 'AC_ON')}
          >
            <Power size={16} />
            <span>{s.acOn ? 'A/C Ligado' : 'A/C Desligado'}</span>
          </button>

          <button
            type="button"
            className={`ctrl-btn${s.trunkOpen ? ' active-warm' : ''}`}
            disabled={busy}
            onClick={() => onCommand('TRUNK_TOGGLE')}
          >
            <Car size={16} />
            <span>Porta-malas</span>
          </button>

          <button
            type="button"
            className="ctrl-btn"
            disabled={busy}
            onClick={() => onCommand('LIGHTS_FLASH_HORN')}
          >
            <Volume2 size={16} />
            <span>Buzina / Faróis</span>
          </button>
        </div>

        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 10,
            marginTop: 12,
            paddingTop: 12,
            borderTop: '1px solid var(--outline-variant)',
          }}
        >
          <button
            type="button"
            onClick={() => onNavigate('controls')}
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: 6,
              fontSize: '0.8rem',
              fontWeight: 600,
              color: 'var(--cyan)',
              padding: '4px 2px',
            }}
          >
            <Fan size={15} />
            <span>Abrir Clima completo</span>
            <ChevronRight size={15} />
          </button>

          <button
            type="button"
            onClick={() => onNavigate('cameras')}
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: 6,
              fontSize: '0.8rem',
              fontWeight: 600,
              color: 'var(--primary)',
              padding: '4px 2px',
            }}
          >
            <Camera size={15} />
            <span>Ver Câmeras</span>
            <ChevronRight size={15} />
          </button>
        </div>
      </section>

      {/* TPMS 4-Tire Pressure Card */}
      <section className="card">
        <div className="card-header">
          <div>
            <h2 className="card-title">Pressão dos Pneus (TPMS)</h2>
            <p className="card-subtitle">
              Leitura por roda em {showBarUnits ? 'bar' : 'PSI'} · Alerta abaixo de 31 PSI
            </p>
          </div>
          <span className={`badge ${hasLowTire ? 'warm' : 'mint'}`}>
            {hasLowTire ? 'Atenção' : 'Normal'}
          </span>
        </div>

        <div className="grid-4">
          {tires.map((tire) => (
            <div
              key={tire.code}
              className="kpi-tile"
              style={
                tire.low
                  ? {
                      borderColor: 'rgba(245, 158, 11, 0.55)',
                      background: 'rgba(245, 158, 11, 0.1)',
                    }
                  : undefined
              }
            >
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 6,
                }}
              >
                <span className="eyebrow" style={{ color: tire.low ? 'var(--warning)' : undefined }}>
                  {tire.code}
                </span>
                <span style={{ fontSize: '0.7rem', color: 'var(--on-surface-variant)' }}>
                  {tire.label}
                </span>
              </div>
              <div
                className="kpi-value mono"
                style={{ color: tire.low ? 'var(--warning)' : 'var(--on-surface)' }}
              >
                {formatPsiOrBar(tire.psi, showBarUnits)}
              </div>
              <div
                className="kpi-sub"
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: 4,
                  color: tire.low ? 'var(--warning)' : 'var(--primary)',
                  fontWeight: 600,
                }}
              >
                {tire.low ? (
                  <>
                    <TriangleExclamationPoint size={12} />
                    Calibrar (&lt; 31 PSI)
                  </>
                ) : (
                  'Pressão ideal'
                )}
              </div>
            </div>
          ))}
        </div>
      </section>

      {/* Active / Latest Trip Mini Summary Strip */}
      {s.tripDistanceKm > 0 && (
        <section className="card-low">
          <div
            style={{
              display: 'flex',
              flexWrap: 'wrap',
              alignItems: 'center',
              justifyContent: 'space-between',
              gap: 10,
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 10 }}>
              <span className={`badge ${s.tripActive ? 'mint' : 'cyan'}`}>
                {s.tripActive ? 'VIAGEM EM ANDAMENTO' : 'ÚLTIMA VIAGEM'}
              </span>
              <span
                className="mono"
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: 6,
                  fontSize: '0.88rem',
                  fontWeight: 700,
                  color: 'var(--on-surface)',
                }}
              >
                <Route size={15} color="var(--cyan)" />
                {formatPtNum(s.tripDistanceKm, 1)} km
              </span>
              <span className="mono" style={{ fontSize: '0.8rem', color: 'var(--on-surface-variant)' }}>
                {formatPtNum(s.tripElectricKwh, 1)} kWh ·{' '}
                {s.tripFuelLiters > 0.01 ? `${formatPtNum(s.tripFuelLiters, 2)} L` : '100% EV'}
              </span>
            </div>

            <button
              type="button"
              onClick={() => onNavigate('battery')}
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: 4,
                fontSize: '0.78rem',
                fontWeight: 600,
                color: 'var(--primary)',
              }}
            >
              <span>Ver histórico</span>
              <ChevronRight size={14} />
            </button>
          </div>
        </section>
      )}
    </div>
  );
}
