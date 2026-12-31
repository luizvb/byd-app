import { useEffect, useId, useMemo, useRef, useState } from 'react';
import type { PointerEvent } from 'react';
import {
  Clock,
  Compass,
  Download,
  Gauge,
  MapPin,
  Mountain,
  TrendingUp,
  X,
  Zap,
} from 'lucide-react';
import type { RouteColorMetric, RoutePointItem, RouteSessionItem } from '../types';
import { formatDateTimePt, formatPtNum } from '../types';
import { exportRouteGpx, exportRouteJson } from '../services/exportUtils';

export interface RouteDetailModalProps {
  session: RouteSessionItem;
  points: RoutePointItem[];
  onClose: () => void;
}

const METRIC_OPTIONS: readonly { key: RouteColorMetric; label: string }[] = [
  { key: 'CONSUMPTION', label: 'Consumo' },
  { key: 'SLOPE', label: 'Inclinação' },
  { key: 'POWER_KW', label: 'Potência' },
  { key: 'SPEED', label: 'Velocidade' },
  { key: 'SOC', label: 'SoC %' },
];

const MAP_W = 640;
const MAP_H = 264;
const MAP_PAD = 34;

const PROF_W = 640;
const PROF_H = 144;
const PROF_PAD_L = 46;
const PROF_PAD_R = 14;
const PROF_PAD_T = 16;
const PROF_PAD_B = 24;

function formatDurationSec(sec: number): string {
  const totalMin = Math.max(0, Math.round(sec / 60));
  if (totalMin < 60) return `${totalMin} min`;
  const h = Math.floor(totalMin / 60);
  const m = totalMin % 60;
  return m > 0 ? `${h}h ${String(m).padStart(2, '0')}min` : `${h}h`;
}

function formatClockPt(tsMs: number): string {
  if (!tsMs) return '--:--:--';
  return new Date(tsMs).toLocaleTimeString('pt-BR', {
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });
}

function getPointColor(pt: RoutePointItem, metric: RouteColorMetric): string {
  switch (metric) {
    case 'CONSUMPTION': {
      if (pt.powerKw < -0.5 || (pt.elecKwhPer100Km != null && pt.elecKwhPer100Km < 0)) {
        return '#38bdf8';
      }
      if (pt.kmPerL != null) {
        if (pt.kmPerL >= 22) return '#4edea3';
        if (pt.kmPerL >= 15) return '#22c55e';
        if (pt.kmPerL >= 11) return '#ffb95f';
        return '#ff7b72';
      }
      const elec = pt.elecKwhPer100Km ?? 14;
      if (elec <= 14) return '#4edea3';
      if (elec <= 19) return '#ffb95f';
      return '#ff7b72';
    }
    case 'SLOPE':
      if (pt.slopePercent <= -2) return '#38bdf8';
      if (pt.slopePercent <= 2) return '#4edea3';
      if (pt.slopePercent <= 5) return '#ffb95f';
      return '#ff7b72';
    case 'POWER_KW':
      if (pt.powerKw < -1) return '#38bdf8';
      if (pt.powerKw <= 15) return '#4edea3';
      if (pt.powerKw <= 32) return '#ffb95f';
      return '#ff7b72';
    case 'SPEED':
      if (pt.speedKmh < 30) return '#38bdf8';
      if (pt.speedKmh < 60) return '#4edea3';
      if (pt.speedKmh < 90) return '#ffb95f';
      return '#ff7b72';
    case 'SOC':
      if (pt.socExactPercent >= 60) return '#4edea3';
      if (pt.socExactPercent >= 30) return '#38bdf8';
      if (pt.socExactPercent >= 18) return '#ffb95f';
      return '#ff7b72';
  }
}

