ALTER TABLE "computer_use_hosts" ALTER COLUMN "remote_device_id" DROP NOT NULL;--> statement-breakpoint
ALTER TABLE "phone_use_devices" ALTER COLUMN "remote_device_id" DROP NOT NULL;--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "name_customized" boolean DEFAULT false NOT NULL;--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "access_allowed" boolean DEFAULT false NOT NULL;--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "access_expires_at" timestamp;--> statement-breakpoint
ALTER TABLE "phone_use_devices" ADD COLUMN IF NOT EXISTS "name_customized" boolean DEFAULT false NOT NULL;--> statement-breakpoint
ALTER TABLE "phone_use_devices" ADD COLUMN IF NOT EXISTS "access_allowed" boolean DEFAULT false NOT NULL;--> statement-breakpoint
ALTER TABLE "phone_use_devices" ADD COLUMN IF NOT EXISTS "access_expires_at" timestamp;