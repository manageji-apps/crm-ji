-- V10: integrations (API keys, signed webhooks), multi-factor authentication, customer portal, e-signature evidence, outbound/inbound
-- messaging channels (SMS / WhatsApp / e-mail log) and the personal calendar feed.
CREATE SCHEMA IF NOT EXISTS portal;

-- ---------------------------------------------------------------- API keys and webhooks
CREATE TABLE integration.api_keys (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, key_prefix text NOT NULL UNIQUE, key_hash text NOT NULL, permissions text[] NOT NULL DEFAULT '{}',
  active boolean NOT NULL DEFAULT true, expires_at timestamptz, last_used_at timestamptz, run_as uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name),
  FOREIGN KEY (run_as, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE TABLE integration.webhooks (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, url text NOT NULL, secret text NOT NULL, events text[] NOT NULL DEFAULT '{*}',
  active boolean NOT NULL DEFAULT true, consecutive_failures int NOT NULL DEFAULT 0, disabled_reason text,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE integration.webhook_deliveries (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id), webhook_id uuid NOT NULL,
  event_id uuid, event_type text NOT NULL, payload jsonb NOT NULL,
  status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SENDING','DELIVERED','FAILED')),
  attempts int NOT NULL DEFAULT 0, next_attempt_at timestamptz NOT NULL DEFAULT now(), response_status int, error text,
  created_at timestamptz NOT NULL DEFAULT now(), delivered_at timestamptz,
  UNIQUE (webhook_id, event_id),
  FOREIGN KEY (webhook_id, tenant_id) REFERENCES integration.webhooks(id, tenant_id) ON DELETE CASCADE
);
CREATE INDEX webhook_deliveries_due ON integration.webhook_deliveries (next_attempt_at) WHERE status = 'PENDING';

-- Cross-tenant lookups that must work before a tenant is known (API key) or by the delivery worker.
CREATE FUNCTION integration.resolve_api_key(p_prefix text)
RETURNS TABLE (id uuid, tenant_id uuid, key_hash text, permissions text[], run_as uuid, expires_at timestamptz, tenant_status text, user_status text)
LANGUAGE sql SECURITY DEFINER SET search_path = integration, identity, platform, pg_temp AS
$$ SELECT k.id, k.tenant_id, k.key_hash, k.permissions, k.run_as, k.expires_at, t.status, u.status
     FROM integration.api_keys k JOIN platform.tenants t ON t.id = k.tenant_id JOIN identity.users u ON u.id = k.run_as AND u.tenant_id = k.tenant_id
    WHERE k.key_prefix = p_prefix AND k.active $$;
CREATE FUNCTION integration.claim_webhook_deliveries(p_max int)
RETURNS TABLE (id uuid, tenant_id uuid, webhook_id uuid, event_id uuid, event_type text, payload jsonb, attempts int, url text, secret text)
LANGUAGE sql SECURITY DEFINER SET search_path = integration, pg_temp AS $$
  UPDATE integration.webhook_deliveries d SET status = 'SENDING', attempts = d.attempts + 1
   FROM integration.webhooks w
   WHERE w.id = d.webhook_id AND d.id IN (SELECT x.id FROM integration.webhook_deliveries x WHERE x.status = 'PENDING' AND x.next_attempt_at <= now()
                                          ORDER BY x.next_attempt_at LIMIT p_max FOR UPDATE SKIP LOCKED)
  RETURNING d.id, d.tenant_id, d.webhook_id, d.event_id, d.event_type, d.payload, d.attempts, w.url, w.secret
$$;
CREATE FUNCTION integration.finish_webhook_delivery(p_id uuid, p_ok boolean, p_status int, p_error text, p_max_attempts int)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = integration, pg_temp AS $$
DECLARE d integration.webhook_deliveries; BEGIN
  SELECT * INTO d FROM integration.webhook_deliveries WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RETURN; END IF;
  IF p_ok THEN
    UPDATE integration.webhook_deliveries SET status = 'DELIVERED', response_status = p_status, error = NULL, delivered_at = now() WHERE id = p_id;
    UPDATE integration.webhooks SET consecutive_failures = 0 WHERE id = d.webhook_id;
  ELSE
    UPDATE integration.webhook_deliveries SET response_status = p_status, error = left(p_error, 500),
      status = CASE WHEN attempts >= p_max_attempts THEN 'FAILED' ELSE 'PENDING' END,
      next_attempt_at = now() + (least(power(2, attempts) * 30, 21600) || ' seconds')::interval WHERE id = p_id;
    UPDATE integration.webhooks SET consecutive_failures = consecutive_failures + 1,
      active = CASE WHEN consecutive_failures + 1 >= 25 THEN false ELSE active END,
      disabled_reason = CASE WHEN consecutive_failures + 1 >= 25 THEN 'Disabled after 25 consecutive failed deliveries' ELSE disabled_reason END
     WHERE id = d.webhook_id;
  END IF;
END $$;

-- ---------------------------------------------------------------- multi-factor authentication (TOTP, RFC 6238)
CREATE TABLE idp.mfa_factors (
  account_id uuid PRIMARY KEY REFERENCES idp.accounts(id) ON DELETE CASCADE,
  secret text NOT NULL, confirmed boolean NOT NULL DEFAULT false, recovery_hashes text[] NOT NULL DEFAULT '{}',
  last_step bigint NOT NULL DEFAULT 0, created_at timestamptz NOT NULL DEFAULT now(), confirmed_at timestamptz
);
CREATE TABLE idp.mfa_challenges (
  token_hash text PRIMARY KEY, account_id uuid NOT NULL REFERENCES idp.accounts(id) ON DELETE CASCADE,
  attempts int NOT NULL DEFAULT 0, expires_at timestamptz NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------- customer portal
CREATE TABLE portal.users (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  contact_id uuid NOT NULL, account_id uuid NOT NULL, idp_subject uuid NOT NULL UNIQUE, email text NOT NULL, full_name text NOT NULL,
  status text NOT NULL DEFAULT 'INVITED' CHECK (status IN ('INVITED','ACTIVE','DEACTIVATED')),
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, contact_id),
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id)
);
CREATE FUNCTION portal.resolve_subject(p_subject uuid)
RETURNS TABLE (tenant_id uuid, portal_user_id uuid, contact_id uuid, account_id uuid, email text, full_name text, status text, tenant_status text)
LANGUAGE sql SECURITY DEFINER SET search_path = portal, platform, pg_temp AS
$$ SELECT u.tenant_id, u.id, u.contact_id, u.account_id, u.email, u.full_name, u.status, t.status FROM portal.users u JOIN platform.tenants t ON t.id = u.tenant_id WHERE u.idp_subject = p_subject $$;
CREATE FUNCTION portal.activate(p_subject uuid) RETURNS void LANGUAGE sql SECURITY DEFINER SET search_path = portal, pg_temp AS
$$ UPDATE portal.users SET status = 'ACTIVE', updated_at = now() WHERE idp_subject = p_subject AND status = 'INVITED' $$;

