import { apiTestStripeCustomerId } from "../../../__tests__/mocks";
import {
  grantInvoice,
  singleCreditPrice,
  serveStripeWorkspace,
} from "./helpers/stripe-invoice-grants";
import { deliverSignedStripeEvent } from "./helpers/signed-stripe-event";
import { randomUUID } from "node:crypto";
import { test, expect } from "vitest";
import { christmasContract } from "@okouai/api-contracts/contracts/christmas";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { setupApp } from "../../../__tests__/test-helpers";
import { testContext, accept } from "../../../__tests__/test-context";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { createRouteMocks } from "./helpers/route-test";
import { createBddApi } from "./helpers/api-bdd";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { christmasRoutes } from "../christmas";
import { chatEventsRoutes } from "../chat-events";
import { chatThreadRoutes } from "../chat-threads";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";

const context = testContext();
const mocks = createRouteMocks(context);
const bdd = createBddApi(context);
const app = setupApp({
  context,
  routes: [
    ...christmasRoutes,
    ...chatEventsRoutes,
    ...chatThreadRoutes,
    ...billingUsagePackCreditsRoutes,
  ],
});
const client = app(christmasContract);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
function setup() {
  mockOptionalEnv("CHRISTMAS_2026_ENABLED", "true");
  mockOptionalEnv("CHRISTMAS_2026_COUPON_ID", "coupon_30");
  mockNow(new Date("2026-12-19T08:00:00Z"));
  const actor = bdd.user();
  mocks.clerk.session(actor.userId, actor.orgId);
  return actor;
}
function claim(gift: number) {
  return client.claim({ headers, body: { gift } });
}
async function status() {
  return (await accept(client.status({ headers }), [200])).body;
}
async function balance() {
  return (
    await accept(app(billingUsagePackCreditsContract).get({ headers }), [200])
  ).body.bonusCredits;
}
async function launch(threadId: string, eventId: string, connected = true) {
  const prompt = "Replace the whole example with my own task";
  await accept(
    app(chatThreadsContract).create({
      headers,
      body: {
        clientThreadId: threadId,
        eventId: randomUUID(),
        title: "A fresh thread",
        ...(connected ? { model: "claude-fable-5-1" } : {}),
      },
    }),
    [201],
  );
  await accept(
    app(chatEventsContract).send({
      headers,
      body: {
        threadId,
        clientEventId: eventId,
        prompt,
        hasTextContent: true,
        userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
      },
    }),
    [201],
  );
  await flushWaitUntilForTest();
}
test("an accepted task counts once and an ordinary chat with the same prompt does not", async () => {
  const actor = setup();
  const fixture = createChatEventsFixture(context);
  fixture.chatCallbacks.acceptChatObjectStorage();
  fixture.api.acceptStorageDownloads();
  fixture.api.acceptTelemetryIngest();
  fixture.chatCallbacks.disableVapid();
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
  mockClaudeCodeTokenEndpoint();
  await fixture.api.configureRunnerGroup();
  await fixture.api.grantProEntitlement(actor);
  await fixture.api.createPersonalModelProvider(actor, {
    type: "claude-code-oauth-token",
    secret: "claude-token-" + randomUUID(),
  });
  mocks.clerk.session(actor.userId, actor.orgId);
  expect((await client.status({ headers: {} })).status).toBe(401);
  const normal = randomUUID();
  await launch(normal, randomUUID());
  expect((await status()).completed).toStrictEqual([]);
  const body = { eventId: randomUUID(), threadId: randomUUID(), task: 5 };
  expect(
    (await client.reserve({ headers, body: { ...body, threadId: normal } }))
      .status,
  ).toBe(409);
  expect((await client.reserve({ headers, body })).status).toBe(200);
  expect(
    (await client.reserve({ headers, body: { ...body, task: 4 } })).status,
  ).toBe(409);
  expect((await claim(5)).status).toBe(409);
  await launch(body.threadId, body.eventId);
  expect((await status()).completed).toStrictEqual([5]);
  const results = await Promise.all([claim(5), claim(5)]);
  expect(
    results.map((r) => {
      return r.status;
    }),
  ).toStrictEqual([202, 202]);
  await expect(balance()).resolves.toBe(0);
  const [pending] = (await status()).claims;
  expect(pending).toMatchObject({
    gift: 5,
    credits: null,
    expiresAt: null,
    here: true,
  });
  expect((await status()).claims).toHaveLength(1);
  if (!pending || !actor.orgId) {
    throw new Error("Missing workspace claim");
  }
  const customer = apiTestStripeCustomerId(actor.orgId);
  serveStripeWorkspace(customer, actor.orgId);
  mockEnv("OKOU_PRICE_CREDIT_SINGLE", singleCreditPrice);
  // The check-in issuer starts the seven days when it processes the claim.
  mockNow(new Date("2026-12-19T08:05Z"));
  const expiresAt = "2026-12-26T08:05:00.000Z";
  const invoice = grantInvoice(customer, singleCreditPrice, 200, {
    orgId: actor.orgId,
    userId: actor.userId,
    type: "credit_purchase",
    creditsExpiresAt: expiresAt,
    taskSourceEventId: pending.requestId,
  });
  const paid = { type: "invoice.paid", data: { object: invoice } };
  await deliverSignedStripeEvent(context.signal, paid);
  await deliverSignedStripeEvent(context.signal, paid);
  await expect(balance()).resolves.toBe(200);
  expect((await status()).claims).toStrictEqual([
    { ...pending, credits: 200, expiresAt },
  ]);
  mockNow(new Date("2026-12-26T08:00Z"));
  await expect(balance()).resolves.toBe(200);
  mockNow(new Date("2026-12-26T08:05Z"));
  await expect(balance()).resolves.toBe(0);
});
test("the offer is independent of the six claims and ends at Pacific midnight January 11", async () => {
  setup();
  for (const [time, active, bonus] of [
    ["2026-12-25T07:59:59.999Z", true, false],
    ["2026-12-25T08:00Z", true, true],
    ["2026-12-28T07:59:59.999Z", true, true],
    ["2026-12-28T08:00Z", false, true],
    ["2027-01-11T07:59:59.999Z", false, true],
    ["2027-01-11T08:00Z", false, false],
  ] as const) {
    mockNow(new Date(time));
    await expect(status()).resolves.toMatchObject({
      active,
      bonus,
      offer: bonus ? "ready" : "closed",
      claims: [],
    });
    expect((await claim(7)).status).toBe(400);
  }
  mockNow(new Date("2026-12-28T08:00Z"));
  expect((await claim(1)).status).toBe(409);
  mockOptionalEnv("CHRISTMAS_2026_ENABLED", undefined);
  await expect(status()).resolves.toMatchObject({
    active: false,
    bonus: false,
    offer: "closed",
  });
});

test("a send accepted into the queue without an admitted run cannot earn a gift", async () => {
  setup();
  const body = { eventId: randomUUID(), threadId: randomUUID(), task: 2 };
  expect((await client.reserve({ headers, body })).status).toBe(200);
  await launch(body.threadId, body.eventId, false);
  expect((await status()).completed).toStrictEqual([]);
  expect((await claim(2)).status).toBe(409);
});
