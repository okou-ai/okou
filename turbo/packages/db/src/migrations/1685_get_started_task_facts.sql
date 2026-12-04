CREATE TABLE "get_started_task_archive" (
	"singleton" boolean PRIMARY KEY DEFAULT true NOT NULL,
	"after_id" uuid,
	"available_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "get_started_task_archive_singleton" CHECK ("get_started_task_archive"."singleton")
);
--> statement-breakpoint
CREATE TABLE "get_started_task_facts" (
	"sequence" bigserial PRIMARY KEY NOT NULL,
	"id" uuid NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"source" text DEFAULT 'app' NOT NULL,
	"input" jsonb NOT NULL,
	CONSTRAINT "get_started_task_source_check" CHECK ("get_started_task_facts"."source" IN ('app','legacy','history'))
);
--> statement-breakpoint
CREATE TABLE "get_started_task_payments" (
	"id" uuid PRIMARY KEY NOT NULL,
	"invoice_id" text NOT NULL,
	"reward_key" text NOT NULL,
	"source_event_id" uuid,
	"quest_key" text NOT NULL,
	"org_id" text NOT NULL,
	"beneficiary_user_id" text,
	"credits" bigint NOT NULL,
	"granted_at" timestamp NOT NULL,
	"expires_at" timestamp NOT NULL
);
--> statement-breakpoint
CREATE UNIQUE INDEX "uq_get_started_task_event" ON "get_started_task_facts" USING btree ("id");--> statement-breakpoint
CREATE INDEX "idx_get_started_task_user" ON "get_started_task_facts" USING btree ("user_id");--> statement-breakpoint
CREATE INDEX "idx_get_started_task_org" ON "get_started_task_facts" USING btree ("org_id");--> statement-breakpoint
CREATE UNIQUE INDEX "uq_get_started_task_invoice" ON "get_started_task_payments" USING btree ("invoice_id");--> statement-breakpoint
CREATE UNIQUE INDEX "uq_get_started_task_reward" ON "get_started_task_payments" USING btree ("reward_key");--> statement-breakpoint
CREATE INDEX "idx_get_started_payment_user" ON "get_started_task_payments" USING btree ("beneficiary_user_id");--> statement-breakpoint
CREATE INDEX "idx_get_started_payment_org" ON "get_started_task_payments" USING btree ("org_id");