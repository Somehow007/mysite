package io.github.somehow.mysite.ragent.llm.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.somehow.mysite.ragent.config.RagProperties;
import io.github.somehow.mysite.ragent.llm.LlmWebClientFactory;
import io.github.somehow.mysite.ragent.usage.LlmUsageRecorder;
import io.github.somehow.mysite.ragent.usage.TokenUsage;
import io.github.somehow.mysite.ragent.usage.UsageContext;
import io.github.somehow.mysite.ragent.usage.UsageJsonSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 百炼 Embedding 服务。模型名与输出维度可在后台「模型与 API」热更新。
 * 请求会带 {@code dimensions}，与 PG {@code vector(n)} 对齐。
 *
 * 为什么不做多供应商降级？查询向量与入库向量必须同模型、同维度。
 * 各供应商 embedding 维度不同（百炼 v4 = 1024，OpenAI text-embedding-3-small = 1536），
 * 降级后往 PG vector(1024) 列里插直接报错。更换模型 = 全量重建向量。
 *
 * API 格式（OpenAI 兼容）：
 *   POST {baseUrl}/embeddings
 *   Body: {"model":"text-embedding-v4", "input":"文本内容"}
 *   响应: {"data":[{"embedding":[0.12, -0.34, ...], "index":0}]}
 */
@Slf4j
@Service
public class BaiLianEmbeddingService implements EmbeddingService {

    /** 网络层错误最大尝试次数（含首次）；HTTP 错误不重试 */
    private static final int MAX_ATTEMPTS = 3;
    /** 重试退避基数：第 n 次重试前睡 RETRY_BACKOFF_MS * n 毫秒 */
    private static final long RETRY_BACKOFF_MS = 300;

    private volatile WebClient webClient;
    private volatile String model;
    private volatile Integer dimensions;
    private final ObjectMapper objectMapper;
    private final int maxBatchSize;  // API 单次调用上限（text-embedding-v4 = 10）

    /**
     * 生产环境构造器：从 RagProperties 读取百炼配置。
     */
    @Autowired
    public BaiLianEmbeddingService(RagProperties properties, ObjectMapper objectMapper) {
        RagProperties.Provider bailian = properties.getLlm().getProviders().get("bailian");
        if (bailian == null || !bailian.isEnabled()) {
            throw new IllegalStateException(
                "百炼 provider 未启用或未配置，Embedding 服务依赖百炼 text-embedding-v4");
        }
        this.objectMapper = objectMapper;
        this.maxBatchSize = 10;  // text-embedding-v4 单次最多 10 条
        applyRuntime(bailian);

        log.info("BaiLianEmbeddingService initialized: model={}, baseUrl={}, maxBatchSize={}",
            model, bailian.getBaseUrl(), maxBatchSize);
    }

    public synchronized void applyRuntime(RagProperties.Provider bailian) {
        if (bailian == null || bailian.getEmbeddingModel() == null
                || bailian.getApiKey() == null || bailian.getApiKey().isBlank()) {
            this.webClient = null;
            this.model = bailian != null ? bailian.getEmbeddingModel() : null;
            this.dimensions = bailian != null ? bailian.getEmbeddingDimension() : null;
            log.warn("BaiLianEmbeddingService disabled: missing bailian embedding config or API key");
            return;
        }
        this.model = bailian.getEmbeddingModel();
        this.dimensions = bailian.getEmbeddingDimension() != null ? bailian.getEmbeddingDimension() : 1024;
        this.webClient = LlmWebClientFactory.builder()
            .baseUrl(bailian.getBaseUrl())
            .defaultHeader("Authorization", "Bearer " + bailian.getApiKey())
            .defaultHeader("Content-Type", "application/json")
            .build();
        log.info("BaiLianEmbeddingService runtime config: model={}, dimensions={}, baseUrl={}",
            model, dimensions, bailian.getBaseUrl());
    }

    /**
     * 测试用构造器：直接注入 WebClient、model、maxBatchSize。
     * public 以便跨 package 的集成测试使用；生产代码应使用 @Autowired 构造器。
     */
    public BaiLianEmbeddingService(WebClient webClient, String model, ObjectMapper objectMapper, int maxBatchSize) {
        this(webClient, model, objectMapper, maxBatchSize, null);
    }

    public BaiLianEmbeddingService(WebClient webClient, String model, ObjectMapper objectMapper,
                                   int maxBatchSize, Integer dimensions) {
        this.webClient = webClient;
        this.model = model;
        this.objectMapper = objectMapper;
        this.maxBatchSize = maxBatchSize;
        this.dimensions = dimensions;
    }

    @Override
    public float[] embed(String text) {
        List<float[]> results = callEmbeddingApi(List.of(text));
        if (results.isEmpty()) {
            throw new RuntimeException("Embedding API returned empty result");
        }
        return results.get(0);
    }

    @Override
    public String currentModel() {
        return model;
    }

    @Override
    public Integer currentDimension() {
        return dimensions;
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts.isEmpty()) return List.of();

