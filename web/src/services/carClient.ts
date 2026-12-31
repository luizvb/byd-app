import type {
  AutonomySample,
  CameraOverview,
  CarSyncBundle,
  ChargeItem,
  ClipItem,
  ConnectionMode,
  ConsumptionHistoryBundle,
  GeminiKeyStatus,
  PairingConfig,
  RoutePointItem,
  RouteSessionItem,
  TripItem,
  VehicleStatus,
  WebPrefs,
} from '../types';
import { applyDemoCommand, buildDemoRoutePoints, buildInitialDemoBundle } from './demoData';

const PREFS_STORAGE_KEY = 'songplus_web_prefs_v1';

export const DEFAULT_PREFS: WebPrefs = {
  connectionMode: 'DEMO',
  directUrl: '',
  cloudUrl: '',
  apiToken: '',
  vehicleName: 'BYD Song Plus DM-i 2024',
  refreshIntervalSec: 10,
  showBarUnits: false,
};

export function loadPrefs(): WebPrefs {
  try {
    const raw = localStorage.getItem(PREFS_STORAGE_KEY);
    if (!raw) return { ...DEFAULT_PREFS };
    const parsed = JSON.parse(raw) as Partial<WebPrefs>;
    return {
      ...DEFAULT_PREFS,
      ...parsed,
      connectionMode:
        parsed.connectionMode === 'DIRECT_HTTP' ||
        parsed.connectionMode === 'CLOUD_RELAY' ||
        parsed.connectionMode === 'DEMO'
          ? parsed.connectionMode
          : 'DEMO',
      refreshIntervalSec:
        typeof parsed.refreshIntervalSec === 'number' ? parsed.refreshIntervalSec : 10,
    };
  } catch {
    return { ...DEFAULT_PREFS };
  }
}

export function savePrefs(prefs: WebPrefs): void {
  try {
    localStorage.setItem(PREFS_STORAGE_KEY, JSON.stringify(prefs));
  } catch {
    // ignore storage quota errors
  }
}

export function isFirebaseRtdbUrl(url: string): boolean {
  const lower = url.toLowerCase();
  return lower.includes('firebaseio.com') || lower.includes('firebasedatabase.app');
}

export function isMixedContentBlocked(targetUrl: string): boolean {
  if (typeof window === 'undefined') return false;
  const pageIsHttps = window.location.protocol === 'https:';
  const targetIsHttp = targetUrl.trim().toLowerCase().startsWith('http://');
  return pageIsHttps && targetIsHttp;
}

export function buildCloudEndpointUrl(baseUrl: string, path: string, token: string): string {
  const cleanBase = baseUrl.trim().replace(/\/+$/, '');
  const cleanPath = path.trim().replace(/^\/+/, '');
  if (isFirebaseRtdbUrl(cleanBase)) {
    const suffix = token.trim() ? `?auth=${encodeURIComponent(token.trim())}` : '';
    return `${cleanBase}/${cleanPath}.json${suffix}`;
  }
  return `${cleanBase}/${cleanPath}`;
}

export function parsePairingInput(raw: string): PairingConfig | null {
  const trimmed = raw.trim();
  if (!trimmed) return null;
  if (trimmed.toLowerCase().startsWith('songplus://pair')) {
    const query = trimmed.includes('?') ? trimmed.slice(trimmed.indexOf('?') + 1) : '';
    if (!query) return null;
    const params = new URLSearchParams(query);
    const directUrl = (params.get('directUrl') || '').trim();
    const cloudUrl = (params.get('cloudUrl') || '').trim();
    const modeParam = (params.get('mode') || '').toUpperCase();
    const mode: ConnectionMode =
      modeParam === 'CLOUD_RELAY'
        ? 'CLOUD_RELAY'
        : modeParam === 'DIRECT_HTTP'
          ? 'DIRECT_HTTP'
          : cloudUrl
            ? 'CLOUD_RELAY'
            : 'DIRECT_HTTP';
    return {
      mode,
      directUrl,
      cloudUrl,
      token: (params.get('token') || '').trim(),
      vehicleName: (params.get('name') || '').trim(),
    };
  }
  if (/^https?:\/\//i.test(trimmed)) {
    if (isFirebaseRtdbUrl(trimmed)) {
      return { mode: 'CLOUD_RELAY', directUrl: '', cloudUrl: trimmed, token: '', vehicleName: '' };
    }
    return { mode: 'DIRECT_HTTP', directUrl: trimmed, cloudUrl: '', token: '', vehicleName: '' };
  }
  return null;
}

