CREATE TABLE "run_estimates" (
	"run_id" uuid PRIMARY KEY NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"chat_thread_id" uuid NOT NULL,
	"params_version" text NOT NULL,
	"kind" text NOT NULL,
	"pages" integer,
	"images" integer NOT NULL,
	"estimated_seconds" integer NOT NULL,
	"estimated_credits" integer NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "run_estimates_kind_check" CHECK ("run_estimates"."kind" IN ('presentation', 'document', 'report', 'website', 'image')),
	CONSTRAINT "run_estimates_non_negative_check" CHECK ("run_estimates"."images" >= 0 AND "run_estimates"."estimated_seconds" > 0 AND "run_estimates"."estimated_credits" >= 0 AND ("run_estimates"."pages" IS NULL OR "run_estimates"."pages" > 0))
);
--> statement-breakpoint
CREATE INDEX "idx_run_estimates_chat_thread" ON "run_estimates" USING btree ("chat_thread_id");