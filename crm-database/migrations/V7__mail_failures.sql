-- V7: a send that the mail server refused is recorded as FAILED (and retried by the next send), never as SENT.
DO $$
DECLARE c text;
BEGIN
  SELECT conname INTO c FROM pg_constraint
   WHERE conrelid = 'marketing.campaign_events'::regclass AND contype = 'c' AND pg_get_constraintdef(oid) LIKE '%UNSUBSCRIBED%';
  IF c IS NOT NULL THEN EXECUTE format('ALTER TABLE marketing.campaign_events DROP CONSTRAINT %I', c); END IF;
END $$;
ALTER TABLE marketing.campaign_events ADD CONSTRAINT campaign_events_kind_check CHECK (kind IN ('SENT','SKIPPED','RESPONDED','UNSUBSCRIBED','FAILED'));
