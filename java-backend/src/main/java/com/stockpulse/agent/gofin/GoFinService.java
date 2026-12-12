package com.stockpulse.agent.gofin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.stream.StreamSupport;

/**
 * Reads what the GoFin runner produces (status, signals export, radar nav) and asks it
 * for runs. All state lives in files, so this service works whether or not the runner
 * container is up; it just reports the runner as offline.
 */
@Slf4j
@Service
public class GoFinService {

    static final String STATUS_FILE = "status.json";
    static final String REQUEST_FILE = "run-request";
    static final String EXPORT_FILE = "export/gofin_signals.json";
    static final String NAV_FILE = "spa/nav.json";

    /** Runner writes a heartbeat every minute while idle. */
    static final Duration IDLE_HEARTBEAT_TIMEOUT = Duration.ofMinutes(3);
    /** During a run it does not, so allow for a long run before calling it dead. */
    static final Duration RUNNING_HEARTBEAT_TIMEOUT = Duration.ofMinutes(60);

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final Path publishDir;
    private final Path controlDir;
    private final ObjectMapper mapper;
    private final Clock clock;

    private volatile CachedJson cachedExport;

    @Autowired
    public GoFinService(GoFinProperties properties, ObjectMapper mapper) {
        this(Paths.get(properties.getPublishDir()), Paths.get(properties.getControlDir()), mapper, Clock.systemUTC());
    }

    GoFinService(Path publishDir, Path controlDir, ObjectMapper mapper, Clock clock) {
        this.publishDir = publishDir.toAbsolutePath().normalize();
        this.controlDir = controlDir.toAbsolutePath().normalize();
        this.mapper = mapper;
        this.clock = clock;
    }

    public Path getPublishDir() {
        return publishDir;
    }

    // ------------------------------------------------------------------ status

    /** Everything the Radars page needs: runner state, data freshness, and the radar list. */
    public ObjectNode status() {
        ObjectNode result = NODES.objectNode();
        JsonNode runner = readJson(controlDir.resolve(STATUS_FILE)).orElse(null);
        Optional<JsonNode> export = export();
        ArrayNode radars = radars();

        boolean online = isRunnerOnline(runner);
        result.put("available", radars.size() > 0);
        result.put("runnerOnline", online);
        result.put("runRequested", Files.exists(controlDir.resolve(REQUEST_FILE)));
        result.set("runner", runner == null ? NODES.nullNode() : runner);
        result.set("dataAsOf", export.map(e -> e.path("dataAsOf")).orElse(NODES.nullNode()));
        result.set("generatedAt", export.map(e -> e.path("generatedAt")).orElse(NODES.nullNode()));
        result.put("symbolCount", export.map(e -> e.path("symbols").size()).orElse(0));
        result.set("radars", radars);
        return result;
    }

    boolean isRunnerOnline(JsonNode runner) {
        if (runner == null) {
            return false;
        }
        Instant beat = parseInstant(runner.path("heartbeatAt").asText(null));
        if (beat == null) {
            return false;
        }
        Duration limit = "running".equals(runner.path("state").asText())
                ? RUNNING_HEARTBEAT_TIMEOUT : IDLE_HEARTBEAT_TIMEOUT;
        return Duration.between(beat, clock.instant()).compareTo(limit) <= 0;
    }

    /**
     * Radar list from GoFin's nav.json, with paths made relative to the site root
     * ("../projects/x/output/index.html" becomes "projects/x/output/index.html").
     * Groups keep their "items".
     */
    public ArrayNode radars() {
        ArrayNode out = NODES.arrayNode();
        JsonNode nav = readJson(publishDir.resolve(NAV_FILE)).orElse(null);
        if (nav == null || !nav.isArray()) {
            return out;
        }
        for (JsonNode entry : nav) {
            ObjectNode mapped = mapNavEntry(entry);
            if (mapped != null) {
                out.add(mapped);
            }
        }
        return out;
    }

