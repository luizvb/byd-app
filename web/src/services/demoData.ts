import type {
  AutonomySample,
  CarSyncBundle,
  ChargeItem,
  ClipItem,
  RoutePointItem,
  RouteSessionItem,
  TripItem,
  VehicleStatus,
} from '../types';

export function buildInitialDemoBundle(nowMs = Date.now()): CarSyncBundle {
  const hourMs = 3_600_000;
  const samples: AutonomySample[] = [];
  for (let hoursAgo = 23; hoursAgo >= 0; hoursAgo--) {
    const ts = nowMs - hoursAgo * hourMs;
    const wave = Math.sin((23 - hoursAgo) * 0.45);
    const rawSoc =
      hoursAgo >= 16
        ? 84 - (23 - hoursAgo) * 4
        : hoursAgo >= 10
          ? 42 + (16 - hoursAgo) * 9
          : 92 - (10 - hoursAgo) * 2 + Math.round(wave * 2);
    const soc = Math.max(22, Math.min(98, rawSoc));
    const evKm = Math.round(soc * 0.68);
    const fuelPct = Math.max(80, Math.min(96, 92 - Math.floor((23 - hoursAgo) / 5)));
    const fuelKm = Math.round(fuelPct * 9.3);
    const charging = hoursAgo >= 10 && hoursAgo <= 15;
    samples.push({
      timestampMs: ts,
      socPercent: soc,
      socExactPercent: Number((soc + 0.4).toFixed(1)),
      evRangeKm: evKm,
      fuelRangeKm: fuelKm,
      fuelPercent: fuelPct,
      totalRangeKm: evKm + fuelKm,
      battery12vVolts: charging ? 14.1 : hoursAgo % 3 === 0 ? 13.6 : 13.7,
      powerKw: charging ? -3.3 : Number((wave * 8.0).toFixed(1)),
      instantKmPerL: Number((20.0 + wave * 2.5).toFixed(1)),
      avg50KmPerL: Number((21.2 + wave * 1.1).toFixed(1)),
      consumptionKwhPer100: Number((13.8 - wave * 0.9).toFixed(1)),
      outsideTempC: 25 + Math.round(Math.sin(hoursAgo * 0.3) * 4),
      gear: [18, 17, 6, 3].includes(hoursAgo) ? 'D' : 'P',
      isCharging: charging,
      chargingPowerKw: charging ? 3.3 : 0,
      evHevMode: soc >= 45 ? 'EV' : 'HEV',
      driveMode: 'Eco',
    });
  }

  const trips: TripItem[] = [
    {
      id: 't1',
      startedAtMs: nowMs - 2 * hourMs,
      endedAtMs: nowMs - 2 * hourMs + 28 * 60_000,
      distanceKm: 18.4,
      durationMin: 28,
      electricKwh: 2.5,
      fuelLiters: 0,
      electricCostBrl: 2.13,
      fuelCostBrl: 0,
      savingsVsGasBrl: 7.63,
      source: 'AUTO_GEAR',
      startSocPercent: 81,
      endSocPercent: 76,
      kmPerL: null,
      driveMode: 'Eco',
      evHevMode: 'EV',
    },
    {
      id: 't2',
      startedAtMs: nowMs - 6 * hourMs,
      endedAtMs: nowMs - 6 * hourMs + 42 * 60_000,
      distanceKm: 36.2,
      durationMin: 42,
      electricKwh: 3.1,
      fuelLiters: 0.95,
      electricCostBrl: 2.64,
      fuelCostBrl: 5.8,
      savingsVsGasBrl: 10.76,
      source: 'AUTO_GEAR',
      startSocPercent: 91,
      endSocPercent: 81,
      kmPerL: 38.1,
      driveMode: 'Eco',
      evHevMode: 'HEV',
    },
    {
      id: 't3',
      startedAtMs: nowMs - 20 * hourMs,
      endedAtMs: nowMs - 20 * hourMs + 35 * 60_000,
      distanceKm: 24.8,
      durationMin: 35,
      electricKwh: 3.4,
      fuelLiters: 0.25,
      electricCostBrl: 2.89,
      fuelCostBrl: 1.53,
      savingsVsGasBrl: 8.74,
      source: 'AUTO_GEAR',
      startSocPercent: 66,
      endSocPercent: 48,
      kmPerL: 99.2,
      driveMode: 'Normal',
      evHevMode: 'EV',
    },
    {
      id: 't4',
      startedAtMs: nowMs - 44 * hourMs,
      endedAtMs: nowMs - 44 * hourMs + 61 * 60_000,
      distanceKm: 54.0,
      durationMin: 61,
      electricKwh: 4.2,
      fuelLiters: 2.1,
      electricCostBrl: 3.57,
      fuelCostBrl: 12.81,
      savingsVsGasBrl: 12.26,
      source: 'AUTO_GEAR',
      startSocPercent: 78,
      endSocPercent: 52,
      kmPerL: 25.7,
      driveMode: 'Eco',
      evHevMode: 'HEV',
    },
    {
      id: 't5',
      startedAtMs: nowMs - 70 * hourMs,
      endedAtMs: nowMs - 70 * hourMs + 19 * 60_000,
      distanceKm: 12.1,
      durationMin: 19,
      electricKwh: 1.7,
      fuelLiters: 0,
      electricCostBrl: 1.45,
      fuelCostBrl: 0,
      savingsVsGasBrl: 4.97,
      source: 'MANUAL',
      startSocPercent: 89,
      endSocPercent: 80,
      kmPerL: null,
      driveMode: 'Eco',
      evHevMode: 'EV',
    },
  ];

  const charges: ChargeItem[] = [
    {
      id: 'c1',
      timestampMs: nowMs - 11 * hourMs,
      type: 'AC',
      startSocPercent: 42,
      endSocPercent: 92,
      kwhAdded: 9.4,
      costBrl: 7.99,
      sohEstimatePercent: 97.4,
    },
    {
      id: 'c2',
      timestampMs: nowMs - 38 * hourMs,
      type: 'AC',
      startSocPercent: 18,
      endSocPercent: 100,
      kwhAdded: 14.6,
      costBrl: 12.41,
      sohEstimatePercent: 97.6,
    },
    {
      id: 'c3',
      timestampMs: nowMs - 90 * hourMs,
      type: 'AC',
      startSocPercent: 24,
      endSocPercent: 80,
      kwhAdded: 10.1,
      costBrl: 9.2,
      sohEstimatePercent: null,
    },
  ];

  const routes: RouteSessionItem[] = [
    {
      id: 'demo-route-1',
      name: 'Casa → Paulista (Demo)',
      startedAtMs: nowMs - 6 * hourMs,
      endedAtMs: nowMs - 6 * hourMs + 42 * 60_000,
      pointCount: 28,
      distanceKm: 36.2,
      durationSec: 2520,
      elevationGainM: 184,
      maxSlopePercent: 7.8,
      avgSpeedKmh: 51.7,
      avgKmPerL: 24.1,
      avgElecKwhPer100Km: 13.4,
    },
    {
      id: 'demo-route-2',
      name: 'Retorno Urbano (Demo)',
      startedAtMs: nowMs - 2 * hourMs,
      endedAtMs: nowMs - 2 * hourMs + 28 * 60_000,
      pointCount: 24,
      distanceKm: 18.4,
      durationSec: 1680,
      elevationGainM: 96,
      maxSlopePercent: 5.2,
      avgSpeedKmh: 39.4,
      avgKmPerL: null,
      avgElecKwhPer100Km: 13.6,
    },
  ];

  const clips: ClipItem[] = [
    {
      name: 'SENTRY_20261231_184210_avm_saved.mp4',
      sizeBytes: 148_200_000,
      lastModifiedMs: nowMs - 45 * 60_000,
      isSentry: true,
    },
    {
      name: 'LOOP_20261231_171105_avm_trip.mp4',
      sizeBytes: 642_500_000,
      lastModifiedMs: nowMs - 2 * hourMs,
      isSentry: false,
    },
    {
      name: 'SENTRY_20261231_141105_manual.mp4',
      sizeBytes: 96_500_000,
      lastModifiedMs: nowMs - 4 * hourMs,
      isSentry: true,
    },
  ];

  const status: VehicleStatus = {
    gear: 'P',
    isCharging: false,
    speedKmh: 0,
    socPercent: 76,
    socExactPercent: 76.4,
    evRangeKm: 52,
    fuelRangeKm: 815,
    fuelPercent: 88,
    totalRangeKm: 867,
    battery12vVolts: 13.8,
    powerKw: 0,
    consumptionKwhPer100: 13.9,
    instantFuelLPer100Km: 4.6,
    instantKmPerL: 21.7,
    avg50KmPerL: 21.4,
    tripDistanceKm: 18.4,
    tripFuelLiters: 0,
    tripElectricKwh: 2.5,
    tripActive: false,
    chargingPowerKw: 0,
    chargeEtaMin: 0,
    outsideTempC: 27,
    cabinTempC: 22,
    tpmsPsi: [36, 36, 35, 36],
    doorsLocked: true,
    windowsState: 'CLOSED',
    windowLevels: { FL: 0, FR: 0, RL: 0, RR: 0 },
    sunroofState: 'CLOSED',
    sunshadeOpen: false,
    trunkOpen: false,
    acOn: false,
    acAutoMode: true,
    acMaxCool: false,
    acDualZone: false,
    acTargetTempC: 22,
    acPassengerTempC: 22,
    acFanLevel: 2,
    acCycleMode: 'INTERNAL',
    acFrontDefrost: false,
    acRearDefrost: false,
    acAirPurifier: false,
    seatVentLevel: 0,
    seatHeatLevel: 0,
    seatPassVentLevel: 0,
    seatPassHeatLevel: 0,
    driveMode: 'Eco',
    highRegen: true,
    evHevMode: 'EV',
    steeringFeel: 'Comfort',
    brakeFeel: 'Comfort',
    laneAssistMode: 'Manutencao',
    laneAssistFeel: 'Normal',
    socTargetPercent: 0,
    sentryArmed: false,
    dashcamRecording: true,
    telemetryLive: true,
    clipsCount: clips.length,
    lastActionStatus: 'Modo Demo ativo · Explore os controles e conecte ao carro em Opções',
  };

  return {
    vehicleName: 'BYD Song Plus DM-i 2024',
    syncedAtMs: nowMs,
    status,
    autonomySamples: samples,
    history: {
      totals: {
        tripCount: trips.length,
        chargeCount: charges.length,
        totalDistanceKm: trips.reduce((a, b) => a + b.distanceKm, 0),
        totalElectricKwh: trips.reduce((a, b) => a + b.electricKwh, 0),
        totalFuelLiters: trips.reduce((a, b) => a + b.fuelLiters, 0),
        totalSavingsBrl: trips.reduce((a, b) => a + b.savingsVsGasBrl, 0),
        totalChargeCostBrl: charges.reduce((a, b) => a + b.costBrl, 0),
        totalChargeKwh: charges.reduce((a, b) => a + b.kwhAdded, 0),
        overallKmPerL: 22.4,
        lastSohPercent: 97.4,
      },
      trips,
      charges,
    },
    routes,
    cameras: {
      cameras: [
        { id: 'avm:grid', facingLabel: 'AVM 360° · Grade 2×2', bestVideoWidth: 1280, bestVideoHeight: 960 },
        { id: 'avm:front', facingLabel: 'Frontal AVM', bestVideoWidth: 1280, bestVideoHeight: 720 },
      ],
      dashcamRecording: true,
      sentryArmed: false,
      cameraStatus: 'Demo ao vivo · AVM 360° (viagem contínua)',
      clipsCount: clips.length,
      storageUsedBytes: clips.reduce((a, b) => a + b.sizeBytes, 0),
      hasLiveSnapshot: true,
      snapshotTimestampMs: nowMs,
      snapshotCameraId: 'avm:grid',
    },
    clips,
    latestSnapshotDataUrl: null,
  };
}

