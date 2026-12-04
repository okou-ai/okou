ALTER TABLE "org_plan_entitlements" ADD COLUMN "free_member_limit" integer DEFAULT 3 NOT NULL;--> statement-breakpoint
ALTER TABLE "org_plan_entitlements" ADD COLUMN "clerk_member_limit_before_free" integer;--> statement-breakpoint
ALTER TABLE "org_plan_entitlements" ADD COLUMN "clerk_synced_free_member_limit" integer;--> statement-breakpoint
ALTER TABLE "org_plan_entitlements" ADD COLUMN "clerk_member_limit_write_target" integer;--> statement-breakpoint
ALTER TABLE "org_plan_entitlements" ADD COLUMN "clerk_member_limit_attempted_at" timestamp;--> statement-breakpoint
CREATE INDEX "idx_org_pending_member_limit" ON "org_plan_entitlements" USING btree ("clerk_member_limit_attempted_at" NULLS FIRST,"org_id") WHERE "org_plan_entitlements"."clerk_synced_free_member_limit" IS DISTINCT FROM -1 AND CASE WHEN "org_plan_entitlements"."plan_key" = 'limited-free-1'
          THEN "org_plan_entitlements"."clerk_synced_free_member_limit" IS DISTINCT FROM "org_plan_entitlements"."free_member_limit"
          ELSE "org_plan_entitlements"."clerk_member_limit_before_free" IS NOT NULL
            AND "org_plan_entitlements"."clerk_synced_free_member_limit" IS DISTINCT FROM 0 END;--> statement-breakpoint
ALTER TABLE "org_plan_entitlements" ADD CONSTRAINT "chk_org_free_member_limit" CHECK ("org_plan_entitlements"."free_member_limit" > 0);