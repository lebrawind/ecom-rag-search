-- 知识文档主表：营销规则 / 商品信息都存这里。status 与 version 是变更管道（B3）和时效过滤的依据
CREATE TABLE IF NOT EXISTS kb_document (
    id           VARCHAR(16)  NOT NULL PRIMARY KEY,        -- 业务主键：R101.. / P201..
    doc_type     VARCHAR(20)  NOT NULL,                    -- PROMO_RULE / PRODUCT
    category     VARCHAR(40)  NOT NULL,                    -- 细分类目（跨店满减、数码配件…）
    title        VARCHAR(120) NOT NULL,
    content      TEXT         NOT NULL,                    -- 正文（检索与回答的唯一事实来源）
    status       VARCHAR(16)  NOT NULL,                    -- ACTIVE / OFFLINE
    version      INT          NOT NULL DEFAULT 1,          -- 每次变更 +1，消费端据此幂等
    content_hash VARCHAR(64)  NULL,                        -- 内容指纹：变了才重建索引
    update_time  DATETIME     NOT NULL,
    KEY idx_doc_type (doc_type),
    KEY idx_status (status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

-- 评测集：query → 期望命中的文档（HitRate@5 / MRR 的判定依据）
CREATE TABLE IF NOT EXISTS kb_eval_case (
    id            INT          NOT NULL PRIMARY KEY,
    query_text    VARCHAR(255) NOT NULL,
    expected_any  VARCHAR(255) NOT NULL,                   -- JSON 数组：命中任一即算对；空数组 = 应无结果
    category      VARCHAR(40)  NOT NULL,                   -- 业务主题
    qtype         VARCHAR(16)  NULL                        -- 查询类型分层：TERM 术语型 / SEMANTIC 语义型 / MIXED 混合 / NEGATIVE 负例（人工标注，随 eval_cases.json 版本化）
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

-- MQ 消费幂等表（B3 用）：message_key 唯一，重复消息直接丢弃
CREATE TABLE IF NOT EXISTS mq_consume_log (
    message_key  VARCHAR(128) NOT NULL PRIMARY KEY,
    consumed_at  DATETIME     NOT NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