export function buildDemoRoutePoints(routeId: string, nowMs = Date.now()): RoutePointItem[] {
  const baseLat = routeId === 'demo-route-2' ? -23.562 : -23.588;
  const baseLon = routeId === 'demo-route-2' ? -46.656 : -46.685;
  const count = routeId === 'demo-route-2' ? 24 : 28;
  return Array.from({ length: count }, (_, i) => {
    const progress = i / Math.max(1, count - 1);
    const lat = baseLat + progress * 0.026 + Math.sin(progress * 5.0) * 0.002;
    const lon = baseLon + progress * 0.03 + Math.sin(progress * 3.2) * 0.0025;
    const alt = 740 + Math.sin(progress * 4.5) * 42 + progress * 35;
    const slope = Number((Math.sin(progress * 6.0) * 6.8).toFixed(1));
    const kw = Number((12.0 + slope * 4.2).toFixed(1));
    const speed = Math.max(12, Math.round(38 + Math.sin(progress * 3.5) * 28));
    const soc = Math.max(10, Math.min(100, Number((90 - progress * 11).toFixed(1))));
    return {
      timestampMs: nowMs - (count - i) * 60_000,
      latitude: lat,
      longitude: lon,
      altitudeM: Number(alt.toFixed(1)),
      speedKmh: speed,
      slopePercent: slope,
      powerKw: kw,
      socExactPercent: soc,
      kmPerL: routeId === 'demo-route-2' ? null : Number(Math.max(8, Math.min(40, 22 - slope * 1.1)).toFixed(1)),
      elecKwhPer100Km: Number(Math.max(-12, Math.min(34, 14 + slope * 1.3)).toFixed(1)),
    };
  });
}

