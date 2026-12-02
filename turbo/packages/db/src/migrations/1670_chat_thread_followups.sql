CREATE TABLE "chat_thread_followups" (
	"user_event_id" uuid PRIMARY KEY NOT NULL,
	"thread_id" uuid NOT NULL,
	"prompt" text NOT NULL,
	"kind" text NOT NULL,
	"generation_type" text,
	"created_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "chat_thread_followups_kind_check" CHECK ("chat_thread_followups"."kind" IN ('talk', 'generate', 'workflow', 'email')),
	CONSTRAINT "chat_thread_followups_generation_type_check" CHECK ("chat_thread_followups"."generation_type" IS NULL OR ("chat_thread_followups"."kind" = 'generate' AND "chat_thread_followups"."generation_type" IN ('image', 'presentation', 'website'))),
	CONSTRAINT "chat_thread_followups_prompt_check" CHECK (char_length("chat_thread_followups"."prompt") BETWEEN 1 AND 2000)
);
--> statement-breakpoint
ALTER TABLE "chat_thread_followups" ADD CONSTRAINT "chat_thread_followups_thread_id_chat_threads_id_fk" FOREIGN KEY ("thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "chat_thread_followups_thread_idx" ON "chat_thread_followups" USING btree ("thread_id");