export function parsePairingFromWindowSearch(): PairingConfig | null {
  if (typeof window === 'undefined' || !window.location.search) return null;
  const params = new URLSearchParams(window.location.search);
  const pairParam = params.get('pair');
  if (pairParam) return parsePairingInput(pairParam);
  const directUrl = (params.get('directUrl') || '').trim();
  const cloudUrl = (params.get('cloudUrl') || '').trim();
  const token = (params.get('token') || '').trim();
  const modeParam = (params.get('mode') || '').toUpperCase();
  if (!directUrl && !cloudUrl) return null;
  const mode: ConnectionMode =
    modeParam === 'CLOUD_RELAY'
      ? 'CLOUD_RELAY'
      : modeParam === 'DIRECT_HTTP'
        ? 'DIRECT_HTTP'
        : cloudUrl
          ? 'CLOUD_RELAY'
          : 'DIRECT_HTTP';
  return {
    mode,
    directUrl,
    cloudUrl,
    token,
    vehicleName: (params.get('name') || '').trim(),
  };
}

function authHeaders(token: string, json = false): Record<string, string> {
  const h: Record<string, string> = {};
  if (token.trim()) {
    h['Authorization'] = `Bearer ${token.trim()}`;
    h['X-SongPlus-Token'] = token.trim();
  }
  if (json) h['Content-Type'] = 'application/json';
  return h;
}

function num(v: unknown, fallback = 0): number {
  const n = Number(v);
  return Number.isFinite(n) ? n : fallback;
}

function bool(v: unknown, fallback = false): boolean {
  return typeof v === 'boolean' ? v : fallback;
}

function str(v: unknown, fallback = ''): string {
  return typeof v === 'string' ? v : fallback;
}

export function parseVehicleStatus(raw: Record<string, unknown> = {}): VehicleStatus {
  const tpmsRaw = Array.isArray(raw.tpmsPsi) && raw.tpmsPsi.length === 4 ? raw.tpmsPsi : [36, 36, 35, 36];
  const winRaw = (raw.windowLevels && typeof raw.windowLevels === 'object' ? raw.windowLevels : {}) as Record<
    string,
    unknown
  >;
  const instantL100 = num(raw.instantFuelLPer100Km, 5.0);
  const instantKmL = num(raw.instantKmPerL, instantL100 > 0.1 ? 100 / instantL100 : 0);
  const soc = Math.round(num(raw.socPercent, 0));
  return {
    gear: str(raw.gear, 'P'),
    isCharging: bool(raw.isCharging, false),
    speedKmh: num(raw.speedKmh, 0),
    socPercent: soc,
    socExactPercent: num(raw.socExactPercent, soc),
    evRangeKm: Math.round(num(raw.evRangeKm, 0)),
    fuelRangeKm: Math.round(num(raw.fuelRangeKm, 0)),
    fuelPercent: Math.round(num(raw.fuelPercent, 0)),
    totalRangeKm: Math.round(num(raw.totalRangeKm, 0)),
    battery12vVolts: num(raw.battery12vVolts, 12.6),
    powerKw: num(raw.powerKw, 0),
    consumptionKwhPer100: num(raw.consumptionKwhPer100, 14.0),
    instantFuelLPer100Km: instantL100,
    instantKmPerL: instantKmL,
    avg50KmPerL: num(raw.avg50KmPerL, 0),
    tripDistanceKm: num(raw.tripDistanceKm, 0),
    tripFuelLiters: num(raw.tripFuelLiters, 0),
    tripElectricKwh: num(raw.tripElectricKwh, 0),
    tripActive: bool(raw.tripActive, false),
    chargingPowerKw: num(raw.chargingPowerKw, 0),
    chargeEtaMin: Math.round(num(raw.chargeEtaMin, 0)),
    outsideTempC: Math.round(num(raw.outsideTempC, 25)),
    cabinTempC: Math.round(num(raw.cabinTempC, 22)),
    tpmsPsi: tpmsRaw.map((x) => Math.round(num(x, 36))),
    doorsLocked: bool(raw.doorsLocked, true),
    windowsState: str(raw.windowsState, 'CLOSED'),
    windowLevels: {
      FL: Math.round(num(winRaw.FL, 0)),
      FR: Math.round(num(winRaw.FR, 0)),
      RL: Math.round(num(winRaw.RL, 0)),
      RR: Math.round(num(winRaw.RR, 0)),
    },
    sunroofState: str(raw.sunroofState, 'CLOSED'),
    sunshadeOpen: bool(raw.sunshadeOpen, false),
    trunkOpen: bool(raw.trunkOpen, false),
    acOn: bool(raw.acOn, false),
    acAutoMode: bool(raw.acAutoMode, true),
    acMaxCool: bool(raw.acMaxCool, false),
    acDualZone: bool(raw.acDualZone, false),
    acTargetTempC: Math.round(num(raw.acTargetTempC, 22)),
    acPassengerTempC: Math.round(num(raw.acPassengerTempC, 22)),
    acFanLevel: Math.round(num(raw.acFanLevel, 2)),
    acCycleMode: str(raw.acCycleMode, 'INTERNAL'),
    acFrontDefrost: bool(raw.acFrontDefrost, false),
    acRearDefrost: bool(raw.acRearDefrost, false),
    acAirPurifier: bool(raw.acAirPurifier, false),
    seatVentLevel: Math.round(num(raw.seatVentLevel, 0)),
    seatHeatLevel: Math.round(num(raw.seatHeatLevel, 0)),
    seatPassVentLevel: Math.round(num(raw.seatPassVentLevel, 0)),
    seatPassHeatLevel: Math.round(num(raw.seatPassHeatLevel, 0)),
    driveMode: str(raw.driveMode, 'Eco'),
    highRegen: bool(raw.highRegen, true),
    evHevMode: str(raw.evHevMode, 'HEV'),
    steeringFeel: str(raw.steeringFeel, 'Comfort'),
    brakeFeel: str(raw.brakeFeel, 'Comfort'),
    laneAssistMode: str(raw.laneAssistMode, 'Off'),
    laneAssistFeel: str(raw.laneAssistFeel, 'Normal'),
    socTargetPercent: Math.round(num(raw.socTargetPercent, 0)),
    sentryArmed: bool(raw.sentryArmed, false),
    dashcamRecording: bool(raw.dashcamRecording, false),
    telemetryLive: bool(raw.telemetryLive, false),
    clipsCount: Math.round(num(raw.clipsCount, 0)),
    lastActionStatus: str(raw.lastActionStatus, 'Pronto'),
  };
}

