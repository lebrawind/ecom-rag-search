package com.rag.web;

import com.rag.kb.SearchHit;
import com.rag.kb.SearchService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class SearchController {

    private final SearchService searchService;

    public SearchController(SearchService searchService) { this.searchService = searchService; }

    /** 混合检索：GET /search?q=跨店满减&mode=HYBRID&topK=5 */
    @GetMapping("/search")
    public List<SearchHit> search(@RequestParam String q,
                                  @RequestParam(defaultValue = "HYBRID") String mode,
                                  @RequestParam(defaultValue = "5") int topK) throws Exception {
        return searchService.search(q, topK, SearchService.Mode.valueOf(mode));
    }
}