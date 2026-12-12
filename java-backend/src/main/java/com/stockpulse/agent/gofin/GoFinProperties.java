package com.stockpulse.agent.gofin;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Where the GoFin integration finds its files. Bound from {@code app.gofin.*}.
 *
 * The {@code gofin} docker-compose service runs the GoFin pipeline and writes:
 * radar pages into {@code publishDir}, and status / signals export / run requests into
 * {@code controlDir}. This backend only reads them, apart from creating the run-request file.
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.gofin")
public class GoFinProperties {

    /** GoFin's generated static site (its {@code publish/} folder). */
    private String publishDir = "/gofin/publish";

    /** Folder shared with the GoFin runner container. */
    private String controlDir = "/gofin-control";
}