    private ObjectNode mapNavEntry(JsonNode entry) {
        String id = entry.path("id").asText("");
        if (id.isBlank()) {
            return null;
        }
        ObjectNode mapped = NODES.objectNode();
        mapped.put("id", id);
        mapped.put("title", entry.path("title").asText(id));
        if (entry.has("items")) {
            ArrayNode items = mapped.putArray("items");
            for (JsonNode item : entry.path("items")) {
                ObjectNode child = mapNavEntry(item);
                if (child != null) {
                    items.add(child);
                }
            }
            return mapped;
        }
        String path = sitePath(entry.path("path").asText(""));
        if (path == null) {
            return null;
        }
        mapped.put("path", path);
        return mapped;
    }

    /** Normalizes a nav path to one inside the publish folder, or null if it escapes it. */
    static String sitePath(String navPath) {
        if (navPath == null || navPath.isBlank() || navPath.contains("://")) {
            return null;
        }
        Path resolved = Paths.get("/site/spa").resolve(navPath).normalize();
        if (!resolved.startsWith("/site/")) {
            return null;
        }
        return Paths.get("/site").relativize(resolved).toString().replace('\\', '/');
    }

    // ------------------------------------------------------------------ run requests

    public enum RunRequestResult { REQUESTED, ALREADY_RUNNING, RUNNER_OFFLINE }

    /** Asks the runner for a run by creating the request file it polls for. */
    public RunRequestResult requestRun() throws IOException {
        JsonNode runner = readJson(controlDir.resolve(STATUS_FILE)).orElse(null);
        if (!isRunnerOnline(runner)) {
            return RunRequestResult.RUNNER_OFFLINE;
        }
        if ("running".equals(runner.path("state").asText())) {
            return RunRequestResult.ALREADY_RUNNING;
        }
        Files.writeString(controlDir.resolve(REQUEST_FILE), clock.instant().toString(), StandardCharsets.UTF_8);
        log.info("GoFin run requested");
        return RunRequestResult.REQUESTED;
    }

    // ------------------------------------------------------------------ signals

    /** GoFin data for one symbol, or empty if GoFin does not cover it. */
    public Optional<ObjectNode> signalsFor(String ticker) {
        String symbol = normalizeTicker(ticker);
        if (symbol == null) {
            return Optional.empty();
        }
        return export().flatMap(root -> {
            JsonNode entry = root.path("symbols").path(symbol);
            if (!entry.isObject()) {
                // GoFin uses Yahoo's dash for share classes (BRK-B); StockPulse may use a dot.
                entry = root.path("symbols").path(symbol.replace('.', '-'));
            }
            if (!entry.isObject()) {
                return Optional.empty();
            }
            ObjectNode copy = ((ObjectNode) entry).deepCopy();
            copy.set("dataAsOf", root.path("dataAsOf"));
            return Optional.of(copy);
        });
    }

    /** GICS sector and sub-industry, from GoFin's S&P 500 list. */
    public record GicsClassification(String sector, String subIndustry) { }

    /** GICS classification for an S&P 500 member GoFin covers; empty otherwise. */
    public Optional<GicsClassification> gicsFor(String ticker) {
        return signalsFor(ticker)
                .map(entry -> entry.path("gics"))
                .filter(gics -> gics.hasNonNull("sector") && !gics.path("sector").asText().isBlank())
                .map(gics -> new GicsClassification(
                        gics.path("sector").asText(),
                        gics.hasNonNull("subIndustry") ? gics.path("subIndustry").asText() : null));
    }

    static String normalizeTicker(String ticker) {
        if (ticker == null) {
            return null;
        }
        String symbol = ticker.trim().toUpperCase(Locale.ROOT);
        return symbol.matches("[A-Z0-9][A-Z0-9.\\-]{0,14}") ? symbol : null;
    }

