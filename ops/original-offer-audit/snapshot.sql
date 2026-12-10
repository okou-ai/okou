-- Financial snapshot: retain invoice-less operations and terminal tombstones.
-- Read-only and timeouts are transaction-local because production uses a pooler.
-- eslint-disable-next-line api/no-db-transaction -- Billing atomicity: offer, receipt and wallet evidence must share a read-only financial snapshot; single-statement alternative: one SELECT cannot enforce transaction-local read-only and timeout settings on the production pooler.
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '3s';
SET LOCAL TIME ZONE 'UTC';
WITH "offers" AS MATERIALIZED (
    SELECT invoice_id, org_id, user_id, quest_key, reward_key, credits, created_at, updated_at, expires_at, withdrawn
    FROM public.billing_task_invoice_offers ORDER BY invoice_id LIMIT 10001
),
"supplied" AS MATERIALIZED (
    SELECT jsonb_array_elements_text(:'invoice_hashes'::jsonb) AS invoice_hash
),
"invoice_scope" AS MATERIALIZED (
    SELECT invoice_id FROM offers
),
"payments" AS MATERIALIZED (
    SELECT id, invoice_id, reward_key, source_event_id, quest_key, org_id, beneficiary_user_id,
      credits, granted_at, expires_at FROM public.get_started_task_payments
    WHERE invoice_id IN (SELECT invoice_id FROM invoice_scope)
      OR encode(sha256(convert_to(invoice_id, 'UTF8')), 'hex') IN (SELECT invoice_hash FROM supplied)
    ORDER BY id LIMIT 10001
),
"grants" AS MATERIALIZED (
    SELECT id, substring(idempotency_key FROM 9) AS invoice_id, org_id, user_id, grant_type,
      idempotency_key, original_amount, remaining_amount, created_at, expires_at
    FROM public.usage_pack_credit_grants
    WHERE idempotency_key IN (SELECT 'invoice:' || invoice_id FROM invoice_scope)
      OR (left(idempotency_key, 8) = 'invoice:' AND
          encode(sha256(convert_to(substring(idempotency_key FROM 9), 'UTF8')), 'hex') IN (SELECT invoice_hash FROM supplied))
    ORDER BY id LIMIT 10001
),
"orgGrants" AS MATERIALIZED (
    SELECT id, org_id, source, stripe_invoice_id AS invoice_id, amount, remaining, created_at, expires_at
    FROM public.credit_expires_record
    WHERE stripe_invoice_id IN (SELECT invoice_id FROM invoice_scope)
      OR encode(sha256(convert_to(stripe_invoice_id, 'UTF8')), 'hex') IN (SELECT invoice_hash FROM supplied)
    ORDER BY id LIMIT 10001
)
SELECT jsonb_build_object(
    'schemaVersion', 1,
    'service', 'app',
    'environment', 'production',
    'snapshotAt', transaction_timestamp(),
    'readOnly', current_setting('transaction_read_only') = 'on',
    'complete', (SELECT count(*) FROM "offers") <= 10000 AND (SELECT count(*) FROM "payments") <= 10000 AND (SELECT count(*) FROM "grants") <= 10000 AND (SELECT count(*) FROM "orgGrants") <= 10000,
    'suppliedInvoiceHashes', :'invoice_hashes'::jsonb,
    'walletKeyContract', 'invoice:{invoiceId}',
    'offers', COALESCE((SELECT jsonb_agg(to_jsonb(r)) FROM "offers" r), '[]'::jsonb),
    'payments', COALESCE((SELECT jsonb_agg(to_jsonb(r)) FROM "payments" r), '[]'::jsonb),
    'grants', COALESCE((SELECT jsonb_agg(to_jsonb(r)) FROM "grants" r), '[]'::jsonb),
    'orgGrants', COALESCE((SELECT jsonb_agg(to_jsonb(r)) FROM "orgGrants" r), '[]'::jsonb)
);
ROLLBACK;
