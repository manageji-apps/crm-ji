package com.crmji.support;

import com.crmji.shared.EntityDef;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static com.crmji.shared.Field.bool;
import static com.crmji.shared.Field.integer;
import static com.crmji.shared.Field.text;

/** Helpdesk configuration resources. Anyone who works tickets can read them; only {@code support.configure} changes them. */
@Configuration
public class SupportEntities {
    @Bean EntityDef ticketCategories() {
        return new EntityDef("ticket-categories", "support.categories", "ticket").perms("ticket.read", "support.configure", "support.configure").events("ticket_category").sort("name ASC")
            .fields(text("name").req().max(100).search().sort(), bool("active").filter());
    }
    @Bean EntityDef ticketQueues() {
        return new EntityDef("ticket-queues", "support.queues", "ticket").perms("ticket.read", "support.configure", "support.configure").events("ticket_queue").sort("name ASC")
            .fields(text("name").req().max(100).search().sort(), bool("active").filter());
    }
    @Bean EntityDef slaPolicies() {
        return new EntityDef("sla-policies", "support.sla_policies", "ticket").perms("ticket.read", "support.configure", "support.configure").events("sla_policy")
            .sort("CASE priority WHEN 'URGENT' THEN 1 WHEN 'HIGH' THEN 2 WHEN 'NORMAL' THEN 3 ELSE 4 END")
            .fields(text("name").req().max(100), text("priority").req().in("LOW", "NORMAL", "HIGH", "URGENT").filter(), integer("response_minutes").req(),
                integer("resolution_minutes").req(), bool("business_hours_only"), integer("warn_pct"), bool("active").filter());
    }
}
