-- V9: Enterprise CRM specification gap closure ("Enterprise CRM Software.docx"): sales orders, contracts, targets, territories, partners and deal
-- registration, subscriptions (MRR / ARR), calendar, field visits, communication hub (conversations, messages, notifications), automation rules,
-- document templates and saved reports. All tenant-owned, Row-Level-Security protected, composite tenant-safe foreign keys.
CREATE SCHEMA IF NOT EXISTS comm;
CREATE SCHEMA IF NOT EXISTS automation;
CREATE SCHEMA IF NOT EXISTS reporting;

-- ---------------------------------------------------------------- territories
CREATE TABLE sales.territories (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, kind text NOT NULL DEFAULT 'CUSTOM' CHECK (kind IN ('COUNTRY','STATE','CITY','CUSTOM')),
  parent_id uuid, manager_id uuid, cities text[] NOT NULL DEFAULT '{}', states text[] NOT NULL DEFAULT '{}', revenue_target numeric(18,2) CHECK (revenue_target IS NULL OR revenue_target >= 0),
  active boolean NOT NULL DEFAULT true, description text,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name),
  FOREIGN KEY (parent_id, tenant_id) REFERENCES sales.territories(id, tenant_id),
  FOREIGN KEY (manager_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
ALTER TABLE sales.leads ADD COLUMN territory_id uuid;
ALTER TABLE sales.leads ADD FOREIGN KEY (territory_id, tenant_id) REFERENCES sales.territories(id, tenant_id);
ALTER TABLE sales.accounts ADD COLUMN territory_id uuid;
ALTER TABLE sales.accounts ADD FOREIGN KEY (territory_id, tenant_id) REFERENCES sales.territories(id, tenant_id);

-- ---------------------------------------------------------------- partners and deal registration
CREATE TABLE sales.partners (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, kind text NOT NULL DEFAULT 'RESELLER' CHECK (kind IN ('DEALER','DISTRIBUTOR','RESELLER','REFERRAL')),
  status text NOT NULL DEFAULT 'PROSPECT' CHECK (status IN ('PROSPECT','ONBOARDING','VERIFIED','ACTIVE','SUSPENDED','TERMINATED')),
  tier text, parent_partner_id uuid, territory_id uuid, account_id uuid, contact_name text, email text, phone text, tax_id text,
  commission_pct numeric(5,2) NOT NULL DEFAULT 0 CHECK (commission_pct BETWEEN 0 AND 100), sales_target numeric(18,2) CHECK (sales_target IS NULL OR sales_target >= 0),
  verified_at timestamptz, notes text,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name),
  FOREIGN KEY (parent_partner_id, tenant_id) REFERENCES sales.partners(id, tenant_id),
  FOREIGN KEY (territory_id, tenant_id) REFERENCES sales.territories(id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id)
);
CREATE TABLE sales.deal_registrations (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  partner_id uuid NOT NULL, opportunity_id uuid NOT NULL, status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED','EXPIRED')),
  protected_until date, decision_reason text, expected_value numeric(18,2),
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (partner_id, tenant_id) REFERENCES sales.partners(id, tenant_id),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id)
);
-- one live protection per opportunity: a second approved registration for the same deal is a channel conflict
CREATE UNIQUE INDEX deal_registration_one_approved ON sales.deal_registrations (tenant_id, opportunity_id) WHERE status = 'APPROVED';

