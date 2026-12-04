DROP TABLE "email_outbox" RESTRICT;--> statement-breakpoint
DROP INDEX "mail_notifications_outbox_unique";--> statement-breakpoint
ALTER TABLE "mail_notifications" DROP COLUMN "outbox_id";
