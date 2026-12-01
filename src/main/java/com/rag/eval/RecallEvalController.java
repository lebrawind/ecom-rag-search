package com.rag.eval;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;

@RestController
public class RecallEvalController {

    private final RecallEvalService service;

    public RecallEvalController(RecallEvalService service) { this.service = service; }

    @GetMapping("/eval/recall")
    public String run() throws Exception {
        String report = service.run();
        Files.writeString(Path.of("eval-recall.md"), report);
        return "检索评测完成，报告已写入 eval-recall.md";
    }
}