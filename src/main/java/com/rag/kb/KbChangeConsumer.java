package com.rag.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * MQ 消费者：收到知识文档变更事件后，增量更新向量表和 ES 索引。
 * 幂等：mq_consume_log 表（INSERT IGNORE，重复消息直接跳过）。
 */
@Component
@RocketMQMessageListener(topic = KbChangeProducer.TOPIC, consumerGroup = "rag-search-consumer")
public class KbChangeConsumer implements RocketMQListener<String> {

    private static final Logger log = LoggerFactory.getLogger(KbChangeConsumer.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final KbDocumentMapper docMapper;
    private final EmbeddingService embeddingService;
    private final EsIndexBootstrap esIndex;

    public KbChangeConsumer(JdbcTemplate jdbc, KbDocumentMapper docMapper,
                            EmbeddingService embeddingService, EsIndexBootstrap esIndex) {
        this.jdbc = jdbc;
        this.docMapper = docMapper;
        this.embeddingService = embeddingService;
        this.esIndex = esIndex;
    }

    @Override
    public void onMessage(String message) {
        try {
            KbChangeEvent event = mapper.readValue(message, KbChangeEvent.class);
            String key = event.docId() + ":" + event.event();

            // ① 幂等检查
            int inserted = jdbc.update(
                "INSERT IGNORE INTO mq_consume_log(message_key, consumed_at) VALUES(?, NOW())", key);
            if (inserted == 0) {
                log.info("[MQ] 重复消息跳过: {}", key);
                return;
            }

            // ② 按事件类型处理
            if (KbChangeEvent.EVENT_DELETE.equals(event.event())) {
                embeddingService.removeSingle(event.docId());
                esIndex.removeSingle(event.docId());
                log.info("[MQ] 已删除: {}", event.docId());
            } else {
                KbDocument doc = docMapper.findById(event.docId());
                if (doc == null) {
                    log.warn("[MQ] 文档不存在: {}", event.docId());
                    return;
                }
                embeddingService.indexSingle(doc);
                esIndex.indexSingle(doc);
                log.info("[MQ] 已增量更新: {}", event.docId());
            }
        } catch (Exception e) {
            log.error("[MQ] 消费失败", e);
            throw new RuntimeException("消费失败，触发 MQ 重试", e);   // 抛出 → MQ 稍后重投
        }
    }
}