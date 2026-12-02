package com.dji.sample.iadron.nav;

import com.dji.sample.iadron.model.DronePose;
import com.dji.sample.iadron.model.StickCommandParam;
import com.dji.sample.iadron.service.DrcSessionService;
import com.dji.sample.iadron.service.PoseTracker;
import com.dji.sdk.mqtt.drc.DrcDownPublish;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class GoToPointService {

    /** Cada orden dura 300 ms*/
    private static final long COMMAND_DURATION_MS = 300;

    // Obstáculos distancias de parado en mm
    private static final int STOP_AROUND_MM = 1000;
    private static final double STOP_SECTOR_DEG = 30;   // ± grados alrededor de la dirección de avance
    private static final int STOP_UP_MM = 800;
    private static final int STOP_DOWN_MM = 500;
    private static final long HSI_STALE_MS = 1500; // Tiempo de cancelacion al no recibir telemetria

    @Autowired
    private PoseTracker poseTracker;

    @Autowired
    private DrcSessionService drcSessionService;

    @Autowired
    private HsiTracker hsiTracker;

    @Autowired
    private DrcDownPublish drcDownPublish;

    private final Map<String, PointNavigator> navigators = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSampleAt = new ConcurrentHashMap<>();
    private final Map<String, String> lastLoggedState = new ConcurrentHashMap<>();
    private final Map<String, Long> lastHsiAt = new ConcurrentHashMap<>();
    private final Map<String, Boolean> landing = new ConcurrentHashMap<>();
    private final Map<String, Boolean> guardLogged = new ConcurrentHashMap<>();

    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "iadron-nav");
        t.setDaemon(true);
        return t;
    });

    public GoToPointService() {
        loop.scheduleAtFixedRate(this::tickAll, 100, 100, TimeUnit.MILLISECONDS);
    }

    /** Fija el origen (0,0,0) en la posición y el rumbo actuales del dron. */
    public Map<String, Object> setOrigin(String dockSn) {
        DronePose p = freshDrcPose(dockSn);
        PointNavigator nav = navigators.computeIfAbsent(dockSn, k -> new PointNavigator());
        // Altura absoluta del despegue = height - elevation de la OSD normal
        Double takeoff = poseTracker.latestDockOsd(dockSn)
                .filter(d -> d.getHeight() != null && d.getElevation() != null)
                .map(d -> (double) d.getHeight() - d.getElevation())
                .orElse(null);
        feedGround(dockSn, nav);
        nav.setOrigin(p.getAttitudeHead(), p.getHeight(), takeoff, p.getReceivedAt());
        lastSampleAt.put(dockSn, p.getReceivedAt());
        landing.remove(dockSn);
        log.info("[IADRON-NAV] {} {}", dockSn, nav.getMessage());
        return nav.status();
    }

    /** Fija el suelo de la nave (ya dentro): desde aquí la Z es altura absoluta sobre ese suelo. */
    public Map<String, Object> lockFloor(String dockSn) {
        PointNavigator nav = navigators.get(dockSn);
        if (nav == null) {
            throw new IllegalStateException("Origen sin fijar: llama antes a /nav/origin");
        }
        feedGround(dockSn, nav);
        nav.lockFloor(System.currentTimeMillis());
        log.info("[IADRON-NAV] {} {}", dockSn, nav.getMessage());
        return nav.status();
    }

    public Map<String, Object> goTo(String dockSn, double x, double y, double z, Double yaw) {
        if (!drcSessionService.isActive(dockSn)) {
            throw new IllegalStateException("No hay sesión DRC: llama antes a /drc/enter");
        }
        PointNavigator nav = navigators.get(dockSn);
        if (nav == null) {
            throw new IllegalStateException("Origen sin fijar: llama antes a /nav/origin");
        }
        nav.start(x, y, z, yaw, System.currentTimeMillis());
        landing.remove(dockSn);
        log.info("[IADRON-NAV] {} {}", dockSn, nav.getMessage());
        return nav.status();
    }

    public Map<String, Object> stop(String dockSn) {
        PointNavigator nav = navigators.get(dockSn);
        if (nav != null) {
            nav.cancel("Parado por el usuario");
        }
        if (drcSessionService.isActive(dockSn)) {
            drcSessionService.hold(dockSn);
        }
        log.info("[IADRON-NAV] {} parado por el usuario", dockSn);
        return status(dockSn);
    }

    /**
     * Aterriza donde está (drc_emergency_landing)
     */
    public Map<String, Object> land(String dockSn) {
        PointNavigator nav = navigators.get(dockSn);
        if (nav != null) {
            nav.cancel("Aterrizando");
        }
        landing.put(dockSn, true);
        if (drcSessionService.isActive(dockSn)) {
            drcSessionService.hold(dockSn);   // palancas a 0
        }
        loop.schedule(() -> {
            drcDownPublish.publish(dockSn, "drc_emergency_landing");
            poseTracker.logDrcEvent(dockSn, "landing_sent", null);
            log.warn("[IADRON-NAV] {} ATERRIZAJE enviado (drc_emergency_landing)", dockSn);
        }, 700, TimeUnit.MILLISECONDS);
        return Map.of("state", "ATERRIZANDO", "message", "Aterrizaje enviado: baja donde está (se pausa si ve un obstáculo debajo)");
    }

    public Map<String, Object> status(String dockSn) {
        PointNavigator nav = navigators.get(dockSn);
        return nav == null ? Map.of("state", "SIN_ORIGEN", "message", "Fija el origen") : nav.status();
    }

    // ---------------------------------------------------------------- bucle

    private void tickAll() {
        navigators.forEach((dockSn, nav) -> {
            try {
                tick(dockSn, nav);
            } catch (RuntimeException e) {
                nav.cancel("Error: " + e.getMessage());
                log.error("[IADRON-NAV] {} error en el bucle de navegación", dockSn, e);
            }
        });
    }

    private void tick(String dockSn, PointNavigator nav) {
        // Odometría con cada muestra OSD
        poseTracker.latestByGateway(dockSn).ifPresent(p -> {
            if (p.getSource() != DronePose.Source.DRC_OSD) {
                return;
            }
            Long last = lastSampleAt.get(dockSn);
            if (last != null && p.getReceivedAt() <= last) {
                return;
            }
            lastSampleAt.put(dockSn, p.getReceivedAt());
            if (p.getSpeedX() == null || p.getSpeedY() == null || p.getAttitudeHead() == null || p.getHeight() == null) {
                return;   // muestra incompleta: se ignora (si faltan muchas, la navegación se pausa por telemetría)
            }
            nav.onTelemetry(p.getSpeedX(), p.getSpeedY(), p.getSpeedZ() == null ? null : p.getSpeedZ().doubleValue(),
                    p.getAttitudeHead(), p.getHeight(), p.getReceivedAt());
        });

        //  Altura sobre el suelo (sensor de abajo)
        feedGround(dockSn, nav);
        // Precauciones de lavantamiento de dron
        boolean joystick = poseTracker.latestDockOsd(dockSn)
                .map(o -> "VIRTUAL_JOYSTICK".equals(o.getModeCode())).orElse(false);
        if (!nav.isActive() && joystick && !landing.containsKey(dockSn) && drcSessionService.isActive(dockSn)) {
            PointNavigator.Command up = nav.guardIdle(System.currentTimeMillis());
            HsiTracker.Reading hr = hsiTracker.get(dockSn);
            Integer upMm = hr == null ? null : hr.data.getUpDistance();
            if (up != null && up.h > 0 && upMm != null && upMm > 0 && upMm < STOP_UP_MM) {
                up = null;   // tendría que subir y hay algo encima: mejor quieto
                nav.cancel("Tendría que subir y hay un obstáculo encima a " + upMm + " mm: me quedo quieto");
            }
            if (up != null) {
                if (guardLogged.put(dockSn, true) == null) {
                    log.warn("[IADRON-NAV] {} parado, corrigiendo altura: {} (orden vertical {} m/s)", dockSn, nav.getMessage(),
                            String.format("%.2f", up.h));
                    poseTracker.logDrcEvent(dockSn, "ground_guard", nav.status());
                }
                StickCommandParam cmd = new StickCommandParam();
                cmd.setX(0f);
                cmd.setY(0f);
                cmd.setH((float) up.h);
                cmd.setW(0f);
                cmd.setDurationMs(COMMAND_DURATION_MS);
                drcSessionService.stick(dockSn, cmd);
            } else if (guardLogged.remove(dockSn) != null) {
                drcSessionService.hold(dockSn);
                log.info("[IADRON-NAV] {} altura corregida", dockSn);
            }
        }

        // Control
        boolean wasActive = nav.isActive();
        if (wasActive) {
            if (!drcSessionService.isActive(dockSn)) {
                nav.cancel("Sesión DRC cerrada");
            } else {
                long now = System.currentTimeMillis();
                PointNavigator.Command c = nav.step(now);
                if (nav.isActive()) {
                    c = applyObstacles(dockSn, nav, c, now);   // nunca aborta: frena el avance y la navegación espera o rodea
                }
                if (nav.isActive()) {
                    StickCommandParam cmd = new StickCommandParam();
                    cmd.setX((float) c.x);
                    cmd.setY((float) c.y);
                    cmd.setH((float) c.h);
                    cmd.setW((float) c.w);
                    cmd.setDurationMs(COMMAND_DURATION_MS);
                    drcSessionService.stick(dockSn, cmd);
                } else {
                    drcSessionService.hold(dockSn);   // llegado o abortado: hover
                }
            }
            // Registro en el log de vuelo (logs/iadron)
            poseTracker.logDrcEvent(dockSn, "nav", nav.status());
        }

        // Cambios de estado al log normal
        String st = nav.getState().name();
        if (!st.equals(lastLoggedState.put(dockSn, st)) && !st.equals("YENDO") && !st.equals("GIRANDO")) {
            log.info("[IADRON-NAV] {} {}", dockSn, nav.getMessage());
        }
    }

    /**
     * Sensores de obstáculos sobre la orden: si hay algo en la dirección de avance, se informa a la navegación
     * (que espera y, si sigue, rodea) y el avance se anula en esta orden. Arriba/abajo solo se anula la vertical.
     */
    private PointNavigator.Command applyObstacles(String dockSn, PointNavigator nav, PointNavigator.Command c, long now) {
        HsiTracker.Reading r = hsiTracker.get(dockSn);
        if (r == null || now - r.receivedAt > HSI_STALE_MS) {
            nav.reportBlocked("Sin datos de los sensores de obstáculos", Double.NaN, Double.NaN, false, now);
            return new PointNavigator.Command(0, 0, 0, 0);
        }
        com.dji.sdk.cloudapi.control.HsiInfoPush d = r.data;
        if (Boolean.FALSE.equals(d.getHorizontalWork()) || Boolean.FALSE.equals(d.getHorizontalEnable())) {
            nav.reportBlocked("La detección de obstáculos horizontal está desactivada o no funciona", Double.NaN, Double.NaN, false, now);
            return new PointNavigator.Command(0, 0, 0, 0);
        }
        double cx = c.x, cy = c.y, ch = c.h;

        // Horizontal: hacia donde avanza o, si está esperando, hacia donde QUIERE avanzar
        Double angle = Math.hypot(c.x, c.y) > 0.01 ? Double.valueOf(Math.toDegrees(Math.atan2(c.y, c.x))) : nav.intendedBodyAngle();
        if (angle != null) {
            int min = HsiTracker.minAround(d, angle, STOP_SECTOR_DEG);
            if (min == HsiTracker.NO_DATA) {
                nav.reportBlocked(String.format("Sin lecturas de obstáculos hacia %.0f°", angle), Double.NaN, Double.NaN, false, now);
                cx = cy = 0;
            } else if (min < STOP_AROUND_MM) {
                int left = HsiTracker.minAround(d, angle - 90, 30);
                int right = HsiTracker.minAround(d, angle + 90, 30);
                nav.reportBlocked(String.format("Obstáculo a %d mm hacia %.0f°", min, angle),
                        left == HsiTracker.NO_DATA ? Double.NaN : left,
                        right == HsiTracker.NO_DATA ? Double.NaN : right, true, now);
                cx = cy = 0;
            }
        }
        // Vertical: no subir contra algo ni bajar contra algo, pero seguir en horizontal
        Integer upMm = d.getUpDistance(), downMm = d.getDownDistance();
        if (ch > 0.01 && upMm != null && upMm > 0 && upMm < STOP_UP_MM) {
            ch = 0;
        }
        if (ch < -0.01 && downMm != null && downMm > 0 && downMm < STOP_DOWN_MM) {
            ch = 0;
        }
        return new PointNavigator.Command(cx, cy, ch, c.w);
    }

    /** Pasa al navegador la lectura del sensor de abajo si es nueva. */
    private void feedGround(String dockSn, PointNavigator nav) {
        HsiTracker.Reading r = hsiTracker.get(dockSn);
        if (r == null) {
            return;
        }
        Long last = lastHsiAt.get(dockSn);
        if (last != null && r.receivedAt <= last) {
            return;
        }
        lastHsiAt.put(dockSn, r.receivedAt);
        nav.onCeiling(r.data.getUpDistance(), r.data.getUpWork(), r.receivedAt);   // techo: detecta la entrada en la nave
        nav.onGround(r.data.getDownDistance(), r.data.getDownWork(), r.receivedAt);
    }

    private DronePose freshDrcPose(String dockSn) {
        DronePose p = poseTracker.latestByGateway(dockSn)
                .filter(x -> x.getSource() == DronePose.Source.DRC_OSD)
                .orElseThrow(() -> new IllegalStateException(
                        "No llega telemetría DRC de " + dockSn + ": ¿estás en DRC con el dron en el aire?"));
        long age = System.currentTimeMillis() - p.getReceivedAt();
        if (age > 1000 || p.getAttitudeHead() == null || p.getHeight() == null) {
            throw new IllegalStateException("Telemetría DRC antigua o incompleta (" + age + " ms)");
        }
        return p;
    }

    @PreDestroy
    void shutdown() {
        loop.shutdownNow();
    }
}