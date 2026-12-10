DROP INDEX "idx_feishu_org_installations_org_platform";--> statement-breakpoint
ALTER TABLE "feishu_org_installations" ADD COLUMN "removed_at" timestamp;--> statement-breakpoint
CREATE UNIQUE INDEX "idx_feishu_org_installations_org_platform" ON "feishu_org_installations" USING btree ("org_id","platform","installation_type") WHERE "feishu_org_installations"."removed_at" IS NULL;