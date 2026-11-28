-- V6: optional AI assistance (SRS 5.16, 9.2): approved knowledge base for retrieval, and a usage log of every AI call.
CREATE SCHEMA IF NOT EXISTS ai;

-- Only APPROVED articles are ever used to answer questions. Editing an approved article puts it back to DRAFT (see KnowledgeHook).
CREATE TABLE ai.knowledge_articles (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  title text NOT NULL, body text NOT NULL, category text,
  status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','APPROVED','ARCHIVED')),
  approved_by uuid, approved_at timestamptz,
  tsv tsvector GENERATED ALWAYS AS (setweight(to_tsvector('english', coalesce(title, '')), 'A') || setweight(to_tsvector('english', coalesce(body, '')), 'B')) STORED,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, title),
  FOREIGN KEY (approved_by, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE INDEX knowledge_tsv ON ai.knowledge_articles USING gin (tsv);
CREATE INDEX knowledge_tenant_status ON ai.knowledge_articles (tenant_id, status);

-- One row per AI call. Prompts and answers are NOT stored (they may contain customer data): only what is needed to audit, bill and evaluate.
CREATE TABLE ai.requests (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  user_id uuid, task text NOT NULL CHECK (task IN ('SUMMARIZE','NEXT_ACTIONS','DRAFT_EMAIL','ASK')),
  entity text, entity_id uuid,
  provider text NOT NULL, model text, generated_by text NOT NULL CHECK (generated_by IN ('MODEL','RULES')),
  status text NOT NULL CHECK (status IN ('OK','DEGRADED','NO_ANSWER')),
  redactions int NOT NULL DEFAULT 0, prompt_chars int NOT NULL DEFAULT 0, output_chars int NOT NULL DEFAULT 0, latency_ms int NOT NULL DEFAULT 0,
  error text, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ai_requests_tenant_time ON ai.requests (tenant_id, created_at DESC);

ALTER TABLE ai.knowledge_articles ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON ai.knowledge_articles USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant());
ALTER TABLE ai.requests ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON ai.requests USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant());
GRANT USAGE ON SCHEMA ai TO crm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ai.knowledge_articles TO crm_app;
GRANT SELECT, INSERT ON ai.requests TO crm_app;      -- the usage log is append-only for the application

INSERT INTO identity.permissions (code, module, description) VALUES
 ('ai.use','ai','Use the AI assistant: summaries, suggested next steps, e-mail drafts and knowledge questions'),
 ('ai.admin','ai','Turn AI assistance on or off, see AI usage and evaluate lead scoring'),
 ('knowledge.read','ai','Read knowledge articles'),
 ('knowledge.write','ai','Create and edit knowledge articles (drafts)'),
 ('knowledge.delete','ai','Delete knowledge articles'),
 ('knowledge.approve','ai','Approve knowledge articles so that the assistant may answer from them');

INSERT INTO identity.role_permissions (role_id, tenant_id, permission_code)
SELECT r.id, r.tenant_id, p.code FROM identity.roles r
JOIN (VALUES
  ('ADMIN','ai.use'),('ADMIN','ai.admin'),('ADMIN','knowledge.read'),('ADMIN','knowledge.write'),('ADMIN','knowledge.delete'),('ADMIN','knowledge.approve'),
  ('SALES_MANAGER','ai.use'),('SALES_MANAGER','knowledge.read'),
  ('SALES_EXEC','ai.use'),('SALES_EXEC','knowledge.read'),
  ('MARKETING','ai.use'),('MARKETING','knowledge.read'),
  ('SUPPORT_AGENT','ai.use'),('SUPPORT_AGENT','knowledge.read'),('SUPPORT_AGENT','knowledge.write'),
  ('SUPPORT_MANAGER','ai.use'),('SUPPORT_MANAGER','knowledge.read'),('SUPPORT_MANAGER','knowledge.write'),('SUPPORT_MANAGER','knowledge.delete'),('SUPPORT_MANAGER','knowledge.approve'),
  ('ANALYST','ai.use'),('ANALYST','knowledge.read')) AS p(role_code, code) ON p.role_code = r.code
WHERE r.system
ON CONFLICT DO NOTHING;