    /** Today's standout names across radars, for the dashboard. */
    public ObjectNode highlights(int limit) {
        int n = Math.max(1, Math.min(limit, 50));
        ObjectNode result = NODES.objectNode();
        Optional<JsonNode> export = export();
        result.set("dataAsOf", export.map(e -> e.path("dataAsOf")).orElse(NODES.nullNode()));
        List<JsonNode> symbols = export
                .map(e -> StreamSupport.stream(e.path("symbols").spliterator(), false).toList())
                .orElse(List.of());

        result.set("smaSignals", pick(symbols,
                s -> "selected".equals(s.path("radars").path("sma").path("status").asText()),
                Comparator.comparingDouble((JsonNode s) -> s.path("radars").path("sma").path("score").asDouble()).reversed(),
                n));
        result.set("sipLeaders", pick(symbols,
                s -> s.path("radars").path("sip").path("rank").isNumber(),
                Comparator.comparingInt(s -> s.path("radars").path("sip").path("rank").asInt()),
                n));
        result.set("memeLeaders", pick(symbols,
                s -> s.path("radars").path("meme").path("rank").isNumber(),
                Comparator.comparingInt(s -> s.path("radars").path("meme").path("rank").asInt()),
                n));
        ToDoubleFunction<JsonNode> rsi = s -> s.path("metrics").path("rsi").asDouble();
        result.set("overbought", pick(symbols,
                s -> s.path("metrics").path("rsi").isNumber() && rsi.applyAsDouble(s) >= 70,
                Comparator.comparingDouble(rsi).reversed(), n));
        result.set("oversold", pick(symbols,
                s -> s.path("metrics").path("rsi").isNumber() && rsi.applyAsDouble(s) <= 30,
                Comparator.comparingDouble(rsi), n));
        return result;
    }

    private static ArrayNode pick(List<JsonNode> symbols, Predicate<JsonNode> filter,
                                  Comparator<JsonNode> order, int limit) {
        ArrayNode out = NODES.arrayNode();
        symbols.stream().filter(filter).sorted(order).limit(limit).forEach(s -> out.add(summary(s)));
        return out;
    }

    /** Compact row: identity, price move, and each radar's headline field. */
    private static ObjectNode summary(JsonNode s) {
        ObjectNode row = NODES.objectNode();
        row.set("symbol", s.path("symbol"));
        row.set("security", s.path("security"));
        JsonNode m = s.path("metrics");
        row.set("close", m.path("close"));
        row.set("changePct", m.path("changePct"));
        row.set("rsi", m.path("rsi"));
        JsonNode radars = s.path("radars");
        JsonNode sma = radars.path("sma");
        if ("selected".equals(sma.path("status").asText())) {
            row.set("smaSignal", sma.path("signal"));
            row.set("smaDirection", sma.path("direction"));
            row.set("smaScore", sma.path("score"));
        }
        if (radars.path("sip").has("rank")) {
            row.set("sipRank", radars.path("sip").path("rank"));
        }
        if (radars.path("meme").has("rank")) {
            row.set("memeRank", radars.path("meme").path("rank"));
        }
        return row;
    }

    // ------------------------------------------------------------------ files

    /** Parsed signals export, re-read only when the runner replaces the file. */
    Optional<JsonNode> export() {
        Path file = controlDir.resolve(EXPORT_FILE);
        try {
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            FileTime modified = Files.getLastModifiedTime(file);
            long size = Files.size(file);
            CachedJson cached = cachedExport;
            if (cached != null && cached.modified().equals(modified) && cached.size() == size) {
                return Optional.of(cached.root());
            }
            JsonNode root = mapper.readTree(file.toFile());
            cachedExport = new CachedJson(modified, size, root);
            return Optional.of(root);
        } catch (IOException e) {
            log.warn("Could not read GoFin export {}: {}", file, e.getMessage());
            CachedJson cached = cachedExport;
            return cached == null ? Optional.empty() : Optional.of(cached.root());
        }
    }

    private Optional<JsonNode> readJson(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readTree(file.toFile()));
        } catch (IOException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
            return Optional.empty();
        }
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private record CachedJson(FileTime modified, long size, JsonNode root) { }

    // visible for tests
    List<String> radarIds() {
        List<String> ids = new ArrayList<>();
        radars().forEach(r -> ids.add(r.path("id").asText()));
        return ids;
    }
}