export function parseSyncBundle(obj: Record<string, unknown>): CarSyncBundle {
  const autoObj = obj.autonomyHistory as Record<string, unknown> | undefined;
  const rawSamples = (autoObj?.samples ?? obj.autonomySamples) as Record<string, unknown>[] | undefined;
  const autonomySamples: AutonomySample[] = Array.isArray(rawSamples)
    ? rawSamples
        .map((r) => ({
          timestampMs: num(r.timestampMs, 0),
          socPercent: Math.round(num(r.socPercent, 0)),
          socExactPercent: num(r.socExactPercent, num(r.socPercent, 0)),
          evRangeKm: Math.round(num(r.evRangeKm, 0)),
          fuelRangeKm: Math.round(num(r.fuelRangeKm, 0)),
          fuelPercent: Math.round(num(r.fuelPercent, 0)),
          totalRangeKm: Math.round(num(r.totalRangeKm, 0)),
          battery12vVolts: num(r.battery12vVolts, 12.6),
          powerKw: num(r.powerKw, 0),
          instantKmPerL: num(r.instantKmPerL, 0),
          avg50KmPerL: num(r.avg50KmPerL, 0),
          consumptionKwhPer100: num(r.consumptionKwhPer100, 14),
          outsideTempC: Math.round(num(r.outsideTempC, 25)),
          gear: str(r.gear, 'P'),
          isCharging: bool(r.isCharging, false),
          chargingPowerKw: num(r.chargingPowerKw, 0),
          evHevMode: str(r.evHevMode, 'HEV'),
          driveMode: str(r.driveMode, 'Eco'),
        }))
        .sort((a, b) => a.timestampMs - b.timestampMs)
    : [];

  const histRaw = (obj.history ?? {}) as Record<string, unknown>;
  const totalsRaw = (histRaw.totals ?? {}) as Record<string, unknown>;
  const trips: TripItem[] = Array.isArray(histRaw.trips)
    ? (histRaw.trips as Record<string, unknown>[]).map((t, idx) => ({
        id: str(t.id, `trip-${idx}`),
        startedAtMs: num(t.startedAtMs, num(t.timestampMs, 0)),
        endedAtMs: num(t.endedAtMs, num(t.startedAtMs, 0)),
        distanceKm: num(t.distanceKm, 0),
        durationMin: Math.round(num(t.durationMin, 0)),
        electricKwh: num(t.electricKwh, 0),
        fuelLiters: num(t.fuelLiters, 0),
        electricCostBrl: num(t.electricCostBrl, 0),
        fuelCostBrl: num(t.fuelCostBrl, 0),
        savingsVsGasBrl: num(t.savingsVsGasBrl, 0),
        source: str(t.source, 'AUTO_GEAR'),
        startSocPercent: t.startSocPercent != null ? Math.round(num(t.startSocPercent)) : undefined,
        endSocPercent: t.endSocPercent != null ? Math.round(num(t.endSocPercent)) : undefined,
        kmPerL: t.kmPerL != null ? num(t.kmPerL) : null,
        driveMode: str(t.driveMode, ''),
        evHevMode: str(t.evHevMode, ''),
      }))
    : [];

  const charges: ChargeItem[] = Array.isArray(histRaw.charges)
    ? (histRaw.charges as Record<string, unknown>[]).map((c, idx) => ({
        id: str(c.id, `charge-${idx}`),
        timestampMs: num(c.timestampMs, 0),
        type: str(c.type, 'AC'),
        startSocPercent: Math.round(num(c.startSocPercent, 0)),
        endSocPercent: Math.round(num(c.endSocPercent, 0)),
        kwhAdded: num(c.kwhAdded, 0),
        costBrl: num(c.costBrl, 0),
        sohEstimatePercent: c.sohEstimatePercent != null ? num(c.sohEstimatePercent) : null,
      }))
    : [];

  const history: ConsumptionHistoryBundle = {
    totals: {
      tripCount: Math.round(num(totalsRaw.tripCount, trips.length)),
      chargeCount: Math.round(num(totalsRaw.chargeCount, charges.length)),
      totalDistanceKm: num(totalsRaw.totalDistanceKm, trips.reduce((a, b) => a + b.distanceKm, 0)),
      totalElectricKwh: num(totalsRaw.totalElectricKwh, trips.reduce((a, b) => a + b.electricKwh, 0)),
      totalFuelLiters: num(totalsRaw.totalFuelLiters, trips.reduce((a, b) => a + b.fuelLiters, 0)),
      totalSavingsBrl: num(totalsRaw.totalSavingsBrl, trips.reduce((a, b) => a + b.savingsVsGasBrl, 0)),
      totalChargeCostBrl: num(totalsRaw.totalChargeCostBrl, charges.reduce((a, b) => a + b.costBrl, 0)),
      totalChargeKwh: num(totalsRaw.totalChargeKwh, charges.reduce((a, b) => a + b.kwhAdded, 0)),
      overallKmPerL: num(totalsRaw.overallKmPerL, 0),
      lastSohPercent: totalsRaw.lastSohPercent != null ? num(totalsRaw.lastSohPercent) : null,
    },
    trips,
    charges,
  };

  const routes: RouteSessionItem[] = Array.isArray(obj.routes)
    ? (obj.routes as Record<string, unknown>[]).map((r, idx) => ({
        id: str(r.id, `route-${idx}`),
        name: str(r.name, `Rota #${idx + 1}`),
        startedAtMs: num(r.startedAtMs, 0),
        endedAtMs: r.endedAtMs != null ? num(r.endedAtMs) : null,
        pointCount: Math.round(num(r.pointCount, 0)),
        distanceKm: num(r.distanceKm, 0),
        durationSec: Math.round(num(r.durationSec, 0)),
        elevationGainM: num(r.elevationGainM, 0),
        maxSlopePercent: num(r.maxSlopePercent, 0),
        avgSpeedKmh: num(r.avgSpeedKmh, 0),
        avgKmPerL: r.avgKmPerL != null ? num(r.avgKmPerL) : null,
        avgElecKwhPer100Km: r.avgElecKwhPer100Km != null ? num(r.avgElecKwhPer100Km) : null,
      }))
    : [];

  const clips: ClipItem[] = Array.isArray(obj.clips)
    ? (obj.clips as Record<string, unknown>[]).map((c) => ({
        name: str(c.name, ''),
        sizeBytes: num(c.sizeBytes, num(c.size, 0)),
        lastModifiedMs: num(c.lastModifiedMs, num(c.modifiedMs, 0)),
        isSentry: bool(c.isSentry, str(c.name).toUpperCase().startsWith('SENTRY_')),
        downloadUrl: str(c.downloadUrl, ''),
      }))
    : [];

  const camRaw = (obj.cameras ?? {}) as Record<string, unknown>;
  const cameras: CameraOverview = {
    cameras: Array.isArray(camRaw.cameras)
      ? (camRaw.cameras as Record<string, unknown>[]).map((c) => ({
          id: str(c.id, '0'),
          facingLabel: str(c.facingLabel, 'AVM'),
          bestVideoWidth: Math.round(num(c.bestVideoWidth, 1280)),
          bestVideoHeight: Math.round(num(c.bestVideoHeight, 720)),
        }))
      : [],
    dashcamRecording: bool(camRaw.dashcamRecording, false),
    sentryArmed: bool(camRaw.sentryArmed, false),
    cameraStatus: str(camRaw.cameraStatus, 'Standby'),
    clipsCount: Math.round(num(camRaw.clipsCount, clips.length)),
    storageUsedBytes: num(camRaw.storageUsedBytes, clips.reduce((a, b) => a + b.sizeBytes, 0)),
    hasLiveSnapshot: bool(camRaw.hasLiveSnapshot, false),
    snapshotTimestampMs: num(camRaw.snapshotTimestampMs, 0),
    snapshotCameraId: str(camRaw.snapshotCameraId, ''),
  };

  const snapB64 = str(obj.latestSnapshotBase64, '').trim();
  const latestSnapshotDataUrl = snapB64 ? `data:image/jpeg;base64,${snapB64}` : null;

  return {
    vehicleName: str(obj.vehicleName, 'BYD Song Plus DM-i 2024'),
    syncedAtMs: num(obj.syncedAtMs, Date.now()),
    status: parseVehicleStatus((obj.status ?? {}) as Record<string, unknown>),
    autonomySamples,
    history,
    routes,
    cameras,
    clips,
    latestSnapshotDataUrl,
  };
}

