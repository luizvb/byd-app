import { useId, useMemo, useRef, useState } from 'react';
import type { PointerEvent } from 'react';
import { Activity } from 'lucide-react';
import type { AutonomyMetric, AutonomySample, TimeRangeFilter } from '../types';
import { formatDateTimePt, formatPtNum } from '../types';

export interface AutonomyChartProps {
  samples: AutonomySample[];
}

interface MetricConfig {
  key: AutonomyMetric;
  label: string;
  unit: string;
  decimals: number;
  color: string;
  extract: (sample: AutonomySample) => number;
}

const METRICS: readonly MetricConfig[] = [
  {
    key: 'SOC',
    label: 'SoC %',
    unit: '%',
    decimals: 1,
    color: '#38bdf8',
    extract: (s) => (s.socExactPercent > 0 ? s.socExactPercent : s.socPercent),
  },
  {
    key: 'TOTAL_RANGE',
    label: 'Total km',
    unit: 'km',
    decimals: 0,
    color: '#4edea3',
    extract: (s) => s.totalRangeKm,
  },
  {
    key: 'EV_RANGE',
    label: 'EV km',
    unit: 'km',
    decimals: 0,
    color: '#38bdf8',
    extract: (s) => s.evRangeKm,
  },
  {
    key: 'CONSUMPTION_KML',
    label: 'km/L',
    unit: 'km/L',
    decimals: 1,
    color: '#ffb95f',
    extract: (s) => (s.avg50KmPerL > 0 ? s.avg50KmPerL : s.instantKmPerL),
  },
  {
    key: 'BATTERY_12V',
    label: '12V',
    unit: 'V',
    decimals: 1,
    color: '#4edea3',
    extract: (s) => s.battery12vVolts,
  },
];

const TIMEFRAMES: readonly { key: TimeRangeFilter; label: string; windowMs: number | null }[] = [
  { key: 'H24', label: '24h', windowMs: 24 * 3_600_000 },
  { key: 'D7', label: '7d', windowMs: 7 * 24 * 3_600_000 },
  { key: 'D30', label: '30d', windowMs: 30 * 24 * 3_600_000 },
  { key: 'ALL', label: 'Tudo', windowMs: null },
];

const VIEW_W = 640;
const VIEW_H = 210;
const PAD_L = 48;
const PAD_R = 14;
const PAD_T = 16;
const PAD_B = 28;

interface PlotPoint {
  x: number;
  y: number;
  value: number;
  sample: AutonomySample;
}

function buildSmoothPath(pts: PlotPoint[], minY: number, maxY: number): string {
  if (pts.length === 0) return '';
  if (pts.length === 1) return `M ${pts[0].x.toFixed(1)} ${pts[0].y.toFixed(1)}`;
  const clampY = (y: number) => Math.max(minY, Math.min(maxY, y));
  const parts: string[] = [`M ${pts[0].x.toFixed(1)} ${pts[0].y.toFixed(1)}`];
  for (let i = 0; i < pts.length - 1; i++) {
    const p0 = pts[Math.max(0, i - 1)];
    const p1 = pts[i];
    const p2 = pts[i + 1];
    const p3 = pts[Math.min(pts.length - 1, i + 2)];
    const cp1x = p1.x + (p2.x - p0.x) / 6;
    const cp1y = clampY(p1.y + (p2.y - p0.y) / 6);
    const cp2x = p2.x - (p3.x - p1.x) / 6;
    const cp2y = clampY(p2.y - (p3.y - p1.y) / 6);
    parts.push(
      `C ${cp1x.toFixed(1)} ${cp1y.toFixed(1)}, ${cp2x.toFixed(1)} ${cp2y.toFixed(1)}, ${p2.x.toFixed(1)} ${p2.y.toFixed(1)}`
    );
  }
  return parts.join(' ');
}

function formatAxisTick(val: number, decimals: number): string {
  return formatPtNum(val, decimals);
}

