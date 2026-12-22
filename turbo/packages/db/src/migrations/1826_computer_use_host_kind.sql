ALTER TABLE "computer_use_hosts" ADD COLUMN "host_kind" text DEFAULT 'desktop' NOT NULL;--> statement-breakpoint
UPDATE "computer_use_hosts" SET "host_kind" = 'standalone' WHERE "session_id" LIKE 'gateway:_%';
