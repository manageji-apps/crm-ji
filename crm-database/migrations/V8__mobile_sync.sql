-- V8: mobile / offline sync (SRS 5.18). Every offline change carries a client-generated operation id; the server remembers the outcome so a retried
-- upload (lost response, flaky network) is answered from this table instead of being applied twice.
CREATE SCHEMA IF NOT EXISTS sync;
CREATE TABLE sync.applied_ops (
  tenant_id uuid NOT NULL REFERENCES platform.tenants(id), user_id uuid NOT NULL, op_id uuid NOT NULL,
  status text NOT NULL CHECK (status IN ('APPLIED','CONFLICT','REJECTED')), result jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, user_id, op_id)
);
ALTER TABLE sync.applied_ops ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON sync.applied_ops USING (tenant_id = platform.current_tenant()) WITH CHECK (tenant_id = platform.current_tenant());
GRANT USAGE ON SCHEMA sync TO crm_app;
GRANT SELECT, INSERT ON sync.applied_ops TO crm_app;
