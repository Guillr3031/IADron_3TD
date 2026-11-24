package com.dji.sample.iadron.ia;

import com.dji.sample.control.model.enums.DroneAuthorityEnum;
import com.dji.sample.control.model.param.DronePayloadParam;
import com.dji.sample.control.service.IControlService;
import com.dji.sample.iadron.model.DronePose;
import com.dji.sample.iadron.nav.GoToPointService;
import com.dji.sample.iadron.service.PoseTracker;
import com.dji.sdk.cloudapi.control.CameraModeSwitchRequest;
import com.dji.sdk.cloudapi.control.CameraPhotoTakeRequest;
import com.dji.sdk.cloudapi.control.LensStorageSettingsEnum;
import com.dji.sdk.cloudapi.control.PhotoStorageSetRequest;
import com.dji.sdk.cloudapi.control.api.AbstractControlService;
import com.dji.sdk.cloudapi.device.CameraModeEnum;
import com.dji.sdk.cloudapi.device.PayloadIndex;
import com.dji.sdk.common.HttpResultResponse;
import com.dji.sdk.common.SDKManager;
import com.dji.sdk.config.version.GatewayManager;
import com.dji.sdk.mqtt.services.ServicesReplyData;
import com.dji.sdk.mqtt.services.TopicServicesResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * IADron: fotos térmicas CONTINUAS durante el vuelo, en su propio hilo (uno por Dock).
 *
 *  - Prepara la cámara UNA vez (control de la cámara, guardar solo térmica, modo foto) y después solo dispara.
 *  - Un disparo cada intervalo; nunca dos a la vez (espera la respuesta del Dock antes del siguiente).
 *  - Cada disparo se apunta en ShotLog con la posición del navegador (x, y, z sobre el suelo, rumbo).
 *  - La subida a MinIO y el envío a la IA NO pasan por aquí: los hace ThermalForwarder en su hilo.
 *  - Se para solo si: el dron aterriza / vuelve a casa / se desconecta, demasiados errores seguidos,
 *    o se supera la duración máxima.
 *
 * Ningún paso de este hilo toca el bucle de navegación (iadron-nav): si el Dock tarda en responder
 * una foto, el dron sigue volando igual.
 */
@Slf4j
@Service
public class PhotoBurstService {

    static final long MIN_INTERVAL_MS = 1000;
    static final long DEFAULT_INTERVAL_MS = 2000;
    static final int MAX_CONSECUTIVE_ERRORS = 5;
    static final long ERROR_PAUSE_MS = 1500;
    static final long MAX_BURST_MS = 30 * 60_000;
    static final long POSE_STALE_MS = 5000;        // sin OSD del dron: no se dispara (se espera)
    static final long POSE_LOST_MS = 30_000;       // sin OSD del dron tanto tiempo: se para
    static final long SETUP_VALID_MS = 10 * 60_000; // la preparación de cámara se repite pasado esto
    static final String DEFAULT_PAYLOAD = "81-0-0";

    /** Modos del dron en los que NO tiene sentido seguir haciendo fotos. */
    private static final Set<String> STOP_MODES = Set.of("IDLE", "LANDING_AUTO", "LANDING_FORCED",
            "LANDING_THREE_PROPELLER", "RETURN_AUTO", "DISCONNECTED", "UPGRADING");

    private final IControlService controlService;
    private final AbstractControlService sdkControl;
    private final GoToPointService nav;
    private final PoseTracker poseTracker;
    private final ShotLog shotLog;

    private final Map<String, Burst> bursts = new ConcurrentHashMap<>();
    private final Map<String, Object> cameraLocks = new ConcurrentHashMap<>();
    private final Map<String, Long> setupAt = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    public PhotoBurstService(IControlService controlService, AbstractControlService sdkControl,
                             GoToPointService nav, PoseTracker poseTracker, ShotLog shotLog) {
        this.controlService = controlService;
        this.sdkControl = sdkControl;
        this.nav = nav;
        this.poseTracker = poseTracker;
        this.shotLog = shotLog;
    }

    private static class Burst {
        final String dockSn, payload;
        final long intervalMs, startedAt = System.currentTimeMillis();
        volatile boolean running = true;
        volatile int shots, errors, consecutiveErrors, skippedNoPose;
        volatile long lastShotAt, lastReplyMs, endedAt;
        volatile String lastError, stopReason;
        Thread thread;

        Burst(String dockSn, String payload, long intervalMs) {
            this.dockSn = dockSn;
            this.payload = payload;
            this.intervalMs = intervalMs;
        }
    }

