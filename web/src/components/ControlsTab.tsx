import {
  Bell,
  Car,
  Fan,
  Flame,
  Gauge,
  Lock,
  Minus,
  Plus,
  Power,
  Shield,
  Snowflake,
  Sparkles,
  Sun,
  Unlock,
  Wind,
} from 'lucide-react';
import type { CarSyncBundle } from '../types';
import { climateSummary, sunroofLabelPt, windowsLabelPt } from '../types';

export type FeedbackTone = 'idle' | 'pending' | 'ok' | 'err';

export interface ControlFeedback {
  tone: FeedbackTone;
  message: string;
}

export interface ControlsTabProps {
  bundle: CarSyncBundle;
  busy: boolean;
  feedback: ControlFeedback;
  onCommand: (cmd: string) => void | Promise<void>;
}

const MIN_TEMP_C = 17;
const MAX_TEMP_C = 33;
const MAX_FAN_LEVEL = 7;

function clamp(val: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, val));
}

function formatTemp(tempC: number): string {
  if (tempC <= MIN_TEMP_C) return 'LO';
  if (tempC >= MAX_TEMP_C) return 'HI';
  return `${tempC}°C`;
}

function formatFan(level: number): string {
  return level <= 0 ? 'Off' : `${level}`;
}

function seatLevelLabel(level: number): string {
  return level <= 0 ? 'Off' : `Nv ${level}`;
}

function eqIgnoreCase(a: string, b: string): boolean {
  return a.trim().toLowerCase() === b.trim().toLowerCase();
}

