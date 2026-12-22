CREATE TABLE "provider_response_cache" (
	"key" text PRIMARY KEY NOT NULL,
	"value" jsonb NOT NULL,
	"expires_at" timestamp NOT NULL
);
--> statement-breakpoint
CREATE TABLE "workflow_owner_profile_cache" (
	"user_id" text PRIMARY KEY NOT NULL,
	"found" boolean NOT NULL,
	"display_name" text,
	"image_url" text,
	"expires_at" timestamp NOT NULL
);
--> statement-breakpoint
ALTER TABLE "discord_chat_thread_routes" ADD COLUMN "typing_access_key" text;--> statement-breakpoint
ALTER TABLE "discord_chat_thread_routes" ADD COLUMN "typing_access_until" timestamp;