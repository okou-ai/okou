CREATE TABLE "last_thread_run_meta" (
	"chat_thread_id" uuid PRIMARY KEY NOT NULL,
	"last_run_id" uuid NOT NULL,
	"runner_group" varchar(255),
	"runner_profile" varchar(64),
	"runner_id" uuid,
	"runner_heartbeat_generation" bigint,
	"runner_hostname" varchar(255),
	"completed_at" timestamp NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
ALTER TABLE "last_thread_run_meta" ADD CONSTRAINT "last_thread_run_meta_chat_thread_id_chat_threads_id_fk" FOREIGN KEY ("chat_thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;