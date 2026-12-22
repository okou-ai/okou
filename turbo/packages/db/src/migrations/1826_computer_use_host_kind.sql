ALTER TABLE "computer_use_hosts" ADD COLUMN "host_kind" text DEFAULT 'desktop' NOT NULL;--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD CONSTRAINT "computer_use_hosts_host_kind_check" CHECK ("computer_use_hosts"."host_kind" IN ('desktop', 'standalone', 'android'));--> statement-breakpoint
UPDATE "computer_use_hosts" SET "host_kind" = 'standalone' WHERE "session_id" LIKE 'gateway:_%';
