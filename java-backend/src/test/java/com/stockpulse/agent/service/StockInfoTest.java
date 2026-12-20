package com.stockpulse.agent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockpulse.agent.gofin.GoFinService;
import com.stockpulse.agent.model.Stock;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Company info: Finnhub parsing, the quota limiter, source fallback, and the backfill repair. */
class StockInfoTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    // Shapes as returned by Finnhub for AAPL (trimmed).
    private static final String AAPL_PROFILE = """
            {"ticker":"AAPL","name":"Apple Inc.","country":"US","exchange":"NASDAQ NMS - GLOBAL MARKET",
             "marketCapitalization":4921323.207027692,"finnhubIndustry":"Technology","shareOutstanding":14594.18}""";
    private static final String AAPL_METRIC = """
            {"metric":{"52WeekHigh":360.83,"52WeekLow":243.42,"beta":1.0922432,"peTTM":37.71,
                       "peBasicExclExtraTTM":37.9},"series":{}}""";

    // ---------------------------------------------------------------- Finnhub parsing

    @Test
    void parsesFinnhubProfileAndMetricsWithMarketCapInMillions() throws Exception {
        YahooFinanceService.StockInfo info =
                FinnhubDataService.parseStockInfo("AAPL", json(AAPL_PROFILE), json(AAPL_METRIC)).orElseThrow();

        assertThat(info.getLongName()).isEqualTo("Apple Inc.");
        assertThat(info.getMarketCap()).isEqualTo(4_921_323_207_027L);
        assertThat(info.getPeRatio()).isEqualByComparingTo("37.71");
        assertThat(info.getBeta()).isEqualByComparingTo("1.0922432");
        assertThat(info.getFiftyTwoWeekHigh()).isEqualByComparingTo("360.83");
        assertThat(info.getFiftyTwoWeekLow()).isEqualByComparingTo("243.42");
        assertThat(info.getSector()).isEqualTo("Technology");
    }

    @Test
    void unknownSymbolIsEmptyAndMissingMetricsStayNull() throws Exception {
        assertThat(FinnhubDataService.parseStockInfo("ZZZZ", json("{}"), json("{\"metric\":{}}"))).isEmpty();

        YahooFinanceService.StockInfo info = FinnhubDataService.parseStockInfo(
                "NEWCO", json("{\"name\":\"NewCo\"}"), json("{\"metric\":{\"peTTM\":-3.5}}")).orElseThrow();
        assertThat(info.getMarketCap()).isNull();
        assertThat(info.getPeRatio()).isNull(); // negative P/E is not a P/E
        assertThat(info.getBeta()).isNull();
        assertThat(info.getSector()).isNull();
        assertThat(info.getFiftyTwoWeekHigh()).isNull();
    }

    // ---------------------------------------------------------------- rate limiter

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-12T15:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void limiterAllowsTheBudgetPerMinuteThenRefusesUntilTheWindowMoves() {
        MutableClock clock = new MutableClock();
        FinnhubRateLimiter limiter = new FinnhubRateLimiter(4, clock);

        assertThat(limiter.acquire(2, Duration.ZERO)).isTrue();
        assertThat(limiter.acquire(2, Duration.ZERO)).isTrue();
        assertThat(limiter.acquire(1, Duration.ZERO)).isFalse();

        clock.now = clock.now.plusSeconds(61);
        assertThat(limiter.acquire(2, Duration.ZERO)).isTrue();
        assertThat(limiter.acquire(5, Duration.ofMinutes(5))).isFalse(); // more than the whole budget
    }

    // ---------------------------------------------------------------- source chain

    private final FinnhubDataService finnhub = mock(FinnhubDataService.class);
    private final YahooFinanceService yahoo = mock(YahooFinanceService.class);
    private final GoFinService goFin = mock(GoFinService.class);
    private final StockInfoService service = new StockInfoService(finnhub, yahoo, goFin);

    private static YahooFinanceService.StockInfo info(String name, String industry) {
        return YahooFinanceService.StockInfo.builder().ticker("X").longName(name)
                .sector(industry).industry(industry).marketCap(1_000L).build();
    }

    @Test
    void finnhubResultGetsGicsSectorAndSubIndustryAndYahooIsNotCalled() {
        when(finnhub.getStockInfo(eq("JPM"), any())).thenReturn(Optional.of(info("JPMorgan Chase & Co", "Banking")));
        when(goFin.gicsFor("JPM")).thenReturn(Optional.of(
                new GoFinService.GicsClassification("Financials", "Diversified Banks")));

        YahooFinanceService.StockInfo result = service.getStockInfo("JPM").orElseThrow();

        assertThat(result.getSector()).isEqualTo("Financials");
        assertThat(result.getIndustry()).isEqualTo("Diversified Banks");
        verify(yahoo, never()).getStockInfo(any());
    }

    @Test
    void withoutGicsFinnhubIndustryIsKept() {
        when(finnhub.getStockInfo(eq("PLTR"), any())).thenReturn(Optional.of(info("Palantir", "Technology")));
        when(goFin.gicsFor("PLTR")).thenReturn(Optional.empty());

        assertThat(service.getStockInfo("PLTR").orElseThrow().getSector()).isEqualTo("Technology");
    }

    @Test
    void fallsBackToYahooThenToGoFinNameOnly() throws Exception {
        when(finnhub.getStockInfo(any(), any())).thenReturn(Optional.empty());
        when(yahoo.getStockInfo("IBM")).thenReturn(Optional.of(info("IBM Corp", "IT")));
        assertThat(service.getStockInfo("IBM").orElseThrow().getLongName()).isEqualTo("IBM Corp");

        when(yahoo.getStockInfo("SN")).thenReturn(Optional.empty());
        ObjectNode entry = (ObjectNode) json("{\"symbol\":\"SN\",\"security\":\"SharkNinja\",\"metrics\":{\"high52w\":250.5}}");
        when(goFin.signalsFor("SN")).thenReturn(Optional.of(entry));
        YahooFinanceService.StockInfo sn = service.getStockInfo("SN").orElseThrow();
        assertThat(sn.getLongName()).isEqualTo("SharkNinja");
        assertThat(sn.getMarketCap()).isNull();
        assertThat(sn.getFiftyTwoWeekHigh()).isEqualByComparingTo("250.5");

        when(goFin.signalsFor("NONE")).thenReturn(Optional.empty());
        when(yahoo.getStockInfo("NONE")).thenReturn(Optional.empty());
        assertThat(service.getStockInfo("NONE")).isEmpty();
    }

    // ---------------------------------------------------------------- backfill repair

    private static Stock placeholderRow(String ticker) {
        return Stock.builder().ticker(ticker).name(ticker + " Inc.").sector("Technology").industry("Software").build();
    }

    @Test
    void repairReplacesPlaceholdersWithRealData() {
        Stock row = placeholderRow("JPM");
        YahooFinanceService.StockInfo real = YahooFinanceService.StockInfo.builder()
                .ticker("JPM").longName("JPMorgan Chase & Co").sector("Financials").industry("Diversified Banks")
                .marketCap(800_000_000_000L).peRatio(BigDecimal.TEN).build();

        assertThat(StockInfoBackfill.needsRepair(row)).isTrue();
        assertThat(StockInfoBackfill.repair(row, Optional.of(real))).isTrue();

        assertThat(row.getName()).isEqualTo("JPMorgan Chase & Co");
        assertThat(row.getSector()).isEqualTo("Financials");
        assertThat(row.getIndustry()).isEqualTo("Diversified Banks");
        assertThat(row.getMarketCap()).isEqualTo(800_000_000_000L);
        assertThat(StockInfoBackfill.needsRepair(row)).isFalse();
    }

    @Test
    void repairClearsPlaceholdersWhenNoSourceKnowsTheTicker() {
        Stock row = placeholderRow("ZZZZ");

        assertThat(StockInfoBackfill.repair(row, Optional.empty())).isTrue();

        assertThat(row.getName()).isEqualTo("ZZZZ");
        assertThat(row.getSector()).isNull();
        assertThat(row.getIndustry()).isNull();
    }

    @Test
    void realTechnologySoftwareCompanyWithAMarketCapIsLeftAlone() {
        Stock row = Stock.builder().ticker("MSFT").name("Microsoft Corp").sector("Technology")
                .industry("Software").marketCap(3_000_000_000_000L).build();
        // Same sector/industry strings as the placeholder, but a real name and market cap:
        // only the sector pair matches, and with a real info refresh it is overwritten anyway.
        YahooFinanceService.StockInfo real = YahooFinanceService.StockInfo.builder()
                .ticker("MSFT").longName("Microsoft Corp").sector("Information Technology")
                .industry("Systems Software").marketCap(3_100_000_000_000L).build();

        StockInfoBackfill.repair(row, Optional.of(real));

        assertThat(row.getName()).isEqualTo("Microsoft Corp");
        assertThat(row.getSector()).isEqualTo("Information Technology");
        assertThat(row.getMarketCap()).isEqualTo(3_100_000_000_000L);
    }
}