-- ---------------------------------------------------------------- targets, orders, contracts
CREATE TABLE sales.sales_targets (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  scope text NOT NULL CHECK (scope IN ('USER','TEAM','TERRITORY','PARTNER')), user_id uuid, territory_id uuid, partner_id uuid, label text,
  metric text NOT NULL DEFAULT 'REVENUE' CHECK (metric IN ('REVENUE','QUANTITY','CONVERSION')),
  period text NOT NULL CHECK (period IN ('MONTH','QUARTER','YEAR')), period_start date NOT NULL, period_end date NOT NULL, target_value numeric(18,2) NOT NULL CHECK (target_value >= 0),
  currency char(3),
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  CHECK (period_end >= period_start),
  CHECK ((scope = 'USER') = (user_id IS NOT NULL)), CHECK ((scope = 'TERRITORY') = (territory_id IS NOT NULL)), CHECK ((scope = 'PARTNER') = (partner_id IS NOT NULL)),
  UNIQUE (id, tenant_id),
  FOREIGN KEY (user_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (territory_id, tenant_id) REFERENCES sales.territories(id, tenant_id),
  FOREIGN KEY (partner_id, tenant_id) REFERENCES sales.partners(id, tenant_id)
);
CREATE TABLE sales.order_counters (tenant_id uuid NOT NULL REFERENCES platform.tenants(id), year int NOT NULL, kind text NOT NULL, last_value int NOT NULL DEFAULT 0, PRIMARY KEY (tenant_id, year, kind));
CREATE TABLE sales.sales_orders (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  number text NOT NULL, status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','CONFIRMED','FULFILLED','CANCELLED')),
  account_id uuid NOT NULL, opportunity_id uuid, quotation_id uuid, owner_id uuid, currency char(3) NOT NULL DEFAULT 'INR',
  total numeric(18,2) NOT NULL DEFAULT 0 CHECK (total >= 0), order_date date NOT NULL DEFAULT current_date, delivery_date date, delivery_status text, cancel_reason text, notes text,
  confirmed_at timestamptz, cancelled_at timestamptz, erp_reference text,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, number),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id),
  FOREIGN KEY (quotation_id, tenant_id) REFERENCES quotes.quotations(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE TABLE sales.contracts (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  number text NOT NULL, title text NOT NULL, status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','IN_REVIEW','APPROVED','SIGNED','ACTIVE','EXPIRED','TERMINATED','RENEWED')),
  account_id uuid NOT NULL, opportunity_id uuid, owner_id uuid, start_date date, end_date date, value numeric(18,2) CHECK (value IS NULL OR value >= 0), currency char(3) NOT NULL DEFAULT 'INR',
  auto_renew boolean NOT NULL DEFAULT false, renewal_notice_days int NOT NULL DEFAULT 60 CHECK (renewal_notice_days BETWEEN 0 AND 365),
  contract_version int NOT NULL DEFAULT 1, signed_at timestamptz, signed_by text, signature_ref text, renewed_from uuid, document_id uuid, terms text, notice_sent_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  CHECK (end_date IS NULL OR start_date IS NULL OR end_date >= start_date),
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, number),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (renewed_from, tenant_id) REFERENCES sales.contracts(id, tenant_id)
);
CREATE INDEX contracts_expiry ON sales.contracts (tenant_id, end_date) WHERE status IN ('SIGNED','ACTIVE');

-- ---------------------------------------------------------------- subscriptions (recurring revenue)
CREATE TABLE sales.subscriptions (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  account_id uuid NOT NULL, product_id uuid, plan text NOT NULL, status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('TRIAL','ACTIVE','PAST_DUE','CANCELLED','EXPIRED')),
  billing_period text NOT NULL DEFAULT 'MONTHLY' CHECK (billing_period IN ('MONTHLY','QUARTERLY','YEARLY')),
  amount numeric(18,2) NOT NULL CHECK (amount >= 0), currency char(3) NOT NULL DEFAULT 'INR', start_date date NOT NULL DEFAULT current_date, end_date date, renewal_date date,
  auto_renew boolean NOT NULL DEFAULT true, owner_id uuid, contract_id uuid, previous_amount numeric(18,2), cancel_reason text, cancelled_at timestamptz, renewal_opportunity_id uuid,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (product_id, tenant_id) REFERENCES catalog.products(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (contract_id, tenant_id) REFERENCES sales.contracts(id, tenant_id),
  FOREIGN KEY (renewal_opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id)
);

