package com.dji.sample.iadron.ia;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * IADron: registro de disparos. Por cada foto que se ordena se apunta DÓNDE estaba el dron (x, y, z del
 * navegador, sobre el suelo) y CUÁNDO. Cuando la foto llega a MinIO, ThermalForwarder la empareja con su
 * disparo para mandar a la IA la posición real del momento de la foto, y no la del momento en que se sube.
 *
 * Emparejamiento: por orden (FIFO). Con "guardar solo térmica" cada disparo genera UNA foto _T.
 * Los disparos de los que no llega foto en MAX_AGE_MS se descartan para no desincronizar.
 *
 * No depende de nada a propósito, para que no haya dependencias circulares entre beans.
 */
@Component
public class ShotLog {

    static final long MAX_AGE_MS = 120_000;
    static final int MAX_PENDING = 300;

    public static class Shot {
        public final long seq;
        public final long takenAt;
        public final Double x, y, z, heading;
        public final String source;   // "continuas", "suelta", "ruta"

        public Shot(long seq, long takenAt, Double x, Double y, Double z, Double heading, String source) {
            this.seq = seq;
            this.takenAt = takenAt;
            this.x = x;
            this.y = y;
            this.z = z;
            this.heading = heading;
            this.source = source;
        }
    }

    private static class Stats {
        long matched, expired, sent, unmatched;
        long lastUploadLagMs = -1, lastSentLagMs = -1;
    }

    private final Map<String, Deque<Shot>> pending = new ConcurrentHashMap<>();
    private final Map<String, Stats> stats = new ConcurrentHashMap<>();

    public void add(String dockSn, Shot s) {
        Deque<Shot> q = pending.computeIfAbsent(dockSn, k -> new ArrayDeque<>());
        synchronized (q) {
            q.addLast(s);
            while (q.size() > MAX_PENDING) {
                q.pollFirst();
                st(dockSn).expired++;
            }
        }
    }

    /** Disparo correspondiente a una foto que acaba de llegar a MinIO. */
    public Optional<Shot> match(String dockSn, long receivedAt) {
        if (dockSn == null) {
            return Optional.empty();
        }
        Deque<Shot> q = pending.get(dockSn);
        Stats s = st(dockSn);
        if (q == null) {
            s.unmatched++;
            return Optional.empty();
        }
        synchronized (q) {
            while (!q.isEmpty() && receivedAt - q.peekFirst().takenAt > MAX_AGE_MS) {
                q.pollFirst();
                s.expired++;
            }
            Shot shot = q.peekFirst();
            if (shot == null || shot.takenAt > receivedAt) {
                s.unmatched++;
                return Optional.empty();
            }
            q.pollFirst();
            s.matched++;
            s.lastUploadLagMs = receivedAt - shot.takenAt;
            return Optional.of(shot);
        }
    }

    /** La foto de ese disparo ya se mandó a la IA. */
    public void markSent(String dockSn, Shot shot, long sentAt) {
        Stats s = st(dockSn);
        s.sent++;
        if (shot != null) {
            s.lastSentLagMs = sentAt - shot.takenAt;
        }
    }

    public Map<String, Object> stats(String dockSn) {
        Stats s = st(dockSn);
        Deque<Shot> q = pending.get(dockSn);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pendientes_de_llegar", q == null ? 0 : q.size());
        m.put("llegadas_emparejadas", s.matched);
        m.put("llegadas_sin_disparo", s.unmatched);
        m.put("disparos_sin_foto", s.expired);
        m.put("enviadas_ia", s.sent);
        m.put("ultimo_disparo_a_minio_ms", s.lastUploadLagMs);
        m.put("ultimo_disparo_a_ia_ms", s.lastSentLagMs);
        return m;
    }

    private Stats st(String dockSn) {
        return stats.computeIfAbsent(dockSn == null ? "?" : dockSn, k -> new Stats());
    }
}