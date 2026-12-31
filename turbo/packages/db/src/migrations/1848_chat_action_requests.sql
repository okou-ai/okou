CREATE TABLE "chat_action_requests" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"chat_thread_id" uuid,
	"source_input_event_id" uuid,
	"action_type" text NOT NULL,
	"schema_version" smallint DEFAULT 1 NOT NULL,
	"arguments" jsonb NOT NULL,
	"dialog" jsonb NOT NULL,
	"resume_on" text NOT NULL,
	"resume_prompt" text,
	"opened_at" timestamp with time zone,
	"provider_attempt_id" uuid,
	"continuation_event_id" uuid,
	"created_at" timestamp with time zone DEFAULT now() NOT NULL,
	"expires_at" timestamp with time zone NOT NULL,
	"resolved_at" timestamp with time zone,
	"outcome" text,
	"result" jsonb,
	CONSTRAINT "chat_action_requests_provider_attempt_id_unique" UNIQUE("provider_attempt_id"),
	CONSTRAINT "chat_action_requests_continuation_event_id_unique" UNIQUE("continuation_event_id"),
	CONSTRAINT "action_shape" CHECK ("chat_action_requests"."action_type" <> '' AND "chat_action_requests"."schema_version" > 0 AND jsonb_typeof("chat_action_requests"."arguments")='object' AND jsonb_typeof("chat_action_requests"."dialog")='object'),
	CONSTRAINT "action_lifetime" CHECK ("chat_action_requests"."expires_at" > "chat_action_requests"."created_at" AND ("chat_action_requests"."resolved_at" IS NULL OR "chat_action_requests"."resolved_at" >= "chat_action_requests"."created_at")),
	CONSTRAINT "action_origin" CHECK (("chat_action_requests"."chat_thread_id" IS NULL) = ("chat_action_requests"."source_input_event_id" IS NULL) AND "chat_action_requests"."resume_on" IN ('approved','decided','explicit','never') AND ("chat_action_requests"."resume_on"='never' OR "chat_action_requests"."chat_thread_id" IS NOT NULL) AND ("chat_action_requests"."resume_on"<>'never' OR "chat_action_requests"."resume_prompt" IS NULL)),
	CONSTRAINT "action_resolution" CHECK (("chat_action_requests"."resolved_at" IS NULL) = ("chat_action_requests"."outcome" IS NULL) AND ("chat_action_requests"."result" IS NULL) = ("chat_action_requests"."outcome" IS NULL) AND "chat_action_requests"."outcome" IN ('approved','denied','completed','cancelled') AND jsonb_typeof("chat_action_requests"."result")='object'),
	CONSTRAINT "action_continuation" CHECK (CASE WHEN "chat_action_requests"."outcome" IS NULL OR "chat_action_requests"."outcome" = 'cancelled' OR "chat_action_requests"."resume_on"='never' THEN "chat_action_requests"."continuation_event_id" IS NULL WHEN "chat_action_requests"."resume_on"='explicit' THEN "chat_action_requests"."outcome"='approved' OR "chat_action_requests"."continuation_event_id" IS NULL WHEN "chat_action_requests"."resume_on"='decided' OR "chat_action_requests"."outcome" IN ('approved','completed') THEN "chat_action_requests"."continuation_event_id" IS NOT NULL ELSE "chat_action_requests"."continuation_event_id" IS NULL END)
);
--> statement-breakpoint
ALTER TABLE "chat_action_requests" ADD CONSTRAINT "chat_action_requests_chat_thread_id_user_id_chat_threads_id_user_id_fk" FOREIGN KEY ("chat_thread_id","user_id") REFERENCES "public"."chat_threads"("id","user_id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "chat_action_requests_opened_idx" ON "chat_action_requests" USING btree ("action_type","expires_at") WHERE "chat_action_requests"."opened_at" IS NOT NULL AND "chat_action_requests"."outcome" IS NULL;--> statement-breakpoint
CREATE INDEX "chat_action_requests_owner_idx" ON "chat_action_requests" USING btree ("org_id","user_id","action_type","created_at");--> statement-breakpoint
CREATE INDEX "chat_action_requests_thread_idx" ON "chat_action_requests" USING btree ("chat_thread_id");