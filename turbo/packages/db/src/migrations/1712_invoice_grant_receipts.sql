CREATE TABLE "billing_plan_grant_receipts" (
	"invoice_id" text PRIMARY KEY NOT NULL,
	"org_id" text NOT NULL,
	"applied" boolean NOT NULL
);
--> statement-breakpoint
CREATE TABLE "billing_task_invoice_offers" (
	"invoice_id" text PRIMARY KEY NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text,
	"quest_key" text NOT NULL,
	"reward_key" text NOT NULL,
	"credits" bigint NOT NULL,
	"created_at" timestamp NOT NULL,
	"updated_at" timestamp NOT NULL,
	"expires_at" timestamp,
	"withdrawn" boolean NOT NULL
);
--> statement-breakpoint
CREATE INDEX "idx_billing_task_invoice_offer_scope" ON "billing_task_invoice_offers" USING btree ("org_id","user_id","quest_key","created_at");
--> statement-breakpoint
-- Keep the original financial identity of gifts applied before this receipt existed.
INSERT INTO billing_plan_grant_receipts (invoice_id, org_id, applied)
SELECT source_metadata->>'atomPlanInvoiceId', org_id, true FROM org_plan_entitlements
WHERE source = 'stripe_atom_grant' AND source_metadata->>'atomPlanInvoiceId' IS NOT NULL
UNION
SELECT last_processed_invoice_id, org_id, true FROM org_metadata
WHERE subscription_status='atom_grant' AND last_processed_invoice_id IS NOT NULL
UNION
SELECT substring(idempotency_key FROM '^atom-redeem-usage-pack:([^:]+):'), org_id, true
FROM usage_pack_credit_grants WHERE idempotency_key ~ '^atom-redeem-usage-pack:[^:]+:.+$'
ON CONFLICT (invoice_id) DO NOTHING;
