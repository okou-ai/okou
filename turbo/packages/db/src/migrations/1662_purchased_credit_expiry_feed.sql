-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
-- Swap the guards in one short lock. Validate existing rows with writers still active.
ALTER TABLE "feed_items"
  DROP CONSTRAINT "feed_items_type",
  DROP CONSTRAINT IF EXISTS "feed_items_purchased_credit_expiry",
  ADD CONSTRAINT "feed_items_type" CHECK ("feed_items"."type" IN ('suggestion', 'event', 'purchased-credit-expiry')) NOT VALID,
  ADD CONSTRAINT "feed_items_purchased_credit_expiry" CHECK ("feed_items"."type" <> 'purchased-credit-expiry' OR (
          "feed_items"."expires_at" IS NOT NULL
          AND "feed_items"."state"->>'status' IN ('active', 'dismissed')
          AND "feed_items"."content"->>'eventType' = 'purchased-credit-expiry'
          AND "feed_items"."content"->'daysBeforeExpiry' IN ('7'::jsonb, '1'::jsonb)
          AND jsonb_typeof("feed_items"."content"->'creditExpiresAt') = 'string'
          AND jsonb_typeof("feed_items"."content"->'remainingCredits') = 'number'
        ) IS TRUE) NOT VALID;
--> statement-breakpoint
ALTER TABLE "feed_items" VALIDATE CONSTRAINT "feed_items_type", VALIDATE CONSTRAINT "feed_items_purchased_credit_expiry";
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "feed_items_purchased_credit_expiry_order";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "feed_items_purchased_credit_expiry_order" ON "feed_items" USING btree ("expires_at","org_id","user_id","id") WHERE "feed_items"."type" = 'purchased-credit-expiry';
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_usage_pack_purchased_credit_expiry";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_usage_pack_purchased_credit_expiry" ON "usage_pack_credit_grants" USING btree ("expires_at","org_id","user_id") WHERE "usage_pack_credit_grants"."grant_type" = 'purchased' AND "usage_pack_credit_grants"."remaining_amount" > 0;
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
