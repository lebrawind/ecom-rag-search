package com.rag.kb;

/** 评测案例：一条用户问题 + 期望命中的文档 id 列表（JSON 数组字符串） + 查询类型分层标注 */
public class EvalCase {
    private Integer id;
    private String queryText;
    private String expectedAny;   // JSON 数组，如 ["R103","R102"]
    private String category;      // 业务主题（规则-优惠券 / 商品-物流…）
    private String qtype;         // 查询类型分层：TERM 术语型 / SEMANTIC 语义型 / MIXED 混合 / NEGATIVE 负例

    public Integer getId() { return id; }
    public void setId(Integer id) { this.id = id; }
    public String getQueryText() { return queryText; }
    public void setQueryText(String queryText) { this.queryText = queryText; }
    public String getExpectedAny() { return expectedAny; }
    public void setExpectedAny(String expectedAny) { this.expectedAny = expectedAny; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getQtype() { return qtype; }
    public void setQtype(String qtype) { this.qtype = qtype; }
}
