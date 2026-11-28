package com.crmji.comm;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/channels")
public class ChannelController {
    private final ChannelService svc;
    public ChannelController(ChannelService svc) { this.svc = svc; }

    @GetMapping("/config") public Map<String, Object> config() { return svc.config(); }

    @PostMapping("/send")
    public ResponseEntity<Map<String, Object>> send(@RequestBody ChannelService.SendIn in) {
        Map<String, Object> m = svc.send(in);
        return ResponseEntity.status("FAILED".equals(m.get("status")) ? 502 : 201).body(m);
    }

    /** Provider webhook target (use an API key with channel.send). */
    @PostMapping("/inbound") public ResponseEntity<Map<String, Object>> inbound(@RequestBody ChannelService.InboundIn in) { return ResponseEntity.status(201).body(svc.inbound(in)); }

    @GetMapping("/messages")
    public List<Map<String, Object>> messages(@RequestParam(required = false) String entityType, @RequestParam(required = false) UUID entityId,
                                              @RequestParam(required = false) UUID contactId, @RequestParam(required = false) String address, @RequestParam(defaultValue = "50") int size) {
        return svc.messages(entityType, entityId, contactId, address, size);
    }
}
