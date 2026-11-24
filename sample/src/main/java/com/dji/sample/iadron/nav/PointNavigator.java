package com.dji.sample.iadron.nav;

/**
 * IADron - PRUEBA: ir a un punto (x, y, z, yaw)
 *
 *  Recibe la telemetría y devuelve la orden de joystick.
 *
 */
public class PointNavigator {

    // ---------------------------------------------------------------- ajustes (para afinar en pruebas)

    public enum SpeedFrame { NED, BODY }
    public static SpeedFrame SPEED_FRAME = SpeedFrame.NED;

    // Velocidades de prueba
    static final double MAX_SPEED = 0.3;        // m/s horizontal
    static final double MIN_SPEED = 0.05;       // m/s: Velocidad minima
    static final double BOOST_STEP = 0.01;      // m/s que se suma cada 100 ms si se atasca cerca del destino (zona muerta DJI)
    static final double MAX_BOOST = 0.07;       // m/s: EMpujon para zonas muertas
    static final double FINE_H = 0.10;          // m: correccion para ajustar arriveH
    static final double SLOW_RADIUS = 0.5;      // m: cuando empieza a frenar
    static final double KP_Z = 0.6;
    static final double MAX_VZ = 0.3;           // m/s
    static final double Z_DEADBAND = 0.03;      // m
    static final double YAW_KP = 0.5;           // (°/s)/°
    static final double MAX_YAW_RATE = 20;      // °/s
    static final double MIN_YAW_RATE = 3;       // °/s
    static final double ARRIVE_YAW_RATE = 2;    // °/s: el giro tiene que haber parado
    static final double SMOOTH = 0.4;           // suavizado de órdenes (0 = nada)

    static final double ARRIVE_H = 0.10;        // m: máxima precisión de llegada
    static final double ARRIVE_Z = 0.10;        // m
    static final double ARRIVE_SPEED = 0.10;    // m/s
    static final double ARRIVE_YAW = 5;         // °
    static final long SETTLE_MS = 1000;         // Quieto dentro de tolerancia
    static final long TIMEOUT_MS = 180000;      // Va por trayecto para quedarse colgado
    static final double MAX_RADIUS = 50;        // m: Radio de distancia aceptado
    static final double WRONG_DIR_DEG = 60;     // º Si el dron se tuerce mucho
    static final long WRONG_DIR_MS = 1500;      // Se para si detecta mal los ejes
    static final double WRONG_DIR_MIN_SPEED = 0.05;   // m/s: por debajo no se evalúa
    static final double NO_MOVE_CMD = 0.10;
    static final double NO_MOVE_SPEED = 0.03;
    static final long NO_MOVE_MS = 5000;
    static final long TELEMETRY_STALE_MS = 1000; // sin telemetría nueva abortamos operacion
    static final double SPEED_HALF_STEP = 0.05;  // m/s: la mitad del redondeo de 0,1 (Cambiar si sigue sin pillarlo)
    static final double CMD_TAU = 0.6;           // s: lo que tarda en seguir una orden

    // Altura sobre el suelo, ayuda de sensor de abajo para ajustar ante RTK
    static final double GROUND_MIN_VALID = 0.10;  // m: No se lee por debajo
    static final double GROUND_MAX_VALID = 10.0;  // m: El sensor no es fiable por encima
    static final long GROUND_STALE_MS = 700;      // No usar lecturas antiguas para ajustar la altura
    static final double GROUND_FILTER = 0.5;      // suavizado
    /** Altura mínima sobre el suelo */
    static final double MIN_GROUND = 0.8;         // m
    static final double MIN_GROUND_EXIT = 1.0;    // m: deja de subir al pasar de aquí
    static final double MIN_TARGET_Z = 1.0;       // m: Z mínima que se puede pedir
    static final double MAX_TARGET_Z = 6.0;       // m: Z máxima que se puede pedir

    // EStado

    public enum State { SIN_ORIGEN, PARADO, YENDO, GIRANDO, LLEGADO, ABORTADO }

    private boolean originSet;
    private double originHeading;
    private double takeoffHeight;     // altura absoluta del punto de despegue
    private boolean zFromTakeoff;     // Si sale falsa no hay referencia de despegue, z relativa
    private double x, y, z;
    private double vxO, vyO;
    private double vmX, vmY;
    private double vxRep, vyRep;      // velocidad informada del dron
    private double heading;
    private double yawRate;           // °/s medida
    private long lastSampleMs;

