CREATE TABLE "ios_live_activities" (
	"installation_id" uuid PRIMARY KEY NOT NULL,
	"activity_id" text NOT NULL,
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"session_id" text NOT NULL,
	"push_token" text NOT NULL,
	"environment" text NOT NULL,
	"thread_ids" uuid[] NOT NULL,
	"started_at" timestamp NOT NULL,
	"ended_at" timestamp,
	"content_digest" text,
	"pushed_at" timestamp,
	"updated_at" timestamp DEFAULT now() NOT NULL
);
--> statement-breakpoint
CREATE INDEX "idx_ios_live_activities_user_org" ON "ios_live_activities" USING btree ("user_id","org_id");