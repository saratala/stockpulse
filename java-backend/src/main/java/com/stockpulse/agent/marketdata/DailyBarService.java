package com.stockpulse.agent.marketdata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockpulse.agent.signals.Indicators.Series;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Official daily OHLCV bars from Yahoo's chart API, written over the quote-built bars in stock_prices.
 *
 * The real-time updater builds today's bar from 5-minute quote snapshots, so its open is just the
 * first quote seen and a missed day leaves a flat placeholder bar (open = high = low = close).
 * Indicators need real bars, so after each close this job re-downloads the last month for every
 * ticker and upserts it; adjusted_close carries Yahoo's split/dividend-adjusted close.
 *
 * Rows keep the table's convention: one row per trading day at 09:30 New York date, stored as
 * 09:30 UTC (the JVM runs in UTC).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DailyBarService {

    static final ZoneId MARKET_ZONE = ZoneId.of("America/New_York");
    private static final LocalTime BAR_TIME = LocalTime.of(9, 30);
    /** A session's bar is final once the close has settled. */
    private static final LocalTime SESSION_FINAL = LocalTime.of(16, 15);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<String, CachedSeries> cache = new ConcurrentHashMap<>();
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private volatile String lastRefresh = "never";

    private record CachedSeries(LocalDate asOf, Series series) {}

    public record RefreshResult(int tickers, int ok, int failed, int barsWritten, int phantomBarsRemoved) {}

    /** Weekday evenings: pull the last month for every ticker. */
    @Scheduled(cron = "0 30 17 * * MON-FRI", zone = "America/New_York")
    public void scheduledRefresh() {
        refreshAll("1mo");
    }

    /** Refreshes every ticker in the stocks table. {@code range} is a Yahoo range such as 1mo or 2y. */
    public Optional<RefreshResult> refreshAll(String range) {
        if (!refreshing.compareAndSet(false, true)) {
            log.info("Daily bar refresh already running; skipping");
            return Optional.empty();
        }
        try {
            List<String> tickers = jdbc.queryForList("SELECT ticker FROM stocks ORDER BY ticker", String.class);
            if (!tickers.contains("SPY")) {
                ensureStock("SPY", "SPDR S&P 500 ETF Trust", "ETF");
                tickers = new ArrayList<>(tickers);
                tickers.add("SPY");
            }
            int ok = 0, failed = 0, bars = 0, removed = 0;
            for (String t : tickers) {
                try {
                    int[] r = refresh(t, range);
                    bars += r[0];
                    removed += r[1];
                    ok++;
                } catch (Exception e) {
                    failed++;
                    log.warn("Daily bars for {} failed: {}", t, e.getMessage());
                }
                sleep(250); // stay polite to Yahoo
            }
            RefreshResult res = new RefreshResult(tickers.size(), ok, failed, bars, removed);
            lastRefresh = Instant.now() + " range=" + range + " " + res;
            log.info("Daily bar refresh ({}) done: {}", range, res);
            return Optional.of(res);
        } finally {
            refreshing.set(false);
        }
    }

    public boolean isRefreshing() {
        return refreshing.get();
    }

    public String getLastRefresh() {
        return lastRefresh;
    }

    /** @return {bars written, phantom bars removed} */
    public int[] refresh(String ticker, String range) throws Exception {
        List<Bar> bars = fetch(ticker, range);
        if (bars.isEmpty()) return new int[]{0, 0};
        LocalDate today = ZonedDateTime.now(MARKET_ZONE).toLocalDate();
        boolean todayFinal = !ZonedDateTime.now(MARKET_ZONE).toLocalTime().isBefore(SESSION_FINAL);
        List<Object[]> rows = new ArrayList<>();
        for (Bar b : bars) {
            if (b.date.isAfter(today) || (b.date.equals(today) && !todayFinal)) continue;
            double hi = Math.max(b.high, Math.max(b.open, b.close));
            double lo = Math.min(b.low, Math.min(b.open, b.close));
            rows.add(new Object[]{ticker, Timestamp.valueOf(b.date.atTime(BAR_TIME)), b.open, hi, lo, b.close,
                b.volume, b.adjClose});
        }
        if (rows.isEmpty()) return new int[]{0, 0};
        jdbc.batchUpdate("INSERT INTO stock_prices (ticker, date, open, high, low, close, volume, adjusted_close) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (ticker, date) DO UPDATE SET open = EXCLUDED.open, "
            + "high = EXCLUDED.high, low = EXCLUDED.low, close = EXCLUDED.close, volume = EXCLUDED.volume, "
            + "adjusted_close = EXCLUDED.adjusted_close", rows);

        // Daily rows inside the downloaded window that Yahoo doesn't have are days with no session
        // (holidays the quote updater mistook for trading days): remove them.
        Timestamp first = (Timestamp) rows.get(0)[1];
        Timestamp last = (Timestamp) rows.get(rows.size() - 1)[1];
        Set<Timestamp> keep = new HashSet<>();
        rows.forEach(r -> keep.add((Timestamp) r[1]));
        List<Timestamp> existing = jdbc.queryForList("SELECT date FROM stock_prices WHERE ticker = ? AND date BETWEEN ? AND ? "
            + "AND CAST((date AT TIME ZONE 'UTC') AS time) = TIME '09:30:00'", Timestamp.class, ticker, first, last);
        int removed = 0;
        for (Timestamp ts : existing) {
            if (!keep.contains(ts)) {
                removed += jdbc.update("DELETE FROM stock_prices WHERE ticker = ? AND date = ?", ticker, ts);
            }
        }
        cache.remove(ticker);
        return new int[]{rows.size(), removed};
    }

    /**
     * Completed daily bars for {@code ticker}, oldest first, prices adjusted for splits and dividends.
     * Today's row is excluded until the session is final (intraday it is still quote-built).
     * Cached per ticker per day; a refresh of the ticker invalidates it.
     */
    public Series completedSeries(String ticker) {
        ZonedDateTime now = ZonedDateTime.now(MARKET_ZONE);
        LocalDate cutoff = now.toLocalTime().isBefore(SESSION_FINAL) ? now.toLocalDate() : now.toLocalDate().plusDays(1);
        CachedSeries c = cache.get(ticker);
        if (c != null && c.asOf.equals(cutoff)) return c.series;
        Series s = load(ticker, cutoff);
        cache.put(ticker, new CachedSeries(cutoff, s));
        return s;
    }

    private Series load(String ticker, LocalDate before) {
        List<double[]> vals = new ArrayList<>();
        List<LocalDate> dates = new ArrayList<>();
        List<Long> vols = new ArrayList<>();
        jdbc.query("SELECT date, open, high, low, close, volume, adjusted_close FROM stock_prices WHERE ticker = ? "
                + "AND date < ? AND CAST((date AT TIME ZONE 'UTC') AS time) = TIME '09:30:00' ORDER BY date",
            rs -> {
                double close = rs.getDouble("close");
                double adj = rs.getDouble("adjusted_close");
                if (rs.wasNull() || adj <= 0 || close <= 0) adj = close;
                double f = close > 0 ? adj / close : 1;
                dates.add(rs.getTimestamp("date").toLocalDateTime().toLocalDate());
                vals.add(new double[]{rs.getDouble("open") * f, rs.getDouble("high") * f, rs.getDouble("low") * f, adj});
                vols.add(rs.getLong("volume"));
            }, ticker, Timestamp.valueOf(before.atStartOfDay()));
        int n = vals.size();
        LocalDate[] d = dates.toArray(new LocalDate[0]);
        double[] o = new double[n], h = new double[n], l = new double[n], cl = new double[n];
        long[] v = new long[n];
        for (int i = 0; i < n; i++) {
            double[] x = vals.get(i);
            o[i] = x[0]; h[i] = x[1]; l[i] = x[2]; cl[i] = x[3]; v[i] = vols.get(i);
        }
        return new Series(d, o, h, l, cl, v);
    }

    /** The completed series with {@code price} appended as today's provisional bar (if it isn't there yet). */
    public Series seriesWithLivePrice(String ticker, double price, long volume) {
        Series s = completedSeries(ticker);
        LocalDate today = ZonedDateTime.now(MARKET_ZONE).toLocalDate();
        if (s.size() == 0 || !s.dates()[s.last()].isBefore(today) || price <= 0) return s;
        double prev = s.close()[s.last()];
        return s.append(today, prev, Math.max(prev, price), Math.min(prev, price), price, volume);
    }

    private record Bar(LocalDate date, double open, double high, double low, double close, double adjClose, long volume) {}

    private List<Bar> fetch(String ticker, String range) throws Exception {
        String symbol = URLEncoder.encode(ticker.replace('.', '-'), StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://query1.finance.yahoo.com/v8/finance/chart/"
                + symbol + "?range=" + URLEncoder.encode(range, StandardCharsets.UTF_8) + "&interval=1d&events=div%2Csplit"))
            .header("User-Agent", "Mozilla/5.0")
            .timeout(Duration.ofSeconds(20))
            .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        JsonNode result = objectMapper.readTree(resp.body()).path("chart").path("result").path(0);
        JsonNode ts = result.path("timestamp");
        JsonNode q = result.path("indicators").path("quote").path(0);
        JsonNode adj = result.path("indicators").path("adjclose").path(0).path("adjclose");
        List<Bar> out = new ArrayList<>();
        for (int i = 0; i < ts.size(); i++) {
            JsonNode o = q.path("open").path(i), h = q.path("high").path(i), l = q.path("low").path(i),
                c = q.path("close").path(i), v = q.path("volume").path(i), a = adj.path(i);
            if (o.isNull() || h.isNull() || l.isNull() || c.isNull() || c.asDouble() <= 0) continue;
            LocalDate date = Instant.ofEpochSecond(ts.get(i).asLong()).atZone(MARKET_ZONE).toLocalDate();
            double close = c.asDouble();
            out.add(new Bar(date, o.asDouble(), h.asDouble(), l.asDouble(), close,
                a.isMissingNode() || a.isNull() ? close : a.asDouble(), v.isNull() ? 0 : v.asLong()));
        }
        return out;
    }

    private void ensureStock(String ticker, String name, String sector) {
        jdbc.update("INSERT INTO stocks (ticker, name, sector, created_at, updated_at) VALUES (?, ?, ?, now(), now()) "
            + "ON CONFLICT (ticker) DO NOTHING", ticker, name, sector);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
