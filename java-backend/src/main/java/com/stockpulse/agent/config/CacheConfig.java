package com.stockpulse.agent.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.cache.RedisCacheManagerBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;

import java.time.Duration;

/**
 * Per-cache TTLs on top of spring.cache.redis.time-to-live (5 minutes).
 *
 * Company info changes rarely and costs two Finnhub calls per ticker (60/minute on the
 * free tier), so it is kept for a day instead of being re-fetched every scheduler cycle.
 */
@Configuration
public class CacheConfig {

    @Bean
    public RedisCacheManagerBuilderCustomizer stockInfoCacheTtl(
            @Value("${app.stock-data.cache.stock-info-ttl:86400}") long stockInfoTtlSeconds) {
        return builder -> builder.withCacheConfiguration("stock-info",
                RedisCacheConfiguration.defaultCacheConfig()
                        .entryTtl(Duration.ofSeconds(stockInfoTtlSeconds))
                        .disableCachingNullValues());
    }
}
