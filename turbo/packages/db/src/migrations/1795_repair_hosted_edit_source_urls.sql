-- Shared edits stored the site alias instead of the published version URL.
-- Only repair the artifact from the edit that published the active version.
UPDATE "artifacts" AS a
SET "source_url" = d."artifact_url"
FROM "artifact_content_edits" AS e
JOIN "hosted_deployments" AS d ON d."id" = e."target_id" AND d."id" = e."id"
JOIN "hosted_sites" AS s ON s."id" = d."site_id" AND s."active_deployment_id" = d."id"
WHERE a."id" = e."artifact_id"
  AND e."committed_at" IS NOT NULL
  AND d."status" = 'ready'
  AND s."deleted_at" IS NULL
  AND a."deleted_at" IS NULL
  AND a."kind" IN ('hosted-site', 'presentation')
  AND a."logical_key" = 'site:' || s."id"::text
  AND a."org_id" = s."org_id" AND d."org_id" = s."org_id"
  AND a."author_user_id" = s."user_id" AND d."user_id" = s."user_id"
  AND a."source_url" = d."url"
  AND d."artifact_url" <> d."url";
