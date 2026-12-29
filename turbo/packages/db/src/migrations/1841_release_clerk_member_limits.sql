DROP INDEX "idx_org_pending_member_limit";--> statement-breakpoint
CREATE INDEX "idx_org_pending_member_limit" ON "org_plan_entitlements" USING btree ("clerk_member_limit_attempted_at" NULLS FIRST,"org_id") WHERE "org_plan_entitlements"."clerk_synced_free_member_limit" IS DISTINCT FROM -1 AND (
    "org_plan_entitlements"."clerk_synced_free_member_limit" IS DISTINCT FROM 0
    OR "org_plan_entitlements"."clerk_member_limit_before_free" > 0
    OR "org_plan_entitlements"."clerk_member_limit_write_target" IS NOT NULL);