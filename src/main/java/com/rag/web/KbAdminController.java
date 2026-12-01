package com.rag.web;

import com.rag.kb.KbChangeEvent;
import com.rag.kb.KbChangeProducer;
import com.rag.kb.KbDocument;
import com.rag.kb.KbDocumentMapper;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

/** 知识管理接口：规则/商品变更 → MySQL upsert → 发 MQ → 消费者增量更新向量+ES */
@RestController
public class KbAdminController {

    private final KbDocumentMapper mapper;
    private final KbChangeProducer producer;

    public KbAdminController(KbDocumentMapper mapper, KbChangeProducer producer) {
        this.mapper = mapper;
        this.producer = producer;
    }

    /** 新增或修改文档（MySQL upsert + 发 MQ） */
    @PostMapping("/kb/update")
    public String update(@RequestBody KbDocument doc) {
        doc.setStatus(doc.getStatus() == null ? "ACTIVE" : doc.getStatus());
        doc.setUpdateTime(LocalDateTime.now());
        mapper.upsert(doc);
        producer.send(new KbChangeEvent(doc.getId(), KbChangeEvent.EVENT_UPDATE));
        return "已更新并通知重建索引: " + doc.getId();
    }

    /** 下架文档（MySQL 标记 OFFLINE + 发 MQ 删除事件） */
    @PostMapping("/kb/offline/{id}")
    public String offline(@PathVariable String id) {
        mapper.updateStatus(id, "OFFLINE");
        producer.send(new KbChangeEvent(id, KbChangeEvent.EVENT_DELETE));
        return "已下架并通知移除索引: " + id;
    }
}