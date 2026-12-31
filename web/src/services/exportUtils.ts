import type { CarSyncBundle, RoutePointItem, RouteSessionItem } from '../types';
import { formatBrl, formatDateTimePt, formatPtNum } from '../types';

function triggerDownload(filename: string, content: string, mime: string): void {
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function stamp(): string {
  return new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14);
}

export function exportFullReportJson(bundle: CarSyncBundle): void {
  const safe = { ...bundle, latestSnapshotDataUrl: undefined };
  triggerDownload(
    `songplus_relatorio_${stamp()}.json`,
    JSON.stringify(safe, null, 2),
    'application/json;charset=utf-8'
  );
}

export function exportTripsCsv(bundle: CarSyncBundle): void {
  const header = 'id,inicio,fim,distancia_km,duracao_min,kwh_eletrico,combustivel_l,custo_ev_brl,custo_comb_brl,economia_brl,km_l,modo,ev_hev';
  const rows = bundle.history.trips.map((t) =>
    [
      t.id,
      new Date(t.startedAtMs).toISOString(),
      new Date(t.endedAtMs).toISOString(),
      t.distanceKm.toFixed(2),
      t.durationMin,
      t.electricKwh.toFixed(2),
      t.fuelLiters.toFixed(2),
      t.electricCostBrl.toFixed(2),
      t.fuelCostBrl.toFixed(2),
      t.savingsVsGasBrl.toFixed(2),
      t.kmPerL != null ? t.kmPerL.toFixed(1) : '',
      t.driveMode || '',
      t.evHevMode || '',
    ].join(',')
  );
  triggerDownload(`songplus_viagens_${stamp()}.csv`, [header, ...rows].join('\n'), 'text/csv;charset=utf-8');
}

export function exportChargesCsv(bundle: CarSyncBundle): void {
  const header = 'id,data_hora,tipo,soc_inicio,soc_fim,kwh_adicionados,custo_brl,soh_estimado';
  const rows = bundle.history.charges.map((c) =>
    [
      c.id,
      new Date(c.timestampMs).toISOString(),
      c.type,
      c.startSocPercent,
      c.endSocPercent,
      c.kwhAdded.toFixed(2),
      c.costBrl.toFixed(2),
      c.sohEstimatePercent != null ? c.sohEstimatePercent.toFixed(1) : '',
    ].join(',')
  );
  triggerDownload(`songplus_recargas_${stamp()}.csv`, [header, ...rows].join('\n'), 'text/csv;charset=utf-8');
}

export function exportAutonomyCsv(bundle: CarSyncBundle): void {
  const header = 'timestamp,soc_pct,ev_km,comb_km,total_km,bateria_12v,potencia_kw,km_l,kwh_100km,temp_ext_c,marcha';
  const rows = bundle.autonomySamples.map((a) =>
    [
      new Date(a.timestampMs).toISOString(),
      a.socExactPercent.toFixed(1),
      a.evRangeKm,
      a.fuelRangeKm,
      a.totalRangeKm,
      a.battery12vVolts.toFixed(2),
      a.powerKw.toFixed(1),
      a.instantKmPerL.toFixed(1),
      a.consumptionKwhPer100.toFixed(1),
      a.outsideTempC,
      a.gear,
    ].join(',')
  );
  triggerDownload(`songplus_autonomia_${stamp()}.csv`, [header, ...rows].join('\n'), 'text/csv;charset=utf-8');
}

export function buildTextSummary(bundle: CarSyncBundle): string {
  const s = bundle.status;
  const tot = bundle.history.totals;
  return [
    `🚗 ${bundle.vehicleName}`,
    `Atualizado: ${formatDateTimePt(bundle.syncedAtMs)} · Marcha ${s.gear}`,
    `Autonomia total: ${s.totalRangeKm} km (EV ${s.evRangeKm} km · ${s.socPercent}% | Comb. ${s.fuelRangeKm} km · ${s.fuelPercent}%)`,
    `Consumo 50 km: ${formatPtNum(s.avg50KmPerL, 1)} km/L · Bateria 12V: ${formatPtNum(s.battery12vVolts, 1)} V`,
    `Viagens: ${tot.tripCount} (${formatPtNum(tot.totalDistanceKm, 1)} km) · Economia acumulada: ${formatBrl(tot.totalSavingsBrl)}`,
  ].join('\n');
}

export function exportRouteGpx(session: RouteSessionItem, points: RoutePointItem[]): void {
  const esc = (v: string) => v.replace(/[<>&'"]/g, (ch) => `&#${ch.charCodeAt(0)};`);
  const trkpts = points
    .map(
      (p) =>
        `      <trkpt lat="${p.latitude.toFixed(6)}" lon="${p.longitude.toFixed(6)}"><ele>${p.altitudeM.toFixed(
          1
        )}</ele><time>${new Date(p.timestampMs).toISOString()}</time></trkpt>`
    )
    .join('\n');
  const gpx = `<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="Song Plus Companion Web" xmlns="http://www.topografix.com/GPX/1/1">
  <trk>
    <name>${esc(session.name)}</name>
    <trkseg>
${trkpts}
    </trkseg>
  </trk>
</gpx>`;
  triggerDownload(`rota_${session.id}.gpx`, gpx, 'application/gpx+xml;charset=utf-8');
}

export function exportRouteJson(session: RouteSessionItem, points: RoutePointItem[]): void {
  triggerDownload(
    `rota_${session.id}.json`,
    JSON.stringify({ session, points }, null, 2),
    'application/json;charset=utf-8'
  );
}
