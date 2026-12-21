#!/usr/bin/env tsx

// Notion requires the operator to paste the pending token into its developer
// console. Run with the deployed API environment on a trusted operator host.
import { writeFile } from "node:fs/promises";
import { isAbsolute } from "node:path";
import { notionWebhookSecrets } from "@okouai/db/schema/notion-event";
import { and, eq } from "drizzle-orm";
import { closeDbPool, db } from "../lib/db";
import { env } from "../lib/env";
import { decryptStoredSecretValue } from "../signals/services/crypto.utils";
import { onRejection } from "../signals/utils";

async function readRegistration(): Promise<void> {
  const output = process.argv[2];
  if (!output || !isAbsolute(output) || process.argv.length !== 3) {
    throw new Error(
      "Usage: pnpm notion:read-registration <absolute path to new private file>",
    );
  }
  const stagingId = env("NOTION_WEBHOOK_STAGING_ID");
  const trustedIds = env("NOTION_WEBHOOK_TRUSTED_IDS");
  if (!stagingId || trustedIds?.includes(stagingId)) {
    throw new Error("Configure a fresh, untrusted Notion staging ID first");
  }

  const [registration] = await db()
    .select({ token: notionWebhookSecrets.encryptedVerificationToken })
    .from(notionWebhookSecrets)
    .where(
      and(
        eq(notionWebhookSecrets.id, stagingId),
        eq(notionWebhookSecrets.active, false),
      ),
    );
  if (!registration) {
    throw new Error("No pending registration for this staging ID");
  }
  const token = await decryptStoredSecretValue(registration.token);
  await writeFile(output, token, { flag: "wx", mode: 0o600 });
}

await onRejection(readRegistration(), closeDbPool);
await closeDbPool();
