// @vitest-environment-options {"url":"https://app.okou.ai"}
import { screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import { initSentry } from "../../../lib/sentry.ts";
import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findButton,
  RUN_THREAD_ID,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();

function upgrade() {
  return HttpResponse.json(
    {
      error: {
        code: "CLIENT_UPGRADE_REQUIRED",
        message: "Upgrade this client",
      },
    },
    { status: 426 },
  );
}

const updateDialog = { name: "Update required" } as const;

test("fetch-003 Searching the connector catalog reveals a required client refresh after delivery", async () => {
  await setupPage({ context, path: "/connectors" });
  const search = await screen.findByPlaceholderText("Find connectors");
  await findButton("Connect GitHub");
  expect(screen.queryByRole("dialog", updateDialog)).toBeNull();
  const request = context.mocks.deferred<void>();
  const reply = context.mocks.deferred<void>();
  context.mocks.http.get(
    "*" + connectorCatalogContract.discovery.path,
    async () => {
      request.resolve();
      await reply.promise;
      return upgrade();
    },
  );
  await fill(search, "quarterly ledger");
  await request.promise;
  expect(screen.queryByRole("dialog", updateDialog)).toBeNull();
  reply.resolve();
  await expect(
    screen.findByRole("dialog", updateDialog),
  ).resolves.toHaveTextContent("Refresh to get the latest version.");
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
});

test("shared-database-browser-005 The indicator service requires the member to update", async () => {
  const received = context.mocks.deferred<void>();
  const reply = context.mocks.deferred<void>();
  context.mocks.http.get(
    "*" + chatThreadsContract.indicators.path,
    async () => {
      received.resolve();
      await reply.promise;
      return upgrade();
    },
  );
  const opening = await startPage({
    context,
    path: "/workflows",
  });
  await opening.content;
  click(await findButton("Open chat list menu"));
  await received.promise;
  expect(screen.queryByRole("dialog", updateDialog)).toBeNull();
  reply.resolve();
  await expect(
    screen.findByRole("dialog", updateDialog),
  ).resolves.toHaveTextContent("Refresh to get the latest version.");
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
});

test("worker-runtime-001 A chat database catch-up 426 aborts the app without reporting to Sentry", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.http.get("https://api.instatus.com/issues", () => {
    return HttpResponse.json({});
  });
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const body = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  context.mocks.http.get(
    "*/api/chat-threads/:threadId/event-rows",
    async () => {
      received.resolve();
      await body.promise;
      return upgrade();
    },
  );
  const page = await startPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
  });
  await received.promise;
  body.resolve();
  await expect(page.ready).rejects.toMatchObject({ name: "AbortError" });
  await expect(
    screen.findByRole("dialog", updateDialog),
  ).resolves.toBeVisible();
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(sentry.reports).toStrictEqual([]);
});

test("message-port-017 A workspace snapshot 426 aborts startup without reporting to Sentry", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.http.get("https://api.instatus.com/issues", () => {
    return HttpResponse.json({});
  });
  const arrived = context.mocks.deferred<void>();
  const deliver = context.mocks.deferred<void>();
  context.mocks.http.get("*" + chatThreadsContract.snapshot.path, async () => {
    if (!arrived.settled()) {
      arrived.resolve();
    }
    await deliver.promise;
    return upgrade();
  });
  const page = await startPage({
    context,
    path: "/workflows",
    host: "app.okou.ai",
  });
  await arrived.promise;
  deliver.resolve();
  await expect(page.ready).rejects.toMatchObject({ name: "AbortError" });
  await expect(
    screen.findByRole("dialog", updateDialog),
  ).resolves.toBeVisible();
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(sentry.reports).toStrictEqual([]);
});

test("realtime-token-001 Ably token renewal 426 aborts the app, closes realtime, and skips Sentry", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.http.get("https://api.instatus.com/issues", () => {
    return HttpResponse.json({});
  });
  await setupPage({
    context,
    path: "/workflows",
    host: "app.okou.ai",
  });
  await waitFor(() => {
    expect(context.mocks.ably.hasChannelSubscription()).toBeTruthy();
  });

  const renewalRequested = context.mocks.deferred<void>();
  context.mocks.http.post(
    "*" + platformRealtimeTokenContract.create.path,
    () => {
      if (!renewalRequested.settled()) {
        renewalRequested.resolve();
      }
      return upgrade();
    },
  );

  const reauth = context.mocks.ably.triggerReauth(window._okou?.rootSignal);
  await renewalRequested.promise;
  await expect(reauth).rejects.toMatchObject({ name: "AbortError" });

  await expect(
    screen.findByRole("dialog", updateDialog),
  ).resolves.toBeVisible();
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(context.mocks.ably.hasChannelSubscription()).toBeFalsy();
  expect(sentry.reports).toStrictEqual([]);
});