-- ---------------------------------------------------------------- calendar and field visits
CREATE TABLE sales.calendar_events (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  title text NOT NULL, kind text NOT NULL DEFAULT 'MEETING' CHECK (kind IN ('MEETING','CALL','DEMO','APPOINTMENT','VISIT','OTHER')),
  starts_at timestamptz NOT NULL, ends_at timestamptz NOT NULL, all_day boolean NOT NULL DEFAULT false, location text, meeting_url text, recording_url text, minutes text,
  recurrence text CHECK (recurrence IS NULL OR recurrence IN ('DAILY','WEEKLY','MONTHLY')), recurrence_until date, shared boolean NOT NULL DEFAULT false,
  owner_id uuid, attendee_ids jsonb NOT NULL DEFAULT '[]', lead_id uuid, account_id uuid, contact_id uuid, opportunity_id uuid, status text NOT NULL DEFAULT 'SCHEDULED' CHECK (status IN ('SCHEDULED','COMPLETED','CANCELLED')),
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  CHECK (ends_at >= starts_at),
  UNIQUE (id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (lead_id, tenant_id) REFERENCES sales.leads(id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id)
);
CREATE INDEX calendar_events_time ON sales.calendar_events (tenant_id, starts_at);
-- Location is only ever recorded when the person explicitly checks in (consent is the act of checking in), never tracked in the background.
CREATE TABLE sales.visits (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  account_id uuid NOT NULL, contact_id uuid, owner_id uuid, planned_for date NOT NULL DEFAULT current_date, status text NOT NULL DEFAULT 'PLANNED' CHECK (status IN ('PLANNED','CHECKED_IN','COMPLETED','CANCELLED')),
  purpose text, notes text, outcome text, check_in_at timestamptz, check_in_lat numeric(9,6) CHECK (check_in_lat IS NULL OR check_in_lat BETWEEN -90 AND 90), check_in_lng numeric(9,6) CHECK (check_in_lng IS NULL OR check_in_lng BETWEEN -180 AND 180),
  check_out_at timestamptz, check_out_lat numeric(9,6), check_out_lng numeric(9,6), route_order int, travel_expense numeric(18,2) CHECK (travel_expense IS NULL OR travel_expense >= 0), currency char(3),
  photo_document_ids jsonb NOT NULL DEFAULT '[]', verified boolean NOT NULL DEFAULT false, verified_by uuid, offline_op_id uuid,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);

-- ---------------------------------------------------------------- communication hub
-- A conversation is a channel (public / private / direct) or is attached to one CRM record (contextual chat).
CREATE TABLE comm.conversations (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  kind text NOT NULL CHECK (kind IN ('PUBLIC','PRIVATE','DIRECT','RECORD')), name text, entity_type text CHECK (entity_type IS NULL OR entity_type IN ('lead','account','contact','opportunity','quotation','ticket','contract','order')), entity_id uuid,
  archived boolean NOT NULL DEFAULT false, retention_days int CHECK (retention_days IS NULL OR retention_days > 0),
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  CHECK ((kind = 'RECORD') = (entity_id IS NOT NULL)),
  UNIQUE (id, tenant_id)
);
CREATE UNIQUE INDEX conversation_one_per_record ON comm.conversations (tenant_id, entity_type, entity_id) WHERE kind = 'RECORD';
CREATE TABLE comm.conversation_members (
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id), conversation_id uuid NOT NULL, user_id uuid NOT NULL, last_read_at timestamptz, joined_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (conversation_id, user_id),
  FOREIGN KEY (conversation_id, tenant_id) REFERENCES comm.conversations(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (user_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE TABLE comm.messages (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  conversation_id uuid NOT NULL, author_id uuid NOT NULL, body text NOT NULL CHECK (length(body) BETWEEN 1 AND 8000), parent_id uuid, mentions uuid[] NOT NULL DEFAULT '{}',
  document_ids uuid[] NOT NULL DEFAULT '{}', reactions jsonb NOT NULL DEFAULT '{}', pinned boolean NOT NULL DEFAULT false,
  edited_at timestamptz, deleted_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
  tsv tsvector GENERATED ALWAYS AS (to_tsvector('simple', body)) STORED,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (conversation_id, tenant_id) REFERENCES comm.conversations(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (author_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (parent_id, tenant_id) REFERENCES comm.messages(id, tenant_id)
);
CREATE INDEX messages_conversation ON comm.messages (conversation_id, created_at);
CREATE INDEX messages_tsv ON comm.messages USING gin (tsv);
-- The original text of every edited or deleted message is kept here (SRS 11.2: deletion with audit history).
CREATE TABLE comm.message_history (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id), message_id uuid NOT NULL, action text NOT NULL CHECK (action IN ('EDIT','DELETE')),
  old_body text NOT NULL, actor_id uuid NOT NULL, at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (message_id, tenant_id) REFERENCES comm.messages(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE comm.notifications (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id), user_id uuid NOT NULL,
  kind text NOT NULL, title text NOT NULL, body text, entity_type text, entity_id uuid, read_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, tenant_id),
  FOREIGN KEY (user_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE INDEX notifications_user ON comm.notifications (user_id, created_at DESC);

-- ---------------------------------------------------------------- automation (business rules + workflow actions)
-- Rules are data, never code: a trigger event, a few validated conditions and one allow-listed action.
CREATE TABLE automation.rules (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, description text, active boolean NOT NULL DEFAULT false, trigger_event text NOT NULL,
  conditions jsonb NOT NULL DEFAULT '[]', action text NOT NULL CHECK (action IN ('CREATE_TASK','NOTIFY','ADD_TAG','ASSIGN_OWNER')), action_config jsonb NOT NULL DEFAULT '{}',
  rule_version int NOT NULL DEFAULT 1, runs int NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE automation.rule_runs (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id), rule_id uuid NOT NULL, event_id uuid, status text NOT NULL CHECK (status IN ('DONE','SKIPPED','FAILED')),
  detail text, duration_ms int, created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (rule_id, tenant_id) REFERENCES automation.rules(id, tenant_id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX rule_runs_once_per_event ON automation.rule_runs (rule_id, event_id) WHERE event_id IS NOT NULL;

-- ---------------------------------------------------------------- document templates and saved reports
CREATE TABLE documents.templates (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, kind text NOT NULL DEFAULT 'OTHER' CHECK (kind IN ('QUOTATION','PROPOSAL','CONTRACT','AGREEMENT','LETTER','MINUTES','REPORT','EMAIL','OTHER')),
  entity_type text CHECK (entity_type IS NULL OR entity_type IN ('lead','account','contact','opportunity','quotation','ticket','contract','order')),
  body text NOT NULL, active boolean NOT NULL DEFAULT true, template_version int NOT NULL DEFAULT 1,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE reporting.saved_reports (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, module text NOT NULL CHECK (module IN ('leads','accounts','contacts','opportunities','tasks','contracts','orders','subscriptions','visits')),
  definition jsonb NOT NULL DEFAULT '{}', chart text NOT NULL DEFAULT 'TABLE' CHECK (chart IN ('TABLE','BAR','LINE','PIE','FUNNEL','KPI')), shared boolean NOT NULL DEFAULT false, pinned boolean NOT NULL DEFAULT false,
  owner_id uuid,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE TABLE reporting.saved_searches (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id), user_id uuid NOT NULL, query text NOT NULL CHECK (length(query) BETWEEN 1 AND 300),
  pinned boolean NOT NULL DEFAULT false, created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, tenant_id),
  FOREIGN KEY (user_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
-- custom field definitions: values live in the existing `custom` jsonb column of leads, accounts, contacts and opportunities
CREATE TABLE automation.custom_fields (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  entity text NOT NULL CHECK (entity IN ('leads','accounts','contacts','opportunities')), key text NOT NULL CHECK (key ~ '^[a-z][a-z0-9_]{1,40}$'), label text NOT NULL,
  type text NOT NULL CHECK (type IN ('TEXT','NUMBER','DATE','BOOLEAN','SELECT')), options text[] NOT NULL DEFAULT '{}', required boolean NOT NULL DEFAULT false, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, entity, key)
);

-- ---------------------------------------------------------------- row-level security and privileges
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['sales.territories','sales.partners','sales.deal_registrations','sales.sales_targets','sales.order_counters','sales.sales_orders','sales.contracts',
    'sales.subscriptions','sales.calendar_events','sales.visits','comm.conversations','comm.conversation_members','comm.messages','comm.message_history','comm.notifications',
    'automation.rules','automation.rule_runs','automation.custom_fields','documents.templates','reporting.saved_reports','reporting.saved_searches']
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON %s USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant())', t);
  END LOOP;
END $$;
GRANT USAGE ON SCHEMA comm, automation, reporting TO crm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA comm, automation, reporting TO crm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA sales, documents TO crm_app;
REVOKE UPDATE, DELETE ON comm.message_history FROM crm_app;   -- the history of edited / deleted messages is append-only

-- Cross-tenant listing for the periodic monitor (identifiers only); each hit is then handled inside its own tenant context.
CREATE FUNCTION sales.due_renewals(max_rows int) RETURNS TABLE (tenant_id uuid, kind text, record_id uuid)
LANGUAGE sql SECURITY DEFINER SET search_path = sales, pg_temp STABLE AS $$
  SELECT c.tenant_id, 'CONTRACT_NOTICE', c.id FROM sales.contracts c
   WHERE c.status IN ('SIGNED','ACTIVE') AND c.end_date IS NOT NULL AND c.end_date > current_date AND c.end_date <= current_date + c.renewal_notice_days
     AND c.notice_sent_at IS NULL
  UNION ALL
  SELECT c.tenant_id, 'CONTRACT_EXPIRED', c.id FROM sales.contracts c WHERE c.status IN ('SIGNED','ACTIVE') AND c.end_date IS NOT NULL AND c.end_date < current_date
  UNION ALL
  SELECT s.tenant_id, 'SUBSCRIPTION_RENEWAL', s.id FROM sales.subscriptions s
   WHERE s.status IN ('ACTIVE','TRIAL') AND s.renewal_date IS NOT NULL AND s.renewal_date <= current_date + 30 AND s.renewal_opportunity_id IS NULL
  LIMIT max_rows
$$;
REVOKE ALL ON FUNCTION sales.due_renewals(int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION sales.due_renewals(int) TO crm_app;

-- ---------------------------------------------------------------- permissions
INSERT INTO identity.permissions (code, module, description) VALUES
 ('order.read','sales','Read sales orders'),('order.write','sales','Create, confirm, amend and cancel sales orders'),('order.all','sales','See every sales order, not only own'),
 ('contract.read','sales','Read contracts'),('contract.write','sales','Create, approve, sign, amend and renew contracts'),('contract.all','sales','See every contract, not only own'),
 ('target.read','sales','Read sales targets and attainment'),('target.write','sales','Set sales targets'),
 ('territory.read','sales','Read territories'),('territory.write','sales','Manage territories'),
 ('partner.read','sales','Read partners and deal registrations'),('partner.write','sales','Manage partners and decide deal registrations'),
 ('subscription.read','sales','Read subscriptions and recurring revenue'),('subscription.write','sales','Manage subscriptions'),('subscription.all','sales','See every subscription, not only own'),
 ('calendar.read','sales','Read calendar events'),('calendar.write','sales','Create calendar events'),('calendar.all','sales','See every event, not only own and shared'),
 ('visit.read','sales','Read field visits'),('visit.write','sales','Plan, check in and report field visits'),('visit.all','sales','See every visit, not only own'),
 ('chat.use','comm','Use chat channels, record conversations and notifications'),('chat.admin','comm','Moderate chat: archive channels and see every private channel'),
 ('automation.read','automation','Read automation rules and their run history'),('automation.write','automation','Create, edit and switch automation rules'),
 ('template.read','documents','Read document templates'),('template.write','documents','Create and edit document templates'),
 ('report.write','reporting','Create, share and delete saved reports'),('customfield.write','automation','Define custom fields');

INSERT INTO identity.role_permissions (role_id, tenant_id, permission_code)
SELECT r.id, r.tenant_id, p.code FROM identity.roles r
JOIN (VALUES
 ('ADMIN','order.read'),('ADMIN','order.write'),('ADMIN','order.all'),('ADMIN','contract.read'),('ADMIN','contract.write'),('ADMIN','contract.all'),('ADMIN','target.read'),('ADMIN','target.write'),
 ('ADMIN','territory.read'),('ADMIN','territory.write'),('ADMIN','partner.read'),('ADMIN','partner.write'),('ADMIN','subscription.read'),('ADMIN','subscription.write'),('ADMIN','subscription.all'),
 ('ADMIN','calendar.read'),('ADMIN','calendar.write'),('ADMIN','calendar.all'),('ADMIN','visit.read'),('ADMIN','visit.write'),('ADMIN','visit.all'),('ADMIN','chat.use'),('ADMIN','chat.admin'),
 ('ADMIN','automation.read'),('ADMIN','automation.write'),('ADMIN','template.read'),('ADMIN','template.write'),('ADMIN','report.write'),('ADMIN','customfield.write'),
 ('SALES_MANAGER','order.read'),('SALES_MANAGER','order.write'),('SALES_MANAGER','order.all'),('SALES_MANAGER','contract.read'),('SALES_MANAGER','contract.write'),('SALES_MANAGER','contract.all'),
 ('SALES_MANAGER','target.read'),('SALES_MANAGER','target.write'),('SALES_MANAGER','territory.read'),('SALES_MANAGER','territory.write'),('SALES_MANAGER','partner.read'),('SALES_MANAGER','partner.write'),
 ('SALES_MANAGER','subscription.read'),('SALES_MANAGER','subscription.write'),('SALES_MANAGER','subscription.all'),('SALES_MANAGER','calendar.read'),('SALES_MANAGER','calendar.write'),('SALES_MANAGER','calendar.all'),
 ('SALES_MANAGER','visit.read'),('SALES_MANAGER','visit.write'),('SALES_MANAGER','visit.all'),('SALES_MANAGER','chat.use'),('SALES_MANAGER','automation.read'),('SALES_MANAGER','template.read'),('SALES_MANAGER','template.write'),('SALES_MANAGER','report.write'),
 ('SALES_EXEC','order.read'),('SALES_EXEC','order.write'),('SALES_EXEC','contract.read'),('SALES_EXEC','contract.write'),('SALES_EXEC','target.read'),('SALES_EXEC','territory.read'),('SALES_EXEC','partner.read'),
 ('SALES_EXEC','subscription.read'),('SALES_EXEC','subscription.write'),('SALES_EXEC','calendar.read'),('SALES_EXEC','calendar.write'),('SALES_EXEC','visit.read'),('SALES_EXEC','visit.write'),('SALES_EXEC','chat.use'),('SALES_EXEC','template.read'),
 ('MARKETING','territory.read'),('MARKETING','calendar.read'),('MARKETING','calendar.write'),('MARKETING','chat.use'),('MARKETING','template.read'),('MARKETING','template.write'),
 ('SUPPORT_AGENT','calendar.read'),('SUPPORT_AGENT','calendar.write'),('SUPPORT_AGENT','chat.use'),('SUPPORT_AGENT','template.read'),
 ('SUPPORT_MANAGER','calendar.read'),('SUPPORT_MANAGER','calendar.write'),('SUPPORT_MANAGER','calendar.all'),('SUPPORT_MANAGER','chat.use'),('SUPPORT_MANAGER','template.read'),('SUPPORT_MANAGER','template.write'),('SUPPORT_MANAGER','automation.read'),
 ('ANALYST','order.read'),('ANALYST','order.all'),('ANALYST','contract.read'),('ANALYST','contract.all'),('ANALYST','target.read'),('ANALYST','territory.read'),('ANALYST','partner.read'),
 ('ANALYST','subscription.read'),('ANALYST','subscription.all'),('ANALYST','calendar.read'),('ANALYST','visit.read'),('ANALYST','visit.all'),('ANALYST','chat.use'),('ANALYST','template.read'),('ANALYST','report.write')
) AS p(role_code, code) ON p.role_code = r.code
WHERE r.system
ON CONFLICT DO NOTHING;