-- ---------------------------------------------------------------- e-signature evidence
CREATE TABLE documents.signatures (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  entity_type text NOT NULL CHECK (entity_type IN ('contract','quotation')), entity_id uuid NOT NULL,
  signer_name text NOT NULL, signer_email text, signer_kind text NOT NULL DEFAULT 'STAFF' CHECK (signer_kind IN ('STAFF','CUSTOMER')),
  signer_user_id uuid, intent text NOT NULL DEFAULT 'I have read and agree to this document',
  document_hash text NOT NULL, signature_image text, source_ip text, user_agent text, signed_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, tenant_id)
);
CREATE INDEX signatures_entity ON documents.signatures (entity_type, entity_id);

-- ---------------------------------------------------------------- messaging channels
CREATE TABLE comm.channel_messages (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  channel text NOT NULL CHECK (channel IN ('SMS','WHATSAPP','EMAIL')), direction text NOT NULL CHECK (direction IN ('OUT','IN')),
  address text NOT NULL, subject text, body text NOT NULL,
  status text NOT NULL CHECK (status IN ('SENT','LOGGED','FAILED','RECEIVED')), provider text, provider_ref text, error text,
  entity_type text, entity_id uuid, contact_id uuid, sent_by uuid, created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, tenant_id)
);
CREATE INDEX channel_messages_entity ON comm.channel_messages (tenant_id, entity_type, entity_id, created_at DESC);
CREATE INDEX channel_messages_address ON comm.channel_messages (tenant_id, address, created_at DESC);
CREATE TABLE comm.opt_outs (
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id), channel text NOT NULL, address text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, channel, address)
);

