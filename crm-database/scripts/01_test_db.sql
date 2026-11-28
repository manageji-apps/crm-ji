-- Separate database for automated tests (never run tests against the working database).
SELECT 'CREATE DATABASE crm_test OWNER crm_owner' WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname='crm_test')\gexec
