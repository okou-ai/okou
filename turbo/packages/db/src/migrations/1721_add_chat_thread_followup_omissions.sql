CREATE TABLE "chat_thread_followup_omissions" (
	"user_event_id" uuid PRIMARY KEY NOT NULL,
	"thread_id" uuid NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
ALTER TABLE "chat_thread_followup_omissions" ADD CONSTRAINT "chat_thread_followup_omissions_thread_id_chat_threads_id_fk" FOREIGN KEY ("thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "chat_thread_followup_omissions_thread_idx" ON "chat_thread_followup_omissions" USING btree ("thread_id");