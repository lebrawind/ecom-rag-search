package com.rag.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;

/**
 * 首次启动把语料与评测集灌入 MySQL（表为空时才导入，幂等）。
 * 语料是 JSON 文件而非 SQL 脚本：结构化、易维护，content_hash 在此统一计算。
 * @Order(1)：必须在 ES 索引引导（@Order(2)）之前执行——ES 要从库里读 ACTIVE 文档。
 */
@Order(1)
@Component
public class CorpusLoader implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CorpusLoader.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KbDocumentMapper mapper;

    public CorpusLoader(KbDocumentMapper mapper) { this.mapper = mapper; }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (mapper.countAll() == 0) {
            JsonNode docs = MAPPER.readTree(new ClassPathResource("corpus/kb_documents.json").getInputStream());
            int n = 0;
            for (JsonNode d : docs) {
                KbDocument doc = new KbDocument();
                doc.setId(d.get("id").asText());
                doc.setDocType(d.get("docType").asText());
                doc.setCategory(d.get("category").asText());
                doc.setTitle(d.get("title").asText());
                doc.setContent(d.get("content").asText());
                doc.setStatus(d.path("status").asText("ACTIVE"));
                doc.setUpdateTime(LocalDateTime.parse(d.path("updateTime").asText("2026-11-20T10:00:00")));
                doc.setContentHash(sha256(doc.getTitle() + "\n" + doc.getContent()));
                mapper.upsert(doc);
                n++;
            }
            log.info("[语料导入] {} 条知识文档", n);
        } else {
            log.info("[语料导入] 表非空（{} 条），跳过", mapper.countAll());
        }

        if (mapper.countEvalCases() == 0) {
            JsonNode cases = MAPPER.readTree(new ClassPathResource("corpus/eval_cases.json").getInputStream());
            int n = 0;
            for (JsonNode c : cases) {
                EvalCase ec = new EvalCase();
                ec.setId(c.get("id").asInt());
                ec.setQueryText(c.get("query").asText());
                ec.setExpectedAny(MAPPER.writeValueAsString(c.get("expectedAny")));
                ec.setCategory(c.get("category").asText());
                mapper.insertEvalCase(ec);
                n++;
            }
            log.info("[评测集导入] {} 条", n);
        }
    }

    static String sha256(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    }
}
