package com.crmji.integration;

/** Where committed outbox events go. The default is in-process; a RabbitMQ adapter replaces it in the Standard profile. */
public interface EventPublisher {
    void publish(Event event) throws Exception;
}
