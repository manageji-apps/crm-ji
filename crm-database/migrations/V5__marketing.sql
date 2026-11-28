-- V5: marketing and campaigns (SRS 5.9, 8.4): campaigns, costs, members, segments, e-mail templates, web forms, send log.
CREATE SCHEMA IF NOT EXISTS marketing;

CREATE TABLE marketing.email_templates (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, subject text NOT NULL, body text NOT NULL, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
-- criteria is a small, validated JSON document: {status, rating, minScore, sourceId, ownerId, city, tag}
CREATE TABLE marketing.segments (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, entity text NOT NULL CHECK (entity IN ('LEAD','CONTACT')), criteria jsonb NOT NULL DEFAULT '{}',
  description text,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE marketing.campaigns (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, channel text NOT NULL DEFAULT 'EMAIL' CHECK (channel IN ('EMAIL','SOCIAL','EVENT','WEBINAR','ADS','OTHER')),
  status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','ACTIVE','COMPLETED','CANCELLED')),
  start_date date, end_date date, budget numeric(18,2) CHECK (budget IS NULL OR budget >= 0), currency char(3),
  owner_id uuid, source_id uuid, segment_id uuid, template_id uuid, description text,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  CHECK (end_date IS NULL OR start_date IS NULL OR end_date >= start_date),
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (source_id, tenant_id) REFERENCES sales.lead_sources(id, tenant_id),
  FOREIGN KEY (segment_id, tenant_id) REFERENCES marketing.segments(id, tenant_id),
  FOREIGN KEY (template_id, tenant_id) REFERENCES marketing.email_templates(id, tenant_id)
);
CREATE INDEX campaigns_tenant_status ON marketing.campaigns (tenant_id, status);
CREATE TABLE marketing.campaign_costs (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  campaign_id uuid NOT NULL, amount numeric(18,2) NOT NULL CHECK (amount > 0), incurred_on date NOT NULL DEFAULT current_date, description text,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (campaign_id, tenant_id) REFERENCES marketing.campaigns(id, tenant_id) ON DELETE CASCADE
);
-- A member is exactly one lead or one contact. unsubscribe_token lets a recipient opt out without logging in.
CREATE TABLE marketing.campaign_members (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  campaign_id uuid NOT NULL, lead_id uuid, contact_id uuid,
  status text NOT NULL DEFAULT 'ADDED' CHECK (status IN ('ADDED','SENT','RESPONDED','EXCLUDED')),
  origin text NOT NULL DEFAULT 'MANUAL' CHECK (origin IN ('MANUAL','SEGMENT','FORM')),
  excluded_reason text, sent_at timestamptz, responded_at timestamptz,
  unsubscribe_token text NOT NULL DEFAULT encode(gen_random_bytes(24), 'hex') UNIQUE,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid,
  CHECK ((lead_id IS NULL) <> (contact_id IS NULL)),
  UNIQUE (id, tenant_id),
  FOREIGN KEY (campaign_id, tenant_id) REFERENCES marketing.campaigns(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (lead_id, tenant_id) REFERENCES sales.leads(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX campaign_members_lead ON marketing.campaign_members (campaign_id, lead_id) WHERE lead_id IS NOT NULL;
CREATE UNIQUE INDEX campaign_members_contact ON marketing.campaign_members (campaign_id, contact_id) WHERE contact_id IS NOT NULL;
-- Every send attempt is recorded, including the ones skipped for lack of consent (SRS 12: consent must be respected and provable).
CREATE TABLE marketing.campaign_events (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  campaign_id uuid NOT NULL, member_id uuid NOT NULL, kind text NOT NULL CHECK (kind IN ('SENT','SKIPPED','RESPONDED','UNSUBSCRIBED')),
  detail text, provider text, occurred_at timestamptz NOT NULL DEFAULT now(), actor_id uuid,
  FOREIGN KEY (campaign_id, tenant_id) REFERENCES marketing.campaigns(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (member_id, tenant_id) REFERENCES marketing.campaign_members(id, tenant_id) ON DELETE CASCADE
);
CREATE INDEX campaign_events_campaign ON marketing.campaign_events (campaign_id, occurred_at);
CREATE TABLE marketing.web_forms (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, public_key text NOT NULL UNIQUE DEFAULT encode(gen_random_bytes(18), 'hex'),
  campaign_id uuid, source_id uuid, active boolean NOT NULL DEFAULT true,
  consent_text text NOT NULL DEFAULT 'I agree to be contacted about products and services.',
  success_message text NOT NULL DEFAULT 'Thank you, we will be in touch.', require_phone boolean NOT NULL DEFAULT false,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name),
  FOREIGN KEY (campaign_id, tenant_id) REFERENCES marketing.campaigns(id, tenant_id),
  FOREIGN KEY (source_id, tenant_id) REFERENCES sales.lead_sources(id, tenant_id)
);

-- leads already carry campaign_id (V1); make it a real, tenant-safe reference
ALTER TABLE sales.leads ADD FOREIGN KEY (campaign_id, tenant_id) REFERENCES marketing.campaigns(id, tenant_id);
CREATE INDEX leads_tenant_campaign ON sales.leads (tenant_id, campaign_id) WHERE campaign_id IS NOT NULL;

-- ---------------------------------------------------------------- public lookups
-- Anonymous visitors (a web form, an unsubscribe link) have no token, so the tenant cannot come from the caller. These owner-rights
-- functions map a random, unguessable key to the tenant and return only what the public handler needs.
CREATE FUNCTION marketing.resolve_form(p_key text)
RETURNS TABLE (tenant_id uuid, form_id uuid, name text, campaign_id uuid, source_id uuid, active boolean, consent_text text, success_message text, require_phone boolean, tenant_active boolean)
LANGUAGE sql SECURITY DEFINER SET search_path = marketing, platform, pg_temp STABLE AS $$
  SELECT f.tenant_id, f.id, f.name, f.campaign_id, f.source_id, f.active, f.consent_text, f.success_message, f.require_phone, (t.status = 'ACTIVE')
  FROM marketing.web_forms f JOIN platform.tenants t ON t.id = f.tenant_id WHERE f.public_key = p_key
$$;
CREATE FUNCTION marketing.resolve_member(p_token text) RETURNS TABLE (tenant_id uuid, member_id uuid)
LANGUAGE sql SECURITY DEFINER SET search_path = marketing, pg_temp STABLE AS $$
  SELECT m.tenant_id, m.id FROM marketing.campaign_members m WHERE m.unsubscribe_token = p_token
$$;
REVOKE ALL ON FUNCTION marketing.resolve_form(text) FROM PUBLIC;
REVOKE ALL ON FUNCTION marketing.resolve_member(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION marketing.resolve_form(text) TO crm_app;
GRANT EXECUTE ON FUNCTION marketing.resolve_member(text) TO crm_app;

-- ---------------------------------------------------------------- Row-Level Security and grants
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['marketing.email_templates','marketing.segments','marketing.campaigns','marketing.campaign_costs',
    'marketing.campaign_members','marketing.campaign_events','marketing.web_forms']
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON %s USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant())', t);
  END LOOP;
END $$;
GRANT USAGE ON SCHEMA marketing TO crm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA marketing TO crm_app;

-- ---------------------------------------------------------------- permissions
INSERT INTO identity.permissions (code, module, description) VALUES
 ('campaign.read','marketing','View campaigns, segments, templates, forms and campaign performance'),
 ('campaign.write','marketing','Create and change campaigns, segments, templates, forms and members'),
 ('campaign.delete','marketing','Delete campaigns, segments, templates and forms'),
 ('campaign.send','marketing','Send a campaign to its members (outward-facing)');

INSERT INTO identity.role_permissions (role_id, tenant_id, permission_code)
SELECT r.id, r.tenant_id, p.code FROM identity.roles r
JOIN (VALUES
  ('ADMIN','campaign.read'),('ADMIN','campaign.write'),('ADMIN','campaign.delete'),('ADMIN','campaign.send'),
  ('MARKETING','campaign.read'),('MARKETING','campaign.write'),('MARKETING','campaign.delete'),('MARKETING','campaign.send'),
  ('SALES_MANAGER','campaign.read'),('ANALYST','campaign.read')) AS p(role_code, code) ON p.role_code = r.code
WHERE r.system
ON CONFLICT DO NOTHING;

-- a starter template for existing tenants (new tenants: ProvisioningService)
INSERT INTO marketing.email_templates (tenant_id, name, subject, body)
SELECT id, 'Introduction', 'Hello {{name}}',
  E'Hello {{name}},\n\nThank you for your interest. We would like to tell you more about what we do for companies like {{company}}.\n\nIf you prefer not to hear from us, use the link below.\n{{unsubscribe_link}}'
FROM platform.tenants;
