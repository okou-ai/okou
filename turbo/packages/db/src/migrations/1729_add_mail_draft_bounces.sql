ALTER TABLE "mail_drafts" ADD COLUMN "bounces" jsonb;--> statement-breakpoint
ALTER TABLE "mail_drafts" ADD COLUMN "bounce_check_at" timestamp;--> statement-breakpoint
CREATE INDEX "idx_mail_drafts_bounce_check_at" ON "mail_drafts" USING btree ("bounce_check_at") WHERE status = 'sent' AND bounce_check_at IS NOT NULL;