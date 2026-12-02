package com.dji.sample.iadron.nav;

import com.dji.sample.iadron.ia.PhotoBurstService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * IADron: ruta de waypoints
 */
@Slf4j
@Service
public class RouteService {

    static final int MAX_POINTS = 100;
    static final int MAX_LAPS = 50;
    static final long POLL_MS = 100;
    static final int MAX_LEG_RETRIES = 3;         // reintentos de un mismo punto si el tramo se aborta por algo recuperable
    static final long RETRY_WAIT_MS = 3000;

    public static class Waypoint {
        public double x;
        public double y;
        public double z;
        public Double yaw;
        public double wait = 2;     // Tiempo que permanece en el waypoint
        public boolean photo;       // foto al llegar
    }

    public static class RouteParam {
        public List<Waypoint> points;
        public boolean loop;                 // Definie las vueltas de las rutas
        public boolean returnToOrigin;       // volver 0,0 (afinar para que solo sea al llegar al último waypoint que este fuera de la nave)
        public boolean burst;                // fotos cada x segundos continuas
        public Long burstIntervalMs;
    }

    private static class Run {
        final String dockSn;
        final RouteParam p;
        final long startedAt = System.currentTimeMillis();
        volatile boolean cancel;
        volatile int index = -1, lap = 1, done = -1;
        volatile String state = "EN_CURSO", phase = "Empezando", message;
        volatile long endedAt;
        Thread thread;

        Run(String dockSn, RouteParam p) {
            this.dockSn = dockSn;
            this.p = p;
        }
    }

    private static class RouteAbort extends RuntimeException {
        RouteAbort(String m) {
            super(m);
        }
    }

    private final GoToPointService nav;
    private final PhotoBurstService photos;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();

    public RouteService(GoToPointService nav, PhotoBurstService photos) {
        this.nav = nav;
        this.photos = photos;
    }

    // ---------------------------------------------------------------- API

    public synchronized Map<String, Object> start(String dockSn, RouteParam p) {
        Run old = runs.get(dockSn);
        if (old != null && "EN_CURSO".equals(old.state)) {
            throw new IllegalStateException("Ya hay una ruta en curso: párala antes");
        }
        validate(p);
        Object origin = nav.status(dockSn).get("origin_set");
        if (!Boolean.TRUE.equals(origin)) {
            throw new IllegalStateException("Entra en DRC y fija el origen antes de iniciar la ruta");
        }
        Run r = new Run(dockSn, p);
        r.thread = new Thread(() -> execute(r), "iadron-route-" + dockSn);
        r.thread.setDaemon(true);
        runs.put(dockSn, r);
        r.thread.start();
        log.info("[IADRON-RUTA] {} ruta de {} puntos{}{}{}", dockSn, p.points.size(),
                p.loop ? " en bucle" : "", p.returnToOrigin ? " + vuelta al origen" : "",
                p.burst ? " con fotos continuas" : "");
        return status(dockSn);
    }

    /** Corta la ruta y deja el dron quieto. */
    public Map<String, Object> stop(String dockSn, String reason) {
        Run r = runs.get(dockSn);
        if (r != null && "EN_CURSO".equals(r.state)) {
            r.message = reason;
            r.cancel = true;
            r.thread.interrupt();
        }
        nav.stop(dockSn);
        return status(dockSn);
    }

    public Map<String, Object> status(String dockSn) {
        Map<String, Object> m = new LinkedHashMap<>();
        Run r = runs.get(dockSn);
        if (r == null) {
            m.put("state", "SIN_RUTA");
            return m;
        }
        m.put("state", r.state);
        m.put("phase", r.phase);
        m.put("message", r.message);
        m.put("index", r.index);
        m.put("done", r.done);
        m.put("lap", r.lap);
        m.put("points", r.p.points.size());
        m.put("burst", r.p.burst);
        m.put("duration_s", ((r.endedAt > 0 ? r.endedAt : System.currentTimeMillis()) - r.startedAt) / 1000);
        return m;
    }

    // ---------------------------------------------------------------- hilo

    private void execute(Run r) {
        List<Waypoint> pts = r.p.points;
        try {
            if (r.p.burst) {
                try {
                    photos.start(r.dockSn, r.p.burstIntervalMs, null);
                } catch (RuntimeException e) {
                    throw new RouteAbort("No se pudieron empezar las fotos continuas: " + e.getMessage());
                }
            }
            do {
                r.done = -1;
                for (int i = 0; i < pts.size(); i++) {
                    r.index = i;
                    flyTo(r, pts.get(i), String.format("%sPunto %d/%d", r.p.loop ? "Vuelta " + r.lap + " · " : "", i + 1, pts.size()));
                    r.done = i;
                }
            } while (r.p.loop && ++r.lap <= MAX_LAPS);
            if (r.p.returnToOrigin) {
                r.index = -1;
                Waypoint home = new Waypoint();
                home.z = pts.get(pts.size() - 1).z;
                home.wait = 0;
                flyTo(r, home, "Vuelta al origen");
            }
            finish(r, "COMPLETADA", "Ruta completada");
        } catch (RouteAbort e) {
            finish(r, "INTERRUMPIDA", (r.index >= 0 ? "Punto " + (r.index + 1) + ": " : "") + e.getMessage());
        } catch (InterruptedException e) {
            finish(r, "INTERRUMPIDA", r.message == null ? "Ruta parada" : r.message);
        } catch (RuntimeException e) {
            log.error("[IADRON-RUTA] {} error", r.dockSn, e);
            finish(r, "INTERRUMPIDA", "Error: " + e.getMessage());
        } finally {
            if (r.p.burst) {
                photos.stop(r.dockSn, "Fin de la ruta");
            }
        }
    }

