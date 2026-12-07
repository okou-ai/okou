-- Drop the retired Antigravity dedicated-worker profile table. #54776
-- (212502bbc3) removed all readers and writers and shipped in api-v2.182.3
-- (promoted 2026-12-07T06:06:37Z). The antigravity-member-profiles-independent-api
-- rollback floor pins 212502bbc3, so no supported rollback target queries it.
-- RESTRICT rejects the drop if any unexpected catalog dependency exists.
DROP TABLE "antigravity_member_profiles" RESTRICT;