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
| **双路召回**：向量（语义）+ ES 关键词（IK 分词 + 电商词典，title 加权 ×2，`minimum_should_match=50%`） | 向量查不准专有名词（"满300减50"），关键词查不到换说法的提问；msm 防"只含一个高频词"的文档靠词频挤进前排 |
| **IK 电商词典**（`src/main/resources/es/ecom_ext.dic`） | 「顺丰」「价保」「满减」被切成单字 → 几十条商品靠单字匹配霸榜 |
| **加权 RRF 融合**（`k=20`，关键词 ×2）+ **单路冠军加成** | 等权 `k=60` 下单路第 1 名（1/61）会被"两路都排第 5"的文档（2/65）反超——经典排挤问题 |
| **向量阈值**（余弦 < 0.45 不参与融合） | 低相似度噪声稀释融合分；阈值由分布数据定出（期望文档 min 0.52） |
| **新鲜度微调**（7 天内 +0.003） | 同分时新规则优先——**原值 0.03 与 RRF 分同量级，会盖过相关性本身**（B1 负结果的隐藏根因） |
| **证据门控**（Top1 相似度低 且 关键词未命中 → 不调 LLM） | 证据不足硬答的幻觉；无关提问白烧一次 LLM |
| **引用校验**（`[n]` 越界 = 编造来源） | LLM 虚构引用；`citationValid` 可被前端用于降权展示 |
| **变更管道 + 增量更新**（MQ 事件只带 docId，消费端回查 MySQL） | 全量重建 3s vs 单条几十 ms；消息体不带过期数据 |
| **消费幂等**（`INSERT IGNORE mq_consume_log`） | MQ 至少一次投递 → 重复消息不重复处理 |
| **变更主动失效缓存**（消费后清空查询缓存） | 否则规则改了，用户还看到 5 分钟前的旧答案 |
| **TTL 分级**：正常 300s+随机 0~60s；空结果/降级 60s | 防雪崩（批量同时过期）、防穿透（"查不到"反复打穿 ES+LLM） |
| **缓存全 try-catch 绕过** | Redis 挂了不影响搜索——缓存是优化，不是依赖 |
| **三层降级**：证据不足→提示 / LLM 失败→规则原文 / 整体异常→友好文案 | 任何一层故障，用户都不收到白屏或裸 500 |

## 评测（40 道标注题，可复跑）

**检索消融**（`GET /eval/recall`，HitRate@5 / MRR，档位累积叠加，每档差值 = 该改动的贡献）：

| 档位 | HitRate@5 | MRR | 相对上一档 |
|---|---|---|---|
| 向量单路（BGE-small-zh） | 40/40 | 0.913 | — |
| 关键词单路（ES + IK + 电商词典） | 23/40 | 0.508 | — |
| ① B1 原始算法（k=60 等权 RRF + 新鲜度 0.03） | 19/40（48%） | 0.418 | 基线 |
| ② + `minimum_should_match=50%` | 22/40 | 0.446 | **+3** |
| ③ + 新鲜度量级修正（0.03 → 0.003） | 32/40（80%） | 0.707 | **+10** |
| ④ + 加权 RRF（k=20，关键词 ×2） | **40/40（100%）** | 0.846 | **+8** |
| ⑤ + 向量阈值 0.45 | 40/40 | 0.858 | +0（MRR +0.012） |
| ⑥ + 单路冠军加成（生产配置） | 40/40 | **0.896** | +0（MRR +0.038） |

**消融里最值钱的一条**：① → ③ 的 +10 不是"调参调出来的"，是一个**量级 bug**——新鲜度加成 `0.03` 与 RRF 单路第 1 名的分（`1/61≈0.016`）同量级，7 天内更新的文档不管相不相关都会被顶到前排。B1 阶段"混合 63% < 关键词 70%"的负结果，根因就在这里。

**必须主动说的三个边界**：
- **IK 电商词典**是索引层基础设施，所有档位共享、无法在表内单独剥离。它的作用是让「顺丰」「价保」「满减」不被切成单字——修复前「发顺丰要补多少钱」的关键词路 Top5 全是含「顺」「丰」的商品。
- **无 holdout**：阈值 / msm / k 都是看着这 40 题定的，**100% 存在过拟合风险**，不能当泛化性能宣传。向量阈值的依据是分布（期望文档余弦 min 0.52 / median 0.715，非期望 median 0.533），不是拍脑袋。
- **⑤⑥ 对 HitRate 贡献为 0**，只提升 MRR——它们的价值在鲁棒性（防噪声、防排挤），不在这 40 题上。不充数。

**证据门控**（`/ask`，LLM 之前的一道闸）：

| 场景 | 门控判定 | 耗时 |
|---|---|---|
| 负例「银耳羹怎么泡」（下架商品） | 拦截：Top1 相似度 0.47 < 0.50 且关键词未命中 | **113ms，未调 LLM** |
| 无关「今天天气怎么样」 | 拦截：关键词路零召回（msm 50%） | **7ms** |
| 正例「跨店满减能和店铺券一起用吗」 | 放行：Top1 相似度 0.80 + 关键词 Top1 | 进入 LLM |

