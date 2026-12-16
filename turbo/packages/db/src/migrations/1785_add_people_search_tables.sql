CREATE TABLE "people_forms" (
	"id" uuid PRIMARY KEY NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"chat_thread_id" uuid NOT NULL,
	"skill_slug" text,
	"title" text NOT NULL,
	"description" text,
	"submit_label" text,
	"fields" jsonb NOT NULL,
	"status" text DEFAULT 'pending' NOT NULL,
	"answers" jsonb,
	"submitted_at" timestamp,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
CREATE TABLE "people_list_rows" (
	"id" uuid PRIMARY KEY NOT NULL,
	"list_id" uuid NOT NULL,
	"dedupe_key" text NOT NULL,
	"rank" integer DEFAULT 0 NOT NULL,
	"name" text NOT NULL,
	"role" text,
	"organization" text,
	"location" text,
	"avatar_url" text,
	"profile_url" text,
	"email" text,
	"email_status" text DEFAULT 'none' NOT NULL,
	"why_match" text,
	"why_now" text,
	"evidence" jsonb DEFAULT '[]'::jsonb NOT NULL,
	"fields" jsonb DEFAULT '{}'::jsonb NOT NULL,
	"feedback" text DEFAULT 'none' NOT NULL,
	"feedback_reason" text,
	"is_selected" boolean DEFAULT false NOT NULL,
	"outreach_status" text DEFAULT 'not_contacted' NOT NULL,
	"user_notes" text,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
CREATE TABLE "people_lists" (
	"id" uuid PRIMARY KEY NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"chat_thread_id" uuid NOT NULL,
	"source_form_id" uuid,
	"skill_slug" text,
	"title" text NOT NULL,
	"criteria_summary" text,
	"columns" jsonb NOT NULL,
	"recommended_action" text,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
ALTER TABLE "people_forms" ADD CONSTRAINT "people_forms_chat_thread_id_chat_threads_id_fk" FOREIGN KEY ("chat_thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "people_list_rows" ADD CONSTRAINT "people_list_rows_list_id_people_lists_id_fk" FOREIGN KEY ("list_id") REFERENCES "public"."people_lists"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "people_lists" ADD CONSTRAINT "people_lists_chat_thread_id_chat_threads_id_fk" FOREIGN KEY ("chat_thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "people_lists" ADD CONSTRAINT "people_lists_source_form_id_people_forms_id_fk" FOREIGN KEY ("source_form_id") REFERENCES "public"."people_forms"("id") ON DELETE set null ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "idx_people_forms_chat_thread" ON "people_forms" USING btree ("chat_thread_id","created_at");--> statement-breakpoint
CREATE INDEX "idx_people_forms_org_user" ON "people_forms" USING btree ("org_id","user_id","created_at");--> statement-breakpoint
CREATE UNIQUE INDEX "people_list_rows_list_dedupe_unique" ON "people_list_rows" USING btree ("list_id","dedupe_key");--> statement-breakpoint
CREATE INDEX "idx_people_list_rows_list_rank" ON "people_list_rows" USING btree ("list_id","rank","created_at");--> statement-breakpoint
CREATE INDEX "idx_people_list_rows_list_feedback" ON "people_list_rows" USING btree ("list_id","feedback");--> statement-breakpoint
CREATE INDEX "idx_people_lists_chat_thread" ON "people_lists" USING btree ("chat_thread_id","created_at");--> statement-breakpoint
CREATE INDEX "idx_people_lists_org_user" ON "people_lists" USING btree ("org_id","user_id","updated_at");