function getMetricLegend(metric: RouteColorMetric): readonly { label: string; color: string }[] {
  switch (metric) {
    case 'CONSUMPTION':
      return [
        { label: 'Regen', color: '#38bdf8' },
        { label: 'Eficiente', color: '#4edea3' },
        { label: 'Moderado', color: '#ffb95f' },
        { label: 'Alto consumo', color: '#ff7b72' },
      ];
    case 'SLOPE':
      return [
        { label: 'Descida (≤ -2%)', color: '#38bdf8' },
        { label: 'Plano', color: '#4edea3' },
        { label: 'Subida (2–5%)', color: '#ffb95f' },
        { label: 'Íngreme (> 5%)', color: '#ff7b72' },
      ];
    case 'POWER_KW':
      return [
        { label: 'Regen (< -1 kW)', color: '#38bdf8' },
        { label: 'Leve', color: '#4edea3' },
        { label: 'Média/Alta', color: '#ffb95f' },
        { label: 'Pico (> 32 kW)', color: '#ff7b72' },
      ];
    case 'SPEED':
      return [
        { label: '< 30 km/h', color: '#38bdf8' },
        { label: '30–59 km/h', color: '#4edea3' },
        { label: '60–89 km/h', color: '#ffb95f' },
        { label: '≥ 90 km/h', color: '#ff7b72' },
      ];
    case 'SOC':
      return [
        { label: '≥ 60%', color: '#4edea3' },
        { label: '30–59%', color: '#38bdf8' },
        { label: '18–29%', color: '#ffb95f' },
        { label: '< 18%', color: '#ff7b72' },
      ];
  }
}

function getProfileMetricValue(pt: RoutePointItem, metric: RouteColorMetric): number {
  switch (metric) {
    case 'CONSUMPTION':
      if (pt.kmPerL != null) return pt.kmPerL;
      return pt.elecKwhPer100Km != null ? Math.max(0, 35 - pt.elecKwhPer100Km) : 18;
    case 'SLOPE':
      return pt.slopePercent;
    case 'POWER_KW':
      return pt.powerKw;
    case 'SPEED':
      return pt.speedKmh;
    case 'SOC':
      return pt.socExactPercent;
  }
}

function getProfileMetricLabel(metric: RouteColorMetric): string {
  switch (metric) {
    case 'CONSUMPTION':
      return 'Eficiência';
    case 'SLOPE':
      return 'Inclinação (%)';
    case 'POWER_KW':
      return 'Potência (kW)';
    case 'SPEED':
      return 'Velocidade (km/h)';
    case 'SOC':
      return 'SoC (%)';
  }
}