export function AutonomyChart({ samples }: AutonomyChartProps) {
  const gradId = useId();
  const svgRef = useRef<SVGSVGElement | null>(null);
  const [metric, setMetric] = useState<AutonomyMetric>('SOC');
  const [timeframe, setTimeframe] = useState<TimeRangeFilter>('H24');
  const [scrubIdx, setScrubIdx] = useState<number | null>(null);

  const cfg = METRICS.find((m) => m.key === metric) ?? METRICS[0];
  const tfCfg = TIMEFRAMES.find((t) => t.key === timeframe) ?? TIMEFRAMES[0];

  const sorted = useMemo(
    () => [...samples].sort((a, b) => a.timestampMs - b.timestampMs),
    [samples]
  );

  const filtered = useMemo(() => {
    if (sorted.length === 0) return [];
    if (tfCfg.windowMs === null) return sorted;
    const latestTs = sorted[sorted.length - 1].timestampMs;
    const cutoff = latestTs - tfCfg.windowMs;
    return sorted.filter((s) => s.timestampMs >= cutoff);
  }, [sorted, tfCfg.windowMs]);

  const chartData = useMemo(() => {
    if (filtered.length < 2) return null;
    const values = filtered.map((s) => cfg.extract(s));
    const rawMin = Math.min(...values);
    const rawMax = Math.max(...values);
    const avg = values.reduce((acc, v) => acc + v, 0) / values.length;

    const spread = rawMax - rawMin;
    const pad = spread > 0.001 ? spread * 0.14 : Math.max(1, Math.abs(rawMax) * 0.08);
    const domainMin = cfg.key === 'SOC' ? Math.max(0, rawMin - pad) : rawMin - pad;
    const domainMax = cfg.key === 'SOC' ? Math.min(100, rawMax + pad) : rawMax + pad;
    const domainSpan = Math.max(0.001, domainMax - domainMin);

    const plotW = VIEW_W - PAD_L - PAD_R;
    const plotH = VIEW_H - PAD_T - PAD_B;
    const minTs = filtered[0].timestampMs;
    const maxTs = filtered[filtered.length - 1].timestampMs;
    const tsSpan = maxTs - minTs;

    const yFor = (v: number) => PAD_T + plotH - ((v - domainMin) / domainSpan) * plotH;

    const points: PlotPoint[] = filtered.map((sample, idx) => {
      const value = values[idx];
      const xRatio = tsSpan > 0 ? (sample.timestampMs - minTs) / tsSpan : idx / (filtered.length - 1);
      return {
        x: PAD_L + xRatio * plotW,
        y: yFor(value),
        value,
        sample,
      };
    });

    const linePath = buildSmoothPath(points, PAD_T, PAD_T + plotH);
    const first = points[0];
    const last = points[points.length - 1];
    const areaPath = `${linePath} L ${last.x.toFixed(1)} ${(PAD_T + plotH).toFixed(1)} L ${first.x.toFixed(1)} ${(PAD_T + plotH).toFixed(1)} Z`;

    return {
      points,
      linePath,
      areaPath,
      min: rawMin,
      max: rawMax,
      avg,
      avgY: yFor(avg),
      yTicks: [
        { val: domainMax, y: PAD_T },
        { val: (domainMax + domainMin) / 2, y: PAD_T + plotH / 2 },
        { val: domainMin, y: PAD_T + plotH },
      ],
    };
  }, [filtered, cfg]);

  const handlePointer = (e: PointerEvent<SVGSVGElement>) => {
    if (!chartData || !svgRef.current) return;
    const rect = svgRef.current.getBoundingClientRect();
    if (rect.width <= 0) return;
    const svgX = ((e.clientX - rect.left) / rect.width) * VIEW_W;
    let bestIdx = 0;
    let bestDist = Infinity;
    for (let i = 0; i < chartData.points.length; i++) {
      const dist = Math.abs(chartData.points[i].x - svgX);
      if (dist < bestDist) {
        bestDist = dist;
        bestIdx = i;
      }
    }
    setScrubIdx(bestIdx);
  };

  const activePoint =
    chartData && chartData.points.length > 0
      ? chartData.points[
          scrubIdx !== null && scrubIdx < chartData.points.length
            ? scrubIdx
            : chartData.points.length - 1
        ]
      : null;

  return (
    <div className="stack-md" style={{ gap: 12 }}>
      {/* Metric & Timeframe Controls */}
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
          {METRICS.map((m) => (
            <button
              key={m.key}
              type="button"
              className={`seg-item${metric === m.key ? ' active-cyan' : ''}`}
              onClick={() => {
                setMetric(m.key);
                setScrubIdx(null);
              }}
            >
              {m.label}
            </button>
          ))}
        </div>

        <div className="seg-rail">
          {TIMEFRAMES.map((tf) => (
            <button
              key={tf.key}
              type="button"
              className={`seg-item${timeframe === tf.key ? ' active' : ''}`}
              onClick={() => {
                setTimeframe(tf.key);
                setScrubIdx(null);
              }}
            >
              {tf.label}
            </button>
          ))}
        </div>
      </div>

      {/* Empty State */}
      {!chartData || !activePoint ? (
        <div
          className="card-low"
          style={{
            minHeight: 170,
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            justifyContent: 'center',
            textAlign: 'center',
            gap: 8,
            color: 'var(--on-surface-variant)',
          }}
        >
          <Activity size={24} color="var(--outline)" />
          <div style={{ fontSize: '0.88rem', fontWeight: 600, color: 'var(--on-surface)' }}>
            Dados insuficientes no período selecionado
          </div>
          <div style={{ fontSize: '0.78rem', maxWidth: 380 }}>
            São necessárias pelo menos 2 amostras para desenhar a curva de tendência. Selecione
            &ldquo;Tudo&rdquo; ou aguarde novas leituras sincronizadas do carro.
          </div>
        </div>
      ) : (
        <>
          {/* Live Scrubbing Readout Strip */}
          <div
            className="card-low"
            style={{
              display: 'flex',
              flexWrap: 'wrap',
              alignItems: 'center',
              justifyContent: 'space-between',
              gap: 8,
              padding: '9px 12px',
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <span
                style={{
                  width: 8,
                  height: 8,
                  borderRadius: 999,
                  background: cfg.color,
                  display: 'inline-block',
                }}
              />
              <span style={{ fontSize: '0.76rem', color: 'var(--on-surface-variant)' }}>
                {scrubIdx !== null ? 'Ponto selecionado' : 'Última leitura'} ·{' '}
                <span className="mono">{formatDateTimePt(activePoint.sample.timestampMs)}</span>
              </span>
            </div>

            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              {activePoint.sample.isCharging && (
                <span className="badge mint">
                  Carregando {formatPtNum(activePoint.sample.chargingPowerKw, 1)} kW
                </span>
              )}
              <span className="mono" style={{ fontSize: '1.02rem', fontWeight: 700, color: cfg.color }}>
                {formatPtNum(activePoint.value, cfg.decimals)} {cfg.unit}
              </span>
            </div>
          </div>

          {/* Interactive SVG Chart */}
          <div className="chart-box">
            <svg
              ref={svgRef}
              viewBox={`0 0 ${VIEW_W} ${VIEW_H}`}
              preserveAspectRatio="none"
              role="img"
              aria-label={`Gráfico interativo de ${cfg.label}`}
              onPointerDown={handlePointer}
              onPointerMove={handlePointer}
              onPointerLeave={() => setScrubIdx(null)}
              style={{ cursor: 'crosshair' }}
            >
              <defs>
                <linearGradient id={gradId} x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stopColor={cfg.color} stopOpacity="0.28" />
                  <stop offset="100%" stopColor={cfg.color} stopOpacity="0.01" />
                </linearGradient>
              </defs>

              {/* Horizontal Grid Lines & Y Labels */}
              {chartData.yTicks.map((t, idx) => (
                <g key={idx}>
                  <line
                    x1={PAD_L}
                    x2={VIEW_W - PAD_R}
                    y1={t.y}
                    y2={t.y}
                    stroke="#2e3036"
                    strokeWidth="1"
                  />
                  <text
                    x={PAD_L - 8}
                    y={t.y + 4}
                    textAnchor="end"
                    fill="#75777d"
                    fontSize="10.5"
                    fontFamily="var(--font-mono)"
                  >
                    {formatAxisTick(t.val, cfg.decimals)}
                  </text>
                </g>
              ))}

              {/* Dashed Average Line */}
              <line
                x1={PAD_L}
                x2={VIEW_W - PAD_R}
                y1={chartData.avgY}
                y2={chartData.avgY}
                stroke={cfg.color}
                strokeOpacity="0.5"
                strokeWidth="1.2"
                strokeDasharray="5 4"
              />
              <text
                x={VIEW_W - PAD_R - 2}
                y={Math.max(PAD_T + 10, chartData.avgY - 4)}
                textAnchor="end"
                fill={cfg.color}
                fillOpacity="0.82"
                fontSize="10"
                fontFamily="var(--font-mono)"
              >
                Méd {formatPtNum(chartData.avg, cfg.decimals)}
              </text>

              {/* Translucent Area Gradient */}
              <path d={chartData.areaPath} fill={`url(#${gradId})`} />

              {/* Smooth Curve */}
              <path
                d={chartData.linePath}
                fill="none"
                stroke={cfg.color}
                strokeWidth="2.4"
                strokeLinecap="round"
                strokeLinejoin="round"
              />

              {/* Scrubbing Crosshair & Highlight Dot */}
              <line
                x1={activePoint.x}
                x2={activePoint.x}
                y1={PAD_T}
                y2={VIEW_H - PAD_B}
                stroke="#e1e2e9"
                strokeOpacity={scrubIdx !== null ? '0.35' : '0.16'}
                strokeWidth="1"
                strokeDasharray="3 3"
              />
              <circle
                cx={activePoint.x}
                cy={activePoint.y}
                r="7.5"
                fill={cfg.color}
                fillOpacity="0.22"
              />
              <circle
                cx={activePoint.x}
                cy={activePoint.y}
                r="4"
                fill={cfg.color}
                stroke="#111319"
                strokeWidth="1.8"
              />

              {/* X-Axis Start / End Timestamps */}
              <text
                x={PAD_L}
                y={VIEW_H - 7}
                textAnchor="start"
                fill="#75777d"
                fontSize="10"
                fontFamily="var(--font-mono)"
              >
                {formatDateTimePt(chartData.points[0].sample.timestampMs)}
              </text>
              <text
                x={VIEW_W - PAD_R}
                y={VIEW_H - 7}
                textAnchor="end"
                fill="#75777d"
                fontSize="10"
                fontFamily="var(--font-mono)"
              >
                {formatDateTimePt(
                  chartData.points[chartData.points.length - 1].sample.timestampMs
                )}
              </text>
            </svg>
          </div>

          {/* Min / Avg / Max Footer Strip */}
          <div className="grid-3">
            <div className="card-low" style={{ padding: '10px 12px' }}>
              <div className="eyebrow">Mínimo</div>
              <div className="mono" style={{ fontSize: '0.98rem', fontWeight: 700, marginTop: 3 }}>
                {formatPtNum(chartData.min, cfg.decimals)} {cfg.unit}
              </div>
            </div>
            <div className="card-low" style={{ padding: '10px 12px' }}>
              <div className="eyebrow">Média</div>
              <div
                className="mono"
                style={{ fontSize: '0.98rem', fontWeight: 700, marginTop: 3, color: cfg.color }}
              >
                {formatPtNum(chartData.avg, cfg.decimals)} {cfg.unit}
              </div>
            </div>
            <div className="card-low" style={{ padding: '10px 12px' }}>
              <div className="eyebrow">Máximo</div>
              <div className="mono" style={{ fontSize: '0.98rem', fontWeight: 700, marginTop: 3 }}>
                {formatPtNum(chartData.max, cfg.decimals)} {cfg.unit}
              </div>
            </div>
          </div>
        </>
      )}
    </div>
  );
}