    private Double tx, ty, tz, tyaw;  // destino
    private long startMs, nearSinceMs;
    private long wrongDirSinceMs;
    private long noMoveSinceMs;
    private long legMaxMs;
    private double lastCx, lastCy, lastCh, lastCw;
    private double boost;             // empujon por si se queda atascado
    private double zBaro;             // altura relativa al despegue
    private Double ground;            // altura del suelo medida por el sensor
    private long groundAt;            // Ultima lectura del suelo
    private Double groundOffset;
    private boolean lowGuard;         // Sube por caida al suelo
    private State state = State.SIN_ORIGEN;
    private String message = "Fija el origen";

    /** Orden de joystick en el marco del dron. */
    public static class Command {
        public final double x, y, h, w;
        Command(double x, double y, double h, double w) {
            this.x = x; this.y = y; this.h = h; this.w = w;
        }
        static final Command ZERO = new Command(0, 0, 0, 0);
    }

    // ---------------------------------------------------------------- origen y odometría

    /**
     * @param height        altura ABSOLUTA actual (OSD DRC "height")
     * @param takeoffHeight altura ABSOLUTA del despegue (OSD normal: height - elevation), o null si no se conoce
     */
    public synchronized void setOrigin(double headingDeg, double height, Double takeoffHeight, long now) {
        originHeading = norm180(headingDeg);
        heading = headingDeg;
        zFromTakeoff = takeoffHeight != null;
        this.takeoffHeight = zFromTakeoff ? takeoffHeight : height;
        x = 0; y = 0; vxO = 0; vyO = 0; vmX = 0; vmY = 0; vxRep = 0; vyRep = 0;
        zBaro = height - this.takeoffHeight;
        z = zEffective(now);
        lastSampleMs = now;
        originSet = true;
        cancelTarget(State.PARADO, String.format("Origen fijado: rumbo %.1f°, Z = %.2f m %s", originHeading, z,
                groundFresh(now) ? "sobre el suelo (sensor)"
                        : zFromTakeoff ? "sobre el despegue (SIN sensor de suelo)" : "(SIN sensor de suelo ni referencia de despegue)"));
    }

    /** Una muestra de telemetría DRC. speedX/speedY según SPEED_FRAME. */
    public synchronized void onTelemetry(double speedX, double speedY, double headingDeg, double height, long sampleMs) {
        double dt = Math.max(0, Math.min(0.3, (sampleMs - lastSampleMs) / 1000.0));
        if (dt > 0) {
            yawRate = 0.5 * yawRate + 0.5 * norm180(headingDeg - heading) / dt;
        }
        heading = headingDeg;
        if (!originSet) {
            lastSampleMs = sampleMs;
            return;
        }
        lastSampleMs = sampleMs;

        double a = 1 - Math.exp(-dt / CMD_TAU);
        vmX += (lastCx - vmX) * a;
        vmY += (lastCy - vmY) * a;

        double[] m = fromOrigin(vmX, vmY, headingDeg);

        double sx = clamp(m[0], speedX - SPEED_HALF_STEP, speedX + SPEED_HALF_STEP);
        double sy = clamp(m[1], speedY - SPEED_HALF_STEP, speedY + SPEED_HALF_STEP);

        double[] rep = toOrigin(speedX, speedY, headingDeg);
        vxRep = rep[0];
        vyRep = rep[1];
        double[] v = toOrigin(sx, sy, headingDeg);
        vxO = v[0];
        vyO = v[1];

        x += vxO * dt;
        y += vyO * dt;
        zBaro = height - takeoffHeight;
        z = zEffective(sampleMs);
    }

    /** Velocidad en los ejes del dron (SPEED_FRAME) -> marco origen. */
    private double[] toOrigin(double sx, double sy, double headingDeg) {
        if (SPEED_FRAME == SpeedFrame.NED) {
            double h0 = Math.toRadians(originHeading);
            return new double[]{sx * Math.cos(h0) + sy * Math.sin(h0), -sx * Math.sin(h0) + sy * Math.cos(h0)};
        }
        double d = Math.toRadians(headingDeg - originHeading);
        return new double[]{sx * Math.cos(d) - sy * Math.sin(d), sx * Math.sin(d) + sy * Math.cos(d)};
    }

