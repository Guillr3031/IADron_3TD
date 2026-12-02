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
    static final long NO_MOVE_MS = 3000;          // ya no aborta: se trata como un bloqueo (espera y rodeo)
    static final long TELEMETRY_STALE_MS = 1000;  // sin telemetría nueva: PAUSA (quieto) hasta que vuelva
    static final long TELEMETRY_LOST_MS = 15000;  // sin telemetría tanto tiempo: se da el tramo por perdido

    // ---- Bloqueos (obstáculo, el dron no avanza, sin datos de obstáculos): no abortar a la primera
    //  1. Quieto OBS_WAIT_MS (por si es algo que pasa: una persona, una carretilla).
    //  2. Si sigue, rodeo: apartarse DETOUR_DISTS[i] m en perpendicular (hacia el lado más libre), avanzar
    //     DETOUR_FORWARD m en paralelo para dejar el obstáculo atrás, y seguir al destino.
    //  3. Tras MAX_DETOURS rodeos sin éxito, se aborta el tramo como "recuperable" (la ruta lo reintenta).
    static final long OBS_WAIT_MS = 3000;
    static final double[] DETOUR_DISTS = {1.0, 1.5, 2.0};
    static final double DETOUR_FORWARD = 2.0;     // m (sin pasarse del destino)
    static final int MAX_DETOURS = DETOUR_DISTS.length;
    static final double DETOUR_REACHED = 0.15;    // m
    static final long BLOCK_REPORT_MS = 400;      // un bloqueo cuenta mientras se siga informando
    static final long BLIND_ABORT_MS = 10000;     // sin datos de obstáculos: esperar esto como mucho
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

    // Altura sobre el SUELO, sin que objetos, bordillos, rejillas o huecos la cambien.
    // Z se predice con lo que le mandamos subir/bajar y se corrige poco a poco con el sensor de abajo.
    static final double OBJ_GATE = 0.15;          // m: diferencia con lo previsto que se considera otra superficie
    static final double FLOOR_K = 0.10;           // corrección por lectura (~10/s): ~1 s para absorber una deriva
    static final long FLOOR_HOLD_MS = 10000;      // sin lecturas del sensor, se sigue con la velocidad vertical este tiempo

    // Suelo FIJADO dentro de la nave: la altura es absoluta (sobre ese suelo).
    // Se sigue la SUPERFICIE que hay debajo: el suelo o la parte de arriba de un objeto. Un salto en la lectura
    // (más de OBJ_GATE respecto a lo previsto) = cambio de superficie: se apunta su altura y la Z NO cambia.
    // Mientras sigue encima de la misma superficie, la lectura vale igual para corregir la Z (si el dron sube o
    // baja de verdad, la distancia al objeto también cambia). Así puede quedarse parado encima de un objeto
    // todo el tiempo que haga falta sin confundirse.
    // Solo se re-interpreta una "superficie" como suelo si el dron recorre RELOCK_DIST m con la misma diferencia
    // (un error acumulado de verdad). Parado, nunca. Sin sensor más de NO_SENSOR_PAUSE_MS, el avance se pausa.
    static final double RELOCK_DIST = 3.0;        // m recorridos con la misma diferencia
    // Bordes: el sensor ve un cono, así que un borde tarda ~1 s en pasar. Mientras la lectura cambia más de
    // STEADY_MAX en 0,5 s (descontando lo que le hemos mandado subir/bajar) no se corrige nada: se espera a que
    // se estabilice y entonces se decide si es suelo, el mismo objeto u otro.
    static final double STEADY_MAX = 0.08;        // m en ~0,5 s
    static final long NO_SENSOR_PAUSE_MS = 3000;
    static final double ANCHOR_MAX_JUMP = 0.30;   // m: la parada para fijar el suelo no puede estar encima de algo

    // Entrada en la nave AUTOMÁTICA: fuera el sensor de arriba no ve nada (60000); bajo el techo, sí.
    //  1. Techo visto ROOF_CONFIRM_MS seguidos -> "dentro": modo suelo fijado (objetos, bordillo y rejilla se ignoran).
    //  2. Fijar el suelo exacto en la primera parada a ANCHOR_MIN_DIST m o más de donde se vio el techo:
    //     quieto ANCHOR_STILL_MS, lectura estable (desviación < ANCHOR_SPREAD) y por encima de MIN_GROUND.
    static final double UP_MAX_VALID = 15.0;      // m: lectura de arriba válida (60000 = nada)
    static final long ROOF_CONFIRM_MS = 1500;
    static final double ANCHOR_MIN_DIST = 1.0;    // m: lejos de la puerta (bordillo, rejilla)
    static final long ANCHOR_STILL_MS = 1000;
    static final double ANCHOR_SPREAD = 0.05;     // m: desviación típica máxima de las últimas lecturas (ruido normal ~0,03)

    // Parado (llegado, esperando en un punto, PARAR): mantener la Z con el sensor si el dron se desvía solo
    static final double HOLD_Z_DEADBAND = 0.08;   // m
    static final double HOLD_MAX_VZ = 0.2;        // m/s
    static final double STILL_SPEED = 0.05;       // m/s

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
    private Double holdZ;             // Z a mantener con el dron parado (null = no se corrige)
    private long blockedSinceMs, lastBlockReportMs;
    private boolean blockDetourAllowed;
    private double blockFreeLeft = Double.NaN, blockFreeRight = Double.NaN;
    private String blockReason;
    private int detours;
    private Double dtx, dty;          // punto de rodeo (antes del destino)
    private Double dtx2, dty2;        // segundo punto del rodeo (dejar atrás el obstáculo)
    private boolean lastAbortRecoverable;
    private double climb;             // m subidos desde el arranque (velocidad vertical integrada)
    private double vmZ, vzUsed;       // vertical: modelo (orden con retraso) y la usada (hacia arriba +)
    private Double vzDron;            // la que dice el dron (solo informativa)
    private Double floorLevel;        // nivel del suelo en el marco "climb" (z = climb - floorLevel)
    private long floorAt;             // última lectura que corrigió la Z
    private long objectSinceMs;       // desde cuándo hay un objeto debajo (0 = suelo)
    private boolean floorLocked;      // dentro de la nave: solo corrige el suelo (objetos y rejillas se ignoran)
    private boolean floorAnchored;    // suelo exacto fijado (parada dentro o botón)
    private String anchorHow;         // "automático" / "manual"
    private boolean indoor;           // techo detectado
    private long roofSinceMs;
    private Double ceiling;           // m al techo (o a lo que haya encima)
    private Double entryX, entryY;    // dónde se detectó el techo
    private final double[] recentG = new double[10];
    private final double[] recentC = new double[10];   // subida prevista en cada lectura
    private int recentN;
    private long stillSinceMs;
    private double surface;           // m: altura de la superficie de debajo sobre el suelo (0 = suelo, >0 objeto, <0 hueco)
    private double surfaceTravel;     // m recorridos encima de la superficie actual (si no es el suelo)
    private Double lastGx, lastGy;    // posición en la lectura anterior
    private long mismatchSinceMs;
    private int relocks;              // reajustes por deriva desde que se fijó
    private double lastRelock;        // m del último reajuste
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
        floorLocked = false;   // vuelo nuevo: la nave se detecta otra vez (techo) o con el botón
        floorAnchored = false;
        surface = 0;
        surfaceTravel = 0;
        lastGx = lastGy = null;
        indoor = false;
        roofSinceMs = 0;
        entryX = entryY = null;
        relocks = 0;
        zBaro = height - this.takeoffHeight;
        z = zEffective(now);
        lastSampleMs = now;
        originSet = true;
        cancelTarget(State.PARADO, String.format("Origen fijado: rumbo %.1f°, Z = %.2f m %s", originHeading, z,
                groundFresh(now) ? "sobre el suelo (sensor)"
                        : zFromTakeoff ? "sobre el despegue (SIN sensor de suelo)" : "(SIN sensor de suelo ni referencia de despegue)"));
    }

    public synchronized void onTelemetry(double speedX, double speedY, double headingDeg, double height, long sampleMs) {
        onTelemetry(speedX, speedY, null, headingDeg, height, sampleMs);
    }

    /** Una muestra de telemetría DRC. speedX/speedY según SPEED_FRAME; speedZ de la OSD (NED: negativa = sube). */
    public synchronized void onTelemetry(double speedX, double speedY, Double speedZ, double headingDeg, double height, long sampleMs) {
        double gap = (sampleMs - lastSampleMs) / 1000.0;
        if (originSet && gap > 0.3) {
            // Hueco de telemetría: lo que se movió sin verlo (venía a vmX/vmY y luego frenó al pausarse)
            double t = Math.min(gap, TELEMETRY_STALE_MS / 1000.0 + CMD_TAU) - 0.3;   // los 0,3 s normales se suman abajo
            x += vxO * t;
            y += vyO * t;
        }
        double dt = Math.max(0, Math.min(0.3, gap));
        if (dt > 0) {
            yawRate = 0.5 * yawRate + 0.5 * norm180(headingDeg - heading) / dt;
        }
        heading = headingDeg;

        // Vertical: SOLO lo que le mandamos (orden con retraso). La speed_z del dron no sirve dentro:
        // es la derivada de su propia altura, que deriva (el 1-12, 9 s marcando bajar 0,1 m/s con el suelo a la
        // misma distancia). Lo que el dron se mueva sin mandárselo lo corrige el sensor de abajo.
        double az = 1 - Math.exp(-dt / CMD_TAU);
        vmZ += (lastCh - vmZ) * az;
        vzUsed = vmZ;
        vzDron = speedZ == null ? null : -speedZ;
        climb += vzUsed * dt;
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
        // Distancia libre debajo (con objetos): para la protección de suelo
        ground = (ground == null || !groundFresh(now)) ? g : GROUND_FILTER * ground + (1 - GROUND_FILTER) * g;
        groundAt = now;
        if (originSet) {
            tryAutoAnchor(g, now);
            if (floorAnchored && floorAt == now) {
                return;                            // se acaba de fijar con esta lectura
            }
        }

        // Primera lectura (o tras mucho sin sensor): esta es la referencia del suelo hasta que se fije en la nave
        if (floorLevel == null || now - floorAt > FLOOR_HOLD_MS) {
            floorLevel = climb - g;
            surface = 0;
            surfaceTravel = 0;
            floorAt = now;
            if (originSet) {
                z = climb - floorLevel;
                groundOffset = zBaro - z;
            }
            return;
        }

        // Fuera y dentro igual: se sigue la superficie de debajo (suelo / objeto / hueco)
        {
            double step = lastGx == null ? 0 : Math.hypot(x - lastGx, y - lastGy);
            lastGx = x;
            lastGy = y;
            double zPred = climb - floorLevel;
            double innovFloor = g - zPred;                 // ¿es el suelo?
            double innovSurf = g + surface - zPred;        // ¿sigue la misma superficie?
            boolean steady = steadyReading();
            if (!steady) {
                // pasando un borde: ni corregir ni decidir todavía
            } else if (Math.abs(innovFloor) < OBJ_GATE) {
                floorLevel -= FLOOR_K * innovFloor;        // suelo: corregir poco a poco
                surface = 0;
                surfaceTravel = 0;
            } else if (surface != 0 && Math.abs(innovSurf) < OBJ_GATE) {
                floorLevel -= FLOOR_K * innovSurf;         // mismo objeto: también vale para corregir
                surfaceTravel += step;
                if (surfaceTravel >= RELOCK_DIST) {        // 3 m con la misma diferencia: era el suelo con error
                    floorLevel -= innovFloor;
                    relocks++;
                    lastRelock = innovFloor;
                    message = String.format("Altura reajustada %+.2f m: %.0f m seguidos con la misma diferencia",
                            innovFloor, RELOCK_DIST);
                    surface = 0;
                    surfaceTravel = 0;
                }
            } else {
                surface = zPred - g;                       // salto: superficie nueva (objeto o hueco), la Z no cambia
                surfaceTravel = 0;
            }
            objectSinceMs = surface > 0 ? (objectSinceMs == 0 ? now : objectSinceMs) : 0;
            floorAt = now;
            if (originSet) {
                z = climb - floorLevel;
                groundOffset = zBaro - z;
            }
        }
    }

    /**
     * Fija el suelo de la nave con la lectura actual: desde aquí la Z es absoluta (altura sobre ese suelo).
     * Hacerlo ya dentro, quieto y sobre suelo despejado.
     */
    public synchronized void lockFloor(long now) {
        if (!originSet) {
            throw new IllegalStateException("Fija antes el origen");
        }
        if (!groundFresh(now)) {
            throw new IllegalStateException("El sensor de abajo no está dando lectura: no se puede fijar el suelo");
        }
        indoor = true;
        anchor(now, "manual");
    }

    private void anchor(long now, String how) {
        floorLevel = climb - ground;
        floorAt = now;
        floorLocked = true;
        floorAnchored = true;
        anchorHow = how;
        surface = 0;
        surfaceTravel = 0;
        lastGx = lastGy = null;
        mismatchSinceMs = 0;
        objectSinceMs = 0;
        relocks = 0;
        z = ground;
        groundOffset = zBaro - z;
        message = String.format("Suelo de la nave fijado (%s): Z = %.2f m. Desde aquí la altura es absoluta", how, z);
    }

    /** Lectura del sensor de ARRIBA (hsi up_distance, mm): detecta el techo de la nave. */
    public synchronized void onCeiling(Integer upMm, Boolean work, long now) {
        boolean roof = upMm != null && !Boolean.FALSE.equals(work) && upMm > 100 && upMm / 1000.0 < UP_MAX_VALID;
        ceiling = roof ? upMm / 1000.0 : null;
        if (!roof) {
            roofSinceMs = 0;                       // dentro puede haber huecos sin techo a la vista: no se "sale"
            return;
        }
        if (roofSinceMs == 0) {
            roofSinceMs = now;
        }
        if (originSet && !indoor && now - roofSinceMs >= ROOF_CONFIRM_MS) {
            indoor = true;
            entryX = x;
            entryY = y;
            if (!floorLocked) {
                floorLocked = true;                // desde ya: bordillo, rejilla y objetos no cambian la Z
                mismatchSinceMs = 0;
            }
            message = String.format("Dentro de la nave (techo a %.1f m): fijaré el suelo en la primera parada", ceiling);
        }
    }

    /** La superficie de debajo no está cambiando (no estamos pasando un borde). */
    private boolean steadyReading() {
        int n = recentG.length;
        if (recentN < n) {
            return true;
        }
        double a = 0, b = 0;
        for (int k = 0; k < 3; k++) {
            int i = Math.floorMod(recentN - 1 - k, n), j = Math.floorMod(recentN - 5 - k, n);
            a += recentG[i] - recentC[i];          // lectura sin lo que el dron ha subido o bajado
            b += recentG[j] - recentC[j];
        }
        return Math.abs(a - b) / 3 < STEADY_MAX;
    }

    /** Fija el suelo solo, en la primera parada dentro, lejos de la puerta y sobre lectura estable. */
    private void tryAutoAnchor(double g, long now) {
        recentC[recentN % recentC.length] = climb;
        recentG[recentN++ % recentG.length] = g;
        boolean still = Math.hypot(vxO, vyO) < STILL_SPEED && Math.abs(vzUsed) < STILL_SPEED && Math.abs(yawRate) < 3;
        if (!still) {
            stillSinceMs = 0;
            return;
        }
        if (stillSinceMs == 0) {
            stillSinceMs = now;
        }
        if (!indoor || floorAnchored || entryX == null || recentN < recentG.length) {
            return;
        }
        double mean = 0, var = 0;
        for (double v : recentG) {
            mean += v;
        }
        mean /= recentG.length;
        for (double v : recentG) {
            var += (v - mean) * (v - mean);
        }
        double sd = Math.sqrt(var / recentG.length);
        // Encima de algo (la lectura no cuadra con el suelo que traíamos): esperar a la siguiente parada
        boolean overSomething = surface != 0 || (floorLevel != null && Math.abs(g - (climb - floorLevel)) > ANCHOR_MAX_JUMP);
        if (Math.hypot(x - entryX, y - entryY) >= ANCHOR_MIN_DIST && now - stillSinceMs >= ANCHOR_STILL_MS
                && sd <= ANCHOR_SPREAD && ground != null && ground >= MIN_GROUND && !overSomething) {
            ground = mean;                         // fijar con la media de las últimas lecturas, no con una sola
            anchor(now, "automático");
        }
    }

    /** Altura del objeto que hay justo debajo (0 = suelo; negativo = hueco o lectura larga). */
    private Double objectBelow(long now) {
        if (!groundFresh(now) || floorLevel == null) {
            return null;
        }
        return surface;
    }

    private boolean groundFresh(long now) {
        return ground != null && now - groundAt <= GROUND_STALE_MS;
    }

    /** Z que usa la nave dependiendo de interior o exterior */
    private double zEffective(long now) {
        if (floorLevel != null && now - floorAt <= FLOOR_HOLD_MS) {
            return climb - floorLevel;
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
        // Dentro de la nave, parado: si el dron sube o baja solo, volver a la Z en la que se paró
        if (holdZ != null && floorLocked) {
            double dz = holdZ - zEffective(now);
            if (Math.abs(dz) > HOLD_Z_DEADBAND) {
                return new Command(0, 0, clamp(dz * KP_Z, HOLD_MAX_VZ), 0);
            }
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
        tx = targetX; ty = targetY; tz = targetZ; tyaw = yawDeg == null ? null : norm180(originHeading + yawDeg);   // yaw relativo al origen (0 = hacia X)
        startMs = now;
        nearSinceMs = 0;
        wrongDirSinceMs = 0;
        noMoveSinceMs = 0;
        double legDist = Math.sqrt(Math.pow(targetX - x, 2) + Math.pow(targetY - y, 2) + Math.pow(targetZ - z, 2));
        legMaxMs = 20000 + (long) (3000 * legDist / Math.min(MAX_SPEED, MAX_VZ));
        lastCx = lastCy = lastCh = lastCw = 0;
        boost = 0;
        clearBlock();
        detours = 0;
        dtx = dty = dtx2 = dty2 = null;
        lastAbortRecoverable = false;
        state = State.YENDO;
        message = String.format("Yendo a (%.2f, %.2f, %.2f) yaw %s", tx, ty, tz, yawDeg == null ? "libre" : String.format("%.0f°", norm180(yawDeg)));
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
            if (now - lastSampleMs > TELEMETRY_LOST_MS) {
                return abortRecoverable("Sin telemetría DRC desde hace " + (now - lastSampleMs) / 1000 + " s");
            }
            return pause(now, String.format("Sin telemetría DRC desde hace %.1f s: quieto hasta que vuelva", (now - lastSampleMs) / 1000.0));
        }
        if (now - startMs > Math.min(TIMEOUT_MS, legMaxMs)) {
            return abortRecoverable(String.format("Tiempo máximo (%d s) a %.2f m del destino", Math.min(TIMEOUT_MS, legMaxMs) / 1000, Math.hypot(tx - x, ty - y)));
        }

        z = zEffective(now);

        // ---- Suelo fijado y el sensor no lee: no avanzar a ciegas
        if (floorLocked && now - groundAt > NO_SENSOR_PAUSE_MS) {
            noMoveSinceMs = 0;
            wrongDirSinceMs = 0;
            nearSinceMs = 0;
            startMs += 100;                        // el tiempo en pausa no cuenta
            lastCx = lastCy = lastCh = lastCw = 0;
            message = String.format("Sin lectura del sensor de abajo desde hace %.1f s: en pausa", (now - groundAt) / 1000.0);
            return Command.ZERO;
        }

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

        // ---- Bloqueado: esperar y, si sigue, rodear
        if (lastBlockReportMs != 0 && now - lastBlockReportMs < BLOCK_REPORT_MS) {
            if (blockedSinceMs == 0) {
                blockedSinceMs = now;
            }
            long waited = now - blockedSinceMs;
            if (!blockDetourAllowed) {
                if (waited > BLIND_ABORT_MS) {
                    return abortRecoverable(blockReason);
                }
                return pause(now, String.format("%s: quieto (%.0f s)", blockReason, waited / 1000.0));
            }
            if (waited < OBS_WAIT_MS) {
                return pause(now, String.format("%s: espero %.0f s y si sigue lo rodeo", blockReason, (OBS_WAIT_MS - waited) / 1000.0));
            }
            if (detours >= MAX_DETOURS) {
                return abortRecoverable(String.format("%s: sigue bloqueado tras %d rodeos", blockReason, detours));
            }
            planDetour();
            clearBlock();
        } else if (lastBlockReportMs != 0 && now - lastBlockReportMs >= BLOCK_REPORT_MS) {
            clearBlock();                          // despejado: seguir
        }

        // Destino de este momento: el punto de rodeo si lo hay
        if (dtx != null && Math.hypot(dtx - x, dty - y) < DETOUR_REACHED) {
            dtx = dtx2;                            // siguiente punto del rodeo, o ninguno: al destino
            dty = dty2;
            dtx2 = dty2 = null;
            startMs = now;                         // tiempo del tramo desde aquí
        }
        boolean detouring = dtx != null;
        double gx = detouring ? dtx : tx, gy = detouring ? dty : ty;

        double dx = gx - x, dy = gy - y, dz = tz - z;
        double dH = Math.hypot(dx, dy);
        double speed = Math.hypot(vxO, vyO);        // estimada (informada + modelo): para llegar y frenar
        double speedRep = Math.hypot(vxRep, vyRep);  // la que dice el dron: para las comprobaciones de seguridad
        double yawErr = tyaw == null ? 0 : norm180(tyaw - heading);
        boolean okH = !detouring && dH < ARRIVE_H, okZ = Math.abs(dz) < ARRIVE_Z;

        //  Le mando avanzar y la telemetría no ve movimiento: paramos
        if (Math.hypot(lastCx, lastCy) > NO_MOVE_CMD && speedRep < NO_MOVE_SPEED) {
            if (noMoveSinceMs == 0) noMoveSinceMs = now;
            if (now - noMoveSinceMs > NO_MOVE_MS) {
                // El dron no obedece: lo normal es que su propio sistema de obstáculos lo esté frenando.
                // Ya ha esperado NO_MOVE_MS: rodear directamente.
                noMoveSinceMs = 0;
                if (detours >= MAX_DETOURS) {
                    return abortRecoverable(String.format("El dron no avanza (le frena su propio sistema de obstáculos o algo lo bloquea) tras %d rodeos", detours));
                }
                blockFreeLeft = blockFreeRight = Double.NaN;
                planDetour();
                String m = "El dron no avanza: " + message;
                pause(now, m);
                return Command.ZERO;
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
                    x, y, z, dH, norm180(heading - originHeading)));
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

        message = String.format("%s%s dH=%.2f dZ=%.2f yawErr=%.0f° v=%.2f", state, detouring ? " (rodeando obstáculo)" : "", dH, dz, yawErr, speed);
        return new Command(bx, by, ch, cw);
    }

    /**
     * Bloqueo informado desde fuera (sensores de obstáculos). freeLeft/freeRight: mm libres a cada lado de la
     * dirección de avance (NaN si no se sabe). detourAllowed=false: sin datos (no se rodea a ciegas).
     */
    public synchronized void reportBlocked(String reason, double freeLeftMm, double freeRightMm, boolean detourAllowed, long now) {
        if (isActive()) {
            reportBlockedInternal(reason, freeLeftMm, freeRightMm, detourAllowed, now);
        }
    }

    private void reportBlockedInternal(String reason, double freeLeftMm, double freeRightMm, boolean detourAllowed, long now) {
        lastBlockReportMs = now;
        blockReason = reason;
        blockDetourAllowed = detourAllowed;
        if (!Double.isNaN(freeLeftMm)) blockFreeLeft = freeLeftMm;
        if (!Double.isNaN(freeRightMm)) blockFreeRight = freeRightMm;
    }

    private void clearBlock() {
        blockedSinceMs = 0;
        lastBlockReportMs = 0;
        blockFreeLeft = blockFreeRight = Double.NaN;
    }

    /** Punto de rodeo: apartarse en perpendicular a la dirección del destino, hacia el lado más libre. */
    private void planDetour() {
        double dx = tx - x, dy = ty - y, d = Math.hypot(dx, dy);
        if (d < 1e-3) {
            dx = 1;
            dy = 0;
            d = 1;
        }
        double ux = dx / d, uy = dy / d;
        // izquierda = (uy, -ux), derecha = (-uy, ux)  (x adelante, y derecha)
        boolean preferLeft = Double.isNaN(blockFreeLeft) || Double.isNaN(blockFreeRight) || blockFreeLeft >= blockFreeRight;
        boolean left = (detours % 2 == 0) == preferLeft;      // se alterna de lado en cada intento
        double dist = DETOUR_DISTS[detours];
        double px = x + (left ? uy : -uy) * dist, py = y + (left ? -ux : ux) * dist;
        if (Math.hypot(px, py) > MAX_RADIUS) {
            left = !left;
            px = x + (left ? uy : -uy) * dist;
            py = y + (left ? -ux : ux) * dist;
        }
        dtx = px;
        dty = py;
        double fwd = Math.min(DETOUR_FORWARD, Math.max(0, d - 0.5));   // no pasarse del destino
        if (fwd > 0.3) {
            dtx2 = px + ux * fwd;
            dty2 = py + uy * fwd;
        } else {
            dtx2 = dty2 = null;
        }
        detours++;
        message = String.format("Rodeo %d/%d: me aparto %.1f m a la %s, avanzo %.1f m y sigo", detours, MAX_DETOURS, dist,
                left ? "izquierda" : "derecha", fwd > 0.3 ? fwd : 0);
    }

    /**
     * Dirección en la que QUIERE avanzar ahora (marco del dron, grados, 0 = delante, + = derecha), aunque esté
     * parado esperando: para que la comprobación de obstáculos mire hacia ahí. null si no tiene que avanzar.
     */
    public synchronized Double intendedBodyAngle() {
        if (!isActive() || tx == null) {
            return null;
        }
        double gx = dtx != null ? dtx : tx, gy = dtx != null ? dty : ty;
        double dx = gx - x, dy = gy - y;
        if (Math.hypot(dx, dy) <= FINE_H) {
            return null;
        }
        double d = Math.toRadians(heading - originHeading);
        double bx = dx * Math.cos(d) + dy * Math.sin(d);
        double by = -dx * Math.sin(d) + dy * Math.cos(d);
        return Math.toDegrees(Math.atan2(by, bx));
    }

    /** Quieto sin abortar; el tiempo en pausa no cuenta para el máximo del tramo. */
    private Command pause(long now, String msg) {
        noMoveSinceMs = 0;
        wrongDirSinceMs = 0;
        nearSinceMs = 0;
        startMs += 100;
        lastCx = lastCy = lastCh = lastCw = 0;
        message = msg;
        return Command.ZERO;
    }

    private Command abortRecoverable(String reason) {
        Command c = abort(reason);
        lastAbortRecoverable = true;
        return c;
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
        m.put("z_ref", floorLevel != null && now - floorAt <= FLOOR_HOLD_MS
                ? (floorLocked ? "suelo de la nave (fijado)" : groundFresh(now) ? "suelo (sensor)" : "suelo (estimada: sensor sin lectura)")
                : groundOffset != null ? "altura del dron corregida (sin sensor hace rato)"
                : zFromTakeoff ? "despegue (sin sensor de suelo)" : "origen");
        m.put("ground", ground == null ? null : round(ground));   // distancia libre debajo (con objetos)
        Double obj = objectBelow(now);
        m.put("objeto_debajo", obj == null ? null : round(obj));
        m.put("vz", round(vzUsed));
        m.put("vz_dron", vzDron == null ? null : round(vzDron));
        m.put("nave", !indoor && !floorLocked ? "fuera"
                : !floorAnchored ? "dentro: suelo pendiente de fijar (primera parada)"
                : "dentro: suelo fijado (" + anchorHow + ")");
        m.put("techo", ceiling == null ? null : round(ceiling));
        m.put("suelo_fijado", floorAnchored);
        m.put("rodeos", detours);
        m.put("rodeando", dtx != null);
        m.put("bloqueo", lastBlockReportMs != 0 ? blockReason : null);
        m.put("recuperable", state == State.ABORTADO ? lastAbortRecoverable : null);
        m.put("reajustes", relocks);
        m.put("ultimo_reajuste", relocks == 0 ? null : round(lastRelock));
        m.put("z_dron", round(zBaro));
        m.put("heading", round(heading));                                 // brújula
        m.put("yaw", round(norm180(heading - originHeading)));             // relativo al origen (el que se pide)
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
            m.put("target", java.util.Arrays.asList(round(tx), round(ty), round(tz), tyaw == null ? null : round(norm180(tyaw - originHeading))));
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
        lastAbortRecoverable = false;
        cancelTarget(State.ABORTADO, reason);
        return Command.ZERO;
    }

    private void cancelTarget(State newState, String msg) {
        // Altura a mantener parado: la del destino si ha llegado; si no, en la que esté ahora
        holdZ = !originSet ? null : (newState == State.LLEGADO && tz != null) ? tz : (Double) z;
        tx = ty = tz = tyaw = null;
        dtx = dty = dtx2 = dty2 = null;
        clearBlock();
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