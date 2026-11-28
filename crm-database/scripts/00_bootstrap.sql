-- Run once as the postgres superuser. Local development credentials only - change for any shared environment.
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='crm_owner') THEN CREATE ROLE crm_owner LOGIN PASSWORD 'CrmOwner@123'; END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='crm_app')   THEN CREATE ROLE crm_app   LOGIN PASSWORD 'CrmApp@123' NOBYPASSRLS; END IF;
END $$;
SELECT 'CREATE DATABASE crm OWNER crm_owner' WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname='crm')\gexec