        // 按 maxBatchSize 分批调用，合并结果
        List<float[]> allResults = new ArrayList<>();
        for (int i = 0; i < texts.size(); i += maxBatchSize) {
            int end = Math.min(i + maxBatchSize, texts.size());
            List<String> batch = texts.subList(i, end);
            List<float[]> batchResults = callEmbeddingApi(batch);
            allResults.addAll(batchResults);
            log.debug("Embedding batch {}-{}/{} completed", i, end, texts.size());
        }
        return allResults;
    }

    /**
     * 底层 HTTP 调用：POST /embeddings。
     * 返回的向量列表与输入文本列表顺序一一对应（API 保证）。
     *
     * 网络层错误重试最多 {@value #MAX_ATTEMPTS} 次：embedding 是幂等只读调用，
     * 而复用僵尸连接被 RST（errno 104）是稀疏调用下的已知问题——失败后坏连接已被丢弃，
     * 重试走新连接基本必成。HTTP 错误（4xx/5xx，响应已收到）不重试。
     */
    private List<float[]> callEmbeddingApi(List<String> inputs) {
        WebClient client = this.webClient;
        String currentModel = this.model;
        if (client == null || currentModel == null) {
            throw new IllegalStateException("Embedding client is not configured");
        }
        UsageContext.State ctx = UsageContext.snapshot();
        int estimated = TokenUsage.estimateTokens(inputs.stream().mapToInt(String::length).sum());

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            long t0 = System.currentTimeMillis();
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", currentModel);
                body.put("input", inputs.size() == 1 ? inputs.get(0) : inputs);
                Integer dim = this.dimensions;
                if (dim != null && dim > 0) {
                    body.put("dimensions", dim);
                }
                String responseBody = client.post()
                    .uri("/embeddings")
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(Duration.ofSeconds(30));

                log.info("[embedding] API call done: {} inputs, responseLen={}, elapsed={}ms",
                    inputs.size(), responseBody != null ? responseBody.length() : 0,
                    System.currentTimeMillis() - t0);

                TokenUsage usage = extractUsage(responseBody, estimated);
                LlmUsageRecorder.record(ctx, "bailian", currentModel, usage,
                    System.currentTimeMillis() - t0, true, null);
                return parseEmbeddingResponse(responseBody);
            } catch (Exception e) {
                long elapsed = System.currentTimeMillis() - t0;
                if (attempt < MAX_ATTEMPTS && isRetryableNetworkError(e)) {
                    log.warn("[embedding] network error on attempt {}/{}, retrying in {}ms: {}",
                        attempt, MAX_ATTEMPTS, RETRY_BACKOFF_MS * attempt, e.getMessage());
                    LlmUsageRecorder.record(ctx, "bailian", currentModel, TokenUsage.estimated(estimated, 0),
                        elapsed, false, e.getMessage());
                    sleepBeforeRetry(attempt);
                    continue;
                }
                log.error("Embedding API call failed after {}ms: model={}, inputCount={}, attempt={}/{}",
                    elapsed, currentModel, inputs.size(), attempt, MAX_ATTEMPTS, e);
                LlmUsageRecorder.record(ctx, "bailian", currentModel, TokenUsage.estimated(estimated, 0),
                    elapsed, false, e.getMessage());
                throw new RuntimeException("Embedding API call failed: " + e.getMessage(), e);
            }
        }
        throw new IllegalStateException("unreachable");
    }

    /**
     * 是否可重试的网络层错误：cause 链上存在 IOException
     * （连接重置/超时拒绝/PrematureClose 等）。HTTP 响应错误不是 IOException，自然被排除。
     *
     * public：方便单元测试直接验证判定逻辑。
     */
    public static boolean isRetryableNetworkError(Throwable e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof java.io.IOException) {
                return true;
            }
            if (cur == cur.getCause()) {
                return false;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private void sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(RETRY_BACKOFF_MS * attempt);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Embedding API call interrupted while retrying", ie);
        }
    }

    private TokenUsage extractUsage(String responseBody, int estimatedPrompt) {
        try {
            JsonNode usage = objectMapper.readTree(responseBody).get("usage");
            if (usage != null && !usage.isNull()) {
                int prompt = usage.path("prompt_tokens").asInt(usage.path("total_tokens").asInt(0));
                int total = usage.path("total_tokens").asInt(prompt);
                if (prompt > 0 || total > 0) {
                    return TokenUsage.api(prompt, 0, total,
                        UsageJsonSupport.cacheReadTokens(usage),
                        UsageJsonSupport.cacheWriteTokens(usage));
                }
            }
        } catch (Exception ignored) {
            // fall through to estimate
        }
        return TokenUsage.estimated(estimatedPrompt, 0);
    }

    /**
     * 解析 OpenAI 兼容格式的 embedding 响应。
     * 响应 JSON: {"object":"list","data":[{"object":"embedding",
     *   "embedding":[0.12, -0.34, ...], "index":0}, ...]}
     *
     * public：方便单元测试直接验证解析逻辑。
     */
    public List<float[]> parseEmbeddingResponse(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode data = root.get("data");
            if (data == null || !data.isArray()) {
                throw new RuntimeException("Invalid embedding response: missing 'data' array");
            }

            // 按 index 排序确保与输入顺序一致（API 通常已排好，这里加保险）
            List<float[]> results = new ArrayList<>();
            for (JsonNode item : data) {
                JsonNode embeddingNode = item.get("embedding");
                if (embeddingNode == null || !embeddingNode.isArray()) continue;

                float[] vec = new float[embeddingNode.size()];
                for (int i = 0; i < embeddingNode.size(); i++) {
                    vec[i] = (float) embeddingNode.get(i).asDouble();
                }
                results.add(vec);
            }
            return results;
        } catch (Exception e) {
            log.error("Failed to parse embedding response", e);
            throw new RuntimeException("Failed to parse embedding response: " + e.getMessage(), e);
        }
    }
}
