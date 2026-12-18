ALTER TABLE "chat_thread_drafts" ADD COLUMN "draft_ydoc" text;--> statement-breakpoint
ALTER TABLE "chat_thread_drafts" ADD COLUMN "draft_epoch" integer DEFAULT 0 NOT NULL;--> statement-breakpoint
ALTER TABLE "chat_thread_drafts" ADD COLUMN "draft_revision" integer DEFAULT 0 NOT NULL;--> statement-breakpoint
ALTER TABLE "agent_drafts" ADD COLUMN "draft_ydoc" text;--> statement-breakpoint
ALTER TABLE "agent_drafts" ADD COLUMN "draft_epoch" integer DEFAULT 0 NOT NULL;--> statement-breakpoint
ALTER TABLE "agent_drafts" ADD COLUMN "draft_revision" integer DEFAULT 0 NOT NULL;