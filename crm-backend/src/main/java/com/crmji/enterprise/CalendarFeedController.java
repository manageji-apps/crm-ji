package com.crmji.enterprise;

import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class CalendarFeedController {
    private final CalendarFeedService feed;
    public CalendarFeedController(CalendarFeedService feed) { this.feed = feed; }

    @GetMapping("/calendar/feed") public Map<String, Object> status() { return Map.of("exists", feed.exists()); }
    /** Creates (or replaces) the caller's private subscription link. The link is only returned here. */
    @PostMapping("/calendar/feed") public Map<String, Object> regenerate() { return feed.regenerate(); }

    @GetMapping("/public/calendar/{token}.ics")
    public ResponseEntity<String> ics(@PathVariable String token) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/calendar;charset=UTF-8")).cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options", "nosniff").header("Referrer-Policy", "no-referrer").body(feed.ics(token));
    }
}
