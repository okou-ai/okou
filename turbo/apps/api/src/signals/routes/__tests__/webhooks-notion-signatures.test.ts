import { randomUUID } from "node:crypto";
import { webhookNotionContract } from "@okouai/api-contracts/contracts/webhooks";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { webhooksNotionRoutes } from "../webhooks-notion";
import { signedNotionEvent } from "./helpers/notion-webhook";

const context = testContext();

test("only trusts explicitly approved Notion signing keys during overlap, retirement and rollback", async () => {
  const client = setupApp({ context, routes: webhooksNotionRoutes })(
    webhookNotionContract,
  );
  const previousId = randomUUID();
  const nextId = randomUUID();
  const previous = randomUUID();
  const next = randomUUID();

  function register(token: string) {
    return client.post({ body: JSON.stringify({ verification_token: token }) });
  }

  mockEnv("NOTION_WEBHOOK_STAGING_ID", previousId);
  await accept(register(previous), [200]);
  mockEnv("NOTION_WEBHOOK_TRUSTED_IDS", previousId);
  mockEnv("NOTION_WEBHOOK_STAGING_ID", nextId);
  const [a, b] = await Promise.all([
    accept(register(next), [200, 401]),
    accept(register(next), [200, 401]),
  ]);
  expect(
    [a.status, b.status].sort((left, right) => {
      return left - right;
    }),
  ).toStrictEqual([200, 401]);
  await accept(register(randomUUID()), [401]);
  await accept(client.post(signedNotionEvent(next)), [401]);
  await accept(client.post(signedNotionEvent(previous)), [200]);

  mockEnv("NOTION_WEBHOOK_STAGING_ID", undefined);
  mockEnv("NOTION_WEBHOOK_TRUSTED_IDS", `${previousId},${nextId}`);
  const delivery = signedNotionEvent(previous);
  const first = await accept(client.post(delivery), [200]);
  const duplicate = await accept(
    client.post(signedNotionEvent(next, delivery.body)),
    [200],
  );
  expect(first.body.duplicates).toBe(0);
  expect(duplicate.body.duplicates).toBe(1);

  mockEnv("NOTION_WEBHOOK_TRUSTED_IDS", nextId);
  await accept(client.post(signedNotionEvent(previous)), [401]);
  await accept(client.post(signedNotionEvent(next)), [200]);
  await accept(register(randomUUID()), [401]);

  mockEnv("NOTION_WEBHOOK_TRUSTED_IDS", previousId);
  await accept(client.post(signedNotionEvent(next)), [401]);
  await accept(client.post(signedNotionEvent(previous)), [200]);
});

test("an unsigned handshake cannot populate a missing trusted Notion signing key", async () => {
  const client = setupApp({ context, routes: webhooksNotionRoutes })(
    webhookNotionContract,
  );
  const missingId = randomUUID();
  const token = randomUUID();
  mockEnv("NOTION_WEBHOOK_TRUSTED_IDS", missingId);
  mockEnv("NOTION_WEBHOOK_STAGING_ID", missingId.toUpperCase());
  const rejected = await accept(
    client.post({ body: JSON.stringify({ verification_token: token }) }),
    [401],
  );
  expect(rejected.body).toStrictEqual({ error: "Unauthorized" });
  await accept(client.post(signedNotionEvent(token)), [503]);
});
