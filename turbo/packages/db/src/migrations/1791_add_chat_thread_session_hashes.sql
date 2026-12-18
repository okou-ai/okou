CREATE TABLE "chat_thread_session_hashes" (
	"chat_thread_id" uuid PRIMARY KEY NOT NULL,
	"session_hash" varchar(64) NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
ALTER TABLE "chat_thread_session_hashes" ADD CONSTRAINT "chat_thread_session_hashes_chat_thread_id_chat_threads_id_fk" FOREIGN KEY ("chat_thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;