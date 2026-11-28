package com.crmji.integration;

import org.springframework.stereotype.Component;

@Component
public class InProcessEventPublisher implements EventPublisher {
    private final ConsumerRunner runner;
    public InProcessEventPublisher(ConsumerRunner runner) { this.runner = runner; }
    @Override public void publish(Event event) { runner.deliver(event); }
}
