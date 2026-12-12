package com.stockpulse.agent.gofin;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Serves GoFin's static radar pages at /api/v1/gofin/site/** so the UI can embed them
 * same-origin. Going through the API means they need the same sign-in as everything
 * else. Spring's resource resolver rejects paths that would leave the folder.
 */
@Configuration
@RequiredArgsConstructor
public class GoFinWebConfig implements WebMvcConfigurer {

    private final GoFinService service;

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String location = service.getPublishDir().toUri().toString();
        registry.addResourceHandler("/gofin/site/**")
                .addResourceLocations(location.endsWith("/") ? location : location + "/")
                // Pages are regenerated in place after each run; always revalidate.
                .setCacheControl(CacheControl.noCache());
    }
}
