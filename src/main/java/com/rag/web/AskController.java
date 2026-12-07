package com.rag.web;

import com.rag.gen.AskResult;
import com.rag.gen.AskService;
import com.rag.kb.SearchService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AskController {

    private final AskService askService;

    public AskController(AskService askService) { this.askService = askService; }

    /** 问答：GET /ask?q=...；可选 category / docType = 只在该业务线的知识里检索（前置过滤） */
    @GetMapping("/ask")
    public AskResult ask(@RequestParam String q,
                         @RequestParam(required = false) String category,
                         @RequestParam(required = false) String docType) {
        return askService.ask(q, SearchService.Filter.of(docType, category));
    }
}
