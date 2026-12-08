CREATE TABLE "billing_legacy_plan_invoice_references" (
	"org_id" text NOT NULL,
	"source" text NOT NULL,
	"metadata_key" text NOT NULL,
	"invoice_id" text NOT NULL,
	CONSTRAINT "pk_billing_legacy_plan_invoice_refs" PRIMARY KEY("org_id","source","metadata_key")
);
--> statement-breakpoint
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
-- Preserve invoice references before another purchase or expiration replaces a standalone entitlement.
-- A replay must match the original source and metadata field as well as the workspace and invoice ID.
INSERT INTO billing_legacy_plan_invoice_references (org_id, source, metadata_key, invoice_id)
SELECT entitlement.org_id, entitlement.source, reference.key, reference.value
FROM org_plan_entitlements AS entitlement
CROSS JOIN LATERAL jsonb_each_text(CASE WHEN jsonb_typeof(entitlement.source_metadata) = 'object'
  THEN entitlement.source_metadata ELSE '{}'::jsonb END) AS reference
WHERE entitlement.stripe_subscription_id IS NULL AND entitlement.plan_key IN ('pro', 'team')
  AND starts_with(reference.value, 'in_');
--> statement-breakpoint
-- An invoice seen in a standalone wallet or its recorded member bonus is already settled.
INSERT INTO billing_plan_grant_receipts (invoice_id, org_id, applied)
SELECT last_processed_invoice_id, org_id, true
FROM org_metadata
WHERE stripe_subscription_id IS NULL AND starts_with(last_processed_invoice_id, 'in_')
UNION
SELECT key_parts[2], org_id, true
FROM usage_pack_credit_grants
CROSS JOIN LATERAL (SELECT string_to_array(idempotency_key, ':') AS key_parts) AS lot
WHERE grant_type = 'bonus' AND cardinality(key_parts) = 3
  AND starts_with(key_parts[2], 'in_') AND key_parts[3] = user_id
ON CONFLICT (invoice_id) DO NOTHING;
