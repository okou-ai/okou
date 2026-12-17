CREATE TABLE "campaign_chat_threads" (
	"campaign_id" uuid NOT NULL,
	"chat_thread_id" uuid NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "campaign_chat_threads_campaign_id_chat_thread_id_pk" PRIMARY KEY("campaign_id","chat_thread_id")
);
--> statement-breakpoint
CREATE TABLE "campaign_contacts" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"campaign_id" uuid NOT NULL,
	"name" text NOT NULL,
	"email" text,
	"status" text DEFAULT 'ready' NOT NULL,
	"profile" jsonb DEFAULT '[]'::jsonb NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "uq_campaign_contacts_campaign_id_id" UNIQUE("campaign_id","id"),
	CONSTRAINT "chk_campaign_contacts_status" CHECK ("campaign_contacts"."status" IN ('ready', 'contacted', 'replied', 'meeting', 'on_hold', 'paused', 'closed'))
);
--> statement-breakpoint
CREATE TABLE "campaign_email_strategies" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"strategy" text NOT NULL,
	"follow_up_days" jsonb DEFAULT '[]'::jsonb NOT NULL,
	"sender_connector_id" uuid,
	"templates" jsonb DEFAULT '[]'::jsonb NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
CREATE TABLE "campaign_emails" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"campaign_id" uuid NOT NULL,
	"contact_id" uuid NOT NULL,
	"mail_draft_id" uuid,
	"sequence_step" integer DEFAULT 0 NOT NULL,
	"delay_days" integer DEFAULT 0 NOT NULL,
	"subject" text,
	"body" text,
	"scheduled_at" timestamp,
	"replied_at" timestamp,
	"skipped_at" timestamp,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "chk_campaign_emails_sequence_step_nonneg" CHECK ("campaign_emails"."sequence_step" >= 0),
	CONSTRAINT "chk_campaign_emails_delay_days_nonneg" CHECK ("campaign_emails"."delay_days" >= 0)
);
--> statement-breakpoint
CREATE TABLE "campaigns" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"title" text NOT NULL,
	"status" text DEFAULT 'sourcing' NOT NULL,
	"persona" jsonb,
	"email_strategy_id" uuid,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "chk_campaigns_status" CHECK ("campaigns"."status" IN ('sourcing', 'draft', 'running', 'paused', 'completed'))
);
--> statement-breakpoint
CREATE TABLE "people_forms" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"chat_thread_id" uuid NOT NULL,
	"title" text NOT NULL,
	"confirm_label" text,
	"fields" jsonb DEFAULT '[]'::jsonb NOT NULL,
	"values" jsonb,
	"is_confirmed" boolean DEFAULT false NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
ALTER TABLE "campaign_chat_threads" ADD CONSTRAINT "campaign_chat_threads_campaign_id_campaigns_id_fk" FOREIGN KEY ("campaign_id") REFERENCES "public"."campaigns"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "campaign_chat_threads" ADD CONSTRAINT "campaign_chat_threads_chat_thread_id_chat_threads_id_fk" FOREIGN KEY ("chat_thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "campaign_contacts" ADD CONSTRAINT "campaign_contacts_campaign_id_campaigns_id_fk" FOREIGN KEY ("campaign_id") REFERENCES "public"."campaigns"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "campaign_email_strategies" ADD CONSTRAINT "campaign_email_strategies_sender_connector_id_connectors_id_fk" FOREIGN KEY ("sender_connector_id") REFERENCES "public"."connectors"("id") ON DELETE set null ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "campaign_emails" ADD CONSTRAINT "campaign_emails_campaign_id_campaigns_id_fk" FOREIGN KEY ("campaign_id") REFERENCES "public"."campaigns"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "campaign_emails" ADD CONSTRAINT "campaign_emails_mail_draft_id_mail_drafts_id_fk" FOREIGN KEY ("mail_draft_id") REFERENCES "public"."mail_drafts"("id") ON DELETE set null ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "campaign_emails" ADD CONSTRAINT "campaign_emails_campaign_contact_fk" FOREIGN KEY ("campaign_id","contact_id") REFERENCES "public"."campaign_contacts"("campaign_id","id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "campaigns" ADD CONSTRAINT "campaigns_email_strategy_id_campaign_email_strategies_id_fk" FOREIGN KEY ("email_strategy_id") REFERENCES "public"."campaign_email_strategies"("id") ON DELETE set null ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "people_forms" ADD CONSTRAINT "people_forms_chat_thread_id_chat_threads_id_fk" FOREIGN KEY ("chat_thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "idx_campaign_chat_threads_thread" ON "campaign_chat_threads" USING btree ("chat_thread_id","created_at" DESC NULLS LAST);--> statement-breakpoint
CREATE UNIQUE INDEX "uq_campaign_contacts_email" ON "campaign_contacts" USING btree ("campaign_id",lower("email")) WHERE "campaign_contacts"."email" IS NOT NULL;--> statement-breakpoint
CREATE INDEX "idx_campaign_contacts_campaign_status" ON "campaign_contacts" USING btree ("campaign_id","status");--> statement-breakpoint
CREATE INDEX "idx_campaign_contacts_campaign_created" ON "campaign_contacts" USING btree ("campaign_id","created_at");--> statement-breakpoint
CREATE INDEX "idx_campaign_email_strategies_org_user" ON "campaign_email_strategies" USING btree ("org_id","user_id","created_at");--> statement-breakpoint
CREATE UNIQUE INDEX "uq_campaign_emails_step" ON "campaign_emails" USING btree ("campaign_id","contact_id","sequence_step");--> statement-breakpoint
CREATE INDEX "idx_campaign_emails_campaign" ON "campaign_emails" USING btree ("campaign_id");--> statement-breakpoint
CREATE INDEX "idx_campaign_emails_scheduled" ON "campaign_emails" USING btree ("scheduled_at") WHERE "campaign_emails"."scheduled_at" IS NOT NULL AND "campaign_emails"."mail_draft_id" IS NULL AND "campaign_emails"."skipped_at" IS NULL;--> statement-breakpoint
CREATE INDEX "idx_campaigns_org_user_updated" ON "campaigns" USING btree ("org_id","user_id","updated_at" DESC NULLS LAST);--> statement-breakpoint
CREATE INDEX "idx_people_forms_chat_thread" ON "people_forms" USING btree ("chat_thread_id","created_at");--> statement-breakpoint
CREATE INDEX "idx_people_forms_org_user" ON "people_forms" USING btree ("org_id","user_id","created_at");