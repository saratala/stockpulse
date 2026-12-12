package com.stockpulse.agent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockpulse.agent.gofin.GoFinService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * Company name, classification and fundamentals for a ticker.
 *
 * Sources, in order: Finnhub (profile + metrics), then Yahoo quoteSummary (now mostly
 * refused, see YahooFinanceService), then GoFin's universe (name only). Sector and
 * industry come from GoFin's GICS data for S&P 500 members, which is more precise than
 * Finnhub's single industry label. Nothing is invented: a field no source has is null.
 *
 * Complete results are cached for 24 hours (see CacheConfig); misses and partial results
 * are not, so a ticker skipped for Finnhub quota is retried on the next call.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockInfoService {

    /** How long a scheduler thread may wait for Finnhub quota before moving on. */
    static final Duration QUOTA_WAIT = Duration.ofSeconds(3);

    private final FinnhubDataService finnhub;
    private final YahooFinanceService yahoo;
    private final GoFinService goFin;

    // Only complete results are kept for a day; a name-only fallback (Finnhub quota busy)
    // is retried on the next call instead of hiding the market cap for 24 hours.
    @Cacheable(value = "stock-info", key = "#ticker", unless = "#result == null || #result.marketCap == null")
    public Optional<YahooFinanceService.StockInfo> getStockInfo(String ticker) {
        return lookup(ticker, QUOTA_WAIT);
    }

    /** Uncached lookup with a caller-chosen quota wait, for background backfills. */
    public Optional<YahooFinanceService.StockInfo> lookup(String ticker, Duration quotaWait) {
        Optional<YahooFinanceService.StockInfo> info = finnhub.getStockInfo(ticker, quotaWait)
                .or(() -> yahoo.getStockInfo(ticker))
                .or(() -> fromGoFin(ticker));
        info.ifPresent(i -> applyGics(ticker, i));
        return info;
    }

    private void applyGics(String ticker, YahooFinanceService.StockInfo info) {
        goFin.gicsFor(ticker).ifPresent(gics -> {
            info.setSector(gics.sector());
            if (gics.subIndustry() != null) {
                info.setIndustry(gics.subIndustry());
            }
        });
    }

    /** Last resort: GoFin knows the company name for its ~600 symbols, but no fundamentals. */
    private Optional<YahooFinanceService.StockInfo> fromGoFin(String ticker) {
        return goFin.signalsFor(ticker).flatMap(entry -> {
            JsonNode security = entry.path("security");
            if (!security.isTextual() || security.asText().isBlank()) {
                return Optional.empty();
            }
            YahooFinanceService.StockInfo info = YahooFinanceService.StockInfo.builder()
                    .ticker(ticker)
                    .longName(security.asText())
                    .lastUpdated(LocalDateTime.now())
                    .build();
            JsonNode metrics = entry.path("metrics");
            if (metrics.path("high52w").isNumber()) {
                info.setFiftyTwoWeekHigh(metrics.path("high52w").decimalValue());
            }
            return Optional.of(info);
        });
    }
}
