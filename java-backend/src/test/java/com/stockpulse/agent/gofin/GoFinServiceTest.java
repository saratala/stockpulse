package com.stockpulse.agent.gofin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class GoFinServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-11T22:00:00Z");

    @TempDir
    Path publish;
    @TempDir
    Path control;

    private final ObjectMapper mapper = new ObjectMapper();
    private GoFinService service;

    @BeforeEach
    void setUp() {
        service = new GoFinService(publish, control, mapper, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private void runnerStatus(String state, Instant heartbeat) throws IOException {
        write(control.resolve(GoFinService.STATUS_FILE),
                "{\"state\":\"" + state + "\",\"heartbeatAt\":\"" + heartbeat + "\"}");
    }

    private static final String EXPORT = """
            {"schemaVersion":1,"dataAsOf":"2026-12-11","generatedAt":"2026-12-11T21:50:00Z","symbols":{
              "AAPL":{"symbol":"AAPL","security":"Apple","metrics":{"close":100,"changePct":1.5,"rsi":75.2},
                      "radars":{"sma":{"status":"selected","signal":"BOUNCE_UP","direction":"bullish","score":70},
                                "sip":{"rank":3}}},
              "MSFT":{"symbol":"MSFT","security":"Microsoft","metrics":{"close":200,"changePct":-1,"rsi":25},
                      "radars":{"sma":{"status":"selected","signal":"CROSS_DOWN","direction":"bearish","score":80},
                                "sip":{"rank":1},"meme":{"rank":2}}},
              "BRK-B":{"symbol":"BRK-B","security":"Berkshire","metrics":{"close":500,"rsi":50},
                       "radars":{"sma":{"status":"no_trigger"}}}
            }}""";

    @Test
    void navPathsAreMadeRelativeToTheSiteAndEscapesDropped() throws IOException {
        write(publish.resolve(GoFinService.NAV_FILE), """
                [{"id":"sma_radar","title":"SMA Radar","path":"../projects/sma_radar/output/index.html"},
                 {"id":"evil","title":"Evil","path":"../../../etc/passwd"},
                 {"id":"ext","title":"External","path":"https://example.com/x"},
                 {"id":"history","title":"History","items":[
                   {"id":"cup","title":"Cup","path":"../projects/sma_radar/output/cup_handle_backtest.html"}]}]""");

        JsonNode radars = service.radars();

        assertThat(service.radarIds()).containsExactly("sma_radar", "history");
        assertThat(radars.get(0).path("path").asText()).isEqualTo("projects/sma_radar/output/index.html");
        assertThat(radars.get(1).path("items").get(0).path("path").asText())
                .isEqualTo("projects/sma_radar/output/cup_handle_backtest.html");
    }

    @Test
    void statusWithNothingOnDiskReportsUnavailableAndOffline() {
        JsonNode status = service.status();

        assertThat(status.path("available").asBoolean()).isFalse();
        assertThat(status.path("runnerOnline").asBoolean()).isFalse();
        assertThat(status.path("symbolCount").asInt()).isZero();
    }

    @Test
    void runnerIsOfflineWhenHeartbeatIsStaleButRunsGetLonger() throws IOException {
        runnerStatus("idle", NOW.minusSeconds(60));
        assertThat(service.status().path("runnerOnline").asBoolean()).isTrue();

        runnerStatus("idle", NOW.minusSeconds(10 * 60));
        assertThat(service.status().path("runnerOnline").asBoolean()).isFalse();

        runnerStatus("running", NOW.minusSeconds(10 * 60));
        assertThat(service.status().path("runnerOnline").asBoolean()).isTrue();
    }

    @Test
    void requestRunWritesRequestFileOnlyWhenRunnerIsIdleAndOnline() throws IOException {
        assertThat(service.requestRun()).isEqualTo(GoFinService.RunRequestResult.RUNNER_OFFLINE);
        assertThat(control.resolve(GoFinService.REQUEST_FILE)).doesNotExist();

        runnerStatus("running", NOW);
        assertThat(service.requestRun()).isEqualTo(GoFinService.RunRequestResult.ALREADY_RUNNING);
        assertThat(control.resolve(GoFinService.REQUEST_FILE)).doesNotExist();

        runnerStatus("succeeded", NOW);
        assertThat(service.requestRun()).isEqualTo(GoFinService.RunRequestResult.REQUESTED);
        assertThat(control.resolve(GoFinService.REQUEST_FILE)).exists();
    }

    @Test
    void signalsForLooksUpCaseInsensitivelyAndMapsDotShareClasses() throws IOException {
        write(control.resolve(GoFinService.EXPORT_FILE), EXPORT);

        assertThat(service.signalsFor("aapl")).get()
                .satisfies(n -> assertThat(n.path("dataAsOf").asText()).isEqualTo("2026-12-11"));
        assertThat(service.signalsFor("BRK.B")).get()
                .satisfies(n -> assertThat(n.path("symbol").asText()).isEqualTo("BRK-B"));
        assertThat(service.signalsFor("NOPE")).isEmpty();
        assertThat(service.signalsFor("../etc")).isEmpty();
    }

    @Test
    void highlightsRankEachRadar() throws IOException {
        write(control.resolve(GoFinService.EXPORT_FILE), EXPORT);

        JsonNode h = service.highlights(10);

        assertThat(h.path("smaSignals").findValuesAsText("symbol")).containsExactly("MSFT", "AAPL");
        assertThat(h.path("sipLeaders").findValuesAsText("symbol")).containsExactly("MSFT", "AAPL");
        assertThat(h.path("memeLeaders").findValuesAsText("symbol")).containsExactly("MSFT");
        assertThat(h.path("overbought").findValuesAsText("symbol")).containsExactly("AAPL");
        assertThat(h.path("oversold").findValuesAsText("symbol")).containsExactly("MSFT");
        assertThat(h.path("smaSignals").get(0).path("smaSignal").asText()).isEqualTo("CROSS_DOWN");
    }

    @Test
    void exportIsReReadWhenTheRunnerReplacesIt() throws IOException {
        Path file = control.resolve(GoFinService.EXPORT_FILE);
        write(file, EXPORT);
        assertThat(service.status().path("symbolCount").asInt()).isEqualTo(3);

        write(file, "{\"dataAsOf\":\"2026-12-12\",\"symbols\":{\"X\":{\"symbol\":\"X\"}}}");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.from(NOW.plusSeconds(5)));

        assertThat(service.status().path("symbolCount").asInt()).isEqualTo(1);
        assertThat(service.status().path("dataAsOf").asText()).isEqualTo("2026-12-12");
    }
}
