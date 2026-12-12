package com.stockpulse.agent.service;

import com.stockpulse.agent.model.Stock;
import com.stockpulse.agent.repository.StockRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Repairs stock rows written while company info was unavailable. Those got placeholder
 * values ("AAPL Inc.", sector "Technology", industry "Software", no market cap). On start-up
 * this walks such rows in the background, within the Finnhub budget, and replaces the
 * placeholders with real data, or clears them when no source knows the ticker.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StockInfoBackfill {

    static final String PLACEHOLDER_SECTOR = "Technology";
    static final String PLACEHOLDER_INDUSTRY = "Software";
    /** Long wait: this runs on its own thread and should share quota, not skip tickers. */
    private static final Duration QUOTA_WAIT = Duration.ofMinutes(2);

    private final StockRepository stockRepository;
    private final StockInfoService stockInfoService;

    @Value("${app.stock-info.backfill-enabled:true}")
    private boolean enabled = true;

    @EventListener(ApplicationReadyEvent.class)
    public void startBackfill() {
        if (!enabled) {
            return;
        }
        Thread worker = new Thread(this::run, "stock-info-backfill");
        worker.setDaemon(true);
        worker.start();
    }

    void run() {
        List<Stock> stale = stockRepository.findAll().stream().filter(StockInfoBackfill::needsRepair).toList();
        if (stale.isEmpty()) {
            return;
        }
        log.info("Stock info backfill: repairing {} stocks with placeholder or missing company info", stale.size());
        int fixed = 0;
        int cleared = 0;
        for (Stock stock : stale) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                Optional<YahooFinanceService.StockInfo> info = stockInfoService.lookup(stock.getTicker(), QUOTA_WAIT);
                if (repair(stock, info)) {
                    stockRepository.save(stock);
                    if (info.isPresent()) {
                        fixed++;
                    } else {
                        cleared++;
                    }
                }
            } catch (Exception e) {
                log.warn("Stock info backfill failed for {}: {}", stock.getTicker(), e.getMessage());
            }
        }
        log.info("Stock info backfill done: {} filled in, {} placeholders cleared, {} unchanged",
                fixed, cleared, stale.size() - fixed - cleared);
    }

    /** A row looks like it was written with placeholders, or never got a market cap. */
    static boolean needsRepair(Stock stock) {
        return hasPlaceholders(stock) || stock.getMarketCap() == null;
    }

    static boolean hasPlaceholders(Stock stock) {
        String ticker = stock.getTicker();
        return (ticker + " Inc.").equals(stock.getName())
                || (PLACEHOLDER_SECTOR.equals(stock.getSector()) && PLACEHOLDER_INDUSTRY.equals(stock.getIndustry()));
    }

    /** Returns true if the row changed. */
    static boolean repair(Stock stock, Optional<YahooFinanceService.StockInfo> info) {
        String before = stock.getName() + "|" + stock.getSector() + "|" + stock.getIndustry() + "|" + stock.getMarketCap();
        if (hasPlaceholders(stock)) {
            // Drop the invented values first so only real data (or nothing) remains.
            if ((stock.getTicker() + " Inc.").equals(stock.getName())) {
                stock.setName(stock.getTicker());
            }
            if (PLACEHOLDER_SECTOR.equals(stock.getSector()) && PLACEHOLDER_INDUSTRY.equals(stock.getIndustry())) {
                stock.setSector(null);
                stock.setIndustry(null);
            }
        }
        info.ifPresent(i -> RealTimeDataService.applyStockInfo(stock, i));
        String after = stock.getName() + "|" + stock.getSector() + "|" + stock.getIndustry() + "|" + stock.getMarketCap();
        return !before.equals(after);
    }
}
