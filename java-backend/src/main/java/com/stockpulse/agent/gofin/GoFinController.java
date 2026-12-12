package com.stockpulse.agent.gofin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/**
 * GoFin market radars inside StockPulse.
 *
 * <ul>
 *   <li>GET  /gofin/status            runner state, data date, radar list</li>
 *   <li>POST /gofin/refresh           ask the runner for a fresh run</li>
 *   <li>GET  /gofin/signals/{ticker}  GoFin metrics and radar results for one symbol</li>
 *   <li>GET  /gofin/highlights        top names per radar, for the dashboard</li>
 *   <li>GET  /gofin/site/**           the GoFin radar pages themselves (see {@link GoFinWebConfig})</li>
 * </ul>
 * All of it sits behind the normal API sign-in.
 */
@RestController
@RequestMapping("/gofin")
@RequiredArgsConstructor
public class GoFinController {

    private final GoFinService service;

    @GetMapping("/status")
    public ObjectNode status() {
        return service.status();
    }

    @PostMapping("/refresh")
    public ResponseEntity<Map<String, String>> refresh() throws IOException {
        return switch (service.requestRun()) {
            case REQUESTED -> ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(Map.of("result", "requested", "message", "GoFin run requested"));
            case ALREADY_RUNNING -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("result", "already_running", "message", "A GoFin run is already in progress"));
            case RUNNER_OFFLINE -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("result", "runner_offline",
                            "message", "The GoFin runner is not running. Start it with: docker compose up -d gofin"));
        };
    }

    @GetMapping("/signals/{ticker}")
    public ResponseEntity<ObjectNode> signals(@PathVariable String ticker) {
        return service.signalsFor(ticker)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/highlights")
    public ObjectNode highlights(@RequestParam(defaultValue = "8") int limit) {
        return service.highlights(limit);
    }
}
