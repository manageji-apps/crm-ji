-- V4: customer support and helpdesk with SLA (SRS 5.10, 8.6, 13): tickets, categories, queues, comments, history, SLA policies,
-- pauses, escalations and customer feedback.
CREATE SCHEMA IF NOT EXISTS support;

CREATE TABLE support.categories (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE support.queues (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
-- One policy per priority per tenant. Targets are minutes; business_hours_only counts only the tenant's support hours.
CREATE TABLE support.sla_policies (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, priority text NOT NULL CHECK (priority IN ('LOW','NORMAL','HIGH','URGENT')),
  response_minutes int NOT NULL CHECK (response_minutes BETWEEN 1 AND 525600),
  resolution_minutes int NOT NULL CHECK (resolution_minutes BETWEEN 1 AND 525600),
  business_hours_only boolean NOT NULL DEFAULT true, warn_pct int NOT NULL DEFAULT 80 CHECK (warn_pct BETWEEN 1 AND 99),
  active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  CHECK (resolution_minutes >= response_minutes),
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, priority)
);

CREATE TABLE support.number_counters (
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id), year int NOT NULL, last_value int NOT NULL DEFAULT 0, PRIMARY KEY (tenant_id, year)
);
CREATE TABLE support.tickets (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  number text NOT NULL, subject text NOT NULL, description text,
  status text NOT NULL DEFAULT 'NEW' CHECK (status IN ('NEW','OPEN','PENDING_CUSTOMER','ON_HOLD','RESOLVED','CLOSED')),
  priority text NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('LOW','NORMAL','HIGH','URGENT')),
  channel text NOT NULL DEFAULT 'CRM' CHECK (channel IN ('CRM','PORTAL','EMAIL','API','PHONE')),
  category_id uuid, queue_id uuid, product_id uuid, account_id uuid, contact_id uuid,
  requester_name text, requester_email text, assignee_id uuid,
  resolution text, closure_reason text, resolved_at timestamptz, closed_at timestamptz, first_response_at timestamptz,
  -- SLA state (all computed server-side)
  sla_policy_id uuid, response_due_at timestamptz, resolution_due_at timestamptz, response_warn_at timestamptz, resolution_warn_at timestamptz,
  response_warned boolean NOT NULL DEFAULT false, response_breached boolean NOT NULL DEFAULT false,
  resolution_warned boolean NOT NULL DEFAULT false, resolution_breached boolean NOT NULL DEFAULT false,
  sla_paused_at timestamptz, sla_paused_minutes int NOT NULL DEFAULT 0, escalation_level int NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid, version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, number),
  FOREIGN KEY (category_id, tenant_id) REFERENCES support.categories(id, tenant_id),
  FOREIGN KEY (queue_id, tenant_id) REFERENCES support.queues(id, tenant_id),
  FOREIGN KEY (product_id, tenant_id) REFERENCES catalog.products(id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id),
  FOREIGN KEY (assignee_id, tenant_id) REFERENCES identity.users(id, tenant_id),
  FOREIGN KEY (sla_policy_id, tenant_id) REFERENCES support.sla_policies(id, tenant_id)
);
CREATE INDEX tickets_tenant_status ON support.tickets (tenant_id, status);
CREATE INDEX tickets_tenant_assignee ON support.tickets (tenant_id, assignee_id);
CREATE INDEX tickets_tenant_account ON support.tickets (tenant_id, account_id);
CREATE INDEX tickets_sla_scan ON support.tickets (response_due_at, resolution_due_at) WHERE status NOT IN ('RESOLVED','CLOSED');
CREATE INDEX tickets_trgm ON support.tickets USING gin ((lower(number || ' ' || subject)) gin_trgm_ops);

