-- V3: products, price books, quotations and tenant-configurable approval rules (SRS Phase 3, acceptance criterion 9).
CREATE SCHEMA IF NOT EXISTS catalog;
CREATE SCHEMA IF NOT EXISTS quotes;

-- ---------------------------------------------------------------- catalog
CREATE TABLE catalog.products (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  sku text NOT NULL, name text NOT NULL, description text, unit text NOT NULL DEFAULT 'each',
  unit_price numeric(18,2) NOT NULL DEFAULT 0 CHECK (unit_price >= 0), currency char(3) NOT NULL DEFAULT 'INR',
  tax_rate numeric(5,2) NOT NULL DEFAULT 0 CHECK (tax_rate BETWEEN 0 AND 100), active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, sku)
);
CREATE TABLE catalog.price_books (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, currency char(3) NOT NULL DEFAULT 'INR', active boolean NOT NULL DEFAULT true, description text,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE catalog.price_book_entries (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  price_book_id uuid NOT NULL, product_id uuid NOT NULL, unit_price numeric(18,2) NOT NULL CHECK (unit_price >= 0),
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (price_book_id, product_id),
  FOREIGN KEY (price_book_id, tenant_id) REFERENCES catalog.price_books(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (product_id, tenant_id) REFERENCES catalog.products(id, tenant_id)
);

-- ---------------------------------------------------------------- quotations
CREATE TABLE quotes.number_counters (
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id), year int NOT NULL, last_value int NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, year)
);
CREATE TABLE quotes.quotations (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  number text NOT NULL, name text NOT NULL, opportunity_id uuid NOT NULL, account_id uuid NOT NULL, contact_id uuid,
  status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','PENDING_APPROVAL','APPROVED','REJECTED','SENT','ACCEPTED','DECLINED')),
  currency char(3) NOT NULL DEFAULT 'INR', price_book_id uuid, valid_until date,
  subtotal numeric(18,2) NOT NULL DEFAULT 0, discount_total numeric(18,2) NOT NULL DEFAULT 0,
  tax_total numeric(18,2) NOT NULL DEFAULT 0, total numeric(18,2) NOT NULL DEFAULT 0,
  max_discount_pct numeric(5,2) NOT NULL DEFAULT 0,
  terms text, notes text, owner_id uuid NOT NULL, decline_reason text,
  submitted_at timestamptz, approved_at timestamptz, sent_at timestamptz, closed_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, number),
  FOREIGN KEY (opportunity_id, tenant_id) REFERENCES sales.opportunities(id, tenant_id),
  FOREIGN KEY (account_id, tenant_id) REFERENCES sales.accounts(id, tenant_id),
  FOREIGN KEY (contact_id, tenant_id) REFERENCES sales.contacts(id, tenant_id),
  FOREIGN KEY (price_book_id, tenant_id) REFERENCES catalog.price_books(id, tenant_id),
  FOREIGN KEY (owner_id, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE INDEX quotations_tenant_status ON quotes.quotations (tenant_id, status);
CREATE INDEX quotations_tenant_opp ON quotes.quotations (tenant_id, opportunity_id);
CREATE INDEX quotations_tenant_owner ON quotes.quotations (tenant_id, owner_id);

CREATE TABLE quotes.quotation_lines (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, quotation_id uuid NOT NULL, position int NOT NULL,
  product_id uuid, description text NOT NULL, quantity numeric(14,3) NOT NULL CHECK (quantity > 0),
  unit_price numeric(18,2) NOT NULL CHECK (unit_price >= 0), discount_pct numeric(5,2) NOT NULL DEFAULT 0 CHECK (discount_pct BETWEEN 0 AND 100),
  tax_rate numeric(5,2) NOT NULL DEFAULT 0 CHECK (tax_rate BETWEEN 0 AND 100),
  discount_amount numeric(18,2) NOT NULL DEFAULT 0, net_amount numeric(18,2) NOT NULL DEFAULT 0,
  tax_amount numeric(18,2) NOT NULL DEFAULT 0, line_total numeric(18,2) NOT NULL DEFAULT 0,
  UNIQUE (id, tenant_id), UNIQUE (quotation_id, position),
  FOREIGN KEY (quotation_id, tenant_id) REFERENCES quotes.quotations(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (product_id, tenant_id) REFERENCES catalog.products(id, tenant_id)
);

-- ---------------------------------------------------------------- approval rules (configuration)
-- A rule applies when EVERY condition it defines is met (empty conditions = always). Its steps run in order; each step is
-- decided by a user holding the named role. When several rules match, their steps are merged in rule-priority order and a
-- role that appears twice is asked once (the earliest position wins).
CREATE TABLE quotes.approval_rules (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL REFERENCES platform.tenants(id),
  name text NOT NULL, description text, active boolean NOT NULL DEFAULT true, priority int NOT NULL DEFAULT 100,
  currency char(3), min_total numeric(18,2) CHECK (min_total >= 0), min_discount_pct numeric(5,2) CHECK (min_discount_pct BETWEEN 0 AND 100),
  created_at timestamptz NOT NULL DEFAULT now(), created_by uuid, updated_at timestamptz NOT NULL DEFAULT now(), updated_by uuid,
  version int NOT NULL DEFAULT 1,
  UNIQUE (id, tenant_id), UNIQUE (tenant_id, name)
);
CREATE TABLE quotes.approval_rule_steps (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, rule_id uuid NOT NULL, step_no int NOT NULL,
  approver_role text NOT NULL,
  UNIQUE (rule_id, step_no),
  FOREIGN KEY (rule_id, tenant_id) REFERENCES quotes.approval_rules(id, tenant_id) ON DELETE CASCADE
);

-- ---------------------------------------------------------------- approval requests (one per submission)
CREATE TABLE quotes.approval_requests (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, quotation_id uuid NOT NULL,
  status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED','RECALLED','SUPERSEDED')),
  quotation_total numeric(18,2) NOT NULL, quotation_version int NOT NULL, max_discount_pct numeric(5,2) NOT NULL,
  submitted_by uuid NOT NULL, submitted_at timestamptz NOT NULL DEFAULT now(), decided_at timestamptz, summary text,
  UNIQUE (id, tenant_id),
  FOREIGN KEY (quotation_id, tenant_id) REFERENCES quotes.quotations(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (submitted_by, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE UNIQUE INDEX one_pending_request ON quotes.approval_requests (quotation_id) WHERE status = 'PENDING';
CREATE TABLE quotes.approval_steps (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, request_id uuid NOT NULL, step_no int NOT NULL,
  approver_role text NOT NULL, rule_name text,
  status text NOT NULL DEFAULT 'WAITING' CHECK (status IN ('WAITING','PENDING','APPROVED','REJECTED','CANCELLED')),
  decided_by uuid, decided_at timestamptz, comment text,
  UNIQUE (request_id, step_no),
  FOREIGN KEY (request_id, tenant_id) REFERENCES quotes.approval_requests(id, tenant_id) ON DELETE CASCADE,
  FOREIGN KEY (decided_by, tenant_id) REFERENCES identity.users(id, tenant_id)
);
CREATE INDEX approval_steps_pending ON quotes.approval_steps (tenant_id, status, approver_role);

-- ---------------------------------------------------------------- Row-Level Security
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['catalog.products','catalog.price_books','catalog.price_book_entries','quotes.number_counters',
    'quotes.quotations','quotes.quotation_lines','quotes.approval_rules','quotes.approval_rule_steps','quotes.approval_requests','quotes.approval_steps']
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON %s USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant())', t);
  END LOOP;
END $$;
GRANT USAGE ON SCHEMA catalog, quotes TO crm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA catalog, quotes TO crm_app;

-- ---------------------------------------------------------------- permissions
INSERT INTO identity.permissions (code, module, description) VALUES
 ('product.read','catalog','View products and price books'), ('product.write','catalog','Create and edit products and price books'),
 ('product.delete','catalog','Delete products and price books'),
 ('quote.read','quotations','View own quotations'), ('quote.write','quotations','Create, edit, submit, send and close own quotations'),
 ('quote.delete','quotations','Delete draft quotations'), ('quote.all','quotations','See and change every quotation'),
 ('quote.approve','quotations','Decide quotation approval steps assigned to a role the user holds'),
 ('approval.configure','quotations','Configure quotation approval rules');

-- existing tenants: extend the default roles (new tenants get them from the role catalogue at provisioning)
INSERT INTO identity.role_permissions (role_id, tenant_id, permission_code)
SELECT r.id, r.tenant_id, p.code FROM identity.roles r
JOIN (VALUES
  ('ADMIN','product.read'),('ADMIN','product.write'),('ADMIN','product.delete'),('ADMIN','quote.read'),('ADMIN','quote.write'),
  ('ADMIN','quote.delete'),('ADMIN','quote.all'),('ADMIN','quote.approve'),('ADMIN','approval.configure'),
  ('SALES_MANAGER','product.read'),('SALES_MANAGER','product.write'),('SALES_MANAGER','quote.read'),('SALES_MANAGER','quote.write'),
  ('SALES_MANAGER','quote.delete'),('SALES_MANAGER','quote.all'),('SALES_MANAGER','quote.approve'),
  ('SALES_EXEC','product.read'),('SALES_EXEC','quote.read'),('SALES_EXEC','quote.write'),
  ('ANALYST','product.read'),('ANALYST','quote.read'),('ANALYST','quote.all')) AS p(role_code, code) ON p.role_code = r.code
WHERE r.system
ON CONFLICT DO NOTHING;

-- default approval rules for existing tenants (new tenants get the same from ProvisioningService)
INSERT INTO quotes.approval_rules (tenant_id, name, description, priority, min_discount_pct)
SELECT id, 'Discount of 15% or more', 'A sales manager must approve any quotation with a line discounted by 15% or more', 10, 15 FROM platform.tenants;
INSERT INTO quotes.approval_rules (tenant_id, name, description, priority, min_total)
SELECT id, 'Large quotation', 'Quotations of 10,00,000 or more need a sales manager and then an administrator', 20, 1000000 FROM platform.tenants;
INSERT INTO quotes.approval_rule_steps (tenant_id, rule_id, step_no, approver_role)
SELECT tenant_id, id, 1, 'SALES_MANAGER' FROM quotes.approval_rules;
INSERT INTO quotes.approval_rule_steps (tenant_id, rule_id, step_no, approver_role)
SELECT tenant_id, id, 2, 'ADMIN' FROM quotes.approval_rules WHERE name = 'Large quotation';