    /** Marco origen -> ejes del dron (SPEED_FRAME). Inversa de toOrigin. */
    private double[] fromOrigin(double vx, double vy, double headingDeg) {
        if (SPEED_FRAME == SpeedFrame.NED) {
            double h0 = Math.toRadians(originHeading);
            return new double[]{vx * Math.cos(h0) - vy * Math.sin(h0), vx * Math.sin(h0) + vy * Math.cos(h0)};
        }
        double d = Math.toRadians(headingDeg - originHeading);
        return new double[]{vx * Math.cos(d) + vy * Math.sin(d), -vx * Math.sin(d) + vy * Math.cos(d)};
    }

    /**
     * Lectura del sensor de abajo (Se ignoran lecturas deficientes)
     */
    public synchronized void onGround(Integer downMm, Boolean work, long now) {
        if (downMm == null || Boolean.FALSE.equals(work)) {
            return;
        }
        double g = downMm / 1000.0;
        if (g < GROUND_MIN_VALID || g > GROUND_MAX_VALID) {
            return;
        }
        ground = (ground == null || !groundFresh(now)) ? g : GROUND_FILTER * ground + (1 - GROUND_FILTER) * g;
        groundAt = now;
        if (originSet) {
            groundOffset = zBaro - ground;
            z = ground;
        }
    }

    private boolean groundFresh(long now) {
        return ground != null && now - groundAt <= GROUND_STALE_MS;
    }

    /** Z que usa la nave dependiendo de interior o exterior */
    private double zEffective(long now) {
        if (groundFresh(now)) {
            return ground;
        }
        return groundOffset != null ? zBaro - groundOffset : zBaro;
    }

    /**
     * Protección con el dron SIN destino (parado, llegado, abortado): si está demasiado cerca del suelo,
     * devuelve una orden de subir; si no, null. No se usa mientras aterriza.
     */
    public synchronized Command guardIdle(long now) {
        if (!originSet || isActive() || !groundFresh(now)) {
            lowGuard = false;
            return null;
        }
        boolean was = lowGuard;
        if (updateLowGuard()) {
            message = String.format("Demasiado cerca del suelo (%.2f m): subiendo a %.1f m", ground, MIN_GROUND_EXIT);
            return new Command(0, 0, Math.min(MAX_VZ, 0.3), 0);
        }
        if (was) {
            message = String.format("Altura sobre el suelo recuperada (%.2f m)", ground);
        }
        return null;
    }

    /** true mientras haya que subir por estar demasiado cerca del suelo. */
    private boolean updateLowGuard() {
        if (ground == null) {
            return lowGuard = false;
        }
        if (ground < MIN_GROUND) {
            lowGuard = true;
        } else if (ground > MIN_GROUND_EXIT) {
            lowGuard = false;
        }
        return lowGuard;
    }

    // Destino

    public synchronized void start(double targetX, double targetY, double targetZ, Double yawDeg, long now) {
        if (!originSet) {
            throw new IllegalStateException("Origen sin fijar: llama antes a /nav/origin");
        }
        if (Math.hypot(targetX, targetY) > MAX_RADIUS) {
            throw new IllegalArgumentException("Destino fuera del radio permitido (" + MAX_RADIUS + " m)");
        }
        if (targetZ < MIN_TARGET_Z || targetZ > MAX_TARGET_Z) {
            throw new IllegalArgumentException(String.format(
                    "Z fuera de rango (%.1f – %.1f m sobre el suelo): %.2f. Para bajar del todo usa Aterrizar",
                    MIN_TARGET_Z, MAX_TARGET_Z, targetZ));
        }
        tx = targetX; ty = targetY; tz = targetZ; tyaw = yawDeg == null ? null : norm180(yawDeg);
        startMs = now;
        nearSinceMs = 0;
        wrongDirSinceMs = 0;
        noMoveSinceMs = 0;
        double legDist = Math.sqrt(Math.pow(targetX - x, 2) + Math.pow(targetY - y, 2) + Math.pow(targetZ - z, 2));
        legMaxMs = 20000 + (long) (3000 * legDist / Math.min(MAX_SPEED, MAX_VZ));
        lastCx = lastCy = lastCh = lastCw = 0;
        boost = 0;
        state = State.YENDO;
        message = String.format("Yendo a (%.2f, %.2f, %.2f) yaw %s", tx, ty, tz, tyaw == null ? "libre" : String.format("%.0f°", tyaw));
    }

