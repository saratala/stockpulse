package com.stockpulse.agent.controller;

import com.stockpulse.agent.marketdata.DailyBarService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Official daily bars: status and manual refresh/backfill (the nightly job keeps the last month current). */
@RestController
@RequestMapping("/marketdata/daily")
@RequiredArgsConstructor
public class MarketDataController {

    private static final Set<String> RANGES = Set.of("5d", "1mo", "3mo", "6mo", "1y", "2y", "5y");

    private final DailyBarService bars;

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("refreshing", bars.isRefreshing());
        m.put("lastRefresh", bars.getLastRefresh());
        return m;
    }

    /** Re-downloads {@code range} of daily bars for every ticker in the background (2y takes a few minutes). */
    @PostMapping("/refresh")
    public ResponseEntity<Map<String, Object>> refresh(@RequestParam(defaultValue = "1mo") String range) {
        if (!RANGES.contains(range)) {
            return ResponseEntity.badRequest().body(Map.of("error", "range must be one of " + RANGES));
        }
        if (bars.isRefreshing()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "a refresh is already running"));
        }
        CompletableFuture.runAsync(() -> bars.refreshAll(range));
        return ResponseEntity.accepted().body(Map.of("started", true, "range", range));
    }
}
