# 电商知识检索服务（ecom-rag-search）

> 电商营销规则与商品知识的问答服务：**双路混合召回 → RRF 融合 → 重排 → LLM 生成带引用回答**；知识变更经 MQ **秒级生效**；Redis 缓存扛重复查询；LLM 故障降级为规则原文。回答中的每一条结论都能溯源到具体文档。

## 要解决什么问题

大促期间规则极其复杂（跨店满减、店铺券、品类券、预售、价保叠加），客服和消费者需要一个**说得准、查得到、能溯源**的答案：

- **纯 LLM 会编规则** → 知识库必须是唯一事实来源，回答必须带引用；
- **规则高频变更**（活动上线/下架）→ 变更后要秒级可检索，不能等全量重建；
- **生产可用** → 检索质量要有数字，LLM/缓存故障要有降级，不能给用户白屏。

## 架构

```mermaid
flowchart LR
    subgraph 离线索引
        C[语料 JSON] -->|启动导入| DB[(MySQL kb_document)]
        DB -->|全量/增量| ES[(Elasticsearch kb_doc<br/>IK 分词)]
        DB -->|全量/增量| VEC[内存向量表<br/>BGE-small-zh]
    end
    subgraph 在线问答
        Q[用户问题] --> H[混合召回]
        H -->|语义匹配 top20| VEC
        H -->|关键词 top20| ES
        VEC --> RRF[RRF 融合]
        ES --> RRF
        RRF --> RR[新鲜度重排] --> T[Top5]
        T --> LLM[DeepSeek 生成回答<br/>带引用标注]
        T -.失败时.-> FB[降级：返回规则原文]
    end
    subgraph 变更管道
        U[POST /kb/update] -->|upsert| DB
        U -->|MQ 事件 kb-doc-sync| MQ[(RocketMQ)]
        MQ --> CON[消费者<br/>幂等 + 增量重嵌 + 增量更新 ES]
        CON -->|清查询缓存| REDIS[(Redis 查询缓存)]
    end
```

## 核心设计（每条都在防一类具体问题）

| 设计 | 防什么 |
|---|---|
| **双路召回**：向量（语义）+ ES 关键词（IK 分词，title 加权 ×2） | 向量查不准专有名词（"满300减50"），关键词查不到换说法的提问 |
| **RRF 融合**（`1/(60+rank)` 双路求和） | 两路分数纲不同（余弦 vs BM25），加权调参不可控 |
| **新鲜度重排**（7 天内更新 +0.03） | 同分时新规则优先——活动规则有时效 |
| **变更管道 + 增量更新**（MQ 事件只带 docId，消费端回查 MySQL） | 全量重建 3s vs 单条几十 ms；消息体不带过期数据 |
| **消费幂等**（`INSERT IGNORE mq_consume_log`） | MQ 至少一次投递 → 重复消息不重复处理 |
| **变更主动失效缓存**（消费后清空查询缓存） | 否则规则改了，用户还看到 5 分钟前的旧答案 |
| **TTL 分级**：正常 300s+随机 0~60s；空结果/降级 60s | 防雪崩（批量同时过期）、防穿透（"查不到"反复打穿 ES+LLM） |
| **缓存全 try-catch 绕过** | Redis 挂了不影响搜索——缓存是优化，不是依赖 |
| **三层降级**：无检索结果→提示 / LLM 失败→规则原文 / 整体异常→友好文案 | 任何一层故障，用户都不收到白屏或裸 500 |

## 评测（40 道标注题，可复跑）

**检索质量**（`GET /eval/recall`，HitRate@5 / MRR）：

| 模式 | HitRate@5 | MRR |
|---|---|---|
| 向量单路（BGE） | 25/40（63%） | 0.588 |
| 关键词单路（ES+IK） | **28/40（70%）** | **0.620** |
| 混合（RRF+重排） | 25/40（63%） | 0.583 |

> **诚实结论**：语料仅 100 条短文档时，IK 关键词已非常强，RRF 会在部分案例中稀释精确命中。**先把数字测出来，再决定要不要调融合权重**——演进方向是加权 RRF 或"关键词弱时才启用向量路"的自适应路由。

**端到端**：

| 指标 | 结果 |
|---|---|
| `/ask` 全链路（检索+生成，带引用） | ~1100ms |
| 缓存命中 | curl 传输速度 383 B/s → 51167 B/s（**约 130 倍**） |
| 知识变更 → 可检索 | **约 1 秒**（MQ 增量管道） |
| 负例（下架商品） | 三路均未召回 ✅（`status=ACTIVE` 过滤生效） |

## 快速开始

**依赖**：MySQL 3306 · Redis 6379 · Elasticsearch 8.17 + IK 分词插件 · RocketMQ 5.x（NameServer 9876 + Broker）

```bash
# 环境变量
export DB_USERNAME=root DB_PASSWORD=<密码>
export DEEPSEEK_API_KEY=<key>
# ROCKETMQ_NS 默认 127.0.0.1:9876

mvn spring-boot:run   # 端口 8081
```

| 接口 | 用途 |
|---|---|
| `GET /kb/stats` | 知识库概况（100 条：60 规则 + 40 商品） |
| `GET /search?q=跨店满减&topK=5` | 混合检索（结果带 vectorRank / keywordRank） |
| `GET /ask?q=跨店满减能和店铺券一起用吗` | RAG 问答（带引用、sources、degraded 标记） |
| `GET /after-sales/...` 无关 | — |
| `POST /kb/update`（JSON body） | 新增/修改知识 → MQ → 秒级生效 |
| `POST /kb/offline/{id}` | 下架知识 → 移出索引与向量表 |
| `GET /cache/stats` · `POST /cache/clear` | 缓存命中统计 / 手动清空 |
| `GET /eval/recall` | 40 题检索评测（生成 eval-recall.md） |

> 注意：Git Bash 终端发中文 JSON body 会因 GBK 编码报 400。用 `python -c` 写 UTF-8 文件后 `curl -d @file.json` 发送。

## 技术栈

Java 17 · Spring Boot 3.4.5 · LangChain4j 1.23（BGE-small-zh 进程内 ONNX · DeepSeek）· MyBatis · MySQL · Elasticsearch 8.17 + IK · RocketMQ 5.3.1 · Redis（StringRedisTemplate）· JUnit 5

## 目录结构

```
src/main/java/com/rag/
├── kb/        # 知识文档（MySQL/MyBatis）、BGE 向量表、ES 索引引导与查询、MQ 生产/消费
├── gen/       # AskService：检索 → prompt → LLM → 引用/降级（AskResult）
├── cache/     # 查询缓存（TTL 分级/防穿透/变更失效）+ 观测接口
├── eval/      # 40 题检索评测（HitRate@5 / MRR，三模式对比）
└── web/       # 搜索/问答/知识管理/评测控制器
```

## 已知边界与演进方向

- **混合未超单路**：小规模语料下关键词足够强；加权 RRF / 自适应路由是下一步实验；
- **向量表在内存**：重启全量重算约 3s；量级上万后需持久化 + 增量（当前靠 MQ 增量更新内存）；
- 标注集无 holdout，部分标注覆盖不足（如"定金能用券"与"定金能否退还"语义邻近）；
- 单实例、无鉴权；缓存清理用 `KEYS`（生产应改 `SCAN`）；
- `/kb/offline` 端到端待 broker 注册地址（`brokerIP1=127.0.0.1`）修复后复测。