export class CarWebClient {
  private demoBundle: CarSyncBundle = buildInitialDemoBundle();
  private demoGeminiStatus: GeminiKeyStatus = {
    configured: true,
    masked: 'AIza••••DEMO',
    savedInDevice: true,
  };

  private requireDirectUrl(prefs: WebPrefs): string {
    const clean = prefs.directUrl.trim().replace(/\/+$/, '');
    if (!clean) throw new Error('Informe a URL Direta / Túnel HTTPS do carro em Opções.');
    if (isMixedContentBlocked(clean)) {
      throw new Error(
        'Bloqueio HTTPS do navegador: páginas em HTTPS (Vercel) não podem acessar IP HTTP local. Use uma URL HTTPS (Cloudflare Tunnel / Tailscale), troque para Nuvem / Internet ou abra o IP do carro diretamente no Wi-Fi.'
      );
    }
    return clean;
  }

  private requireCloudUrl(prefs: WebPrefs): string {
    const clean = prefs.cloudUrl.trim().replace(/\/+$/, '');
    if (!clean) throw new Error('Informe a URL da Nuvem (Firebase RTDB ou REST) em Opções.');
    return clean;
  }

  async fetchSyncBundle(prefs: WebPrefs, includeSnapshot = true): Promise<CarSyncBundle> {
    if (prefs.connectionMode === 'DEMO') {
      this.demoBundle = {
        ...this.demoBundle,
        syncedAtMs: Date.now(),
        cameras: { ...this.demoBundle.cameras, snapshotTimestampMs: Date.now() },
      };
      return this.demoBundle;
    }

    if (prefs.connectionMode === 'DIRECT_HTTP') {
      const base = this.requireDirectUrl(prefs);
      const res = await fetch(`${base}/api/sync/bundle?includeSnapshot=${includeSnapshot}`, {
        headers: authHeaders(prefs.apiToken),
      });
      if (res.status === 401) throw new Error('Token inválido ou ausente (HTTP 401).');
      if (!res.ok) throw new Error(`HTTP ${res.status} ao buscar telemetria do carro.`);
      const data = (await res.json()) as Record<string, unknown>;
      return parseSyncBundle(data);
    }

    const base = this.requireCloudUrl(prefs);
    const url = buildCloudEndpointUrl(base, 'telemetry', prefs.apiToken);
    const res = await fetch(url, {
      headers: isFirebaseRtdbUrl(base) ? {} : authHeaders(prefs.apiToken),
    });
    if (!res.ok) throw new Error(`HTTP ${res.status} ao ler telemetria da nuvem.`);
    const text = (await res.text()).trim();
    if (!text || text === 'null') {
      throw new Error('Nenhum dado publicado pelo carro ainda neste endpoint.');
    }
    return parseSyncBundle(JSON.parse(text) as Record<string, unknown>);
  }

