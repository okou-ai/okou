// @vitest-environment-options {"url":"https://app.okou.ai"}
import { screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import { initSentry } from "../../../lib/sentry.ts";
import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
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

const accountReadPaths: readonly string[] = [
  billingStatusContract.get.path,
  modelsV2Contract.list.path,
];

test("a signed-out connector redirect starts no billing or model reads", async () => {
  const requests: string[] = [];
  for (const path of accountReadPaths) {
    context.mocks.http.get("*" + path, () => {
      requests.push(path);
      return HttpResponse.error();
    });
  }
  await setupPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: "/connectors/google-drive/redirecting?label=Google+Drive",
  });
  expect(
    screen.getByRole("heading", { name: "Redirecting to Google Drive…" }),
  ).toBeInTheDocument();
  expect(requests).toStrictEqual([]);
});

function holdAccountReads(disconnect: Promise<void>) {
  // Navigation can break both connections without an HTTP response.
  return accountReadPaths.map((path) => {
    const started = context.mocks.deferred<AbortSignal>();
    context.mocks.http.get("*" + path, async ({ request }) => {
      started.resolve(request.signal);
      await disconnect;
      return HttpResponse.error();
    });
    return started.promise;
  });
}

test("disposing an app cancels the billing and model refreshes while the document stays open", async () => {
  const app = createTestRuntime(context);
  mockChatLifecycle(app, { threadId: RUN_THREAD_ID });
  await setupPage({ context: app, path: RUN_PATH, host: "app.okou.ai" });

  const disconnect = context.mocks.deferred<void>();
  const pending = holdAccountReads(disconnect.promise);
  context.mocks.ably.trigger("billing:changed", {});
  const [billing, models] = await Promise.all(pending);
  expect(billing.aborted).toBeFalsy();
  expect(models.aborted).toBeFalsy();

  app.dispose();
  disconnect.resolve();
  expect(window._okou?.rootSignal).toMatchObject({ aborted: false });
  expect(billing.aborted).toBeTruthy();
  expect(models.aborted).toBeTruthy();
});

test("An organization 426 cancels pending billing and model reads before reloading a chat", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.http.get("https://api.instatus.com/issues", () => {
    return HttpResponse.json({});
  });
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const reply = context.mocks.deferred<void>();
  const disconnect = context.mocks.deferred<void>();
  const reload = vi.spyOn(window.location, "reload").mockImplementation(() => {
    disconnect.resolve();
  });
  const pending = holdAccountReads(disconnect.promise);
  context.mocks.http.get("*" + orgContract.get.path, async () => {
    await reply.promise;
    return upgrade();
  });

  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const [billing, models] = await Promise.all(pending);
  expect(billing.aborted).toBeFalsy();
  expect(models.aborted).toBeFalsy();
  reply.resolve();
  await waitFor(() => {
    expect(reload).toHaveBeenCalledTimes(1);
  });
  expect(billing.aborted).toBeTruthy();
  expect(models.aborted).toBeTruthy();
  expect(sentry.reports).toStrictEqual([]);
});

test("fetch-003 Searching the connector catalog reloads on a required client upgrade after delivery", async () => {
  const reload = vi.spyOn(window.location, "reload");
  await setupPage({ context, path: "/connectors" });
  const search = await screen.findByPlaceholderText("Find connectors");
  await findButton("Connect GitHub");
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
  expect(reload).not.toHaveBeenCalled();
  reply.resolve();
  await waitFor(() => {
    expect(reload).toHaveBeenCalledTimes(1);
  });
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(screen.queryByRole("dialog", updateDialog)).toBeNull();
});

test("shared-database-browser-005 The indicator service reloads the page when an update is required", async () => {
  const reload = vi.spyOn(window.location, "reload");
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
    path: "/",
  });
  await opening.content;
  click(await findButton("Open chat list menu"));
  await received.promise;
  expect(reload).not.toHaveBeenCalled();
  reply.resolve();
  await waitFor(() => {
    expect(reload).toHaveBeenCalledTimes(1);
  });
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
});

