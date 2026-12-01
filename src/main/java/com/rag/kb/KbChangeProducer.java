package com.rag.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

/** MQ 生产者：规则变更时发事件 */
@Component
public class KbChangeProducer {

    public static final String TOPIC = "kb-doc-sync";
    private final RocketMQTemplate template;
    private final ObjectMapper mapper = new ObjectMapper();

    public KbChangeProducer(RocketMQTemplate template) { this.template = template; }

    public void send(KbChangeEvent event) {
        try {
            String payload = mapper.writeValueAsString(event);
            Message<String> msg = MessageBuilder.withPayload(payload)
                    .setHeader("KEYS", event.docId())
                    .build();
            template.syncSend(TOPIC, msg);
        } catch (Exception e) {
            throw new IllegalStateException("MQ 发送失败: " + event.docId(), e);
        }
    }
}