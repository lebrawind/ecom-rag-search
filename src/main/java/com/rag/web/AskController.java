package com.rag.web;

import com.rag.gen.AskResult;
import com.rag.gen.AskService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AskController {

    private final AskService askService;

    public AskController(AskService askService) { this.askService = askService; }

    @GetMapping("/ask")
    public AskResult ask(@RequestParam String q) {
        return askService.ask(q);
    }
}