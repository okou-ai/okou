CREATE TABLE "free_image_quotas" (
	"user_id" text PRIMARY KEY NOT NULL,
	"used_count" integer DEFAULT 0 NOT NULL,
	"resets_at" timestamp NOT NULL
);
