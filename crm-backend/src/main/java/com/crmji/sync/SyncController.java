package com.crmji.sync;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Mobile sync API (SRS 5.18): upload queued offline changes, download the cacheable snapshot. */
@RestController
@RequestMapping("/api/v1/sync")
public class SyncController {
    private final SyncService svc;
    public SyncController(SyncService svc) { this.svc = svc; }
    @PostMapping("/push") public Map<String, Object> push(@RequestBody SyncService.PushIn in) { return svc.push(in); }
    @GetMapping("/pull") public Map<String, Object> pull() { return svc.pull(); }
}