  async sendVehicleCommand(
    prefs: WebPrefs,
    cmd: string
  ): Promise<{ message: string; updatedBundle?: CarSyncBundle }> {
    const cleanCmd = cmd.trim();
    if (prefs.connectionMode === 'DEMO') {
      const res = applyDemoCommand(this.demoBundle, cleanCmd);
      this.demoBundle = res.bundle;
      return { message: res.message, updatedBundle: res.bundle };
    }

    if (prefs.connectionMode === 'DIRECT_HTTP') {
      const base = this.requireDirectUrl(prefs);
      const res = await fetch(`${base}/api/action?cmd=${encodeURIComponent(cleanCmd)}`, {
        method: 'POST',
        headers: authHeaders(prefs.apiToken, true),
        body: '{}',
      });
      const json = (await res.json().catch(() => null)) as Record<string, unknown> | null;
      if (!res.ok || json?.ok === false) {
        throw new Error(
          str(json?.message) || str(json?.error) || `HTTP ${res.status} ao executar ${cleanCmd}`
        );
      }
      return { message: str(json?.message) || `Comando enviado: ${cleanCmd}` };
    }

    const base = this.requireCloudUrl(prefs);
    const cmdId =
      typeof crypto !== 'undefined' && 'randomUUID' in crypto
        ? crypto.randomUUID()
        : `cmd-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
    const payload = JSON.stringify({ id: cmdId, cmd: cleanCmd, createdAtMs: Date.now() });
    const cmdUrl = buildCloudEndpointUrl(base, 'command', prefs.apiToken);
    const res = await fetch(cmdUrl, {
      method: isFirebaseRtdbUrl(base) ? 'PUT' : 'POST',
      headers: isFirebaseRtdbUrl(base)
        ? { 'Content-Type': 'application/json' }
        : authHeaders(prefs.apiToken, true),
      body: payload,
    });
    if (!res.ok) throw new Error(`HTTP ${res.status} ao enfileirar comando na nuvem.`);

    // Poll briefly for car ack
    const ackUrl = buildCloudEndpointUrl(base, 'command_ack', prefs.apiToken);
    for (let i = 0; i < 4; i++) {
      await new Promise((r) => setTimeout(r, 800));
      try {
        const ackRes = await fetch(ackUrl, {
          headers: isFirebaseRtdbUrl(base) ? {} : authHeaders(prefs.apiToken),
        });
        if (ackRes.ok) {
          const text = (await ackRes.text()).trim();
          if (text && text !== 'null') {
            const ack = JSON.parse(text) as Record<string, unknown>;
            if (ack.id === cmdId) {
              const msg = str(ack.message, `Executado pelo carro: ${cleanCmd}`);
              if (ack.ok === false) throw new Error(msg);
              return { message: msg };
            }
          }
        }
      } catch (e) {
        if (e instanceof Error && e.message.includes('Erro')) throw e;
      }
    }
    return {
      message: `Comando enviado à fila da nuvem (${cleanCmd}) — aguardando sincronização do carro.`,
    };
  }

  async controlCamera(
    prefs: WebPrefs,
    mode: string,
    enabled: boolean
  ): Promise<{ message: string; updatedBundle?: CarSyncBundle }> {
    const norm = mode.trim().toLowerCase();
    if (norm === 'sentry' && enabled) {
      throw new Error('Modo Sentinela 24/7 não é suportado no Song Plus 2024. Use gravação contínua (D → P).');
    }
    if (prefs.connectionMode === 'DEMO') {
      return this.sendVehicleCommand(prefs, `CAMERA_${norm.toUpperCase()}_${enabled ? 'ON' : 'OFF'}`);
    }
    if (prefs.connectionMode === 'DIRECT_HTTP') {
      const base = this.requireDirectUrl(prefs);
      const res = await fetch(
        `${base}/api/cameras/control?mode=${encodeURIComponent(norm)}&enabled=${enabled}`,
        {
          method: 'POST',
          headers: authHeaders(prefs.apiToken, true),
          body: '{}',
        }
      );
      const json = (await res.json().catch(() => null)) as Record<string, unknown> | null;
      if (!res.ok || json?.ok === false) {
        throw new Error(str(json?.error) || str(json?.message) || `HTTP ${res.status} ao controlar câmera`);
      }
      return { message: str(json?.message, 'Câmera atualizada') };
    }
    return this.sendVehicleCommand(prefs, `CAMERA_${norm.toUpperCase()}_${enabled ? 'ON' : 'OFF'}`);
  }

  async saveCameraEvent(prefs: WebPrefs): Promise<{ message: string; updatedBundle?: CarSyncBundle }> {
    if (prefs.connectionMode === 'DEMO') {
      return this.sendVehicleCommand(prefs, 'CAMERA_SAVE_EVENT');
    }
    if (prefs.connectionMode === 'DIRECT_HTTP') {
      const base = this.requireDirectUrl(prefs);
      const res = await fetch(`${base}/api/cameras/save-event`, {
        method: 'POST',
        headers: authHeaders(prefs.apiToken, true),
        body: '{}',
      });
      const json = (await res.json().catch(() => null)) as Record<string, unknown> | null;
      if (!res.ok) throw new Error(str(json?.error) || `HTTP ${res.status} ao proteger evento`);
      return { message: str(json?.message, 'Evento protegido salvo') };
    }
    return this.sendVehicleCommand(prefs, 'CAMERA_SAVE_EVENT');
  }

  async protectClip(
    prefs: WebPrefs,
    name: string
  ): Promise<{ message: string; updatedBundle?: CarSyncBundle }> {
    if (prefs.connectionMode === 'DEMO') {
      this.demoBundle = {
        ...this.demoBundle,
        clips: this.demoBundle.clips.map((c) => (c.name === name ? { ...c, isSentry: true } : c)),
      };
      return { message: `Clipe protegido (Demo): ${name}`, updatedBundle: this.demoBundle };
    }
    if (prefs.connectionMode !== 'DIRECT_HTTP') {
      throw new Error('Proteção remota de clipe requer modo Direto / Túnel HTTPS.');
    }
    const base = this.requireDirectUrl(prefs);
    const res = await fetch(`${base}/api/clips/protect?name=${encodeURIComponent(name)}`, {
      method: 'POST',
      headers: authHeaders(prefs.apiToken, true),
      body: '{}',
    });
    const json = (await res.json().catch(() => null)) as Record<string, unknown> | null;
    if (!res.ok) throw new Error(str(json?.error) || `HTTP ${res.status} ao proteger clipe`);
    return { message: str(json?.message, 'Clipe protegido') };
  }

  async deleteClip(
    prefs: WebPrefs,
    name: string
  ): Promise<{ message: string; updatedBundle?: CarSyncBundle }> {
    if (prefs.connectionMode === 'DEMO') {
      const clips = this.demoBundle.clips.filter((c) => c.name !== name);
      this.demoBundle = {
        ...this.demoBundle,
        clips,
        cameras: {
          ...this.demoBundle.cameras,
          clipsCount: clips.length,
          storageUsedBytes: clips.reduce((a, b) => a + b.sizeBytes, 0),
        },
        status: { ...this.demoBundle.status, clipsCount: clips.length },
      };
      return { message: `Clipe excluído (Demo): ${name}`, updatedBundle: this.demoBundle };
    }
    if (prefs.connectionMode !== 'DIRECT_HTTP') {
      throw new Error('Exclusão remota de clipe requer modo Direto / Túnel HTTPS.');
    }
    const base = this.requireDirectUrl(prefs);
    const res = await fetch(`${base}/api/clips/delete?name=${encodeURIComponent(name)}`, {
      method: 'POST',
      headers: authHeaders(prefs.apiToken, true),
      body: '{}',
    });
    const json = (await res.json().catch(() => null)) as Record<string, unknown> | null;
    if (!res.ok) throw new Error(str(json?.error) || `HTTP ${res.status} ao excluir clipe`);
    return { message: str(json?.message, 'Clipe excluído') };
  }

  async fetchCameraSnapshotBlobUrl(prefs: WebPrefs): Promise<string | null> {
    if (prefs.connectionMode !== 'DIRECT_HTTP') return null;
    const base = this.requireDirectUrl(prefs);
    const res = await fetch(`${base}/api/cameras/snapshot?t=${Date.now()}`, {
      headers: authHeaders(prefs.apiToken),
    });
    if (!res.ok) throw new Error(`Snapshot indisponível (HTTP ${res.status})`);
    const blob = await res.blob();
    return URL.createObjectURL(blob);
  }

  buildMjpegUrl(prefs: WebPrefs): string | null {
    if (prefs.connectionMode !== 'DIRECT_HTTP' || !prefs.directUrl.trim()) return null;
    if (isMixedContentBlocked(prefs.directUrl)) return null;
    const base = prefs.directUrl.trim().replace(/\/+$/, '');
    const tok = prefs.apiToken.trim() ? `?token=${encodeURIComponent(prefs.apiToken.trim())}` : '';
    return `${base}/api/cameras/mjpeg${tok}`;
  }

  buildClipStreamUrl(prefs: WebPrefs, name: string): string | null {
    if (prefs.connectionMode !== 'DIRECT_HTTP' || !prefs.directUrl.trim()) return null;
    if (isMixedContentBlocked(prefs.directUrl)) return null;
    const base = prefs.directUrl.trim().replace(/\/+$/, '');
    const tok = prefs.apiToken.trim() ? `&token=${encodeURIComponent(prefs.apiToken.trim())}` : '';
    return `${base}/api/clips/download?name=${encodeURIComponent(name)}&inline=1${tok}`;
  }

  async fetchRouteDetail(
    prefs: WebPrefs,
    routeId: string
  ): Promise<{ session: RouteSessionItem; points: RoutePointItem[] }> {
    if (prefs.connectionMode === 'DEMO') {
      const session =
        this.demoBundle.routes.find((r) => r.id === routeId) || this.demoBundle.routes[0];
      return { session, points: buildDemoRoutePoints(session.id) };
    }
    if (prefs.connectionMode !== 'DIRECT_HTTP') {
      throw new Error('Detalhes ponto a ponto da rota estão disponíveis em conexão Direto / Túnel HTTPS.');
    }
    const base = this.requireDirectUrl(prefs);
    const res = await fetch(`${base}/api/routes/detail?id=${encodeURIComponent(routeId)}`, {
      headers: authHeaders(prefs.apiToken),
    });
    if (!res.ok) throw new Error(`HTTP ${res.status} ao carregar detalhes da rota.`);
    const json = (await res.json()) as Record<string, unknown>;
    const sessRaw = (json.session ?? json) as Record<string, unknown>;
    const ptsRaw = (Array.isArray(json.points) ? json.points : []) as Record<string, unknown>[];
    const session: RouteSessionItem = {
      id: str(sessRaw.id, routeId),
      name: str(sessRaw.name, 'Rota GPS'),
      startedAtMs: num(sessRaw.startedAtMs, 0),
      endedAtMs: sessRaw.endedAtMs != null ? num(sessRaw.endedAtMs) : null,
      pointCount: Math.round(num(sessRaw.pointCount, ptsRaw.length)),
      distanceKm: num(sessRaw.distanceKm, 0),
      durationSec: Math.round(num(sessRaw.durationSec, 0)),
      elevationGainM: num(sessRaw.elevationGainM, 0),
      maxSlopePercent: num(sessRaw.maxSlopePercent, 0),
      avgSpeedKmh: num(sessRaw.avgSpeedKmh, 0),
      avgKmPerL: sessRaw.avgKmPerL != null ? num(sessRaw.avgKmPerL) : null,
      avgElecKwhPer100Km: sessRaw.avgElecKwhPer100Km != null ? num(sessRaw.avgElecKwhPer100Km) : null,
    };
    const points: RoutePointItem[] = ptsRaw.map((p) => ({
      timestampMs: num(p.timestampMs, 0),
      latitude: num(p.latitude, 0),
      longitude: num(p.longitude, 0),
      altitudeM: num(p.altitudeM, 0),
      speedKmh: num(p.speedKmh, 0),
      slopePercent: num(p.slopePercent, 0),
      powerKw: num(p.powerKw, 0),
      socExactPercent: num(p.socExactPercent, 0),
      kmPerL: p.kmPerL != null ? num(p.kmPerL) : null,
      elecKwhPer100Km: p.elecKwhPer100Km != null ? num(p.elecKwhPer100Km) : null,
    }));
    return { session, points };
  }

  async testConnection(prefs: WebPrefs): Promise<string> {
    const t0 = performance.now();
    if (prefs.connectionMode === 'DEMO') {
      return `Modo Demo pronto · Bateria ${this.demoBundle.status.socPercent}%`;
    }
    if (prefs.connectionMode === 'DIRECT_HTTP') {
      const base = this.requireDirectUrl(prefs);
      const res = await fetch(`${base}/api/status`, { headers: authHeaders(prefs.apiToken) });
      const latency = Math.round(performance.now() - t0);
      if (res.status === 401) throw new Error('Token inválido ou ausente (HTTP 401).');
      if (!res.ok) throw new Error(`HTTP ${res.status} ao conectar em ${base}`);
      const obj = (await res.json()) as Record<string, unknown>;
      return `Online (${latency} ms) · SoC ${Math.round(num(obj.socPercent))}% · EV ${Math.round(num(obj.evRangeKm))} km`;
    }
    const base = this.requireCloudUrl(prefs);
    const url = buildCloudEndpointUrl(base, 'telemetry', prefs.apiToken);
    const res = await fetch(url, {
      headers: isFirebaseRtdbUrl(base) ? {} : authHeaders(prefs.apiToken),
    });
    const latency = Math.round(performance.now() - t0);
    if (!res.ok) throw new Error(`HTTP ${res.status} ao consultar nuvem.`);
    return `Nuvem acessível (${latency} ms)`;
  }

  async fetchGeminiKeyStatus(prefs: WebPrefs): Promise<GeminiKeyStatus> {
    if (prefs.connectionMode === 'DEMO') return this.demoGeminiStatus;
    if (prefs.connectionMode !== 'DIRECT_HTTP') {
      throw new Error('Atualização da chave Gemini requer conexão Direta / Túnel HTTPS com o carro.');
    }
    const base = this.requireDirectUrl(prefs);
    const res = await fetch(`${base}/api/config/gemini-key`, {
      headers: authHeaders(prefs.apiToken),
    });
    if (res.status === 401) throw new Error('Token inválido ou ausente (HTTP 401).');
    if (!res.ok) throw new Error(`HTTP ${res.status} ao consultar chave Gemini.`);
    const json = (await res.json()) as Record<string, unknown>;
    return {
      configured: bool(json.configured, false),
      masked: str(json.masked, 'Não configurada'),
      savedInDevice: bool(json.savedInDevice, bool(json.configured, false)),
    };
  }

  async updateGeminiApiKey(prefs: WebPrefs, apiKey: string): Promise<string> {
    const clean = apiKey.trim();
    if (clean.length < 10) throw new Error('Chave Gemini inválida (muito curta).');
    if (prefs.connectionMode === 'DEMO') {
      const masked = `${clean.slice(0, 4)}••••${clean.slice(-4)}`;
      this.demoGeminiStatus = { configured: true, masked, savedInDevice: true };
      return `Chave Gemini atualizada (Demo): ${masked}`;
    }
    if (prefs.connectionMode !== 'DIRECT_HTTP') {
      throw new Error('Envio da chave Gemini requer conexão Direta / Túnel HTTPS com o carro.');
    }
    const base = this.requireDirectUrl(prefs);
    const res = await fetch(`${base}/api/config/gemini-key`, {
      method: 'POST',
      headers: authHeaders(prefs.apiToken, true),
      body: JSON.stringify({ apiKey: clean }),
    });
    const json = (await res.json().catch(() => null)) as Record<string, unknown> | null;
    if (!res.ok || json?.ok === false) {
      throw new Error(str(json?.error) || `HTTP ${res.status} ao enviar chave Gemini.`);
    }
    return str(json?.message, 'Chave Gemini atualizada no carro com sucesso.');
  }

  async clearGeminiApiKey(prefs: WebPrefs): Promise<string> {
    if (prefs.connectionMode === 'DEMO') {
      this.demoGeminiStatus = { configured: false, masked: 'Não configurada', savedInDevice: false };
      return 'Chave Gemini removida (Demo).';
    }
    if (prefs.connectionMode !== 'DIRECT_HTTP') {
      throw new Error('Limpeza da chave Gemini requer conexão Direta / Túnel HTTPS com o carro.');
    }
    const base = this.requireDirectUrl(prefs);
    const res = await fetch(`${base}/api/config/gemini-key`, {
      method: 'POST',
      headers: authHeaders(prefs.apiToken, true),
      body: JSON.stringify({ clear: true }),
    });
    const json = (await res.json().catch(() => null)) as Record<string, unknown> | null;
    if (!res.ok || json?.ok === false) {
      throw new Error(str(json?.error) || `HTTP ${res.status} ao remover chave Gemini.`);
    }
    return str(json?.message, 'Chave Gemini removida do carro.');
  }
}

export const carClient = new CarWebClient();
