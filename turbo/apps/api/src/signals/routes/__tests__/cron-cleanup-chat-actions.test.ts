import { randomUUID } from "node:crypto";
import { expect, onTestFinished, test } from "vitest";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { cronChatActionReceiptsContract } from "@okouai/api-contracts/contracts/cron";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { clearMockNow, mockNow } from "../../../lib/time";
import { chatActionsRoutes } from "../chat-actions";
import { cronChatActionReceiptsRoutes } from "../cron-chat-action-receipts";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const sessionHeaders = { authorization: "Bearer clerk-session" } as const;

function createActionClient() {
  return setupApp({
    context,
    routes: [...chatActionsRoutes, ...cronChatActionReceiptsRoutes],
  });
}

test("deletes chat action requests older than 3 days while retaining newer requests", async () => {
  onTestFinished(() => {
    clearMockNow();
  });

  const user = "user_" + randomUUID();
  const org = "org_" + randomUUID();
  createRouteMocks(context).clerk.session(user, org, "org:member");

  const app = createActionClient();
  const actions = app(chatActionsContract);
  const cron = app(cronChatActionReceiptsContract);
  const cronHeaders = {
    authorization: `Bearer ${env("CRON_SECRET")}`,
  } as const;

  const base = Date.parse("2027-01-01T00:00:00.000Z");
  mockNow(base);

  const oldPending = await accept(
    actions.create({
      headers: sessionHeaders,
      body: {
        schemaVersion: 1,
        request: {
          actionType: "channel.connect",
          arguments: { channel: "slack" },
        },
      },
    }),
    [201],
  );

  // Two days later: create a newer request that must survive cleanup at day 3+.
  mockNow(base + 2 * 24 * 60 * 60 * 1000);
  const recent = await accept(
    actions.create({
      headers: sessionHeaders,
      body: {
        schemaVersion: 1,
        request: {
          actionType: "channel.connect",
          arguments: { channel: "discord" },
        },
      },
    }),
    [201],
  );

  // Reject unauthenticated cron calls.
  await accept(
    cron.cleanup({
      headers: { authorization: "Bearer wrong-secret" },
    }),
    [401],
  );

  // Advance to 3 days + 1 minute after the first action (1 day + 1 minute after the second).
  mockNow(base + 3 * 24 * 60 * 60 * 1000 + 60 * 1000);

  const result = await accept(cron.cleanup({ headers: cronHeaders }), [200]);
  expect(result.body.deleted).toBeGreaterThanOrEqual(1);

  await accept(
    actions.get({
      headers: sessionHeaders,
      params: { actionId: oldPending.body.actionId },
    }),
    [404],
  );

  const kept = await accept(
    actions.get({
      headers: sessionHeaders,
      params: { actionId: recent.body.actionId },
    }),
    [200],
  );
  expect(kept.body.actionId).toBe(recent.body.actionId);
  expect(kept.body.status).toBe("expired");
});
