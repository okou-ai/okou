-- Minimal real-PostgreSQL fixtures for historical states unavailable via public APIs.
DROP TABLE IF EXISTS public.billing_task_invoice_offers CASCADE;
CREATE TABLE public.billing_task_invoice_offers (invoice_id text PRIMARY KEY, org_id text, user_id text, quest_key text, reward_key text, credits bigint, created_at timestamp, updated_at timestamp, expires_at timestamp, withdrawn boolean, private_note text DEFAULT 'private-canary');
DROP TABLE IF EXISTS public.get_started_task_payments CASCADE;
CREATE TABLE public.get_started_task_payments (id uuid PRIMARY KEY, invoice_id text, reward_key text, source_event_id uuid, quest_key text, org_id text, beneficiary_user_id text, credits bigint, granted_at timestamp, expires_at timestamp);
DROP TABLE IF EXISTS public.usage_pack_credit_grants CASCADE;
CREATE TABLE public.usage_pack_credit_grants (id uuid PRIMARY KEY, org_id text, user_id text, grant_type text, idempotency_key text UNIQUE, original_amount bigint, remaining_amount bigint, created_at timestamp, expires_at timestamp);
DROP TABLE IF EXISTS public.credit_expires_record CASCADE;
CREATE TABLE public.credit_expires_record (id uuid PRIMARY KEY, org_id text, source text, stripe_invoice_id text, amount bigint, remaining bigint, created_at timestamp, expires_at timestamp);
INSERT INTO billing_task_invoice_offers(invoice_id,org_id,user_id,quest_key,reward_key,credits,withdrawn) VALUES
('in_paid','org_audit','user_audit','workflow','workflow:user_audit',0,true),
('in_deleted','org_audit','user_audit','connector','connector:user_audit',0,true),
('in_active','org_audit',NULL,'slack','slack:team_audit',2000,false);
INSERT INTO get_started_task_payments(id,invoice_id,reward_key,org_id,beneficiary_user_id,credits) VALUES
('00000000-0000-4000-8000-000000000001','in_paid','workflow:user_audit','org_audit','user_audit',1000),
('00000000-0000-4000-8000-000000000002','in_unprojected','slack:team_audit','org_audit',NULL,2000),
('00000000-0000-4000-8000-000000000003','in_other','other','org_audit','user_audit',300);
INSERT INTO usage_pack_credit_grants(id,org_id,user_id,grant_type,idempotency_key,original_amount,remaining_amount) VALUES
('00000000-0000-4000-8000-000000000001','org_audit','user_audit','bonus','invoice:in_paid',1000,1000),
('00000000-0000-4000-8000-000000000002','org_audit','user_audit','bonus','invoice:in_other',300,300);
INSERT INTO credit_expires_record(id,org_id,source,stripe_invoice_id,amount,remaining) VALUES
('00000000-0000-4000-8000-000000000001','org_audit','credit_purchase','in_unprojected',2000,2000);
