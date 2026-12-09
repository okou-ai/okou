CREATE TABLE "gmail_send_queue" (
	"id" uuid PRIMARY KEY NOT NULL,
	"mail_draft_id" uuid NOT NULL,
	"connector_id" uuid NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
ALTER TABLE "gmail_send_queue" ADD CONSTRAINT "gmail_send_queue_mail_draft_id_mail_drafts_id_fk" FOREIGN KEY ("mail_draft_id") REFERENCES "public"."mail_drafts"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE UNIQUE INDEX "gmail_send_queue_mail_draft_unique" ON "gmail_send_queue" USING btree ("mail_draft_id");--> statement-breakpoint
CREATE INDEX "idx_gmail_send_queue_connector_created" ON "gmail_send_queue" USING btree ("connector_id","created_at","id");