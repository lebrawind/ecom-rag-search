package com.rag.web;

import com.rag.kb.KbDocument;
import com.rag.kb.KbDocumentMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 知识库元信息接口：验证导入结果用 */
@RestController
@RequestMapping("/kb")
public class KbController {

    private final KbDocumentMapper mapper;

    public KbController(KbDocumentMapper mapper) { this.mapper = mapper; }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        var all = mapper.findAll();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("documents", all.size());
        m.put("rules", all.stream().filter(d -> "PROMO_RULE".equals(d.getDocType())).count());
        m.put("products", all.stream().filter(d -> "PRODUCT".equals(d.getDocType())).count());
        m.put("active", all.stream().filter(d -> "ACTIVE".equals(d.getStatus())).count());
        m.put("offline", all.stream().filter(d -> "OFFLINE".equals(d.getStatus())).count());
        m.put("evalCases", mapper.countEvalCases());
        m.put("offlineIds", all.stream().filter(d -> "OFFLINE".equals(d.getStatus())).map(KbDocument::getId).toList());
        return m;
    }
}
