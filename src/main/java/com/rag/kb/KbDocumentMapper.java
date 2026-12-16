package com.rag.kb;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Collection;
import java.util.List;

/** 知识文档表的 MyBatis Mapper：注解 SQL，不引 XML */
@Mapper
public interface KbDocumentMapper {

    @Select("SELECT COUNT(*) FROM kb_document")
    long countAll();

    @Select("SELECT * FROM kb_document ORDER BY id")
    List<KbDocument> findAll();

    @Select("SELECT * FROM kb_document WHERE id = #{id}")
    KbDocument findById(@Param("id") String id);

    /** 批量按 id 查：融合候选的新鲜度检查用——一次查询代替 N 次 findById（分段计时暴露的 N+1） */
    @Select("""
        <script>
        SELECT * FROM kb_document WHERE id IN
        <foreach collection='ids' item='i' open='(' separator=',' close=')'>#{i}</foreach>
        </script>
        """)
    List<KbDocument> findByIds(@Param("ids") Collection<String> ids);

    @Select("SELECT * FROM kb_document WHERE status = 'ACTIVE' ORDER BY id")
    List<KbDocument> findActive();

    /** UPSERT：业务主键 id 冲突时覆盖内容并 version+1（变更管道与全量导入共用） */
    @Insert("""
        INSERT INTO kb_document(id, doc_type, category, title, content, status, version, content_hash, update_time)
        VALUES(#{id}, #{docType}, #{category}, #{title}, #{content}, #{status}, 1, #{contentHash}, #{updateTime})
        ON DUPLICATE KEY UPDATE
          doc_type = VALUES(doc_type), category = VALUES(category), title = VALUES(title),
          content = VALUES(content), status = VALUES(status),
          version = version + 1, content_hash = VALUES(content_hash), update_time = VALUES(update_time)
        """)
    int upsert(KbDocument doc);

    @Update("UPDATE kb_document SET status = #{status}, version = version + 1, update_time = NOW() WHERE id = #{id}")
    int updateStatus(@Param("id") String id, @Param("status") String status);

    // ---- 评测集 ----
    @Select("SELECT COUNT(*) FROM kb_eval_case")
    long countEvalCases();

    @Insert("INSERT IGNORE INTO kb_eval_case(id, query_text, expected_any, category, qtype) VALUES(#{id}, #{queryText}, #{expectedAny}, #{category}, #{qtype})")
    int insertEvalCase(EvalCase c);

    @Select("SELECT * FROM kb_eval_case ORDER BY id")
    List<EvalCase> findAllEvalCases();
}
