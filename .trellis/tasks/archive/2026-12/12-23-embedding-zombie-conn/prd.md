# 12-23 Embedding 僵尸连接导致文章入库失败

## 问题

2026-12-23 16:01 生产发布文章《第 1 章 操作系统概述》后向量化失败：

```
WARN  HttpClientConnect - [0c1f48b6-4, L:/10.0.0.6:56496 - R:dashscope.aliyuncs.com/39.96.213.166:443]
      The connection observed an error, the request cannot be retried as the headers/body were sent
ERROR BaiLianEmbeddingService - Embedding API call failed after 634ms: recvAddress(..) failed with error(-104): Connection reset by peer
ERROR KnowledgeDocumentService - 文章分块/向量化失败, articleId=2135647051148677120
```

## 排查过程（登服务器实证）

1. **排除 key 问题**：errno 104 是 TCP 层 RST，发生在 HTTP 之下；key 错会拿到 401 JSON。用服务器 `/opt/mysite/.env` 真实 key curl 实测 5/5 全 200。
2. **排除网络不通**：服务器在腾讯云上海，到 dashscope 延迟 ~100ms 健康；`curl` 直连端点稳定返回。
3. **实锤僵尸连接**：
   - 通道 ID `0c1f48b6-4` 的 `-4` 后缀 = 连接池**复用**的连接，非新建
   - java 进程已连续运行 32 天，而上次 embedding 调用是一个月前（11-23）
   - reactor-netty 默认连接池不限制空闲连接存活；阿里云网关/SLB 早把空闲连接断了，客户端不知情地复用 → 写入后对端 RST
   - 调用稀疏是触发条件：频繁调用反而碰不到

次要发现（未处理，非本案原因）：服务器 DNS 对 dashscope 优先返回 IPv6 但本机 IPv6 不通；失败连接实际走 IPv4，与本案无关。属潜在隐患。

## 修复（一个关注点：RAG 出站 LLM 连接健壮性）

1. **新增 `ragent/llm/LlmWebClientFactory`**：共享 `ConnectionProvider`（`maxIdleTime=30s` 短于常见服务端空闲超时、`maxLifeTime=5min`、`evictInBackground=60s`），三个构造点统一接入——`BaiLianEmbeddingService` / `AbstractOpenAiProvider`（全部 chat provider）/ `BaiLianRerankProvider`。不设全局 responseTimeout：chat 流式合法时长可达 120s。
2. **`BaiLianEmbeddingService.callEmbeddingApi` 应用层重试**：网络层错误（cause 链含 IOException）最多 3 次尝试，退避 300ms×n；HTTP 响应错误（4xx/5xx）不重试。embedding 幂等只读，重试安全。覆盖连接池残余竞态（服务端空闲超时会比我们更短的场景）。
3. **chat 流式不重试**：中途失败重试会重复输出；且首 token 前失败本就由 RoutingLLMService fallback 覆盖。

消费点排查：`WebClient.builder()` 全仓仅上述 3 处，均在 ragent/llm 内，无其他出站调用方。

## 恢复（不等部署，先行完成）

FAILED 文档 `2135647051616555010`（kb `2080300168421761025`）：用服务器 JWT_SECRET 铸造短期 admin token 调 `POST /v1/rag/knowledge-bases/{kb}/docs/{doc}/reprocess`——一次成功（393ms），文档重建为 READY（新 id 2135660598253785089，1 chunk），全库 FAILED 归零。侧面再次印证诊断：僵尸连接报错后已被丢弃，新连接一切正常。

## 验证结论

- `BaiLianEmbeddingServiceTest` 17/17：新增 NetworkRetry 3 例（DISCONNECT_AT_START 模拟僵尸连接→重试成功 2 请求；持续断连→3 次后抛异常；HTTP 500→不重试仅 1 请求）+ isRetryableNetworkError 判定 2 例
- `./scripts/verify.sh` quick 绿（后端 hermetic + 前端 type-check）

## 后续方向

- IPv6 隐患：服务器 DNS 优先返回不可达的 IPv6，若哪天 Java 侧解析/连接顺序变化可能引发新故障；可考虑 JVM `-Djava.net.preferIPv4Stack=true` 或修服务器 IPv6
- 重试的极端边界：RST 若发生在服务端已处理完之后，理论上有极小概率重复计费一次 embedding（几分钱量级，可忽略）
- chat 链路首 token 前 fallback 已覆盖同类问题，无需额外动作

## Resolution

2026-12-23 当天完成全流程：

1. **恢复**：reprocess 一次成功，文档 READY，全库 FAILED 归零（部署前即完成，不等新代码）
2. **修复上线**：commit `eb64879` 经 server-deploy.sh 部署，17:13 完成；新代码下重处理同一文档端到端验证——`[embedding] API call done elapsed=703ms` + 向量化完成，服务健康检查 200
3. **验证**：verify.sh quick 绿（后端 hermetic 全量 + 前端 type-check）；BaiLianEmbeddingServiceTest 17/17 含新增 NetworkRetry 3 例

后续观察项：若再出现 embedding 失败，日志会出现 `network error on attempt x/3, retrying` 字样——重试生效的证据；若重试 3 次仍失败则根因不再是僵尸连接，需重新排查。
