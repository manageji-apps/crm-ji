package com.crmji.integration;

/** An in-process event consumer. Delivery is at-least-once, so handlers run behind an idempotency guard (processed_events). */
public interface EventConsumer {
    String name();
    boolean handles(String eventType);
    void handle(Event event);
}
