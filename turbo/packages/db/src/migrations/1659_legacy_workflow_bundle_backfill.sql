CREATE TABLE "legacy_workflow_bundle_backfill" (
	"workflow_id" uuid PRIMARY KEY NOT NULL,
	"status" text DEFAULT 'pending' NOT NULL,
	"available_at" timestamp DEFAULT now() NOT NULL,
	"lease_id" uuid,
	"lease_expires_at" timestamp,
	"failure_count" integer DEFAULT 0 NOT NULL,
	"verified_target_hash" text,
	"updated_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "legacy_workflow_bundle_backfill_status_check" CHECK ("legacy_workflow_bundle_backfill"."status" IN ('pending', 'running', 'retryable', 'failed', 'migrated', 'canonical', 'deleted')),
	CONSTRAINT "legacy_workflow_bundle_backfill_lease_check" CHECK (("legacy_workflow_bundle_backfill"."status" = 'running' AND "legacy_workflow_bundle_backfill"."lease_id" IS NOT NULL AND "legacy_workflow_bundle_backfill"."lease_expires_at" IS NOT NULL)
        OR ("legacy_workflow_bundle_backfill"."status" <> 'running' AND "legacy_workflow_bundle_backfill"."lease_id" IS NULL AND "legacy_workflow_bundle_backfill"."lease_expires_at" IS NULL)),
	CONSTRAINT "legacy_workflow_bundle_backfill_hash_check" CHECK (("legacy_workflow_bundle_backfill"."status" IN ('migrated', 'canonical') AND "legacy_workflow_bundle_backfill"."verified_target_hash" IS NOT NULL AND "legacy_workflow_bundle_backfill"."verified_target_hash" ~ '^[a-f0-9]{64}$')
        OR ("legacy_workflow_bundle_backfill"."status" NOT IN ('migrated', 'canonical') AND "legacy_workflow_bundle_backfill"."verified_target_hash" IS NULL)),
	CONSTRAINT "legacy_workflow_bundle_backfill_failures_check" CHECK ("legacy_workflow_bundle_backfill"."failure_count" >= 0)
);
--> statement-breakpoint
CREATE INDEX "idx_legacy_workflow_bundle_backfill_claim" ON "legacy_workflow_bundle_backfill" USING btree ("available_at","workflow_id") WHERE "legacy_workflow_bundle_backfill"."status" IN ('pending', 'retryable', 'running');