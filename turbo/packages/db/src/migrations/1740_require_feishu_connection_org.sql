-- Only installation-owned legacy connections inherit the original installation
-- organization. An explicit account organization is never rewritten.
DO $$
DECLARE
  legacy_count bigint;
  explicit_count bigint;
BEGIN
  SELECT count(*) FILTER (WHERE org_id IS NULL),
    count(*) FILTER (WHERE org_id IS NOT NULL)
  INTO legacy_count, explicit_count
  FROM feishu_org_connections;

  IF EXISTS (
    SELECT 1 FROM feishu_org_connections connection
    LEFT JOIN feishu_org_installations installation
      ON installation.id = connection.installation_id
    LEFT JOIN connectors account ON account.id = connection.connector_id
    WHERE connection.org_id IS NULL AND (
      installation.id IS NULL OR (
        connection.connector_id IS NOT NULL AND (
          account.id IS NULL
          OR account.org_id IS DISTINCT FROM installation.org_id
          OR account.user_id IS DISTINCT FROM connection.user_id
        )
      )
    )
  ) THEN
    RAISE EXCEPTION 'Feishu connection ownership audit failed; legacy account ownership does not match its original installation';
  END IF;

  RAISE NOTICE 'Feishu connection ownership audit: % legacy, % explicit', legacy_count, explicit_count;
END $$;
--> statement-breakpoint
UPDATE feishu_org_connections connection
SET org_id = installation.org_id
FROM feishu_org_installations installation
WHERE connection.org_id IS NULL
  AND connection.installation_id = installation.id;
--> statement-breakpoint
ALTER TABLE "feishu_org_connections" ALTER COLUMN "org_id" SET NOT NULL;