test("worker-runtime-001 A chat database catch-up 426 aborts and reloads without reporting to Sentry", async () => {
  const reload = vi.spyOn(window.location, "reload");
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
  expect(reload).toHaveBeenCalledTimes(1);
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(sentry.reports).toStrictEqual([]);
});

test("message-port-017 A workspace snapshot 426 aborts and reloads without reporting to Sentry", async () => {
  const reload = vi.spyOn(window.location, "reload");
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
  expect(reload).toHaveBeenCalledTimes(1);
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(sentry.reports).toStrictEqual([]);
});

test("realtime-token-001 Ably token renewal 426 aborts, closes realtime, reloads, and skips Sentry", async () => {
  const reload = vi.spyOn(window.location, "reload");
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
  context.mocks.http.get("*" + platformRealtimeTokenContract.get.path, () => {
    if (!renewalRequested.settled()) {
      renewalRequested.resolve();
    }
    return upgrade();
  });

  const reauth = context.mocks.ably.triggerReauth(window._okou?.rootSignal);
  await renewalRequested.promise;
  await expect(reauth).rejects.toMatchObject({ name: "AbortError" });

  expect(reload).toHaveBeenCalledTimes(1);
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(context.mocks.ably.hasChannelSubscription()).toBeFalsy();
  expect(sentry.reports).toStrictEqual([]);
});

test("force-upgrade-001 A repeat 426 for the same version within 30s falls back to the static refresh prompt instead of looping", async () => {
  const reload = vi.spyOn(window.location, "reload");

  const first = createTestRuntime(context);
  installPlatformLifecycle(first.signal);
  await setupPage({ context: first, path: "/connectors" });
  const firstSearch = await screen.findByPlaceholderText("Find connectors");
  await findButton("Connect GitHub");
  context.mocks.http.get("*" + connectorCatalogContract.discovery.path, () => {
    return upgrade();
  });
  await fill(firstSearch, "quarterly ledger");
  await waitFor(() => {
    expect(reload).toHaveBeenCalledTimes(1);
  });
  first.dispose();

  const second = createTestRuntime(context);
  installPlatformLifecycle(second.signal);
  await expect(
    setupPage({ context: second, path: "/connectors" }),
  ).rejects.toMatchObject({ name: "AbortError" });
  const dialog = await screen.findByRole("dialog", updateDialog);
  expect(dialog).toBeVisible();
  expect(dialog).toHaveTextContent("Refresh to get the latest version.");
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(reload).toHaveBeenCalledTimes(1);
  click(await findButton("Refresh"));
  expect(reload).toHaveBeenCalledTimes(2);
});

test("force-upgrade-002 Unavailable sessionStorage fails safe to the static refresh prompt without auto-reloading", async () => {
  const reload = vi.spyOn(window.location, "reload");

  await setupPage({ context, path: "/connectors" });
  const search = await screen.findByPlaceholderText("Find connectors");
  await findButton("Connect GitHub");
  context.mocks.http.get("*" + connectorCatalogContract.discovery.path, () => {
    return upgrade();
  });

  const unavailableStorage = vi
    .spyOn(window, "sessionStorage", "get")
    .mockImplementation(() => {
      throw new DOMException("Storage disabled", "SecurityError");
    });
  context.signal.addEventListener(
    "abort",
    () => {
      unavailableStorage.mockRestore();
    },
    { once: true },
  );

  await fill(search, "quarterly ledger");

  const dialog = await screen.findByRole("dialog", updateDialog);
  expect(dialog).toBeVisible();
  expect(dialog).toHaveTextContent("Refresh to get the latest version.");
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(reload).not.toHaveBeenCalled();
  click(await findButton("Refresh"));
  expect(reload).toHaveBeenCalledTimes(1);
});
