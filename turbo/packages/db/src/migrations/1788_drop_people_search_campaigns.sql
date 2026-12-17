-- Drop the retired people-search campaign tables created by #57298.
-- PR #57367 (fa53d5a6ad15c20865b15497161af5b2d3efd36e, shipped in #57360)
-- removed all API/CLI readers, writers, and the peopleCampaign feature switch.
-- The campaign-tables-dropped-api rollback floor pins #57367 so no supported
-- rollback target queries these tables. Clear user_feature_switches first and
-- drop tables in foreign-key dependency order with RESTRICT so unexpected
-- dependents fail closed under the default 1s lock_timeout.
UPDATE "user_feature_switches"
SET "switches" = "switches" - 'peopleCampaign',
    "updated_at" = timezone('UTC', now())
WHERE "switches" ? 'peopleCampaign';--> statement-breakpoint
DROP TABLE "campaign_emails" RESTRICT;--> statement-breakpoint
DROP TABLE "campaign_contacts" RESTRICT;--> statement-breakpoint
DROP TABLE "campaign_chat_threads" RESTRICT;--> statement-breakpoint
DROP TABLE "people_forms" RESTRICT;--> statement-breakpoint
DROP TABLE "campaigns" RESTRICT;--> statement-breakpoint
DROP TABLE "campaign_email_strategies" RESTRICT;
