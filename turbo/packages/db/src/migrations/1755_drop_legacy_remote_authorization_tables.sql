-- Only after #55976 (bab3b293041e5f39b81201c343b428d9593a3045) has replaced all
-- earlier API readers and writers. Update switches first and drop
-- phone_use_grants last so its foreign-key ACCESS EXCLUSIVE locks on
-- chat_threads and phone_use_devices are held only until commit, under the
-- default 1s lock_timeout. RESTRICT keeps unexpected dependents intact.
UPDATE "user_feature_switches"
SET "switches" = "switches" - 'remoteDevices',
    "updated_at" = timezone('UTC', now())
WHERE "switches" ? 'remoteDevices';--> statement-breakpoint
DROP TABLE "computer_use_authorization_requests" RESTRICT;--> statement-breakpoint
DROP TABLE "phone_use_grants" RESTRICT;
