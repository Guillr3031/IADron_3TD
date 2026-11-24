package com.dji.sample.iadron.nav;

import com.dji.sdk.common.HttpResultResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

/**
 * IADron: ruta de waypoints (Controlador).
 *
 *   POST /iadron/api/v1/devices/{dockSn}/route
 *   POST /iadron/api/v1/devices/{dockSn}/route/stop
 *   GET  /iadron/api/v1/devices/{dockSn}/route
 */
@Slf4j
@RestController
@RequestMapping("/iadron/api/v1/devices/{dockSn}/route")
public class RouteController {

    private final RouteService routes;

    public RouteController(RouteService routes) {
        this.routes = routes;
    }

    @PostMapping
    public HttpResultResponse start(@PathVariable String dockSn, @RequestBody RouteService.RouteParam p) {
        return HttpResultResponse.success(routes.start(dockSn, p));
    }

    @PostMapping("/stop")
    public HttpResultResponse stop(@PathVariable String dockSn) {
        return HttpResultResponse.success(routes.stop(dockSn, "Ruta parada por el usuario"));
    }

    @GetMapping
    public HttpResultResponse status(@PathVariable String dockSn) {
        return HttpResultResponse.success(routes.status(dockSn));
    }

    @ExceptionHandler(RuntimeException.class)
    public HttpResultResponse handle(RuntimeException e) {
        log.warn("[IADRON-RUTA] {}", e.getMessage());
        return HttpResultResponse.error(e.getMessage());
    }
}