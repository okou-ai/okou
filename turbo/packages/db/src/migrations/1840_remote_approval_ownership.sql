ALTER TABLE "remote_approval_requests" ALTER COLUMN "thread_id" DROP NOT NULL;--> statement-breakpoint
ALTER TABLE "remote_approval_requests" ADD COLUMN "org_id" text;--> statement-breakpoint
ALTER TABLE "remote_approval_requests" ADD COLUMN "user_id" text;--> statement-breakpoint
ALTER TABLE "remote_approval_requests" ADD COLUMN "denied_at" timestamp;