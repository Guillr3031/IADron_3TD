package com.dji.sample.iadron.thermal;

import com.dji.sample.component.oss.service.impl.OssServiceContext;
import com.dji.sample.iadron.config.IadronProperties;
import com.dji.sample.iadron.ia.ShotLog;
import com.dji.sample.iadron.model.CaptureEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.annotation.PreDestroy;
import java.io.InputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * IADron: cada foto TÉRMICA que el Dock sube a MinIO durante el vuelo
 * se descarga y se manda a la IA como "A|<base64 TI>".
 * Corre en su hilo propio
 */
@Slf4j
@Service
public class ThermalForwarder {

    private final IadronProperties properties;
    private final OssServiceContext oss;
    private final ThermalPipeline pipeline;

    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(4), r -> {
        Thread t = new Thread(r, "iadron-thermal-ia");
        t.setDaemon(true);
        return t;
    }, (task, ex) -> {
        // Por si la cola se llena
        if (!ex.isShutdown()) {
            ex.getQueue().poll();
            log.warn("[IADRON-IA] Cola de envío llena: se descarta la foto más antigua");
            ex.getQueue().offer(task);
        }
    });

    private final ShotLog shotLog;

    public ThermalForwarder(IadronProperties properties, OssServiceContext oss, ThermalPipeline pipeline, ShotLog shotLog) {
        this.properties = properties;
        this.oss = oss;
        this.pipeline = pipeline;
        this.shotLog = shotLog;
    }

    public void onCapture(CaptureEvent capture) {
        IadronProperties.Thermal cfg = properties.getThermal();
        if (!cfg.isEnabled() || !Boolean.TRUE.equals(capture.getThermal())
                || !StringUtils.hasText(capture.getObjectKey())) {
            return;
        }
        long arrived = capture.getReceivedAt() > 0 ? capture.getReceivedAt() : System.currentTimeMillis();
        ShotLog.Shot shot = shotLog.match(capture.getGatewaySn(), arrived).orElse(null);
        worker.execute(() -> {
            try (InputStream in = oss.getObject(capture.getBucket(), capture.getObjectKey())) {
                byte[] bytes = in.readAllBytes();
                if (bytes.length == 0) {
                    throw new IllegalStateException("objeto vacío o no encontrado en MinIO");
                }
                long ts = shot != null ? shot.takenAt : arrived;
                pipeline.process(capture.getFileName(), bytes, capture.getPoseAtUpload(), ts, shot);
                shotLog.markSent(capture.getGatewaySn(), shot, System.currentTimeMillis());
                if (cfg.isDeleteAfterSend()) {
                    boolean ok = Boolean.TRUE.equals(oss.deleteObject(capture.getBucket(), capture.getObjectKey()));
                }
            } catch (Exception e) {
                log.warn("[IADRON-IA] No se pudo enviar {} a la IA: {}", capture.getObjectKey(), e.getMessage());
            }
        });
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
    }
}