package com.dji.sample.iadron.ia;

import com.dji.sdk.common.HttpResultResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

/**
 * IADron: fotos térmicas.
 *
 *   POST /iadron/api/v1/devices/{dockSn}/photos/shot                     una foto suelta
 *   POST /iadron/api/v1/devices/{dockSn}/photos/burst/start?intervalMs=2000   fotos continuas
 *   POST /iadron/api/v1/devices/{dockSn}/photos/burst/stop
 *   GET  /iadron/api/v1/devices/{dockSn}/photos/burst                    estado (fotos, errores, retrasos)
 */
@Slf4j
@RestController
@RequestMapping("/iadron/api/v1/devices/{dockSn}/photos")
public class PhotoController {

    private final PhotoBurstService photos;

    public PhotoController(PhotoBurstService photos) {
        this.photos = photos;
    }

    @PostMapping("/shot")
    public HttpResultResponse shot(@PathVariable String dockSn, @RequestParam(required = false) String payload) {
        return HttpResultResponse.success(photos.single(dockSn, payload, "suelta"));
    }

    @PostMapping("/burst/start")
    public HttpResultResponse start(@PathVariable String dockSn, @RequestParam(required = false) Long intervalMs,
                                    @RequestParam(required = false) String payload) {
        return HttpResultResponse.success(photos.start(dockSn, intervalMs, payload));
    }

    @PostMapping("/burst/stop")
    public HttpResultResponse stop(@PathVariable String dockSn) {
        return HttpResultResponse.success(photos.stop(dockSn, "Parado por el usuario"));
    }

    @GetMapping("/burst")
    public HttpResultResponse status(@PathVariable String dockSn) {
        return HttpResultResponse.success(photos.status(dockSn));
    }

    @ExceptionHandler(RuntimeException.class)
    public HttpResultResponse handle(RuntimeException e) {
        log.warn("[IADRON-FOTO] {}", e.getMessage());
        return HttpResultResponse.error(e.getMessage());
    }
}