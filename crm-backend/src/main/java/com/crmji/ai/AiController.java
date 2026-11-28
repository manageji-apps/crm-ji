package com.crmji.ai;

import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** AI API (SRS 7: POST /ai/assist, POST /ai/summarize). Knowledge articles are the generic resource {@code /knowledge-articles}. */
@RestController
@RequestMapping("/api/v1/ai")
public class AiController {
    private final AiService svc;
    public AiController(AiService svc) { this.svc = svc; }

    @GetMapping("/status") public Map<String, Object> status() { return svc.status(); }
    @PutMapping("/settings") public Map<String, Object> settings(@RequestBody AiService.SettingsIn in) { return svc.setEnabled(in); }
    @PostMapping("/summarize") public Map<String, Object> summarize(@RequestBody AiService.RecordIn in) { return svc.summarize(in); }
    @PostMapping("/assist") public Map<String, Object> assist(@RequestBody AiService.RecordIn in) { return svc.nextActions(in); }
    @PostMapping("/draft-email") public Map<String, Object> draft(@RequestBody AiService.DraftIn in) { return svc.draftEmail(in); }
    @PostMapping("/ask") public Map<String, Object> ask(@RequestBody AiService.AskIn in) { return svc.ask(in); }
    @GetMapping("/lead-scoring/leads/{id}") public Map<String, Object> explain(@PathVariable UUID id) { return svc.explainScore(id); }
    @GetMapping("/lead-scoring/evaluation") public Map<String, Object> evaluation() { return svc.evaluateScoring(); }
    @GetMapping("/usage") public Map<String, Object> usage() { return svc.usage(); }
}
