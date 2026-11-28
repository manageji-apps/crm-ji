package com.crmji.integration;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

/** Event envelope (SRS 8.2). */
public record Event(UUID eventId, String eventType, int eventVersion, UUID tenantId, String aggregateType, UUID aggregateId,
                    Instant occurredAt, String correlationId, UUID actorId, String source, JsonNode data) {}