export function applyDemoCommand(
  bundle: CarSyncBundle,
  rawCmd: string
): { bundle: CarSyncBundle; message: string } {
  const cmd = rawCmd.trim().toUpperCase();
  const s: VehicleStatus = { ...bundle.status, windowLevels: { ...bundle.status.windowLevels } };
  let clips = [...bundle.clips];
  let cameras = { ...bundle.cameras };
  let message = `Comando executado (Demo): ${cmd}`;

  const matchTempDrv = cmd.match(/^AC_TEMP_DRIVER_(\d+)$/);
  const matchTempPass = cmd.match(/^AC_TEMP_PASSENGER_(\d+)$/);
  const matchFan = cmd.match(/^AC_FAN_(\d+)$/);
  const matchSeat = cmd.match(/^SEAT_(VENT|HEAT)_(DRIVER|PASSENGER)_(\d+)$/);

  if (matchTempDrv) {
    const t = Math.max(17, Math.min(33, Number(matchTempDrv[1])));
    s.acOn = true;
    s.acMaxCool = false;
    s.acTargetTempC = t;
    if (!s.acDualZone) s.acPassengerTempC = t;
    message = `Temperatura motorista ajustada para ${t === 17 ? 'LO' : t === 33 ? 'HI' : `${t}°C`}`;
  } else if (matchTempPass) {
    const t = Math.max(17, Math.min(33, Number(matchTempPass[1])));
    s.acOn = true;
    s.acMaxCool = false;
    s.acDualZone = true;
    s.acPassengerTempC = t;
    message = `Temperatura passageiro ajustada para ${t === 17 ? 'LO' : t === 33 ? 'HI' : `${t}°C`}`;
  } else if (matchFan) {
    const f = Math.max(0, Math.min(7, Number(matchFan[1])));
    s.acFanLevel = f;
    s.acOn = f > 0;
    s.acAutoMode = false;
    s.acMaxCool = false;
    message = f === 0 ? 'Ventilador desligado' : `Ventilador ajustado para nível ${f}`;
  } else if (matchSeat) {
    const [, kind, pos, lvlStr] = matchSeat;
    const lvl = Math.max(0, Math.min(2, Number(lvlStr)));
    if (pos === 'DRIVER') {
      if (kind === 'VENT') {
        s.seatVentLevel = lvl;
        if (lvl > 0) s.seatHeatLevel = 0;
      } else {
        s.seatHeatLevel = lvl;
        if (lvl > 0) s.seatVentLevel = 0;
      }
    } else {
      if (kind === 'VENT') {
        s.seatPassVentLevel = lvl;
        if (lvl > 0) s.seatPassHeatLevel = 0;
      } else {
        s.seatPassHeatLevel = lvl;
        if (lvl > 0) s.seatPassVentLevel = 0;
      }
    }
    message = `Banco ${pos === 'DRIVER' ? 'motorista' : 'passageiro'} (${kind === 'VENT' ? 'ventilação' : 'aquecimento'}) nível ${lvl}`;
  } else {
    switch (cmd) {
      case 'AC_ON':
        s.acOn = true;
        s.acMaxCool = false;
        message = 'Ar-condicionado ligado';
        break;
      case 'AC_OFF':
        s.acOn = false;
        s.acMaxCool = false;
        s.acAutoMode = false;
        message = 'Ar-condicionado desligado';
        break;
      case 'AC_MAX_COOL':
        s.acOn = true;
        s.acMaxCool = true;
        s.acAutoMode = false;
        s.acTargetTempC = 17;
        s.acPassengerTempC = 17;
        s.acFanLevel = 7;
        s.acCycleMode = 'INTERNAL';
        s.seatVentLevel = 2;
        s.seatHeatLevel = 0;
        s.seatPassVentLevel = 2;
        s.seatPassHeatLevel = 0;
        message = 'Max Cool + ventilação máxima nos bancos dianteiros ativados';
        break;
      case 'AC_AUTO_ON':
        s.acOn = true;
        s.acAutoMode = true;
        s.acMaxCool = false;
        message = 'Modo AUTO do ar-condicionado ativado';
        break;
      case 'AC_SYNC_ON':
        s.acDualZone = false;
        s.acPassengerTempC = s.acTargetTempC;
        message = 'Zonas sincronizadas (SYNC)';
        break;
      case 'AC_CYCLE_INTERNAL':
        s.acCycleMode = 'INTERNAL';
        message = 'Recirculação interna ativada';
        break;
      case 'AC_CYCLE_EXTERNAL':
        s.acCycleMode = 'EXTERNAL';
        message = 'Entrada de ar externo ativada';
        break;
      case 'AC_DEFROST_ON':
        s.acFrontDefrost = true;
        s.acOn = true;
        message = 'Desembaçador dianteiro ligado';
        break;
      case 'AC_DEFROST_OFF':
        s.acFrontDefrost = false;
        message = 'Desembaçador dianteiro desligado';
        break;
      case 'AC_DEFROST_REAR_ON':
        s.acRearDefrost = true;
        message = 'Desembaçador traseiro ligado';
        break;
      case 'AC_DEFROST_REAR_OFF':
        s.acRearDefrost = false;
        message = 'Desembaçador traseiro desligado';
        break;
      case 'AC_PURIFIER_ON':
        s.acAirPurifier = true;
        message = 'Purificador PM2.5 ligado';
        break;
      case 'AC_PURIFIER_OFF':
        s.acAirPurifier = false;
        message = 'Purificador PM2.5 desligado';
        break;
      case 'SEAT_ALL_OFF':
        s.seatVentLevel = 0;
        s.seatHeatLevel = 0;
        s.seatPassVentLevel = 0;
        s.seatPassHeatLevel = 0;
        message = 'Climatização de todos os bancos desligada';
        break;
      case 'DRIVE_MODE_ECO':
        s.driveMode = 'Eco';
        message = 'Modo Eco selecionado';
        break;
      case 'DRIVE_MODE_NORMAL':
        s.driveMode = 'Normal';
        message = 'Modo Normal selecionado';
        break;
      case 'DRIVE_MODE_SPORT':
        s.driveMode = 'Sport';
        message = 'Modo Sport selecionado';
        break;
      case 'DRIVE_MODE_SNOW':
        s.driveMode = 'Neve';
        message = 'Modo Neve selecionado';
        break;
      case 'EV_MODE':
        s.evHevMode = 'EV';
        message = 'Modo 100% Elétrico (EV) ativo';
        break;
      case 'HEV_MODE':
        s.evHevMode = 'HEV';
        message = 'Modo Híbrido (HEV) ativo';
        break;
      case 'REGEN_HIGH':
        s.highRegen = true;
        message = 'Regeneração Alta ativada';
        break;
      case 'REGEN_STANDARD':
        s.highRegen = false;
        message = 'Regeneração Padrão ativada';
        break;
      case 'SOC_TARGET_OFF':
        s.socTargetPercent = 0;
        message = 'Meta SoC desativada';
        break;
      case 'SOC_TARGET_30':
        s.socTargetPercent = 30;
        message = 'Meta SoC definida em 30%';
        break;
      case 'SOC_TARGET_50':
        s.socTargetPercent = 50;
        message = 'Meta SoC definida em 50%';
        break;
      case 'SOC_TARGET_70':
        s.socTargetPercent = 70;
        message = 'Meta SoC definida em 70%';
        break;
      case 'BRAKE_COMFORT':
        s.brakeFeel = 'Comfort';
        message = 'Freio Conforto ativo';
        break;
      case 'BRAKE_SPORT':
        s.brakeFeel = 'Sport';
        message = 'Freio Sport ativo';
        break;
      case 'STEERING_COMFORT':
        s.steeringFeel = 'Comfort';
        message = 'Direção Conforto ativa';
        break;
      case 'STEERING_SPORT':
        s.steeringFeel = 'Sport';
        message = 'Direção Sport ativa';
        break;
      case 'LKA_OFF':
        s.laneAssistMode = 'Off';
        message = 'Assistente de faixa desligado';
        break;
      case 'LANE_ASSIST_WARNING':
        s.laneAssistMode = 'Avisos';
        message = 'Assistente de faixa em modo Avisos';
        break;
      case 'LANE_ASSIST_KEEP':
        s.laneAssistMode = 'Manutencao';
        message = 'Assistente de faixa em modo Manutenção';
        break;
      case 'DOORS_LOCK':
        s.doorsLocked = true;
        message = 'Portas travadas';
        break;
      case 'DOORS_UNLOCK':
        s.doorsLocked = false;
        message = 'Portas destravadas';
        break;
      case 'TRUNK_TOGGLE':
        s.trunkOpen = !s.trunkOpen;
        message = s.trunkOpen ? 'Porta-malas aberto' : 'Porta-malas fechado';
        break;
      case 'WINDOWS_CLOSE_ALL':
        s.windowsState = 'CLOSED';
        s.windowLevels = { FL: 0, FR: 0, RL: 0, RR: 0 };
        message = 'Todos os vidros fechados';
        break;
      case 'WINDOWS_VENT':
        s.windowsState = 'VENTED';
        s.windowLevels = { FL: 15, FR: 15, RL: 15, RR: 15 };
        message = 'Fresta de ventilação (15%) aberta nos vidros';
        break;
      case 'WINDOWS_OPEN_ALL':
        s.windowsState = 'OPEN';
        s.windowLevels = { FL: 100, FR: 100, RL: 100, RR: 100 };
        message = 'Todos os vidros abertos';
        break;
      case 'WINDOW_FL_TOGGLE':
      case 'WINDOW_FR_TOGGLE':
      case 'WINDOW_RL_TOGGLE':
      case 'WINDOW_RR_TOGGLE': {
        const key = cmd.split('_')[1];
        const nextVal = (s.windowLevels[key] ?? 0) > 0 ? 0 : 100;
        s.windowLevels[key] = nextVal;
        const maxLvl = Math.max(...Object.values(s.windowLevels));
        s.windowsState = maxLvl === 0 ? 'CLOSED' : maxLvl <= 20 ? 'VENTED' : 'OPEN';
        message = `Vidro ${key} ${nextVal > 0 ? 'aberto' : 'fechado'}`;
        break;
      }
      case 'SUNROOF_OPEN':
        s.sunroofState = 'OPEN';
        s.sunshadeOpen = true;
        message = 'Teto solar aberto';
        break;
      case 'SUNROOF_TILT':
        s.sunroofState = 'TILTED';
        s.sunshadeOpen = true;
        message = 'Teto solar basculado';
        break;
      case 'SUNROOF_CLOSE':
        s.sunroofState = 'CLOSED';
        message = 'Teto solar fechado';
        break;
      case 'SUNSHADE_OPEN':
        s.sunshadeOpen = true;
        message = 'Cortina do teto aberta';
        break;
      case 'SUNSHADE_CLOSE':
        s.sunshadeOpen = false;
        message = 'Cortina do teto fechada';
        break;
      case 'LIGHTS_FLASH_HORN':
        message = 'Faróis piscados e buzina acionada';
        break;
      case 'CAMERA_DASHCAM_ON':
        s.dashcamRecording = true;
        cameras.dashcamRecording = true;
        cameras.cameraStatus = 'Gravando viagem completa (D → P)';
        message = 'Gravação contínua da dashcam ativada';
        break;
      case 'CAMERA_DASHCAM_OFF':
        s.dashcamRecording = false;
        cameras.dashcamRecording = false;
        cameras.cameraStatus = 'Dashcam em standby';
        message = 'Gravação da dashcam pausada';
        break;
      case 'CAMERA_SAVE_EVENT': {
        const stamp = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14);
        const newClip: ClipItem = {
          name: `SENTRY_${stamp}_manual.mp4`,
          sizeBytes: 112_400_000,
          lastModifiedMs: Date.now(),
          isSentry: true,
        };
        clips = [newClip, ...clips];
        cameras.clipsCount = clips.length;
        cameras.storageUsedBytes = clips.reduce((a, b) => a + b.sizeBytes, 0);
        s.clipsCount = clips.length;
        message = `Evento protegido salvo: ${newClip.name}`;
        break;
      }
      default:
        break;
    }
  }

  s.lastActionStatus = message;
  return {
    bundle: {
      ...bundle,
      syncedAtMs: Date.now(),
      status: s,
      cameras,
      clips,
    },
    message,
  };
}