CREATE TABLE support.ticket_comments (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, ticket_id uuid NOT NULL,
  body text NOT NULL, internal boolean NOT NULL DEFAULT false, from_customer boolean NOT NULL DEFAULT false,
  author_id uuid, created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, tenant_id),
  FOREIGN KEY (ticket_id, tenant_id) REFERENCES support.tickets(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (author_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE INDEX ticket_comments_ticket ON support.ticket_comments (ticket_id, created_at);
CREATE TABLE support.ticket_status_history (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, ticket_id uuid NOT NULL,
  from_status text, to_status text NOT NULL, note text, changed_by uuid, changed_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (ticket_id, tenant_id) REFERENCES support.tickets(id, tenant_id) ON DELETE CASCADE
);
CREATE INDEX ticket_history_ticket ON support.ticket_status_history (ticket_id, changed_at);
CREATE TABLE support.ticket_assignments (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, ticket_id uuid NOT NULL,
  from_user uuid, to_user uuid, queue_id uuid, reason text, assigned_by uuid, assigned_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (ticket_id, tenant_id) REFERENCES support.tickets(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE support.sla_pauses (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, ticket_id uuid NOT NULL,
  paused_at timestamptz NOT NULL, resumed_at timestamptz, status text NOT NULL, reason text NOT NULL, counted_minutes int,
  FOREIGN KEY (ticket_id, tenant_id) REFERENCES support.tickets(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE support.escalations (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, ticket_id uuid NOT NULL,
  kind text NOT NULL CHECK (kind IN ('RESPONSE_WARNING','RESPONSE_BREACH','RESOLUTION_WARNING','RESOLUTION_BREACH')),
  level int NOT NULL DEFAULT 0, detail text, created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (ticket_id, kind),
  FOREIGN KEY (ticket_id, tenant_id) REFERENCES support.tickets(id, tenant_id) ON DELETE CASCADE
);
CREATE TABLE support.customer_feedback (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, ticket_id uuid NOT NULL UNIQUE,
  rating int NOT NULL CHECK (rating BETWEEN 1 AND 5), comment text, recorded_by uuid, created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (ticket_id, tenant_id) REFERENCES support.tickets(id, tenant_id) ON DELETE CASCADE
);

-- attachments reuse the document store
ALTER TABLE documents.documents ADD COLUMN ticket_id uuid;
ALTER TABLE documents.documents ADD FOREIGN KEY (ticket_id, tenant_id) REFERENCES support.tickets(id, tenant_id);

-- tasks and activities can be linked to tickets (SRS 5.8)
ALTER TABLE sales.activities ADD COLUMN ticket_id uuid;
ALTER TABLE sales.activities ADD FOREIGN KEY (ticket_id, tenant_id) REFERENCES support.tickets(id, tenant_id) ON DELETE SET NULL (ticket_id);

-- ---------------------------------------------------------------- SLA scan across tenants (monitor job)
-- Row-Level Security hides other tenants from the application role, so the periodic monitor asks this function (owner rights) which
-- tickets need a warning or a breach record, then handles each one inside its own tenant context. It only returns identifiers.
CREATE FUNCTION support.due_sla_alerts(max_rows int) RETURNS TABLE (tenant_id uuid, ticket_id uuid, kind text)
LANGUAGE sql SECURITY DEFINER SET search_path = support, pg_temp STABLE AS $$
  SELECT t.tenant_id, t.id, k.kind FROM support.tickets t
  CROSS JOIN LATERAL (VALUES
    ('RESPONSE_WARNING',   t.first_response_at IS NULL AND NOT t.response_warned AND NOT t.response_breached AND t.response_warn_at <= now()),
    ('RESPONSE_BREACH',    t.first_response_at IS NULL AND NOT t.response_breached AND t.response_due_at <= now()),
    ('RESOLUTION_WARNING', t.sla_paused_at IS NULL AND NOT t.resolution_warned AND NOT t.resolution_breached AND t.resolution_warn_at <= now()),
    ('RESOLUTION_BREACH',  t.sla_paused_at IS NULL AND NOT t.resolution_breached AND t.resolution_due_at <= now())
  ) AS k(kind, due)
  WHERE t.status NOT IN ('RESOLVED','CLOSED') AND k.due
  ORDER BY t.resolution_due_at LIMIT max_rows
$$;
REVOKE ALL ON FUNCTION support.due_sla_alerts(int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION support.due_sla_alerts(int) TO crm_app;

-- ---------------------------------------------------------------- Row-Level Security and grants
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['support.categories','support.queues','support.sla_policies','support.number_counters','support.tickets',
    'support.ticket_comments','support.ticket_status_history','support.ticket_assignments','support.sla_pauses','support.escalations','support.customer_feedback']
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON %s USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant())', t);
  END LOOP;
END $$;
GRANT USAGE ON SCHEMA support TO crm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA support TO crm_app;

-- ---------------------------------------------------------------- permissions
INSERT INTO identity.permissions (code, module, description) VALUES
 ('ticket.read','support','View tickets assigned to you, created by you, or unassigned'), ('ticket.write','support','Create, work, comment on and resolve tickets'),
 ('ticket.delete','support','Delete tickets'), ('ticket.all','support','See and change every ticket, assign tickets to others, receive SLA escalations'),
 ('support.configure','support','Configure categories, queues, SLA policies and support hours');

INSERT INTO identity.role_permissions (role_id, tenant_id, permission_code)
SELECT r.id, r.tenant_id, p.code FROM identity.roles r
JOIN (VALUES
  ('ADMIN','ticket.read'),('ADMIN','ticket.write'),('ADMIN','ticket.delete'),('ADMIN','ticket.all'),('ADMIN','support.configure'),
  ('SUPPORT_AGENT','ticket.read'),('SUPPORT_AGENT','ticket.write'),('SUPPORT_AGENT','product.read'),
  ('SUPPORT_MANAGER','product.read'),('SUPPORT_MANAGER','ticket.read'),('SUPPORT_MANAGER','ticket.write'),('SUPPORT_MANAGER','ticket.delete'),('SUPPORT_MANAGER','ticket.all'),('SUPPORT_MANAGER','support.configure'),
  ('SALES_MANAGER','ticket.read'),('SALES_EXEC','ticket.read'),('ANALYST','ticket.read'),('ANALYST','ticket.all')) AS p(role_code, code) ON p.role_code = r.code
WHERE r.system
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------- defaults for existing tenants (new tenants: ProvisioningService)
INSERT INTO support.categories (tenant_id, name) SELECT t.id, c FROM platform.tenants t, unnest(ARRAY['General','Billing','Technical','Feature request']) c;
INSERT INTO support.queues (tenant_id, name) SELECT id, 'Support' FROM platform.tenants;
INSERT INTO support.sla_policies (tenant_id, name, priority, response_minutes, resolution_minutes, business_hours_only)
SELECT t.id, p.name, p.priority, p.resp, p.resol, p.bh FROM platform.tenants t,
  (VALUES ('Urgent','URGENT',15,240,false), ('High','HIGH',60,480,true), ('Normal','NORMAL',240,1440,true), ('Low','LOW',480,4320,true)) AS p(name, priority, resp, resol, bh);
INSERT INTO organization.settings (tenant_id, key, value)
SELECT t.id, s.key, s.value FROM platform.tenants t,
  (VALUES ('support.hours.start','"09:00"'::jsonb), ('support.hours.end','"18:00"'::jsonb), ('support.hours.days','"1,2,3,4,5"'::jsonb),
          ('support.sla.pause_statuses','"PENDING_CUSTOMER,ON_HOLD"'::jsonb), ('support.assignment.mode','"AUTO"'::jsonb)) AS s(key, value)
ON CONFLICT DO NOTHING;
