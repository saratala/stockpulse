package com.stockpulse.agent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockpulse.agent.model.NewsArticle;
import com.stockpulse.agent.model.SentimentScore;
import com.stockpulse.agent.repository.SentimentScoreRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class LLMSentimentService {
    
    private final SentimentScoreRepository sentimentScoreRepository;
    private final ObjectMapper objectMapper;
    
    @Value("${app.llm.openai.api-key:}")
    private String openaiApiKey;
    
    @Value("${app.llm.anthropic.api-key:}")
    private String anthropicApiKey;
    
    @Value("${app.llm.enabled:true}")
    private boolean llmEnabled;
    
    @Value("${app.llm.provider:openai}")
    private String llmProvider;

    @Value("${app.llm.openai.model:gpt-4o-mini}")
    private String openaiModel;

    @Value("${app.llm.anthropic.model:claude-haiku-5-5}")
    private String anthropicModel;

    @Value("${app.llm.ollama.base-url:http://host.docker.internal:11434}")
    private String ollamaBaseUrl;

    @Value("${app.llm.ollama.model:qwen2.5:7b}")
    private String ollamaModel;

    @Value("${app.llm.ollama.timeout-seconds:120}")
    private int ollamaTimeoutSeconds;

    static final Duration LLM_UNREACHABLE_BACKOFF = Duration.ofMinutes(5);

    /** How long one batch may keep starting new articles; the rest wait for the next run. */
    static final Duration BATCH_TIME_LIMIT = Duration.ofMinutes(5);

    @Value("${app.llm.max-parallel-requests:2}")
    private int maxParallelRequests;

    /**
     * Bounded pool for LLM calls. A local model answers one request at a time, so flooding it
     * (previously: every article at once on the common pool) only builds a queue that outlives
     * the batch and starves the next run.
     */
    private volatile ExecutorService llmExecutor;

    private ExecutorService llmExecutor() {
        if (llmExecutor == null) {
            synchronized (this) {
                if (llmExecutor == null) {
                    llmExecutor = Executors.newFixedThreadPool(Math.max(1, maxParallelRequests), r -> {
                        Thread t = new Thread(r, "llm-sentiment");
                        t.setDaemon(true);
                        return t;
                    });
                }
            }
        }
        return llmExecutor;
    }

    @jakarta.annotation.PreDestroy
    void shutdownExecutor() {
        if (llmExecutor != null) {
            llmExecutor.shutdownNow();
        }
    }

    /** Billing/auth/model errors repeat on every article; pause LLM calls instead of failing 1000s of times. */
    static final Duration LLM_ERROR_BACKOFF = Duration.ofHours(1);
    static final Duration LLM_RATE_LIMIT_BACKOFF = Duration.ofMinutes(1);
    private volatile Instant llmBlockedUntil = Instant.EPOCH;
    
    private final WebClient webClient = WebClient.builder()
            .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(10 * 1024 * 1024))
            .build();
    
    /**
     * Analyze sentiment for a single news article
     */
    public SentimentScore analyzeSentiment(NewsArticle article) {
        log.debug("Analyzing sentiment for article: {}", article.getTitle());
        
        if (!llmEnabled) {
            log.debug("LLM is disabled, using fallback sentiment analysis");
            return analyzeSentimentFallback(article);
        }
        if (Instant.now().isBefore(llmBlockedUntil)) {
            return analyzeSentimentFallback(article);
        }
        
        try {
            switch (llmProvider.toLowerCase()) {
                case "openai":
                    return analyzeWithOpenAI(article);
                case "anthropic":
                    return analyzeWithAnthropic(article);
                case "ollama":
                    return analyzeWithOllama(article);
                default:
                    log.warn("Unknown LLM provider: {}, using fallback", llmProvider);
                    return analyzeSentimentFallback(article);
            }
        } catch (Exception e) {
            log.error("Error analyzing sentiment with LLM, using fallback", e);
            return analyzeSentimentFallback(article);
        }
    }
    
    private SentimentScore analyzeWithOpenAI(NewsArticle article) {
        try {
            String prompt = buildSentimentPrompt(article);
            
            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("model", openaiModel);
            requestBody.put("messages", List.of(
                Map.of("role", "system", "content", "You are a financial sentiment analyzer. Analyze the sentiment of financial news articles and return a JSON response with sentiment score (-1 to 1) and confidence (0 to 1)."),
                Map.of("role", "user", "content", prompt)
            ));
            requestBody.put("max_tokens", 150);
            requestBody.put("temperature", 0.1);
            requestBody.put("response_format", Map.of("type", "json_object"));
            
            String response = webClient.post()
                    .uri("https://api.openai.com/v1/chat/completions")
                    .header("Authorization", "Bearer " + openaiApiKey)
                    .header("Content-Type", "application/json")
                    .body(Mono.just(requestBody), Map.class)
                    .retrieve()
                    .bodyToMono(String.class)
                    .timeout(java.time.Duration.ofSeconds(30))
                    .block();
            
            return parseOpenAIResponse(response, article);
            
        } catch (WebClientResponseException e) {
            handleProviderError("OpenAI", openaiModel, e);
            return analyzeSentimentFallback(article);
        } catch (Exception e) {
            log.warn("OpenAI sentiment call failed for '{}': {}", article.getTitle(), e.toString());
            return analyzeSentimentFallback(article);
        }
    }
    
    private SentimentScore analyzeWithAnthropic(NewsArticle article) {
        try {
            String prompt = buildSentimentPrompt(article);
            
            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("model", anthropicModel);
            // Current Claude models think adaptively by default; low effort keeps a one-line
            // classification cheap, and the headroom keeps thinking from truncating the JSON.
            requestBody.put("max_tokens", 1024);
            requestBody.put("output_config", Map.of("effort", "low"));
            requestBody.put("messages", List.of(
                Map.of("role", "user", "content", prompt)
            ));
            
            String response = webClient.post()
                    .uri("https://api.anthropic.com/v1/messages")
                    .header("x-api-key", anthropicApiKey)
                    .header("Content-Type", "application/json")
                    .header("anthropic-version", "2023-06-01")
                    .body(Mono.just(requestBody), Map.class)
                    .retrieve()
                    .bodyToMono(String.class)
                    .timeout(java.time.Duration.ofSeconds(30))
                    .block();
            
            return parseAnthropicResponse(response, article);
            
        } catch (WebClientResponseException e) {
            handleProviderError("Anthropic", anthropicModel, e);
            return analyzeSentimentFallback(article);
        } catch (Exception e) {
            log.warn("Anthropic sentiment call failed for '{}': {}", article.getTitle(), e.toString());
            return analyzeSentimentFallback(article);
        }
    }
    
    /**
     * Local model served by Ollama (https://github.com/ollama/ollama/blob/main/docs/api.md).
     * Requests queue on the local GPU, hence the longer timeout.
     */
    private SentimentScore analyzeWithOllama(NewsArticle article) {
        try {
            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("model", ollamaModel);
            requestBody.put("stream", false);
            requestBody.put("format", "json");
            requestBody.put("think", false);
            requestBody.put("options", Map.of("temperature", 0.1, "num_predict", 200));
            requestBody.put("messages", List.of(
                Map.of("role", "system", "content", "You are a financial sentiment analyzer. Analyze the sentiment of financial news articles and return a JSON response with sentiment score (-1 to 1) and confidence (0 to 1)."),
                Map.of("role", "user", "content", buildSentimentPrompt(article))
            ));

            String response = webClient.post()
                    .uri(ollamaBaseUrl.replaceAll("/+$", "") + "/api/chat")
                    .header("Content-Type", "application/json")
                    .body(Mono.just(requestBody), Map.class)
                    .retrieve()
                    .bodyToMono(String.class)
                    .timeout(Duration.ofSeconds(ollamaTimeoutSeconds))
                    .block();

            JsonNode content = objectMapper.readTree(response).path("message").path("content");
            if (content.isTextual()) {
                return parseSentimentFromContent(content.asText(), article);
            }
            log.warn("Ollama returned no message content for '{}'", article.getTitle());
            return analyzeSentimentFallback(article);

        } catch (WebClientResponseException e) {
            handleProviderError("Ollama", ollamaModel, e);
            return analyzeSentimentFallback(article);
        } catch (WebClientRequestException e) {
            pauseLlm(LLM_UNREACHABLE_BACKOFF, "Ollama is not reachable at " + ollamaBaseUrl + " (" + e.getMostSpecificCause().getMessage() + ")");
            return analyzeSentimentFallback(article);
        } catch (Exception e) {
            log.warn("Ollama sentiment call failed for '{}': {}", article.getTitle(), e.toString());
            return analyzeSentimentFallback(article);
        }
    }

    /**
     * Errors such as an unknown model (404), a bad key (401/403) or an exhausted balance (429
     * insufficient_quota) fail identically for every article, so pause LLM calls and warn once.
     */
    private void handleProviderError(String provider, String model, WebClientResponseException e) {
        int status = e.getStatusCode().value();
        String body = e.getResponseBodyAsString();
        boolean quota = status == 429 && (body.contains("insufficient_quota") || body.contains("credit_balance"));
        Duration pause;
        if (status == 401 || status == 403 || status == 404 || quota) {
            pause = LLM_ERROR_BACKOFF;
        } else if (status == 429 || status == 529) {
            pause = LLM_RATE_LIMIT_BACKOFF;
        } else {
            log.warn("{} sentiment call failed with HTTP {} (model {})", provider, status, model);
            return;
        }
        String detail = body.length() > 300 ? body.substring(0, 300) : body;
        pauseLlm(pause, String.format("%s returned HTTP %d for model %s. Response: %s",
                provider, status, model, detail.replaceAll("\\s+", " ")));
    }

    private void pauseLlm(Duration pause, String reason) {
        if (Instant.now().isAfter(llmBlockedUntil)) {
            log.warn("{}; using keyword sentiment for {} min", reason, Math.max(1, pause.toMinutes()));
        }
        llmBlockedUntil = Instant.now().plus(pause);
    }

    private String buildSentimentPrompt(NewsArticle article) {
        return String.format("""
            Analyze the sentiment of this financial news article for stock ticker %s:
            
            Title: %s
            Content: %s
            
            Please provide your analysis in the following JSON format:
            {
                "sentiment_score": <number between -1 and 1, where -1 is very negative, 0 is neutral, 1 is very positive>,
                "confidence": <number between 0 and 1, where 0 is not confident, 1 is very confident>,
                "reasoning": "<brief explanation of the sentiment analysis>"
            }
            
            Focus on how this news might affect the stock price and investor sentiment.
            """, 
            article.getTicker(), 
            article.getTitle(), 
            article.getContent()
        );
    }
    
    private SentimentScore parseOpenAIResponse(String response, NewsArticle article) {
        try {
            JsonNode root = objectMapper.readTree(response);
            JsonNode choices = root.get("choices");
            
            if (choices != null && choices.isArray() && choices.size() > 0) {
                String content = choices.get(0).get("message").get("content").asText();
                return parseSentimentFromContent(content, article);
            }
            
        } catch (Exception e) {
            log.error("Error parsing OpenAI response for article: {}", article.getTitle(), e);
        }
        
        return analyzeSentimentFallback(article);
    }
    
    private SentimentScore parseAnthropicResponse(String response, NewsArticle article) {
        try {
            JsonNode root = objectMapper.readTree(response);
            JsonNode content = root.get("content");
            
            // The response may start with a thinking block; use the first text block.
            if (content != null && content.isArray()) {
                for (JsonNode block : content) {
                    if ("text".equals(block.path("type").asText()) && block.hasNonNull("text")) {
                        return parseSentimentFromContent(block.get("text").asText(), article);
                    }
                }
            }
            
        } catch (Exception e) {
            log.error("Error parsing Anthropic response for article: {}", article.getTitle(), e);
        }
        
        return analyzeSentimentFallback(article);
    }
    
    private SentimentScore parseSentimentFromContent(String content, NewsArticle article) {
        try {
            // Try to extract JSON from the content
            int jsonStart = content.indexOf('{');
            int jsonEnd = content.lastIndexOf('}');
            
            if (jsonStart != -1 && jsonEnd != -1) {
                String jsonStr = content.substring(jsonStart, jsonEnd + 1);
                JsonNode sentimentJson = objectMapper.readTree(jsonStr);
                
                double sentimentScore = sentimentJson.get("sentiment_score").asDouble();
                double confidence = sentimentJson.get("confidence").asDouble();
                String reasoning = sentimentJson.has("reasoning") ? 
                    sentimentJson.get("reasoning").asText() : "LLM analysis";
                
                return SentimentScore.builder()
                        .ticker(article.getTicker())
                        .newsArticleId(article.getId())
                        .sentimentScore(BigDecimal.valueOf(sentimentScore))
                        .confidence(BigDecimal.valueOf(confidence))
                        .reasoning(reasoning)
                        .analysisProvider("LLM-" + llmProvider)
                        .publishedAt(article.getPublishedAt())
                        .polarity(calculatePolarity(sentimentScore))
                        .source("LLM Analysis")
                        .build();
            }
            
        } catch (Exception e) {
            log.error("Error parsing sentiment JSON from content: {}", content, e);
        }
        
        return analyzeSentimentFallback(article);
    }
    
    /**
     * Fallback sentiment analysis using keyword-based approach
     */
    private SentimentScore analyzeSentimentFallback(NewsArticle article) {
        log.debug("Using fallback sentiment analysis for article: {}", article.getTitle());
        
        String text = (article.getTitle() + " " + article.getContent()).toLowerCase();
        
        // Define sentiment keywords
        String[] positiveWords = {
            "profit", "gain", "up", "rise", "boost", "growth", "increase", "positive", 
            "bull", "rally", "surge", "outperform", "beat", "strong", "good", "excellent",
            "upgrade", "buy", "recommend", "bullish", "optimistic", "recovery", "expansion"
        };
        
        String[] negativeWords = {
            "loss", "down", "fall", "drop", "decline", "negative", "bear", "crash", 
            "plunge", "underperform", "miss", "weak", "bad", "poor", "downgrade", 
            "sell", "bearish", "pessimistic", "recession", "bankruptcy", "layoff"
        };
        
        int positiveCount = 0;
        int negativeCount = 0;
        
        for (String word : positiveWords) {
            if (text.contains(word)) {
                positiveCount++;
            }
        }
        
        for (String word : negativeWords) {
            if (text.contains(word)) {
                negativeCount++;
            }
        }
        
        // Calculate sentiment score
        double sentimentScore = 0.0;
        double confidence = 0.5;
        
        if (positiveCount > negativeCount) {
            sentimentScore = Math.min(1.0, (double) positiveCount / (positiveCount + negativeCount));
            confidence = 0.6;
        } else if (negativeCount > positiveCount) {
            sentimentScore = Math.max(-1.0, -((double) negativeCount / (positiveCount + negativeCount)));
            confidence = 0.6;
        }
        
        return SentimentScore.builder()
                .ticker(article.getTicker())
                .newsArticleId(article.getId())
                .sentimentScore(BigDecimal.valueOf(sentimentScore))
                .confidence(BigDecimal.valueOf(confidence))
                .reasoning("Keyword-based sentiment analysis")
                .analysisProvider("fallback")
                .publishedAt(article.getPublishedAt())
                .polarity(calculatePolarity(sentimentScore))
                .source("Keyword Analysis")
                .build();
    }
    
    /**
     * Analyze sentiment for multiple articles
     */
    public List<SentimentScore> analyzeSentimentBatch(List<NewsArticle> articles) {
        log.info("Analyzing sentiment for {} articles", articles.size());
        
        // Articles not started before the deadline are skipped (null) and stay unscored, so the
        // next scheduled run picks them up instead of piling more requests onto the model.
        Instant deadline = Instant.now().plus(BATCH_TIME_LIMIT);
        List<CompletableFuture<SentimentScore>> futures = articles.stream()
                .map(article -> CompletableFuture.supplyAsync(
                        () -> Instant.now().isAfter(deadline) ? null : analyzeSentiment(article),
                        llmExecutor()))
                .toList();

        List<SentimentScore> results = new ArrayList<>();

        try {
            // Allow in-flight calls (up to the Ollama timeout) to finish after the deadline.
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .get(BATCH_TIME_LIMIT.toSeconds() + ollamaTimeoutSeconds + 10, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            log.warn("Sentiment batch still running after its time limit; saving the articles finished so far");
        } catch (Exception e) {
            log.error("Error in batch sentiment analysis", e);
        }

        for (CompletableFuture<SentimentScore> future : futures) {
            if (future.isDone() && !future.isCompletedExceptionally()) {
                SentimentScore score = future.getNow(null);
                if (score != null) {
                    results.add(score);
                }
            }
        }
        
        // Save results to database
        saveSentimentScores(results);
        
        log.info("Completed sentiment analysis for {} of {} articles", results.size(), articles.size());
        return results;
    }
    
    /**
     * Analyze sentiment for a specific ticker
     */
    public List<SentimentScore> analyzeSentimentForTicker(String ticker, List<NewsArticle> articles) {
        log.info("Analyzing sentiment for ticker: {} with {} articles", ticker, articles.size());
        
        List<NewsArticle> tickerArticles = articles.stream()
                .filter(article -> article.getTicker().equalsIgnoreCase(ticker))
                .toList();
        
        return analyzeSentimentBatch(tickerArticles);
    }
    
    private void saveSentimentScores(List<SentimentScore> scores) {
        try {
            for (SentimentScore score : scores) {
                // Check if sentiment already exists for this article
                boolean exists = sentimentScoreRepository.existsByNewsArticleId(score.getNewsArticleId());
                
                if (!exists) {
                    sentimentScoreRepository.save(score);
                    log.debug("Saved sentiment score for article ID: {}", score.getNewsArticleId());
                } else if (isLlmScore(score)) {
                    // Replace keyword-only scores with the model's; never overwrite another LLM score.
                    List<SentimentScore> existing = sentimentScoreRepository.findByNewsArticleId(score.getNewsArticleId());
                    if (existing.stream().allMatch(s -> "fallback".equals(s.getAnalysisProvider()))) {
                        sentimentScoreRepository.deleteAll(existing);
                        sentimentScoreRepository.save(score);
                        log.debug("Upgraded keyword sentiment to LLM for article ID: {}", score.getNewsArticleId());
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error saving sentiment scores", e);
        }
    }
    
    private static boolean isLlmScore(SentimentScore score) {
        return score.getAnalysisProvider() != null && score.getAnalysisProvider().startsWith("LLM-");
    }

    /**
     * Get aggregate sentiment for a ticker
     */
    public Map<String, Object> getAggregatedSentiment(String ticker, int hours) {
        LocalDateTime since = LocalDateTime.now().minusHours(hours);
        
        List<SentimentScore> scores = sentimentScoreRepository
                .findByTickerAndPublishedAtBetween(ticker.toUpperCase(), since, LocalDateTime.now());
        
        if (scores.isEmpty()) {
            return Map.of(
                "ticker", ticker.toUpperCase(),
                "averageSentiment", 0.0,
                "totalAnalyzed", 0,
                "confidence", 0.0,
                "sentiment", "neutral"
            );
        }
        
        double avgSentiment = scores.stream()
                .mapToDouble(s -> s.getSentimentScore().doubleValue())
                .average()
                .orElse(0.0);
        
        double avgConfidence = scores.stream()
                .mapToDouble(s -> s.getConfidence().doubleValue())
                .average()
                .orElse(0.0);
        
        String sentiment = "neutral";
        if (avgSentiment > 0.1) {
            sentiment = "positive";
        } else if (avgSentiment < -0.1) {
            sentiment = "negative";
        }
        
        return Map.of(
            "ticker", ticker.toUpperCase(),
            "averageSentiment", avgSentiment,
            "totalAnalyzed", scores.size(),
            "confidence", avgConfidence,
            "sentiment", sentiment
        );
    }
    
    /**
     * Calculate polarity from sentiment score
     */
    private SentimentScore.Polarity calculatePolarity(double sentimentScore) {
        if (sentimentScore > 0.1) {
            return SentimentScore.Polarity.positive;
        } else if (sentimentScore < -0.1) {
            return SentimentScore.Polarity.negative;
        } else {
            return SentimentScore.Polarity.neutral;
        }
    }
}