    // ---------------------------------------------------------------- API

    public synchronized Map<String, Object> start(String dockSn, Long intervalMs, String payload) {
        Burst old = bursts.get(dockSn);
        if (old != null && old.running) {
            throw new IllegalStateException("Ya hay fotos continuas en marcha");
        }
        long interval = Math.max(MIN_INTERVAL_MS, intervalMs == null ? DEFAULT_INTERVAL_MS : intervalMs);
        Burst b = new Burst(dockSn, payload == null ? DEFAULT_PAYLOAD : payload, interval);
        String err = flyingError(dockSn);
        if (err != null) {
            throw new IllegalStateException("No se pueden empezar las fotos: " + err);
        }
        b.thread = new Thread(() -> loop(b), "iadron-photo-" + dockSn);
        b.thread.setDaemon(true);
        bursts.put(dockSn, b);
        b.thread.start();
        log.info("[IADRON-FOTO] {} fotos continuas cada {} ms", dockSn, interval);
        return status(dockSn);
    }

    public Map<String, Object> stop(String dockSn, String reason) {
        Burst b = bursts.get(dockSn);
        if (b != null && b.running) {
            end(b, reason == null ? "Parado por el usuario" : reason);
            b.thread.interrupt();
        }
        return status(dockSn);
    }

    public boolean isRunning(String dockSn) {
        Burst b = bursts.get(dockSn);
        return b != null && b.running;
    }