    /** Parada por un motivo de seguridad externo (obstáculos, telemetría incompleta). */
    public synchronized void abortExternal(String reason) {
        if (isActive()) {
            cancelTarget(State.ABORTADO, reason);
        }
    }

    public synchronized void cancel(String reason) {
        cancelTarget(originSet ? State.PARADO : State.SIN_ORIGEN, reason);
    }

    public synchronized boolean isActive() {
        return state == State.YENDO || state == State.GIRANDO;
    }

    /** Llamar cada 100 ms mientras isActive(). Devuelve la orden en el marco del dron. */
    public synchronized Command step(long now) {
        if (!isActive()) {
            return Command.ZERO;
        }
        if (now - lastSampleMs > TELEMETRY_STALE_MS) {
            return abort("Sin telemetría DRC desde hace " + (now - lastSampleMs) + " ms");
        }
        if (now - startMs > Math.min(TIMEOUT_MS, legMaxMs)) {
            return abort(String.format("Tiempo máximo (%d s) a %.2f m del destino", Math.min(TIMEOUT_MS, legMaxMs) / 1000, Math.hypot(tx - x, ty - y)));
        }

        z = zEffective(now);

        // Recuperamos la altura
        if (groundFresh(now) && updateLowGuard()) {
            noMoveSinceMs = 0;
            wrongDirSinceMs = 0;
            nearSinceMs = 0;
            startMs += 100;
            lastCx = lastCy = lastCw = 0;
            lastCh = Math.min(MAX_VZ, 0.3);
            message = String.format("Demasiado cerca del suelo (%.2f m): subiendo a %.1f m antes de seguir", ground, MIN_GROUND_EXIT);
            return new Command(0, 0, lastCh, 0);
        }

        double dx = tx - x, dy = ty - y, dz = tz - z;
        double dH = Math.hypot(dx, dy);
        double speed = Math.hypot(vxO, vyO);        // estimada (informada + modelo): para llegar y frenar
        double speedRep = Math.hypot(vxRep, vyRep);  // la que dice el dron: para las comprobaciones de seguridad
        double yawErr = tyaw == null ? 0 : norm180(tyaw - heading);
        boolean okH = dH < ARRIVE_H, okZ = Math.abs(dz) < ARRIVE_Z;

        //  Le mando avanzar y la telemetría no ve movimiento: paramos
        if (Math.hypot(lastCx, lastCy) > NO_MOVE_CMD && speedRep < NO_MOVE_SPEED) {
            if (noMoveSinceMs == 0) noMoveSinceMs = now;
            if (now - noMoveSinceMs > NO_MOVE_MS) {
                return abort("Ordeno avanzar y la telemetría no ve movimiento en " + NO_MOVE_MS / 1000 + " s: velocidad no fiable o el dron está bloqueado");
            }
        } else {
            noMoveSinceMs = 0;
        }

        // Esta yendo hacia donde se le esta marcando? Sino abortar
        double cmdSpeed = Math.hypot(lastCx, lastCy);
        if (cmdSpeed > WRONG_DIR_MIN_SPEED && speedRep > WRONG_DIR_MIN_SPEED) {
            double cos = (lastCx * vxRep + lastCy * vyRep) / (cmdSpeed * speedRep);
            double angle = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, cos))));
            if (angle > WRONG_DIR_DEG) {
                if (wrongDirSinceMs == 0) wrongDirSinceMs = now;
                if (now - wrongDirSinceMs > WRONG_DIR_MS) {
                    return abort(String.format("El dron se mueve a %.0f° de la dirección ordenada: revisa SPEED_FRAME", angle));
                }
            } else {
                wrongDirSinceMs = 0;
            }
        } else {
            wrongDirSinceMs = 0;
        }

        boolean okYaw = Math.abs(yawErr) < ARRIVE_YAW;
        boolean yawStill = Math.abs(yawRate) < ARRIVE_YAW_RATE;

        //  Llegada dentro de la tolerancia correcta
        if (okH && okZ && speed < ARRIVE_SPEED) {
            if (nearSinceMs == 0) nearSinceMs = now;
        } else {
            nearSinceMs = 0;
        }
        if (nearSinceMs != 0 && now - nearSinceMs > SETTLE_MS && okYaw && yawStill) {
            cancelTarget(State.LLEGADO, String.format("Llegado a (%.2f, %.2f, %.2f) error %.2f m, yaw %.0f°",
                    x, y, z, dH, heading));
            return Command.ZERO;
        }

        double cx = 0, cy = 0, ch = 0, cw = 0;

        state = (okH && okZ) ? State.GIRANDO : State.YENDO;
        // Esto hace que gire en el punto cambiar si queremos que gire mientras vuela (por probar)
        if (okH && okZ && !okYaw) {
            cw = clamp(yawErr * YAW_KP, MAX_YAW_RATE);
            if (Math.abs(cw) < MIN_YAW_RATE) cw = Math.signum(yawErr) * MIN_YAW_RATE;
        }
        // Avance horizontal en el marco origen
        if (dH > FINE_H) {
            double mag = MAX_SPEED * Math.min(1.0, dH / SLOW_RADIUS);
            if (speed < 0.03 && dH < SLOW_RADIUS) {
                boost = Math.min(MAX_BOOST, boost + BOOST_STEP);
            } else if (speed > 0.06) {
                boost = Math.max(0, boost - BOOST_STEP);
            }
            mag = Math.min(MAX_SPEED, Math.max(MIN_SPEED + boost, mag));
            cx = dx / dH * mag;
            cy = dy / dH * mag;
        } else {
            boost = 0;
        }
        //  Altura
        if (Math.abs(dz) > Z_DEADBAND) {
            ch = clamp(dz * KP_Z, MAX_VZ);
        }

        // Suavizado
        cx = lastCx * SMOOTH + cx * (1 - SMOOTH);
        cy = lastCy * SMOOTH + cy * (1 - SMOOTH);
        ch = lastCh * SMOOTH + ch * (1 - SMOOTH);
        cw = lastCw * SMOOTH + cw * (1 - SMOOTH);
        lastCx = cx; lastCy = cy; lastCh = ch; lastCw = cw;

        // Marco origen -> marco del dron
        double d = Math.toRadians(heading - originHeading);
        double bx = cx * Math.cos(d) + cy * Math.sin(d);
        double by = -cx * Math.sin(d) + cy * Math.cos(d);

        message = String.format("%s dH=%.2f dZ=%.2f yawErr=%.0f° v=%.2f", state, dH, dz, yawErr, speed);
        return new Command(bx, by, ch, cw);
    }

    // ---------------------------------------------------------------- consulta

    public synchronized java.util.Map<String, Object> status() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("state", state.name());
        m.put("message", message);
        m.put("origin_set", originSet);
        m.put("origin_heading", round(originHeading));
        m.put("x", round(x));
        m.put("y", round(y));
        m.put("z", round(z));
        long now = System.currentTimeMillis();
        m.put("z_ref", groundFresh(now) ? "suelo (sensor)"
                : groundOffset != null ? "suelo (estimada: sensor sin lectura)"
                : zFromTakeoff ? "despegue (sin sensor de suelo)" : "origen");
        m.put("ground", ground == null ? null : round(ground));
        m.put("z_dron", round(zBaro));
        m.put("heading", round(heading));
        m.put("yaw_rate", round(yawRate));
        m.put("vx_origin", round(vxO));
        m.put("vy_origin", round(vyO));
        m.put("vx_informada", round(vxRep));
        m.put("vy_informada", round(vyRep));
        m.put("vx_modelo", round(vmX));
        m.put("vy_modelo", round(vmY));
        m.put("cmd_x", round(lastCx));
        m.put("cmd_y", round(lastCy));
        m.put("speed_frame", SPEED_FRAME.name());
        if (tx != null) {
            m.put("target", java.util.Arrays.asList(round(tx), round(ty), round(tz), tyaw == null ? null : round(tyaw)));
        }
        return m;
    }

    public synchronized State getState() {
        return state;
    }

    public synchronized String getMessage() {
        return message;
    }

    // ---------------------------------------------------------------- internos

    private Command abort(String reason) {
        cancelTarget(State.ABORTADO, reason);
        return Command.ZERO;
    }

    private void cancelTarget(State newState, String msg) {
        tx = ty = tz = tyaw = null;
        state = newState;
        message = msg;
        lastCx = lastCy = lastCh = lastCw = 0;
        boost = 0;
    }

    static double norm180(double a) {
        return ((a % 360.0) + 540.0) % 360.0 - 180.0;
    }

    private static double clamp(double v, double max) {
        return Math.max(-max, Math.min(max, v));
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}