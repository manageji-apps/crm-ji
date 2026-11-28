package com.crmji.marketing;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Sliding-window limiter for the anonymous web-form endpoint: at most {@code crm.forms.max-per-window} submissions per form and client
 * address in the window. In memory, so it is per instance; behind a load balancer put a shared limiter in front (documented in OPERATIONS).
 */
@Component
public class FormRateLimiter {
    private final ConcurrentHashMap<String, Deque<Long>> hits = new ConcurrentHashMap<>();
    private final int max;
    private final long windowMs;
    public FormRateLimiter(@Value("${crm.forms.max-per-window:10}") int max, @Value("${crm.forms.window-seconds:600}") int windowSeconds) {
        this.max = max; this.windowMs = windowSeconds * 1000L;
    }
    public boolean allow(String key) {
        long now = System.currentTimeMillis();
        if (hits.size() > 20_000) hits.entrySet().removeIf(e -> { synchronized (e.getValue()) { return e.getValue().isEmpty() || now - e.getValue().peekLast() > windowMs; } });
        Deque<Long> d = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (d) {
            while (!d.isEmpty() && now - d.peekFirst() > windowMs) d.pollFirst();
            if (d.size() >= max) return false;
            d.addLast(now);
            return true;
        }
    }
}
