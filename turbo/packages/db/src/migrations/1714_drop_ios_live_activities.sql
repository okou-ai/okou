-- Drop retired ios_live_activities storage that no serving or rollback-eligible
-- API reads or writes. #54945 reverted iOS Live Activities and removed every
-- reader and writer, and is pinned as an enforced API rollback floor
-- (ios-live-activities-independent-api).
-- RESTRICT fails instead of silently dropping an unexpected dependent object.
DROP TABLE "ios_live_activities" RESTRICT;
