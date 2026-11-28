-- V1 foundation: schemas, tenancy, identity, core sales, outbox, audit, documents.
-- Conventions (SRS 6.3): UUID keys, TIMESTAMPTZ, NUMERIC money, tenant_id on every tenant table,
-- composite tenant-aware foreign keys, optimistic locking via "version", Row-Level Security as defence in depth.

CREATE SCHEMA IF NOT EXISTS platform;
CREATE SCHEMA IF NOT EXISTS organization;
CREATE SCHEMA IF NOT EXISTS identity;
CREATE SCHEMA IF NOT EXISTS idp;          -- local identity provider (replaced by Keycloak in the Standard profile)
CREATE SCHEMA IF NOT EXISTS sales;
CREATE SCHEMA IF NOT EXISTS documents;
CREATE SCHEMA IF NOT EXISTS integration;
CREATE SCHEMA IF NOT EXISTS audit;

-- ---------------------------------------------------------------- tenant context
CREATE FUNCTION platform.current_tenant() RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT NULLIF(current_setting('app.tenant_id', true), '')::uuid $$;

-- ---------------------------------------------------------------- platform
CREATE TABLE platform.tenants (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  name text NOT NULL,
  slug text NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$'),
  status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','SUSPENDED','DEACTIVATED')),
  plan text NOT NULL DEFAULT 'ESSENTIAL',
  deployment_mode text NOT NULL DEFAULT 'SAAS' CHECK (deployment_mode IN ('SAAS','ON_PREMISES')),
  locale text NOT NULL DEFAULT 'en-IN',
  timezone text NOT NULL DEFAULT 'Asia/Kolkata',
  currency char(3) NOT NULL DEFAULT 'INR',
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE platform.tenant_modules (
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  module text NOT NULL,
  enabled boolean NOT NULL DEFAULT true,
  PRIMARY KEY (tenant_id, module)
);

-- ---------------------------------------------------------------- organization
CREATE TABLE organization.currencies (code char(3) PRIMARY KEY, name text NOT NULL, symbol text NOT NULL);
INSERT INTO organization.currencies VALUES
 ('INR','Indian Rupee','₹'),('USD','US Dollar','$'),('EUR','Euro','€'),('GBP','Pound Sterling','£'),
 ('AED','UAE Dirham','AED'),('SGD','Singapore Dollar','S$'),('AUD','Australian Dollar','A$');

CREATE TABLE organization.organizations (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, legal_name text, tax_id text, website text, phone text, email text,
  address_line1 text, city text, state text, postal_code text, country text,
  fiscal_year_start_month int NOT NULL DEFAULT 4 CHECK (fiscal_year_start_month BETWEEN 1 AND 12),
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid,
  updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id)
);
CREATE TABLE organization.branches (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, code text, city text, state text, country text, phone text, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid,
  updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE organization.departments (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, code text, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid,
  updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE organization.settings (
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  key text NOT NULL, value jsonb NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  PRIMARY KEY (tenant_id, key)
);

-- ---------------------------------------------------------------- identity (CRM profiles; credentials live in the IdP)
CREATE TABLE identity.permissions (code text PRIMARY KEY, module text NOT NULL, description text NOT NULL);
CREATE TABLE identity.roles (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  code text NOT NULL, name text NOT NULL, description text, system boolean NOT NULL DEFAULT false,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, code)
);
CREATE TABLE identity.role_permissions (
  role_id uuid NOT NULL, tenant_id uuid NOT NULL,
  permission_code text NOT NULL REFERENCES identity.permissions(code),
  PRIMARY KEY (role_id, permission_code),
  FOREIGN KEY (role_id, tenant_id) REFERENCES identity.roles(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE identity.users (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  idp_subject uuid NOT NULL UNIQUE,
  email text NOT NULL, full_name text NOT NULL, phone text, job_title text,
  status text NOT NULL DEFAULT 'INVITED' CHECK (status IN ('INVITED','ACTIVE','DEACTIVATED')),
  branch_id uuid, department_id uuid, manager_id uuid,
  accepts_leads boolean NOT NULL DEFAULT true, last_assigned_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid,
  updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (branch_id, tenant_id) REFERENCES organization.branches(id, tenant_id),
  FOREIGN KEY (department_id, tenant_id) REFERENCES organization.departments(id, tenant_id),
  FOREIGN KEY (manager_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE UNIQUE INDEX users_tenant_email ON identity.users (tenant_id, lower(email));
CREATE TABLE identity.user_roles (
  user_id uuid NOT NULL, role_id uuid NOT NULL, tenant_id uuid NOT NULL,
  PRIMARY KEY (user_id, role_id),
  FOREIGN KEY (user_id, tenant_id) REFERENCES identity.users(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (role_id, tenant_id) REFERENCES identity.roles(id, tenant_id) ON DELETE CASCADE
);

-- ---------------------------------------------------------------- local identity provider
CREATE TABLE idp.accounts (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),     -- the "sub" claim
  email text NOT NULL,
  password_hash text,
  status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('INVITED','ACTIVE','DISABLED')),
  failed_attempts int NOT NULL DEFAULT 0, locked_until timestamptz,
  invite_token_hash text, invite_expires_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), last_login_at timestamptz
);
CREATE UNIQUE INDEX idp_accounts_email ON idp.accounts (lower(email));
CREATE UNIQUE INDEX idp_accounts_invite ON idp.accounts (invite_token_hash) WHERE invite_token_hash IS NOT NULL;
CREATE TABLE idp.refresh_tokens (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  account_id uuid NOT NULL REFERENCES idp.accounts(id) ON DELETE CASCADE,
  token_hash text NOT NULL UNIQUE, expires_at timestamptz NOT NULL,
  revoked boolean NOT NULL DEFAULT false, created_at timestamptz NOT NULL DEFAULT now()
);

-- Server-side membership lookups that must work before a tenant is known.
CREATE FUNCTION identity.resolve_subject(p_subject uuid)
RETURNS TABLE (tenant_id uuid, user_id uuid, status text, tenant_status text)
LANGUAGE sql SECURITY DEFINER SET search_path = identity, platform, pg_temp AS
$$ SELECT u.tenant_id, u.id, u.status, t.status FROM identity.users u JOIN platform.tenants t ON t.id = u.tenant_id WHERE u.idp_subject = p_subject $$;

-- ---------------------------------------------------------------- sales
CREATE TABLE sales.lead_sources (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE sales.accounts (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, type text NOT NULL DEFAULT 'PROSPECT' CHECK (type IN ('PROSPECT','CUSTOMER','PARTNER','OTHER')),
  status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','INACTIVE')),
  industry text, website text, phone text, email text, employees int, annual_revenue numeric(18,2),
  parent_account_id uuid, owner_id uuid, health_score int CHECK (health_score BETWEEN 0 AND 100),
  address_line1 text, city text, state text, postal_code text, country text,
  tags text[] NOT NULL DEFAULT '{}', notes text, last_activity_at timestamptz, custom jsonb NOT NULL DEFAULT '{}',
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (parent_account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE INDEX accounts_tenant_name ON sales.accounts (tenant_id, lower(name));
CREATE INDEX accounts_name_trgm ON sales.accounts USING gin (lower(name) gin_trgm_ops);
CREATE TABLE sales.contacts (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  first_name text, last_name text NOT NULL, email text, phone text, mobile text, job_title text,
  account_id uuid, owner_id uuid,
  address_line1 text, city text, state text, postal_code text, country text,
  consent_email boolean NOT NULL DEFAULT false, consent_phone boolean NOT NULL DEFAULT false, consent_at timestamptz, opt_out boolean NOT NULL DEFAULT false,
  tags text[] NOT NULL DEFAULT '{}', notes text, custom jsonb NOT NULL DEFAULT '{}',
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE INDEX contacts_tenant_email ON sales.contacts (tenant_id, lower(email));
CREATE INDEX contacts_name_trgm ON sales.contacts USING gin (lower(coalesce(first_name,'') || ' ' || last_name) gin_trgm_ops);
CREATE TABLE sales.account_contacts (
  account_id uuid NOT NULL, contact_id uuid NOT NULL, tenant_id uuid NOT NULL, relationship text,
  PRIMARY KEY (account_id, contact_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE sales.leads (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, company text, email text, phone text, job_title text,
  source_id uuid, campaign_id uuid, owner_id uuid,
  status text NOT NULL DEFAULT 'NEW' CHECK (status IN ('NEW','CONTACTED','QUALIFIED','DISQUALIFIED','CONVERTED')),
  rating text CHECK (rating IN ('HOT','WARM','COLD')), score int NOT NULL DEFAULT 0,
  estimated_value numeric(18,2), currency char(3), requirements text,
  consent_marketing boolean NOT NULL DEFAULT false, consent_at timestamptz,
  disqualify_reason text, duplicate_of uuid, first_contact_at timestamptz, response_due_at timestamptz,
  converted_account_id uuid, converted_contact_id uuid, converted_opportunity_id uuid,
  tags text[] NOT NULL DEFAULT '{}', custom jsonb NOT NULL DEFAULT '{}',
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (source_id, tenant_id) REFERENCES sales.lead_sources(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (duplicate_of, tenant_id) REFERENCES sales.leads(id, tenant_id)
);
CREATE INDEX leads_tenant_status ON sales.leads (tenant_id, status);
CREATE INDEX leads_tenant_owner ON sales.leads (tenant_id, owner_id);
CREATE INDEX leads_tenant_email ON sales.leads (tenant_id, lower(email));
CREATE INDEX leads_name_trgm ON sales.leads USING gin (lower(name || ' ' || coalesce(company,'')) gin_trgm_ops);
CREATE TABLE sales.lead_status_history (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, lead_id uuid NOT NULL,
  from_status text, to_status text NOT NULL, reason text, changed_by uuid, changed_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (lead_id, tenant_id) REFERENCES sales.leads(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE sales.lead_assignments (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, lead_id uuid NOT NULL,
  from_owner uuid, to_owner uuid NOT NULL, reason text, assigned_by uuid, assigned_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (lead_id, tenant_id) REFERENCES sales.leads(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE sales.pipelines (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, is_default boolean NOT NULL DEFAULT false, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE UNIQUE INDEX pipelines_one_default ON sales.pipelines (tenant_id) WHERE is_default;
CREATE TABLE sales.pipeline_stages (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, pipeline_id uuid NOT NULL,
  name text NOT NULL, position int NOT NULL, probability int NOT NULL CHECK (probability BETWEEN 0 AND 100),
  expected_days int, stage_type text NOT NULL DEFAULT 'OPEN' CHECK (stage_type IN ('OPEN','WON','LOST')),
  required_fields text[] NOT NULL DEFAULT '{}',
  UNIQUE (id, tenant_id), UNIQUE (pipeline_id, position) DEFERRABLE INITIALLY DEFERRED,
  FOREIGN KEY (pipeline_id, tenant_id) REFERENCES sales.pipelines(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE sales.opportunities (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, account_id uuid NOT NULL, primary_contact_id uuid, pipeline_id uuid NOT NULL, stage_id uuid NOT NULL,
  amount numeric(18,2) NOT NULL DEFAULT 0 CHECK (amount >= 0), currency char(3) NOT NULL DEFAULT 'INR',
  expected_close_date date, probability int NOT NULL DEFAULT 0 CHECK (probability BETWEEN 0 AND 100),
  forecast_category text NOT NULL DEFAULT 'PIPELINE' CHECK (forecast_category IN ('PIPELINE','BEST_CASE','COMMIT','CLOSED','OMITTED')),
  status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','WON','LOST')),
  owner_id uuid, source_id uuid, lead_id uuid, competitor text, win_reason text, lost_reason text, closed_at timestamptz,
  next_action text, next_action_date date, description text, custom jsonb NOT NULL DEFAULT '{}',
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (primary_contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id),
  FOREIGN KEY (pipeline_id, tenant_id) REFERENCES sales.pipelines(id, tenant_id),
  FOREIGN KEY (stage_id, tenant_id) REFERENCES sales.pipeline_stages(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (source_id, tenant_id) REFERENCES sales.lead_sources(id, tenant_id),
  FOREIGN KEY (lead_id, tenant_id) REFERENCES sales.leads(id, tenant_id)
);
CREATE INDEX opps_tenant_status ON sales.opportunities (tenant_id, status);
CREATE INDEX opps_tenant_owner ON sales.opportunities (tenant_id, owner_id);
CREATE INDEX opps_tenant_account ON sales.opportunities (tenant_id, account_id);
CREATE TABLE sales.opportunity_contacts (
  opportunity_id uuid NOT NULL, contact_id uuid NOT NULL, tenant_id uuid NOT NULL, role text,
  PRIMARY KEY (opportunity_id, contact_id),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE sales.stage_history (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, opportunity_id uuid NOT NULL,
  from_stage_id uuid, to_stage_id uuid NOT NULL, note text, changed_by uuid, changed_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id) ON DELETE CASCADE
);
ALTER TABLE sales.leads ADD FOREIGN KEY (converted_account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id);
ALTER TABLE sales.leads ADD FOREIGN KEY (converted_contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id);
ALTER TABLE sales.leads ADD FOREIGN KEY (converted_opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id);
CREATE TABLE sales.lead_conversions (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, lead_id uuid NOT NULL UNIQUE,
  account_id uuid NOT NULL, contact_id uuid, opportunity_id uuid,
  account_created boolean NOT NULL, contact_created boolean NOT NULL,
  converted_by uuid, converted_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (lead_id, tenant_id) REFERENCES sales.leads(id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id)
);
CREATE TABLE sales.activities (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  type text NOT NULL CHECK (type IN ('TASK','CALL','MEETING','NOTE','REMINDER','EMAIL')),
  subject text NOT NULL, description text,
  status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','COMPLETED','CANCELLED')),
  priority text NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('LOW','NORMAL','HIGH','URGENT')),
  due_at timestamptz, completed_at timestamptz, owner_id uuid, duration_min int, location text, outcome text, recurrence text,
  lead_id uuid, account_id uuid, contact_id uuid, opportunity_id uuid,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (lead_id, tenant_id) REFERENCES sales.leads(id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id)
);
CREATE INDEX activities_tenant_owner_due ON sales.activities (tenant_id, owner_id, status, due_at);

-- ---------------------------------------------------------------- documents (metadata here, bytes in object storage)
CREATE TABLE documents.documents (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, category text, content_type text NOT NULL, size_bytes bigint NOT NULL, sha256 text NOT NULL,
  storage_key text NOT NULL, version_no int NOT NULL DEFAULT 1, parent_document_id uuid,
  visibility text NOT NULL DEFAULT 'RESTRICTED' CHECK (visibility IN ('RESTRICTED','TENANT')),
  status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','ARCHIVED')),
  owner_id uuid, lead_id uuid, account_id uuid, contact_id uuid, opportunity_id uuid,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id),
  FOREIGN KEY (lead_id, tenant_id) REFERENCES sales.leads(id, tenant_id)
);

-- ---------------------------------------------------------------- integration: transactional outbox + idempotent consumers
CREATE TABLE integration.outbox_events (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL,
  event_type text NOT NULL, event_version int NOT NULL DEFAULT 1,
  aggregate_type text NOT NULL, aggregate_id uuid NOT NULL,
  occurred_at timestamptz NOT NULL DEFAULT now(), correlation_id text, actor_id uuid, source text NOT NULL DEFAULT 'crm-backend',
  payload jsonb NOT NULL DEFAULT '{}',
  status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','PROCESSING','PUBLISHED','FAILED')),
  attempts int NOT NULL DEFAULT 0, next_attempt_at timestamptz NOT NULL DEFAULT now(), claimed_at timestamptz,
  published_at timestamptz, last_error text
);
CREATE INDEX outbox_pending ON integration.outbox_events (next_attempt_at) WHERE status IN ('PENDING','PROCESSING');
CREATE TABLE integration.processed_events (
  consumer text NOT NULL, event_id uuid NOT NULL, tenant_id uuid NOT NULL, processed_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer, event_id)
);
-- The dispatcher is cross-tenant, so it works through these two definer functions only.
CREATE FUNCTION integration.claim_outbox(p_limit int) RETURNS SETOF integration.outbox_events
LANGUAGE sql SECURITY DEFINER SET search_path = integration, pg_temp AS $$
  UPDATE integration.outbox_events o SET status = 'PROCESSING', claimed_at = now(), attempts = o.attempts + 1
  WHERE o.id IN (SELECT id FROM integration.outbox_events
                 WHERE (status = 'PENDING' AND next_attempt_at <= now()) OR (status = 'PROCESSING' AND claimed_at < now() - interval '5 minutes')
                 ORDER BY occurred_at LIMIT p_limit FOR UPDATE SKIP LOCKED)
  RETURNING o.* $$;
CREATE FUNCTION integration.finish_outbox(p_id uuid, p_ok boolean, p_error text, p_max_attempts int) RETURNS void
LANGUAGE sql SECURITY DEFINER SET search_path = integration, pg_temp AS $$
  UPDATE integration.outbox_events SET
    status = CASE WHEN p_ok THEN 'PUBLISHED' WHEN attempts >= p_max_attempts THEN 'FAILED' ELSE 'PENDING' END,
    published_at = CASE WHEN p_ok THEN now() ELSE published_at END,
    last_error = CASE WHEN p_ok THEN NULL ELSE left(p_error, 1000) END,
    next_attempt_at = CASE WHEN p_ok THEN next_attempt_at ELSE now() + (least(power(2, attempts), 300) || ' seconds')::interval END
  WHERE id = p_id $$;

-- ---------------------------------------------------------------- audit (append-only for the application)
CREATE TABLE audit.audit_logs (
  id bigserial PRIMARY KEY, tenant_id uuid, occurred_at timestamptz NOT NULL DEFAULT now(),
  actor_id uuid, actor_label text, action text NOT NULL, entity_type text, entity_id text,
  outcome text NOT NULL DEFAULT 'SUCCESS', correlation_id text, source_ip text,
  before jsonb, after jsonb, details jsonb
);
CREATE INDEX audit_tenant_time ON audit.audit_logs (tenant_id, occurred_at DESC);
CREATE INDEX audit_entity ON audit.audit_logs (tenant_id, entity_type, entity_id);
CREATE FUNCTION audit.deny_change() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'audit_logs is append-only'; END $$;
CREATE TRIGGER audit_no_update BEFORE UPDATE OR DELETE ON audit.audit_logs FOR EACH ROW EXECUTE FUNCTION audit.deny_change();
CREATE TRIGGER audit_no_truncate BEFORE TRUNCATE ON audit.audit_logs FOR EACH STATEMENT EXECUTE FUNCTION audit.deny_change();

-- ---------------------------------------------------------------- Row-Level Security
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY[
    'organization.organizations','organization.branches','organization.departments','organization.settings',
    'identity.roles','identity.role_permissions','identity.users','identity.user_roles',
    'sales.lead_sources','sales.accounts','sales.contacts','sales.account_contacts','sales.leads','sales.lead_status_history',
    'sales.lead_assignments','sales.pipelines','sales.pipeline_stages','sales.opportunities','sales.opportunity_contacts',
    'sales.stage_history','sales.lead_conversions','sales.activities','documents.documents',
    'integration.outbox_events','integration.processed_events','platform.tenant_modules']
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON %s USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant())', t);
  END LOOP;
END $$;
ALTER TABLE platform.tenants ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON platform.tenants USING (id = platform.current_tenant()) WITH CHECK (id = platform.current_tenant());
ALTER TABLE audit.audit_logs ENABLE ROW LEVEL SECURITY;
CREATE POLICY audit_read ON audit.audit_logs FOR SELECT USING (tenant_id = platform.current_tenant());
CREATE POLICY audit_insert ON audit.audit_logs FOR INSERT WITH CHECK (tenant_id IS NULL OR tenant_id = platform.current_tenant());

-- ---------------------------------------------------------------- privileges for the runtime role
GRANT USAGE ON SCHEMA platform, organization, identity, idp, sales, documents, integration, audit TO crm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA platform, organization, identity, idp, sales, documents, integration TO crm_app;
GRANT SELECT, INSERT ON audit.audit_logs TO crm_app;
GRANT USAGE ON SEQUENCE audit.audit_logs_id_seq TO crm_app;
GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA platform, identity, integration TO crm_app;
REVOKE EXECUTE ON FUNCTION identity.resolve_subject(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION identity.resolve_subject(uuid) TO crm_app;
REVOKE EXECUTE ON FUNCTION integration.claim_outbox(int), integration.finish_outbox(uuid, boolean, text, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION integration.claim_outbox(int), integration.finish_outbox(uuid, boolean, text, int) TO crm_app;
-- the outbox dispatcher must not be able to delete or read other tenants directly
REVOKE DELETE ON integration.outbox_events FROM crm_app;
