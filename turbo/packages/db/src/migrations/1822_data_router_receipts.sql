CREATE TABLE "data_router_billing_runs" (
	"run_id" uuid PRIMARY KEY NOT NULL,
	"billing_ref" uuid,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"thread_id" uuid,
	CONSTRAINT "data_router_billing_runs_billing_ref_unique" UNIQUE("billing_ref")
);
--> statement-breakpoint
ALTER TABLE "data_router_requests" ADD COLUMN "billing_ref" uuid;--> statement-breakpoint
ALTER TABLE "data_router_requests" ADD COLUMN "credits" bigint;