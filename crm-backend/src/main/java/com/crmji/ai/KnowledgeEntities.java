package com.crmji.ai;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.EntityDef;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static com.crmji.shared.Field.text;
import static com.crmji.shared.Field.ts;
import static com.crmji.shared.Field.uuid;

/** Knowledge articles served by the generic CRUD framework. Approval is a separate permission because approved text feeds the assistant's answers. */
@Configuration
public class KnowledgeEntities {
    static class KnowledgeHook implements EntityDef.Hook {
        @Override public void beforeCreate(Map<String, Object> v) {
            if (!"DRAFT".equals(v.getOrDefault("status", "DRAFT"))) throw ApiException.invalid("status", "A new article starts as a draft and is approved by someone with approval rights");
            v.put("status", "DRAFT");
        }
        @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
            CrmPrincipal p = CrmPrincipal.require();
            String from = (String) existing.get("status"), to = (String) ch.getOrDefault("status", from);
            boolean contentChanged = (ch.containsKey("title") && !Objects.equals(ch.get("title"), existing.get("title")))
                || (ch.containsKey("body") && !Objects.equals(ch.get("body"), existing.get("body")));
            if ("APPROVED".equals(to) && !"APPROVED".equals(from)) {
                if (!p.has("knowledge.approve")) throw ApiException.forbidden("You may not approve knowledge articles");
                if (contentChanged) throw ApiException.conflict("EDIT_THEN_APPROVE", "Save the changes first, then approve the article as a separate step");
                ch.put("approved_by", p.userId());
                ch.put("approved_at", OffsetDateTime.now());
            } else if ("APPROVED".equals(from) && contentChanged) {
                // edited text has not been reviewed: it stops being used until it is approved again
                ch.put("status", "DRAFT");
                ch.put("approved_by", null);
                ch.put("approved_at", null);
            } else if (!"APPROVED".equals(to)) {
                ch.put("approved_by", null);
                ch.put("approved_at", null);
            }
        }
    }

    @Bean EntityDef knowledgeArticles() {
        return new EntityDef("knowledge-articles", "ai.knowledge_articles", "knowledge").events("knowledge_article").sort("updated_at DESC").hook(new KnowledgeHook())
            .fields(text("title").req().max(200).search().sort(), text("body").req().max(20000), text("category").max(100).filter(),
                text("status").in("DRAFT", "APPROVED", "ARCHIVED").filter().sort(), uuid("approved_by").sys(), ts("approved_at").sys())
            .extra("(SELECT u.full_name FROM identity.users u WHERE u.id = t.approved_by) AS approved_by_name");
    }
}
