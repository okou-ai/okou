CREATE TABLE "subscription_usage_queries" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"model_provider_account_id" uuid NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"provider_type" varchar(50) NOT NULL,
	"status" varchar(20) DEFAULT 'pending' NOT NULL,
	"error_message" text,
	"requested_at" timestamp DEFAULT now() NOT NULL,
	"started_at" timestamp,
	"finished_at" timestamp,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
ALTER TABLE "subscription_usage_queries" ADD CONSTRAINT "subscription_usage_queries_model_provider_account_id_model_provider_accounts_id_fk" FOREIGN KEY ("model_provider_account_id") REFERENCES "public"."model_provider_accounts"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE UNIQUE INDEX "idx_subscription_usage_queries_one_active" ON "subscription_usage_queries" USING btree ("model_provider_account_id") WHERE "subscription_usage_queries"."status" IN ('pending', 'running');--> statement-breakpoint
CREATE INDEX "idx_subscription_usage_queries_status_requested" ON "subscription_usage_queries" USING btree ("status","requested_at");