export function RouteDetailModal({ session, points, onClose }: RouteDetailModalProps) {
  const elevGradId = useId();
  const mapSvgRef = useRef<SVGSVGElement | null>(null);
  const profSvgRef = useRef<SVGSVGElement | null>(null);
  const [metric, setMetric] = useState<RouteColorMetric>('CONSUMPTION');
  const [selection, setSelection] = useState<{ sessionId: string; idx: number } | null>(null);
  const selectedIdx =
    selection && selection.sessionId === session.id
      ? selection.idx
      : points.length > 0
        ? Math.floor(points.length / 2)
        : 0;
  const setSelectedIdx = (idx: number) => setSelection({ sessionId: session.id, idx });

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onClose]);

  const safeIdx = points.length > 0 ? Math.max(0, Math.min(points.length - 1, selectedIdx)) : 0;
  const selectedPoint = points[safeIdx] ?? null;

  // Spatial GPS projection (lon/lat normalized with cos(lat) aspect correction)
  const mapCoords = useMemo(() => {
    if (points.length === 0) return [];
    const lats = points.map((p) => p.latitude);
    const lons = points.map((p) => p.longitude);
    const meanLat = lats.reduce((a, b) => a + b, 0) / lats.length;
    const cosLat = Math.max(0.2, Math.cos((meanLat * Math.PI) / 180));

    const minLat = Math.min(...lats);
    const maxLat = Math.max(...lats);
    const minLon = Math.min(...lons);
    const maxLon = Math.max(...lons);

    const rawW = (maxLon - minLon) * cosLat;
    const rawH = maxLat - minLat;
    const availW = MAP_W - MAP_PAD * 2;
    const availH = MAP_H - MAP_PAD * 2;

    if (rawW < 1e-7 && rawH < 1e-7) {
      return points.map(() => ({ x: MAP_W / 2, y: MAP_H / 2 }));
    }

    const scale = Math.min(
      rawW > 1e-7 ? availW / rawW : availH / Math.max(1e-7, rawH),
      rawH > 1e-7 ? availH / rawH : availW / Math.max(1e-7, rawW)
    );
    const drawnW = rawW * scale;
    const drawnH = rawH * scale;
    const offsetX = MAP_PAD + (availW - drawnW) / 2;
    const offsetY = MAP_PAD + (availH - drawnH) / 2;

    return points.map((p) => ({
      x: offsetX + (p.longitude - minLon) * cosLat * scale,
      y: offsetY + (maxLat - p.latitude) * scale,
    }));
  }, [points]);

  // Elevation + active metric profile projection
  const profileData = useMemo(() => {
    if (points.length === 0) return null;
    const alts = points.map((p) => p.altitudeM);
    const minAlt = Math.min(...alts);
    const maxAlt = Math.max(...alts);
    const altSpan = Math.max(4, maxAlt - minAlt);

    const metricVals = points.map((p) => getProfileMetricValue(p, metric));
    const minMet = Math.min(...metricVals);
    const maxMet = Math.max(...metricVals);
    const metSpan = Math.max(1, maxMet - minMet);

    const plotW = PROF_W - PROF_PAD_L - PROF_PAD_R;
    const plotH = PROF_H - PROF_PAD_T - PROF_PAD_B;
    const denom = Math.max(1, points.length - 1);

    const items = points.map((pt, i) => {
      const x = PROF_PAD_L + (i / denom) * plotW;
      const elevY = PROF_PAD_T + plotH - ((pt.altitudeM - minAlt) / altSpan) * plotH;
      const metricY = PROF_PAD_T + plotH - ((metricVals[i] - minMet) / metSpan) * (plotH * 0.86) - plotH * 0.07;
      return {
        x,
        elevY,
        metricY,
        color: getPointColor(pt, metric),
      };
    });

    const elevLine = items
      .map((p, idx) => `${idx === 0 ? 'M' : 'L'} ${p.x.toFixed(1)} ${p.elevY.toFixed(1)}`)
      .join(' ');
    const baseY = PROF_PAD_T + plotH;
    const elevArea = `${elevLine} L ${items[items.length - 1].x.toFixed(1)} ${baseY.toFixed(1)} L ${items[0].x.toFixed(1)} ${baseY.toFixed(1)} Z`;

    return {
      items,
      elevLine,
      elevArea,
      minAlt,
      maxAlt,
      baseY,
    };
  }, [points, metric]);

  const handleMapPointer = (e: PointerEvent<SVGSVGElement>) => {
    if (mapCoords.length === 0 || !mapSvgRef.current) return;
    const svg = mapSvgRef.current;
    let svgX = MAP_W / 2;
    let svgY = MAP_H / 2;
    const ctm = svg.getScreenCTM();
    if (ctm) {
      const pt = svg.createSVGPoint();
      pt.x = e.clientX;
      pt.y = e.clientY;
      const loc = pt.matrixTransform(ctm.inverse());
      svgX = loc.x;
      svgY = loc.y;
    } else {
      const rect = svg.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) return;
      svgX = ((e.clientX - rect.left) / rect.width) * MAP_W;
      svgY = ((e.clientY - rect.top) / rect.height) * MAP_H;
    }

    let bestIdx = 0;
    let bestDistSq = Infinity;
    for (let i = 0; i < mapCoords.length; i++) {
      const dx = mapCoords[i].x - svgX;
      const dy = mapCoords[i].y - svgY;
      const d2 = dx * dx + dy * dy;
      if (d2 < bestDistSq) {
        bestDistSq = d2;
        bestIdx = i;
      }
    }
    setSelectedIdx(bestIdx);
  };

  const handleProfilePointer = (e: PointerEvent<SVGSVGElement>) => {
    if (!profileData || !profSvgRef.current || points.length === 0) return;
    const rect = profSvgRef.current.getBoundingClientRect();
    if (rect.width <= 0) return;
    const svgX = ((e.clientX - rect.left) / rect.width) * PROF_W;
    const plotW = PROF_W - PROF_PAD_L - PROF_PAD_R;
    const ratio = Math.max(0, Math.min(1, (svgX - PROF_PAD_L) / plotW));
    const idx = Math.round(ratio * Math.max(0, points.length - 1));
    setSelectedIdx(idx);
  };

  const avgConsumptionLabel =
    session.avgKmPerL != null
      ? `${formatPtNum(session.avgKmPerL, 1)} km/L`
      : session.avgElecKwhPer100Km != null
        ? `${formatPtNum(session.avgElecKwhPer100Km, 1)} kWh/100`
        : '100% EV';

  const legend = getMetricLegend(metric);

  return (
    <div
      className="modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={`Detalhes da rota ${session.name}`}
      onClick={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div className="modal-sheet stack-md">
        {/* Header */}
        <div
          style={{
            display: 'flex',
            alignItems: 'flex-start',
            justifyContent: 'space-between',
            gap: 12,
          }}
        >
          <div style={{ minWidth: 0 }}>
            <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
              <MapPin size={12} />
              ROTA GPS · {points.length} PONTOS
            </div>
            <h2 className="card-title" style={{ fontSize: '1.12rem', marginTop: 4 }}>
              {session.name}
            </h2>
            <p className="card-subtitle mono">{formatDateTimePt(session.startedAtMs)}</p>
          </div>

          <button
            type="button"
            className="icon-btn"
            aria-label="Fechar detalhes da rota"
            onClick={onClose}
            style={{ color: 'var(--on-surface-variant)' }}
          >
            <X size={18} />
          </button>
        </div>

        {/* Route Summary KPI Strip */}
        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(auto-fit, minmax(112px, 1fr))',
            gap: 8,
          }}
        >
          <div className="card-low" style={{ padding: '9px 11px' }}>
            <div className="eyebrow">Distância</div>
            <div className="mono" style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 3 }}>
              {formatPtNum(session.distanceKm, 1)} km
            </div>
          </div>
          <div className="card-low" style={{ padding: '9px 11px' }}>
            <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
              <Clock size={11} /> Duração
            </div>
            <div className="mono" style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 3 }}>
              {formatDurationSec(session.durationSec)}
            </div>
          </div>
          <div className="card-low" style={{ padding: '9px 11px' }}>
            <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
              <Mountain size={11} /> Elevação
            </div>
            <div className="mono" style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 3 }}>
              +{Math.round(session.elevationGainM)} m
            </div>
          </div>
          <div className="card-low" style={{ padding: '9px 11px' }}>
            <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
              <TrendingUp size={11} /> Incl. Máx.
            </div>
            <div className="mono" style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 3 }}>
              {formatPtNum(session.maxSlopePercent, 1)}%
            </div>
          </div>
          <div className="card-low" style={{ padding: '9px 11px' }}>
            <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
              <Gauge size={11} /> Vel. Média
            </div>
            <div className="mono" style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 3 }}>
              {formatPtNum(session.avgSpeedKmh, 1)} km/h
            </div>
          </div>
          <div className="card-low" style={{ padding: '9px 11px' }}>
            <div className="eyebrow" style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
              <Zap size={11} /> Consumo
            </div>
            <div
              className="mono"
              style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 3, color: 'var(--primary)' }}
            >
              {avgConsumptionLabel}
            </div>
          </div>
        </div>

        {/* Color Metric Selector & Legend */}
        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 8,
          }}
        >
          <div className="seg-rail" style={{ flexWrap: 'wrap' }}>
            {METRIC_OPTIONS.map((opt) => (
              <button
                key={opt.key}
                type="button"
                className={`seg-item${metric === opt.key ? ' active-cyan' : ''}`}
                onClick={() => setMetric(opt.key)}
              >
                {opt.label}
              </button>
            ))}
          </div>

          <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 10 }}>
            {legend.map((item) => (
              <span
                key={item.label}
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: 5,
                  fontSize: '0.72rem',
                  color: 'var(--on-surface-variant)',
                }}
              >
                <span
                  style={{
                    width: 8,
                    height: 8,
                    borderRadius: 999,
                    background: item.color,
                    display: 'inline-block',
                  }}
                />
                {item.label}
              </span>
            ))}
          </div>
        </div>

        {points.length === 0 || !profileData || !selectedPoint ? (
          <div
            className="card-low"
            style={{
              padding: '28px 16px',
              textAlign: 'center',
              color: 'var(--on-surface-variant)',
              fontSize: '0.86rem',
            }}
          >
            Esta rota não possui pontos GPS detalhados armazenados.
          </div>
        ) : (
          <>
            {/* Spatial GPS Route Map */}
            <div
              className="card-low"
              style={{
                padding: 10,
                background: '#0d1016',
                position: 'relative',
              }}
            >
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  marginBottom: 6,
                  fontSize: '0.72rem',
                  color: 'var(--on-surface-variant)',
                }}
              >
                <span>Toque ou arraste no traçado para inspecionar cada ponto</span>
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                  <Compass size={12} color="var(--cyan)" /> Norte ↑
                </span>
              </div>

              <svg
                ref={mapSvgRef}
                viewBox={`0 0 ${MAP_W} ${MAP_H}`}
                preserveAspectRatio="xMidYMid meet"
                role="img"
                aria-label="Mapa espacial GPS da rota"
                onPointerDown={handleMapPointer}
                onPointerMove={(e) => {
                  if (e.buttons > 0 || e.pointerType === 'mouse') handleMapPointer(e);
                }}
                style={{
                  width: '100%',
                  height: 'auto',
                  maxHeight: 270,
                  display: 'block',
                  cursor: 'crosshair',
                  touchAction: 'none',
                  userSelect: 'none',
                }}
              >
                {/* Subtle Coordinate Grid */}
                {[0.25, 0.5, 0.75].map((f) => (
                  <g key={f}>
                    <line
                      x1={0}
                      x2={MAP_W}
                      y1={MAP_H * f}
                      y2={MAP_H * f}
                      stroke="#1f2430"
                      strokeWidth="1"
                      strokeDasharray="3 5"
                    />
                    <line
                      x1={MAP_W * f}
                      x2={MAP_W * f}
                      y1={0}
                      y2={MAP_H}
                      stroke="#1f2430"
                      strokeWidth="1"
                      strokeDasharray="3 5"
                    />
                  </g>
                ))}

                {/* Dark Underlay Casing */}
                {mapCoords.length > 1 && (
                  <polyline
                    fill="none"
                    stroke="#070a0f"
                    strokeWidth="9"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                    points={mapCoords.map((c) => `${c.x.toFixed(1)},${c.y.toFixed(1)}`).join(' ')}
                  />
                )}

                {/* Colored GPS Segments */}
                {mapCoords.slice(0, -1).map((coord, idx) => {
                  const next = mapCoords[idx + 1];
                  const segColor = getPointColor(points[idx], metric);
                  return (
                    <line
                      key={idx}
                      x1={coord.x}
                      y1={coord.y}
                      x2={next.x}
                      y2={next.y}
                      stroke={segColor}
                      strokeWidth="4.6"
                      strokeLinecap="round"
                    />
                  );
                })}

                {/* Start Marker */}
                {(() => {
                  const start = mapCoords[0];
                  const flipLeft = start.x > MAP_W - 76;
                  const rectX = flipLeft ? -54 : 10;
                  const textX = flipLeft ? -32 : 32;
                  return (
                    <g transform={`translate(${start.x}, ${start.y})`}>
                      <circle r="7" fill="#4edea3" stroke="#0b0e13" strokeWidth="2.2" />
                      <rect
                        x={rectX}
                        y="-10"
                        width="44"
                        height="18"
                        rx="4"
                        fill="rgba(11,14,19,0.88)"
                        stroke="#4edea3"
                        strokeWidth="0.9"
                      />
                      <text
                        x={textX}
                        y="2.5"
                        textAnchor="middle"
                        fill="#4edea3"
                        fontSize="9.5"
                        fontWeight="700"
                        fontFamily="var(--font-mono)"
                      >
                        INÍCIO
                      </text>
                    </g>
                  );
                })()}

                {/* End Marker */}
                {mapCoords.length > 1 &&
                  (() => {
                    const end = mapCoords[mapCoords.length - 1];
                    const flipRight = end.x < 68;
                    const rectX = flipRight ? 10 : -42;
                    const textX = flipRight ? 26 : -26;
                    const rectY = end.y < 36 ? 8 : -24;
                    const textY = end.y < 36 ? 20.5 : -11.5;
                    return (
                      <g transform={`translate(${end.x}, ${end.y})`}>
                        <circle r="7" fill="#ffb95f" stroke="#0b0e13" strokeWidth="2.2" />
                        <rect
                          x={rectX}
                          y={rectY}
                          width="32"
                          height="18"
                          rx="4"
                          fill="rgba(11,14,19,0.88)"
                          stroke="#ffb95f"
                          strokeWidth="0.9"
                        />
                        <text
                          x={textX}
                          y={textY}
                          textAnchor="middle"
                          fill="#ffb95f"
                          fontSize="9.5"
                          fontWeight="700"
                          fontFamily="var(--font-mono)"
                        >
                          FIM
                        </text>
                      </g>
                    );
                  })()}

                {/* Selected Point Marker */}
                <g transform={`translate(${mapCoords[safeIdx].x}, ${mapCoords[safeIdx].y})`}>
                  <circle r="13" fill={getPointColor(selectedPoint, metric)} fillOpacity="0.26" />
                  <circle
                    r="6.2"
                    fill={getPointColor(selectedPoint, metric)}
                    stroke="#ffffff"
                    strokeWidth="2.2"
                  />
                </g>
              </svg>
            </div>

            {/* Elevation & Speed/Metric Interactive Profile Strip */}
            <div className="card-low" style={{ padding: '10px 12px' }}>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  marginBottom: 6,
                  fontSize: '0.74rem',
                  color: 'var(--on-surface-variant)',
                }}
              >
                <span>Perfil de Altitude (m) &amp; {getProfileMetricLabel(metric)}</span>
                <span className="mono">
                  {Math.round(profileData.minAlt)} m – {Math.round(profileData.maxAlt)} m
                </span>
              </div>

              <svg
                ref={profSvgRef}
                viewBox={`0 0 ${PROF_W} ${PROF_H}`}
                preserveAspectRatio="none"
                role="img"
                aria-label="Perfil interativo de elevação e métrica da rota"
                onPointerDown={handleProfilePointer}
                onPointerMove={(e) => {
                  if (e.buttons > 0 || e.pointerType === 'mouse') handleProfilePointer(e);
                }}
                style={{
                  width: '100%',
                  height: 136,
                  display: 'block',
                  cursor: 'crosshair',
                  touchAction: 'none',
                  userSelect: 'none',
                }}
              >
                <defs>
                  <linearGradient id={elevGradId} x1="0" y1="0" x2="0" y2="1">
                    <stop offset="0%" stopColor="#94a3b8" stopOpacity="0.28" />
                    <stop offset="100%" stopColor="#94a3b8" stopOpacity="0.03" />
                  </linearGradient>
                </defs>

                {/* Horizontal Guidelines & Elevation Ticks */}
                {[
                  { y: PROF_PAD_T, label: `${Math.round(profileData.maxAlt)}m` },
                  {
                    y: (PROF_PAD_T + profileData.baseY) / 2,
                    label: `${Math.round((profileData.maxAlt + profileData.minAlt) / 2)}m`,
                  },
                  { y: profileData.baseY, label: `${Math.round(profileData.minAlt)}m` },
                ].map((tick, idx) => (
                  <g key={idx}>
                    <line
                      x1={PROF_PAD_L}
                      x2={PROF_W - PROF_PAD_R}
                      y1={tick.y}
                      y2={tick.y}
                      stroke="#2e3036"
                      strokeWidth="1"
                    />
                    <text
                      x={PROF_PAD_L - 6}
                      y={tick.y + 3.5}
                      textAnchor="end"
                      fill="#75777d"
                      fontSize="9.5"
                      fontFamily="var(--font-mono)"
                    >
                      {tick.label}
                    </text>
                  </g>
                ))}

                {/* Elevation Silhouette */}
                <path d={profileData.elevArea} fill={`url(#${elevGradId})`} />
                <path
                  d={profileData.elevLine}
                  fill="none"
                  stroke="#94a3b8"
                  strokeOpacity="0.65"
                  strokeWidth="1.5"
                />

                {/* Metric Colored Overlay Curve */}
                {profileData.items.slice(0, -1).map((item, idx) => {
                  const next = profileData.items[idx + 1];
                  return (
                    <line
                      key={idx}
                      x1={item.x}
                      y1={item.metricY}
                      x2={next.x}
                      y2={next.metricY}
                      stroke={item.color}
                      strokeWidth="2.4"
                      strokeLinecap="round"
                    />
                  );
                })}

                {/* Selected Point Scrubber Line & Dots */}
                <line
                  x1={profileData.items[safeIdx].x}
                  x2={profileData.items[safeIdx].x}
                  y1={PROF_PAD_T}
                  y2={profileData.baseY}
                  stroke="#e1e2e9"
                  strokeOpacity="0.45"
                  strokeWidth="1.2"
                  strokeDasharray="3 3"
                />
                <circle
                  cx={profileData.items[safeIdx].x}
                  cy={profileData.items[safeIdx].elevY}
                  r="3.2"
                  fill="#94a3b8"
                  stroke="#111319"
                  strokeWidth="1.2"
                />
                <circle
                  cx={profileData.items[safeIdx].x}
                  cy={profileData.items[safeIdx].metricY}
                  r="4.5"
                  fill={profileData.items[safeIdx].color}
                  stroke="#ffffff"
                  strokeWidth="1.6"
                />

                {/* X-Axis Endpoints */}
                <text
                  x={PROF_PAD_L}
                  y={PROF_H - 6}
                  textAnchor="start"
                  fill="#75777d"
                  fontSize="9.5"
                  fontFamily="var(--font-mono)"
                >
                  Início ({formatClockPt(points[0].timestampMs)})
                </text>
                <text
                  x={PROF_W - PROF_PAD_R}
                  y={PROF_H - 6}
                  textAnchor="end"
                  fill="#75777d"
                  fontSize="9.5"
                  fontFamily="var(--font-mono)"
                >
                  Fim ({formatClockPt(points[points.length - 1].timestampMs)})
                </text>
              </svg>
            </div>

            {/* Selected Point Live Telemetry */}
            <div className="card-low" style={{ padding: '12px 14px' }}>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  marginBottom: 10,
                }}
              >
                <span className="eyebrow">TELEMETRIA DO PONTO SELECIONADO</span>
                <span className="badge mono">
                  #{safeIdx + 1}/{points.length} · {formatClockPt(selectedPoint.timestampMs)}
                </span>
              </div>

              <div
                style={{
                  display: 'grid',
                  gridTemplateColumns: 'repeat(auto-fit, minmax(100px, 1fr))',
                  gap: 8,
                }}
              >
                <div>
                  <div className="kpi-sub">Velocidade</div>
                  <div className="mono" style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 2 }}>
                    {Math.round(selectedPoint.speedKmh)} km/h
                  </div>
                </div>
                <div>
                  <div className="kpi-sub">Inclinação</div>
                  <div
                    className="mono"
                    style={{
                      fontWeight: 700,
                      fontSize: '0.96rem',
                      marginTop: 2,
                      color:
                        selectedPoint.slopePercent <= -2
                          ? 'var(--cyan)'
                          : selectedPoint.slopePercent > 4
                            ? 'var(--secondary)'
                            : 'var(--on-surface)',
                    }}
                  >
                    {selectedPoint.slopePercent > 0 ? '+' : ''}
                    {formatPtNum(selectedPoint.slopePercent, 1)}%
                  </div>
                </div>
                <div>
                  <div className="kpi-sub">Altitude</div>
                  <div className="mono" style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 2 }}>
                    {Math.round(selectedPoint.altitudeM)} m
                  </div>
                </div>
                <div>
                  <div className="kpi-sub">Potência</div>
                  <div
                    className="mono"
                    style={{
                      fontWeight: 700,
                      fontSize: '0.96rem',
                      marginTop: 2,
                      color: selectedPoint.powerKw < -0.5 ? 'var(--cyan)' : 'var(--on-surface)',
                    }}
                  >
                    {selectedPoint.powerKw > 0 ? '+' : ''}
                    {formatPtNum(selectedPoint.powerKw, 1)} kW
                  </div>
                </div>
                <div>
                  <div className="kpi-sub">SoC</div>
                  <div
                    className="mono"
                    style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 2, color: 'var(--primary)' }}
                  >
                    {formatPtNum(selectedPoint.socExactPercent, 1)}%
                  </div>
                </div>
                <div>
                  <div className="kpi-sub">Consumo</div>
                  <div className="mono" style={{ fontWeight: 700, fontSize: '0.96rem', marginTop: 2 }}>
                    {selectedPoint.kmPerL != null
                      ? `${formatPtNum(selectedPoint.kmPerL, 1)} km/L`
                      : selectedPoint.elecKwhPer100Km != null
                        ? `${formatPtNum(selectedPoint.elecKwhPer100Km, 1)} kWh/100`
                        : '--'}
                  </div>
                </div>
              </div>
            </div>
          </>
        )}

        {/* Footer Buttons */}
        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            justifyContent: 'flex-end',
            gap: 8,
            paddingTop: 4,
          }}
        >
          <button
            type="button"
            className="ctrl-btn"
            disabled={points.length === 0}
            onClick={() => exportRouteGpx(session, points)}
          >
            <Download size={15} />
            <span>Exportar GPX</span>
          </button>

          <button
            type="button"
            className="ctrl-btn"
            disabled={points.length === 0}
            onClick={() => exportRouteJson(session, points)}
          >
            <Download size={15} />
            <span>Exportar JSON</span>
          </button>

          <button type="button" className="ctrl-btn active-primary" onClick={onClose}>
            <X size={15} />
            <span>Fechar</span>
          </button>
        </div>
      </div>
    </div>
  );
}