-- ---------------------------------------------------------------- calendar feed (read-only subscription URL for Google / Outlook / Apple)
CREATE TABLE sales.calendar_feeds (
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id), user_id uuid NOT NULL, token_hash text NOT NULL UNIQUE, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, user_id),
  FOREIGN KEY (user_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE FUNCTION sales.resolve_calendar_feed(p_hash text) RETURNS TABLE (tenant_id uuid, user_id uuid)
LANGUAGE sql SECURITY DEFINER SET search_path = sales, identity, pg_temp AS
$$ SELECT f.tenant_id, f.user_id FROM sales.calendar_feeds f JOIN identity.users u ON u.id = f.user_id AND u.tenant_id = f.tenant_id WHERE f.token_hash = p_hash AND u.status = 'ACTIVE' $$;

-- ---------------------------------------------------------------- RLS and grants
DO $$ DECLARE t text; BEGIN
  FOREACH t IN ARRAY ARRAY['integration.api_keys','integration.webhooks','integration.webhook_deliveries','portal.users','documents.signatures',
                           'comm.channel_messages','comm.opt_outs','sales.calendar_feeds']
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON %s USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant())', t);
  END LOOP;
END $$;
GRANT USAGE ON SCHEMA portal TO crm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA portal, comm, documents, integration, idp, sales TO crm_app;
REVOKE UPDATE, DELETE ON documents.signatures FROM crm_app;   -- signature evidence is append-only
REVOKE EXECUTE ON FUNCTION integration.resolve_api_key(text), integration.claim_webhook_deliveries(int), integration.finish_webhook_delivery(uuid, boolean, int, text, int),
  portal.resolve_subject(uuid), portal.activate(uuid), sales.resolve_calendar_feed(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION integration.resolve_api_key(text), integration.claim_webhook_deliveries(int), integration.finish_webhook_delivery(uuid, boolean, int, text, int),
  portal.resolve_subject(uuid), portal.activate(uuid), sales.resolve_calendar_feed(text) TO crm_app;

-- ---------------------------------------------------------------- permissions
INSERT INTO identity.permissions (code, module, description) VALUES
 ('integration.manage','integration','Create API keys and webhooks and read delivery logs'),
 ('portal.manage','portal','Invite and deactivate customer-portal users'),
 ('channel.read','comm','Read SMS / WhatsApp / e-mail message history'),
 ('channel.send','comm','Send SMS / WhatsApp / e-mail messages to contacts');
INSERT INTO identity.role_permissions (role_id, tenant_id, permission_code)
SELECT r.id, r.tenant_id, p.code FROM identity.roles r
JOIN (VALUES
 ('ADMIN','integration.manage'),('ADMIN','portal.manage'),('ADMIN','channel.read'),('ADMIN','channel.send'),
 ('SALES_MANAGER','portal.manage'),('SALES_MANAGER','channel.read'),('SALES_MANAGER','channel.send'),
 ('SALES_EXEC','channel.read'),('SALES_EXEC','channel.send'),
 ('SUPPORT_MANAGER','portal.manage'),('SUPPORT_MANAGER','channel.read'),('SUPPORT_MANAGER','channel.send'),
 ('SUPPORT_AGENT','channel.read'),('SUPPORT_AGENT','channel.send')
) AS p(role_code, code) ON p.role_code = r.code
WHERE r.system
ON CONFLICT DO NOTHING;