    private void flyTo(Run r, Waypoint w, String label) throws InterruptedException {
        checkCancel(r);
        r.phase = label + ": yendo";
        nav.goTo(r.dockSn, w.x, w.y, w.z, w.yaw);

        // Espera a que el dron llegue. Si el tramo se aborta por algo recuperable (bloqueado tras los rodeos,
        // tiempo máximo, telemetría perdida un rato), se reintenta el MISMO punto en vez de cortar la ruta.
        int retries = 0;
        while (true) {
            Thread.sleep(POLL_MS);
            checkCancel(r);
            Map<String, Object> s = nav.status(r.dockSn);
            String st = String.valueOf(s.get("state"));
            if ("LLEGADO".equals(st)) {
                break;
            }
            if ("YENDO".equals(st) || "GIRANDO".equals(st)) {
                r.phase = label + ": " + s.get("message");
                continue;
            }
            if ("ABORTADO".equals(st) && Boolean.TRUE.equals(s.get("recuperable")) && retries < MAX_LEG_RETRIES) {
                retries++;
                log.warn("[IADRON-RUTA] {} {}: {} -> reintento {}/{}", r.dockSn, label, s.get("message"), retries, MAX_LEG_RETRIES);
                long until = System.currentTimeMillis() + RETRY_WAIT_MS;
                while (System.currentTimeMillis() < until) {
                    r.phase = String.format("%s: %s · reintento %d/%d en %d s", label, s.get("message"), retries,
                            MAX_LEG_RETRIES, (until - System.currentTimeMillis() + 999) / 1000);
                    Thread.sleep(POLL_MS);
                    checkCancel(r);
                    String now = String.valueOf(nav.status(r.dockSn).get("state"));
                    if (!"ABORTADO".equals(now)) {
                        throw new RouteAbort("parada mientras esperaba para reintentar: " + nav.status(r.dockSn).get("message"));
                    }
                }
                nav.goTo(r.dockSn, w.x, w.y, w.z, w.yaw);
                continue;
            }
            throw new RouteAbort("navegación " + st + ": " + s.get("message"));
        }

        //  Hacer foto en el punto
        if (w.photo && !photos.isRunning(r.dockSn)) {
            r.phase = label + ": foto";
            Map<String, Object> f = photos.single(r.dockSn, null, "ruta");
            if (!Boolean.TRUE.equals(f.get("ok"))) {
                log.warn("[IADRON-RUTA] {} foto fallida en {}: {}", r.dockSn, label, f.get("message"));
            }
        }

        // Espera
        long until = System.currentTimeMillis() + Math.round(w.wait * 1000);
        while (System.currentTimeMillis() < until) {
            Thread.sleep(POLL_MS);
            checkCancel(r);
            Map<String, Object> s = nav.status(r.dockSn);
            if (!"LLEGADO".equals(String.valueOf(s.get("state")))) {
                throw new RouteAbort("parada durante la espera: " + s.get("message"));
            }
            r.phase = String.format("%s: esperando %d s", label, (until - System.currentTimeMillis() + 999) / 1000);
        }
    }

    private void checkCancel(Run r) throws InterruptedException {
        if (r.cancel || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
    }

    private void finish(Run r, String state, String message) {
        r.state = state;
        r.message = message;
        r.phase = state.equals("COMPLETADA") ? "Terminada" : "Cortada";
        r.endedAt = System.currentTimeMillis();
        log.info("[IADRON-RUTA] {} {}: {}", r.dockSn, state, message);
    }

    private static void validate(RouteParam p) {
        if (p == null || p.points == null || p.points.isEmpty()) {
            throw new IllegalArgumentException("La ruta no tiene puntos");
        }
        if (p.points.size() > MAX_POINTS) {
            throw new IllegalArgumentException("Máximo " + MAX_POINTS + " puntos");
        }
        List<String> bad = new ArrayList<>();
        for (int i = 0; i < p.points.size(); i++) {
            Waypoint w = p.points.get(i);
            if (Math.hypot(w.x, w.y) > PointNavigator.MAX_RADIUS) {
                bad.add("punto " + (i + 1) + ": fuera del radio de " + PointNavigator.MAX_RADIUS + " m");
            }
            if (w.z < PointNavigator.MIN_TARGET_Z || w.z > PointNavigator.MAX_TARGET_Z) {
                bad.add("punto " + (i + 1) + ": Z " + w.z + " fuera de " + PointNavigator.MIN_TARGET_Z + "–" + PointNavigator.MAX_TARGET_Z + " m");
            }
            if (w.wait < 0 || w.wait > 600) {
                bad.add("punto " + (i + 1) + ": espera fuera de 0–600 s");
            }
        }
        if (!bad.isEmpty()) {
            throw new IllegalArgumentException("Ruta no válida: " + String.join("; ", bad));
        }
    }

    @PreDestroy
    void shutdown() {
        runs.values().forEach(r -> {
            r.cancel = true;
            if (r.thread != null) {
                r.thread.interrupt();
            }
        });
    }
}