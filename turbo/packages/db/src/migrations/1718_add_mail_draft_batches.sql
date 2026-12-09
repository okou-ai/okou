CREATE TABLE "mail_draft_batches" (
	"id" uuid PRIMARY KEY NOT NULL,
	"chat_thread_id" uuid NOT NULL,
	"title" text NOT NULL,
	"mail_draft_ids" uuid[] NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
ALTER TABLE "mail_draft_batches" ADD CONSTRAINT "mail_draft_batches_chat_thread_id_chat_threads_id_fk" FOREIGN KEY ("chat_thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "idx_mail_draft_batches_chat_thread" ON "mail_draft_batches" USING btree ("chat_thread_id");