回答中的 `[n]` 引用会被校验：越界引用（`n > sources 数量`）即 LLM 编造的来源，记入 `evidence.invalidCitations`，`citationValid=false`。

**端到端**：

| 指标 | 结果 |
|---|---|
| `/ask` 全链路（检索+生成，带引用） | ~1100ms |
| 缓存命中 | curl 传输速度 383 B/s → 51167 B/s（**约 130 倍**） |
| 知识变更 → 可检索 | **约 1 秒**（MQ 增量管道） |
| 负例（下架商品） | 检索层 `status=ACTIVE` 过滤 + 证据门控双重拦截 ✅ |

## 快速开始

**依赖**：MySQL 3306 · Redis 6379 · Elasticsearch 8.17 + IK 分词插件 · RocketMQ 5.x（NameServer 9876 + Broker）

```bash
# 环境变量
export DB_USERNAME=root DB_PASSWORD=<密码>
export DEEPSEEK_API_KEY=<key>
# ROCKETMQ_NS 默认 127.0.0.1:9876

# IK 电商词典：复制到 ES 插件目录并在 IKAnalyzer.cfg.xml 注册 ext_dict，重启 ES
cp src/main/resources/es/ecom_ext.dic $ES_HOME/plugins/ik/config/
#   <entry key="ext_dict">ecom_ext.dic</entry>

mvn spring-boot:run   # 端口 8081
```

| 接口 | 用途 |
|---|---|
| `GET /kb/stats` | 知识库概况（100 条：60 规则 + 40 商品） |
| `GET /search?q=跨店满减&topK=5` | 混合检索（结果带 vectorRank / keywordRank / vectorSim） |
| `GET /ask?q=跨店满减能和店铺券一起用吗` | RAG 问答（带引用、sources、degraded、evidence 门控结果） |
| `POST /kb/update`（JSON body） | 新增/修改知识 → MQ → 秒级生效 |
| `POST /kb/offline/{id}` | 下架知识 → 移出索引与向量表 |
| `GET /cache/stats` · `POST /cache/clear` | 缓存命中统计 / 手动清空 |
| `GET /eval/recall` | 40 题消融评测（8 档累积叠加，生成 eval-recall.md） |

> 注意：Git Bash 终端发中文 JSON body 会因 GBK 编码报 400。用 `python -c` 写 UTF-8 文件后 `curl -d @file.json` 发送。

## 技术栈

Java 17 · Spring Boot 3.4.5 · LangChain4j 1.23（BGE-small-zh 进程内 ONNX · DeepSeek）· MyBatis · MySQL · Elasticsearch 8.17 + IK · RocketMQ 5.3.1 · Redis（StringRedisTemplate）· JUnit 5

## 目录结构

```
src/main/java/com/rag/
├── kb/        # 知识文档（MySQL/MyBatis）、BGE 向量表、ES 索引引导与查询（msm/词典）、MQ 生产/消费
│              #    SearchService：加权 RRF 融合 + 冠军加成 + 向量阈值 + 新鲜度（Fusion 可配置供消融）
├── gen/       # AskService：检索 → 证据门控 → LLM → 引用校验 → 降级（AskResult 含 Evidence）
├── cache/     # 查询缓存（TTL 分级/防穿透/变更失效）+ 观测接口
├── eval/      # 40 题消融评测（8 档累积叠加，HitRate@5 / MRR，每档贡献可归因）
└── web/       # 搜索/问答/知识管理/评测控制器
src/main/resources/es/ecom_ext.dic   # IK 电商扩展词典（77 词）
```

## 已知边界与演进方向

- **向量单路 40/40 但关键词单路只有 23/40**：100 条短结构化语料下 BGE-small 的语义召回已经很强，关键词路靠 IK 精确命中补专有名词。融合的价值不在这 40 题（向量已满分）而在**鲁棒性**：口语改写、错别字、新文档未嵌入等场景下关键词路是兜底。下一步应构造"向量的 Hard Case"（如同义改写集）验证融合的真实增益；
- **无 holdout**：所有参数（阈值 / msm / k / 权重）在这 40 题上定出，数字有过拟合风险。标注集里还有覆盖缺口（如 #17「秒杀能价保吗」期望 R127，但 R156 也直接回答了问题）。下一步：扩充到 100+ 题并划出 holdout，调参只看 train；
- **IK 词典是静态文件**：新词（新活动名、新品牌）要改文件 + 重启 ES。生产应接 IK 的 `remote_ext_dict`（HTTP 热更新）或从 MySQL 词表定期同步；
- **向量表在内存**：重启全量重算约 3s；量级上万后需持久化 + 增量（当前靠 MQ 增量更新内存）；
- **证据门控阈值 0.50 是全局单值**：按余弦分布定的，但不同类目分布不同（商品类普遍偏低）。演进：按 docType 分阈值，或用 reranker 分数替代余弦做门控；
- **引用校验只查越界，不查语义**：`[1]` 指向真实 source 但内容不支持论断的情况（faithfulness）需要 NLI / LLM-as-judge，未做；
- 单实例、无鉴权；缓存清理用 `KEYS`（生产应改 `SCAN`）。