export function ControlsTab({ bundle, busy, feedback, onCommand }: ControlsTabProps) {
  const s = bundle.status;

  const drvTemp = clamp(s.acTargetTempC, MIN_TEMP_C, MAX_TEMP_C);
  const passTemp = clamp(s.acPassengerTempC, MIN_TEMP_C, MAX_TEMP_C);
  const fanLevel = clamp(s.acFanLevel, 0, MAX_FAN_LEVEL);
  const recircInternal = eqIgnoreCase(s.acCycleMode, 'INTERNAL');

  const isEv = eqIgnoreCase(s.evHevMode, 'EV');
  const isHev = eqIgnoreCase(s.evHevMode, 'HEV');
  const isEco = eqIgnoreCase(s.driveMode, 'Eco');
  const isNormal = eqIgnoreCase(s.driveMode, 'Normal');
  const isSport = eqIgnoreCase(s.driveMode, 'Sport');
  const isSnow = eqIgnoreCase(s.driveMode, 'Neve') || eqIgnoreCase(s.driveMode, 'Snow');
  const isSportBrake = eqIgnoreCase(s.brakeFeel, 'Sport');
  const isSportSteer = eqIgnoreCase(s.steeringFeel, 'Sport');
  const isLaneOff = eqIgnoreCase(s.laneAssistMode, 'Off');
  const isLaneWarn = eqIgnoreCase(s.laneAssistMode, 'Avisos');
  const isLaneKeep =
    eqIgnoreCase(s.laneAssistMode, 'Manutencao') || eqIgnoreCase(s.laneAssistMode, 'Manutenção');

  const winState = s.windowsState.toUpperCase();
  const roofState = s.sunroofState.toUpperCase();

  const feedbackClass =
    feedback.tone === 'idle' ? 'feedback-bar' : `feedback-bar ${feedback.tone}`;
  const feedbackText =
    feedback.message.trim() || s.lastActionStatus || 'Pronto para enviar comandos ao veículo.';

  const send = (cmd: string) => {
    if (busy) return;
    void onCommand(cmd);
  };

  const windowsSpec = [
    { key: 'FL', label: 'DE', cmd: 'WINDOW_FL_TOGGLE' },
    { key: 'FR', label: 'DD', cmd: 'WINDOW_FR_TOGGLE' },
    { key: 'RL', label: 'TE', cmd: 'WINDOW_RL_TOGGLE' },
    { key: 'RR', label: 'TD', cmd: 'WINDOW_RR_TOGGLE' },
  ] as const;

  return (
    <div className="stack-md">
      <div className={feedbackClass} role="status" aria-live="polite">
        <span className="mono" style={{ fontSize: '0.78rem' }}>
          {feedbackText}
        </span>
      </div>

      {/* 1. Clima */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">Climatização Remota</div>
            <h2 className="card-title">Clima</h2>
            <p className="card-subtitle">{climateSummary(s)}</p>
          </div>
          <span className={`badge ${s.acOn ? 'cyan' : ''}`}>
            {s.acOn ? (s.acMaxCool ? 'MAX COOL' : 'LIGADO') : 'DESLIGADO'}
          </span>
        </div>

        <div
          className="grid-3"
          style={{
            gridTemplateColumns: 'repeat(auto-fit, minmax(200px, 1fr))',
            marginBottom: '12px',
          }}
        >
          <div className="card-low">
            <div className="field-label" style={{ marginBottom: '8px' }}>
              Motorista
            </div>
            <div className="stepper-row">
              <button
                type="button"
                className="stepper-btn"
                disabled={busy}
                aria-label="Diminuir temperatura motorista"
                onClick={() =>
                  send(`AC_TEMP_DRIVER_${clamp(drvTemp - 1, MIN_TEMP_C, MAX_TEMP_C)}`)
                }
              >
                <Minus size={18} />
              </button>
              <span className="stepper-val mono">{formatTemp(drvTemp)}</span>
              <button
                type="button"
                className="stepper-btn"
                disabled={busy}
                aria-label="Aumentar temperatura motorista"
                onClick={() =>
                  send(`AC_TEMP_DRIVER_${clamp(drvTemp + 1, MIN_TEMP_C, MAX_TEMP_C)}`)
                }
              >
                <Plus size={18} />
              </button>
            </div>
          </div>

          <div className="card-low">
            <div className="field-label" style={{ marginBottom: '8px' }}>
              Passageiro {!s.acDualZone ? '· SYNC' : ''}
            </div>
            <div className="stepper-row">
              <button
                type="button"
                className="stepper-btn"
                disabled={busy}
                aria-label="Diminuir temperatura passageiro"
                onClick={() =>
                  send(`AC_TEMP_PASSENGER_${clamp(passTemp - 1, MIN_TEMP_C, MAX_TEMP_C)}`)
                }
              >
                <Minus size={18} />
              </button>
              <span className="stepper-val mono">{formatTemp(passTemp)}</span>
              <button
                type="button"
                className="stepper-btn"
                disabled={busy}
                aria-label="Aumentar temperatura passageiro"
                onClick={() =>
                  send(`AC_TEMP_PASSENGER_${clamp(passTemp + 1, MIN_TEMP_C, MAX_TEMP_C)}`)
                }
              >
                <Plus size={18} />
              </button>
            </div>
          </div>

          <div className="card-low">
            <div
              className="field-label"
              style={{ marginBottom: '8px', display: 'flex', alignItems: 'center', gap: '5px' }}
            >
              <Fan size={12} />
              Ventilador
            </div>
            <div className="stepper-row">
              <button
                type="button"
                className="stepper-btn"
                disabled={busy}
                aria-label="Diminuir ventilador"
                onClick={() => send(`AC_FAN_${clamp(fanLevel - 1, 0, MAX_FAN_LEVEL)}`)}
              >
                <Minus size={18} />
              </button>
              <span className="stepper-val mono">{formatFan(fanLevel)}</span>
              <button
                type="button"
                className="stepper-btn"
                disabled={busy}
                aria-label="Aumentar ventilador"
                onClick={() => send(`AC_FAN_${clamp(fanLevel + 1, 0, MAX_FAN_LEVEL)}`)}
              >
                <Plus size={18} />
              </button>
            </div>
          </div>
        </div>

        <div className="btn-grid-3">
          <button
            type="button"
            className={`ctrl-btn ${s.acOn ? 'active-cyan' : ''}`}
            disabled={busy}
            onClick={() => send('AC_ON')}
          >
            <Power size={15} />
            A/C Ligar
          </button>
          <button
            type="button"
            className="ctrl-btn"
            disabled={busy}
            onClick={() => send('AC_OFF')}
          >
            <Power size={15} />
            A/C Desligar
          </button>
          <button
            type="button"
            className={`ctrl-btn ${s.acMaxCool ? 'active-cyan' : ''}`}
            disabled={busy}
            onClick={() => send('AC_MAX_COOL')}
          >
            <Snowflake size={15} />
            <strong>Max Cool + Bancos</strong>
          </button>
          <button
            type="button"
            className={`ctrl-btn ${s.acAutoMode && s.acOn ? 'active-primary' : ''}`}
            disabled={busy}
            onClick={() => send('AC_AUTO_ON')}
          >
            AUTO
          </button>
          <button
            type="button"
            className={`ctrl-btn ${!s.acDualZone ? 'active-primary' : ''}`}
            disabled={busy}
            onClick={() => send('AC_SYNC_ON')}
          >
            SYNC
          </button>
          <button
            type="button"
            className={`ctrl-btn ${recircInternal ? 'active-primary' : ''}`}
            disabled={busy}
            onClick={() => send(recircInternal ? 'AC_CYCLE_EXTERNAL' : 'AC_CYCLE_INTERNAL')}
          >
            {recircInternal ? 'Recirc. Interna' : 'Ar Externo'}
          </button>
          <button
            type="button"
            className={`ctrl-btn ${s.acFrontDefrost ? 'active-warm' : ''}`}
            disabled={busy}
            onClick={() => send(s.acFrontDefrost ? 'AC_DEFROST_OFF' : 'AC_DEFROST_ON')}
          >
            Desemb. Diant.
          </button>
          <button
            type="button"
            className={`ctrl-btn ${s.acRearDefrost ? 'active-warm' : ''}`}
            disabled={busy}
            onClick={() => send(s.acRearDefrost ? 'AC_DEFROST_REAR_OFF' : 'AC_DEFROST_REAR_ON')}
          >
            Desemb. Tras.
          </button>
          <button
            type="button"
            className={`ctrl-btn ${s.acAirPurifier ? 'active-primary' : ''}`}
            disabled={busy}
            onClick={() => send(s.acAirPurifier ? 'AC_PURIFIER_OFF' : 'AC_PURIFIER_ON')}
          >
            <Sparkles size={15} />
            PM2.5 Purificar
          </button>
        </div>
      </section>

      {/* 2. Bancos Dianteiros */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">Conforto Térmico</div>
            <h2 className="card-title">Bancos Dianteiros</h2>
            <p className="card-subtitle mono">
              Mot V{s.seatVentLevel}/A{s.seatHeatLevel} · Pas V{s.seatPassVentLevel}/A
              {s.seatPassHeatLevel}
            </p>
          </div>
        </div>

        <div className="btn-grid" style={{ marginBottom: '10px' }}>
          <button
            type="button"
            className={`ctrl-btn ${s.seatVentLevel > 0 ? 'active-cyan' : ''}`}
            disabled={busy}
            onClick={() => send(`SEAT_VENT_DRIVER_${(s.seatVentLevel + 1) % 3}`)}
          >
            <Wind size={15} />
            Mot. Vent. · {seatLevelLabel(s.seatVentLevel)}
          </button>
          <button
            type="button"
            className={`ctrl-btn ${s.seatHeatLevel > 0 ? 'active-warm' : ''}`}
            disabled={busy}
            onClick={() => send(`SEAT_HEAT_DRIVER_${(s.seatHeatLevel + 1) % 3}`)}
          >
            <Flame size={15} />
            Mot. Aquec. · {seatLevelLabel(s.seatHeatLevel)}
          </button>
          <button
            type="button"
            className={`ctrl-btn ${s.seatPassVentLevel > 0 ? 'active-cyan' : ''}`}
            disabled={busy}
            onClick={() => send(`SEAT_VENT_PASSENGER_${(s.seatPassVentLevel + 1) % 3}`)}
          >
            <Wind size={15} />
            Pas. Vent. · {seatLevelLabel(s.seatPassVentLevel)}
          </button>
          <button
            type="button"
            className={`ctrl-btn ${s.seatPassHeatLevel > 0 ? 'active-warm' : ''}`}
            disabled={busy}
            onClick={() => send(`SEAT_HEAT_PASSENGER_${(s.seatPassHeatLevel + 1) % 3}`)}
          >
            <Flame size={15} />
            Pas. Aquec. · {seatLevelLabel(s.seatPassHeatLevel)}
          </button>
        </div>

        <button
          type="button"
          className="ctrl-btn danger"
          style={{ width: '100%' }}
          disabled={busy}
          onClick={() => send('SEAT_ALL_OFF')}
        >
          Desligar Todos os Bancos
        </button>
      </section>

      {/* 3. Condução DM-i & ADAS */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">Trem de Força & Assistências</div>
            <h2 className="card-title">Condução DM-i &amp; ADAS</h2>
            <p className="card-subtitle">
              {s.evHevMode} · {s.driveMode} · Regen {s.highRegen ? 'Alta' : 'Padrão'} · Meta SoC{' '}
              {s.socTargetPercent > 0 ? `${s.socTargetPercent}%` : 'Off'}
            </p>
          </div>
          <Gauge size={18} style={{ color: 'var(--on-surface-variant)' }} />
        </div>

        <div className="stack-md">
          <div>
            <div className="field-label">Energia</div>
            <div className="btn-grid">
              <button
                type="button"
                className={`ctrl-btn ${isEv ? 'active-cyan' : ''}`}
                disabled={busy}
                onClick={() => send('EV_MODE')}
              >
                EV (Elétrico)
              </button>
              <button
                type="button"
                className={`ctrl-btn ${isHev ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('HEV_MODE')}
              >
                HEV (Híbrido)
              </button>
            </div>
          </div>

          <div>
            <div className="field-label">Modo de Condução</div>
            <div className="btn-grid-4">
              <button
                type="button"
                className={`ctrl-btn ${isEco ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('DRIVE_MODE_ECO')}
              >
                Eco
              </button>
              <button
                type="button"
                className={`ctrl-btn ${isNormal ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('DRIVE_MODE_NORMAL')}
              >
                Normal
              </button>
              <button
                type="button"
                className={`ctrl-btn ${isSport ? 'active-warm' : ''}`}
                disabled={busy}
                onClick={() => send('DRIVE_MODE_SPORT')}
              >
                Sport
              </button>
              <button
                type="button"
                className={`ctrl-btn ${isSnow ? 'active-cyan' : ''}`}
                disabled={busy}
                onClick={() => send('DRIVE_MODE_SNOW')}
              >
                Neve
              </button>
            </div>
          </div>

          <div>
            <div className="field-label">Meta SoC (Reserva de Bateria)</div>
            <div className="btn-grid-4">
              {[
                { label: 'Off', val: 0, cmd: 'SOC_TARGET_OFF' },
                { label: '30%', val: 30, cmd: 'SOC_TARGET_30' },
                { label: '50%', val: 50, cmd: 'SOC_TARGET_50' },
                { label: '70%', val: 70, cmd: 'SOC_TARGET_70' },
              ].map((opt) => (
                <button
                  key={opt.cmd}
                  type="button"
                  className={`ctrl-btn mono ${s.socTargetPercent === opt.val ? 'active-cyan' : ''}`}
                  disabled={busy}
                  onClick={() => send(opt.cmd)}
                >
                  {opt.label}
                </button>
              ))}
            </div>
          </div>

          <div>
            <div className="field-label">Regeneração</div>
            <div className="btn-grid">
              <button
                type="button"
                className={`ctrl-btn ${!s.highRegen ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('REGEN_STANDARD')}
              >
                Padrão
              </button>
              <button
                type="button"
                className={`ctrl-btn ${s.highRegen ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('REGEN_HIGH')}
              >
                Alta
              </button>
            </div>
          </div>

          <div className="grid-2">
            <div>
              <div className="field-label">Sensibilidade do Freio</div>
              <div className="btn-grid">
                <button
                  type="button"
                  className={`ctrl-btn ${!isSportBrake ? 'active-primary' : ''}`}
                  disabled={busy}
                  onClick={() => send('BRAKE_COMFORT')}
                >
                  Conforto
                </button>
                <button
                  type="button"
                  className={`ctrl-btn ${isSportBrake ? 'active-warm' : ''}`}
                  disabled={busy}
                  onClick={() => send('BRAKE_SPORT')}
                >
                  Sport
                </button>
              </div>
            </div>

            <div>
              <div className="field-label">Assistência de Direção</div>
              <div className="btn-grid">
                <button
                  type="button"
                  className={`ctrl-btn ${!isSportSteer ? 'active-primary' : ''}`}
                  disabled={busy}
                  onClick={() => send('STEERING_COMFORT')}
                >
                  Conforto
                </button>
                <button
                  type="button"
                  className={`ctrl-btn ${isSportSteer ? 'active-warm' : ''}`}
                  disabled={busy}
                  onClick={() => send('STEERING_SPORT')}
                >
                  Sport
                </button>
              </div>
            </div>
          </div>

          <div>
            <div className="field-label">Assistente de Faixa (LKA)</div>
            <div className="btn-grid-3">
              <button
                type="button"
                className={`ctrl-btn ${isLaneOff ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('LKA_OFF')}
              >
                Desligado
              </button>
              <button
                type="button"
                className={`ctrl-btn ${isLaneWarn ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('LANE_ASSIST_WARNING')}
              >
                Avisos
              </button>
              <button
                type="button"
                className={`ctrl-btn ${isLaneKeep ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('LANE_ASSIST_KEEP')}
              >
                Manutenção
              </button>
            </div>
          </div>
        </div>
      </section>

      {/* 4. Carroceria & Segurança */}
      <section className="card">
        <div className="card-header">
          <div>
            <div className="eyebrow">Acesso &amp; Aberturas</div>
            <h2 className="card-title">Carroceria &amp; Segurança</h2>
            <p className="card-subtitle">
              Portas {s.doorsLocked ? 'Travadas' : 'Destravadas'} · Vidros{' '}
              {windowsLabelPt(s.windowsState)} · Teto {sunroofLabelPt(s.sunroofState)}
            </p>
          </div>
          <Shield size={18} style={{ color: 'var(--on-surface-variant)' }} />
        </div>

        <div className="stack-md">
          <div>
            <div className="field-label">Portas, Porta-malas &amp; Localizador</div>
            <div className="btn-grid">
              <button
                type="button"
                className={`ctrl-btn ${s.doorsLocked ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('DOORS_LOCK')}
              >
                <Lock size={15} />
                Travar Portas
              </button>
              <button
                type="button"
                className={`ctrl-btn ${!s.doorsLocked ? 'active-warm' : ''}`}
                disabled={busy}
                onClick={() => send('DOORS_UNLOCK')}
              >
                <Unlock size={15} />
                Destravar
              </button>
              <button
                type="button"
                className={`ctrl-btn ${s.trunkOpen ? 'active-warm' : ''}`}
                disabled={busy}
                onClick={() => send('TRUNK_TOGGLE')}
              >
                <Car size={15} />
                Porta-malas {s.trunkOpen ? '(Aberto)' : ''}
              </button>
              <button
                type="button"
                className="ctrl-btn"
                disabled={busy}
                onClick={() => send('LIGHTS_FLASH_HORN')}
              >
                <Bell size={15} />
                Piscar Faróis + Buzina
              </button>
            </div>
          </div>

          <div>
            <div className="field-label">Vidros ({windowsLabelPt(s.windowsState)})</div>
            <div className="btn-grid-3" style={{ marginBottom: '8px' }}>
              <button
                type="button"
                className={`ctrl-btn ${winState === 'CLOSED' ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('WINDOWS_CLOSE_ALL')}
              >
                Fechar Todos
              </button>
              <button
                type="button"
                className={`ctrl-btn ${winState === 'VENTED' ? 'active-cyan' : ''}`}
                disabled={busy}
                onClick={() => send('WINDOWS_VENT')}
              >
                Fresta 15%
              </button>
              <button
                type="button"
                className={`ctrl-btn ${winState === 'OPEN' ? 'active-warm' : ''}`}
                disabled={busy}
                onClick={() => send('WINDOWS_OPEN_ALL')}
              >
                Abrir Todos
              </button>
            </div>
            <div className="btn-grid-4">
              {windowsSpec.map((w) => {
                const lvl = s.windowLevels[w.key] ?? 0;
                return (
                  <button
                    key={w.cmd}
                    type="button"
                    className={`ctrl-btn mono ${lvl > 0 ? 'active-cyan' : ''}`}
                    disabled={busy}
                    onClick={() => send(w.cmd)}
                  >
                    {w.label} {lvl}%
                  </button>
                );
              })}
            </div>
          </div>

          <div>
            <div
              className="field-label"
              style={{ display: 'flex', alignItems: 'center', gap: '5px' }}
            >
              <Sun size={12} />
              Teto Solar &amp; Cortina ({sunroofLabelPt(s.sunroofState)} · Cortina{' '}
              {s.sunshadeOpen ? 'Aberta' : 'Fechada'})
            </div>
            <div className="btn-grid-3" style={{ marginBottom: '8px' }}>
              <button
                type="button"
                className={`ctrl-btn ${roofState === 'OPEN' ? 'active-cyan' : ''}`}
                disabled={busy}
                onClick={() => send('SUNROOF_OPEN')}
              >
                Abrir Teto
              </button>
              <button
                type="button"
                className={`ctrl-btn ${roofState === 'TILTED' ? 'active-cyan' : ''}`}
                disabled={busy}
                onClick={() => send('SUNROOF_TILT')}
              >
                Bascular
              </button>
              <button
                type="button"
                className={`ctrl-btn ${roofState === 'CLOSED' ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('SUNROOF_CLOSE')}
              >
                Fechar Teto
              </button>
            </div>
            <div className="btn-grid">
              <button
                type="button"
                className={`ctrl-btn ${s.sunshadeOpen ? 'active-cyan' : ''}`}
                disabled={busy}
                onClick={() => send('SUNSHADE_OPEN')}
              >
                Abrir Cortina
              </button>
              <button
                type="button"
                className={`ctrl-btn ${!s.sunshadeOpen ? 'active-primary' : ''}`}
                disabled={busy}
                onClick={() => send('SUNSHADE_CLOSE')}
              >
                Fechar Cortina
              </button>
            </div>
          </div>
        </div>
      </section>
    </div>
  );
}
