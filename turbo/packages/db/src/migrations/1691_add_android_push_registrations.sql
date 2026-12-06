CREATE TABLE "android_push_registrations" (
	"installation_id" uuid PRIMARY KEY NOT NULL,
	"revision" bigint NOT NULL,
	"user_id" text NOT NULL,
	"session_id" text NOT NULL,
	"fcm_token" text NOT NULL,
	"application_id" text NOT NULL,
	"enabled" boolean DEFAULT true NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "android_push_registrations_application_id_check" CHECK ("android_push_registrations"."application_id" IN ('ai.okou.android', 'ai.okou.android.debug'))
);
--> statement-breakpoint
CREATE INDEX "idx_android_push_registrations_user" ON "android_push_registrations" USING btree ("user_id");