package com.rag.eval;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

@RestController
public class RecallEvalController {

    private final RecallEvalService service;

    public RecallEvalController(RecallEvalService service) { this.service = service; }

    /**
     * GET /eval/recall —— 默认用固定的新鲜度基准时间（结果可复现）。
     * 可选 refTime（ISO 格式，如 2026-12-07T12:00:00）：换一个基准时间，
     * 看"近 7 天更新的文档占比"如何影响 ①②③ 档。
     */
    @GetMapping("/eval/recall")
    public String run(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime refTime)
            throws Exception {
        LocalDateTime t = refTime != null ? refTime : RecallEvalService.EVAL_REF_TIME;
        String report = service.run(t);
        Files.writeString(Path.of("eval-recall.md"), report);
        return report;   // 接口返回报告本体——消费方直接拿到数据，而不是“去文件里找”的提示
    }

    /**
     * GET /eval/adaptive —— ⑤ 自适应加权实验（holdout 纪律）：
     * TERM/MIXED 每 3 条留 1 条进 holdout，τ 只在训练集扫，holdout 上与 ⑥ 生产对比。
     * 自适应信号：编号模式 → kw=5+msm=0%；bigram 覆盖率 ≥ τ → kw=3；否则 kw=1。
     */
    @GetMapping("/eval/adaptive")
    public String adaptive() throws Exception {
        String report = service.runAdaptive();
        Files.writeString(Path.of("eval-adaptive.md"), report);
        return report;
    }
}