    /** Una foto suelta (botón "Hacer foto" o punto de ruta con foto). Bloquea hasta la respuesta del Dock. */
    public Map<String, Object> single(String dockSn, String payload, String source) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (isRunning(dockSn)) {
            out.put("ok", true);
            out.put("message", "Las fotos continuas ya están en marcha: no hace falta una suelta");
            return out;
        }
        String p = payload == null ? DEFAULT_PAYLOAD : payload;
        String err = shoot(dockSn, p, source);
        out.put("ok", err == null);
        out.put("message", err == null ? "Foto hecha" : err);
        return out;
    }

    public Map<String, Object> status(String dockSn) {
        Map<String, Object> m = new LinkedHashMap<>();
        Burst b = bursts.get(dockSn);
        m.put("running", b != null && b.running);
        if (b != null) {
            long end = b.running ? System.currentTimeMillis() : b.endedAt;
            m.put("interval_ms", b.intervalMs);
            m.put("shots", b.shots);
            m.put("errors", b.errors);
            m.put("sin_telemetria", b.skippedNoPose);
            m.put("duration_s", (end - b.startedAt) / 1000);
            m.put("real_interval_ms", b.shots > 1 ? (end - b.startedAt) / b.shots : null);
            m.put("last_reply_ms", b.lastReplyMs);
            m.put("last_error", b.lastError);
            m.put("stop_reason", b.stopReason);
        }
        m.put("delivery", shotLog.stats(dockSn));
        return m;
    }

    // ---------------------------------------------------------------- hilo

    private void loop(Burst b) {
        long lastPoseOk = System.currentTimeMillis();
        try {
            while (b.running) {
                long t0 = System.currentTimeMillis();
                if (t0 - b.startedAt > MAX_BURST_MS) {
                    end(b, "Duración máxima (" + MAX_BURST_MS / 60000 + " min)");
                    break;
                }
                String notFlying = flyingError(b.dockSn);
                if (notFlying != null) {
                    if (notFlying.startsWith("Sin telemetría")) {
                        b.skippedNoPose++;
                        if (t0 - lastPoseOk > POSE_LOST_MS) {
                            end(b, notFlying);
                            break;
                        }
                        Thread.sleep(500);
                        continue;
                    }
                    end(b, notFlying);
                    break;
                }
                lastPoseOk = t0;

                String err = shoot(b.dockSn, b.payload, "continuas");
                b.lastReplyMs = System.currentTimeMillis() - t0;
                if (err == null) {
                    b.shots++;
                    b.consecutiveErrors = 0;
                    b.lastShotAt = t0;
                } else {
                    b.errors++;
                    b.lastError = err;
                    log.warn("[IADRON-FOTO] {} disparo fallido ({} seguidos): {}", b.dockSn, b.consecutiveErrors + 1, err);
                    if (++b.consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        end(b, MAX_CONSECUTIVE_ERRORS + " errores seguidos: " + err);
                        break;
                    }
                    setupAt.remove(b.dockSn);       // por si se perdió el control de la cámara
                    Thread.sleep(ERROR_PAUSE_MS);
                }
                long wait = b.intervalMs - (System.currentTimeMillis() - t0);
                if (wait > 0) {
                    Thread.sleep(wait);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.error("[IADRON-FOTO] {} error en el hilo de fotos", b.dockSn, e);
            end(b, "Error: " + e.getMessage());
        }
        if (b.running) {
            end(b, "Hilo terminado");
        }
    }

    private void end(Burst b, String reason) {
        if (!b.running) {
            return;
        }
        b.running = false;
        b.stopReason = reason;
        b.endedAt = System.currentTimeMillis();
        log.info("[IADRON-FOTO] {} fotos continuas paradas: {} ({} fotos, {} errores)", b.dockSn, reason, b.shots, b.errors);
    }

    /** Prepara (si hace falta) y dispara. Devuelve null si fue bien o el error. Nunca dos a la vez por Dock. */
    private String shoot(String dockSn, String payload, String source) {
        synchronized (cameraLocks.computeIfAbsent(dockSn, k -> new Object())) {
            GatewayManager gw = SDKManager.getDeviceSDK(dockSn);
            PayloadIndex idx = new PayloadIndex(payload);
            Long prepared = setupAt.get(dockSn);
            if (prepared == null || System.currentTimeMillis() - prepared > SETUP_VALID_MS) {
                String e = setup(dockSn, gw, payload, idx);
                if (e != null) {
                    return e;
                }
                setupAt.put(dockSn, System.currentTimeMillis());
            }
            Map<String, Object> pos = nav.status(dockSn);
            long takenAt = System.currentTimeMillis();
            String e = call(() -> reply(sdkControl.cameraPhotoTake(gw, new CameraPhotoTakeRequest().setPayloadIndex(idx))));
            if (e == null) {
                shotLog.add(dockSn, new ShotLog.Shot(seq.incrementAndGet(), takenAt,
                        num(pos.get("x")), num(pos.get("y")), num(pos.get("z")), num(pos.get("heading")), source));
            }
            return e;
        }
    }

    private String setup(String dockSn, GatewayManager gw, String payload, PayloadIndex idx) {
        String e = call(() -> {
            DronePayloadParam p = new DronePayloadParam();
            p.setPayloadIndex(payload);
            HttpResultResponse r = controlService.seizeAuthority(dockSn, DroneAuthorityEnum.PAYLOAD, p);
            return r.getCode() == HttpResultResponse.CODE_SUCCESS ? null : r.getMessage();
        });
        if (e != null) {
            return "Control de la cámara: " + e;
        }
        // Guardar solo la térmica: si falla se sigue (pero entonces llegan 2 fotos por disparo)
        String st = call(() -> reply(sdkControl.photoStorageSet(gw, new PhotoStorageSetRequest().setPayloadIndex(idx)
                .setPhotoStorageSettings(java.util.List.of(LensStorageSettingsEnum.INFRARED)))));
        if (st != null) {
            log.warn("[IADRON-FOTO] {} no se pudo poner 'solo térmica': {}", dockSn, st);
        }
        e = call(() -> reply(sdkControl.cameraModeSwitch(gw,
                new CameraModeSwitchRequest().setPayloadIndex(idx).setCameraMode(CameraModeEnum.PHOTO))));
        return e == null ? null : "Modo foto: " + e;
    }

    /** null si el dron está volando y con telemetría; si no, el motivo. */
    private String flyingError(String dockSn) {
        DronePose p = poseTracker.latestDockOsd(dockSn).orElse(null);
        if (p == null || System.currentTimeMillis() - p.getReceivedAt() > POSE_STALE_MS) {
            return "Sin telemetría del dron";
        }
        if (p.getModeCode() != null && STOP_MODES.contains(p.getModeCode())) {
            return "El dron está en modo " + p.getModeCode();
        }
        return null;
    }

    private static String call(java.util.function.Supplier<String> s) {
        try {
            return s.get();
        } catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    private static String reply(TopicServicesResponse<ServicesReplyData> resp) {
        if (resp == null || resp.getData() == null) {
            return "sin respuesta del Dock";
        }
        return resp.getData().getResult().isSuccess() ? null : String.valueOf(resp.getData().getResult());
    }

    private static Double num(Object o) {
        return o instanceof Number ? ((Number) o).doubleValue() : null;
    }

    @PreDestroy
    void shutdown() {
        bursts.values().forEach(b -> {
            b.running = false;
            if (b.thread != null) {
                b.thread.interrupt();
            }
        });
    }
}