CREATE TABLE "chat_instant" (
	"input_id" uuid PRIMARY KEY NOT NULL,
	"event_id" uuid NOT NULL,
	"thread_id" uuid NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"prompt_hash" text NOT NULL,
	"answer" text,
	"expires_at" timestamp with time zone NOT NULL
);
--> statement-breakpoint
CREATE INDEX "chat_instant_expires" ON "chat_instant" USING btree ("expires_at");