package io.github.somehow.mysite.ragent.llm;

import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

/**
 * RAG 出站 LLM 调用的共享 WebClient 工厂（embedding / chat / rerank 共用）。
 *
 * 为什么需要它：reactor-netty 默认连接池不限制空闲连接存活时间，
 * 而阿里云 API 网关/SLB 会提前断开空闲连接。LLM 调用稀疏时（embedding 可能数周一次），
 * 复用到服务端已死的"僵尸连接" → 请求写入后对端 RST（errno 104 Connection reset）。
 * —— 2026-12-23 生产事故：文章入库因复用到空闲一个月的连接而失败。
 *
 * 对策：maxIdleTime 远短于常见服务端空闲超时（nginx 75s、网关通常 ≥60s），
 * 获取连接时即丢弃过期连接；后台驱逐兜底。
 * 残余竞态（服务端超时比我们更短）由调用方的应用层重试/chat 的首 token 前 fallback 覆盖。
 *
 * 注意：不设全局 responseTimeout——chat 流式响应合法时长可达 120s，
 * 各调用方自行控制超时（embedding 用 block(30s)，chat 用 provider timeout）。
 */
public final class LlmWebClientFactory {

    private static final ConnectionProvider CONNECTION_PROVIDER = ConnectionProvider.builder("rag-llm")
        .maxIdleTime(Duration.ofSeconds(30))
        .maxLifeTime(Duration.ofMinutes(5))
        .evictInBackground(Duration.ofSeconds(60))
        .build();

    private static final HttpClient HTTP_CLIENT = HttpClient.create(CONNECTION_PROVIDER);

    private LlmWebClientFactory() {
    }

    /** 预置共享连接池的 Builder；调用方继续补 baseUrl/header 后 build()。 */
    public static WebClient.Builder builder() {
        return WebClient.builder().clientConnector(new ReactorClientHttpConnector(HTTP_CLIENT));
    }
}
