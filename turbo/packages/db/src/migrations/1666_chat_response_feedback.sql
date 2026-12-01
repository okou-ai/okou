CREATE TYPE "public"."chat_response_feedback_rating" AS ENUM('up', 'down');--> statement-breakpoint
CREATE TABLE "chat_response_feedback" (
	"user_id" text NOT NULL,
	"thread_id" uuid NOT NULL,
	"run_id" uuid NOT NULL,
	"rating" "chat_response_feedback_rating" NOT NULL,
	"reasons" text[] NOT NULL,
	"comment" text NOT NULL,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "chat_response_feedback_user_id_run_id_pk" PRIMARY KEY("user_id","run_id"),
	CONSTRAINT "chat_response_feedback_reasons_check" CHECK ("chat_response_feedback"."reasons" <@ ARRAY['inaccurate', 'instructions', 'incomplete', 'formatting', 'slow', 'other']::text[]),
	CONSTRAINT "chat_response_feedback_comment_check" CHECK (char_length("chat_response_feedback"."comment") <= 2000)
);
--> statement-breakpoint
ALTER TABLE "chat_response_feedback" ADD CONSTRAINT "chat_response_feedback_thread_id_chat_threads_id_fk" FOREIGN KEY ("thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
ALTER TABLE "chat_response_feedback" ADD CONSTRAINT "chat_response_feedback_run_id_agent_runs_id_fk" FOREIGN KEY ("run_id") REFERENCES "public"."agent_runs"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "chat_response_feedback_run_idx" ON "chat_response_feedback" USING btree ("run_id");--> statement-breakpoint
CREATE INDEX "chat_response_feedback_thread_user_idx" ON "chat_response_feedback" USING btree ("thread_id","user_id");