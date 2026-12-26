// @vitest-environment-options {"url":"https://app.okou.ai"}
import { cleanup, screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { workflowsCollectionContract } from "@okouai/api-contracts/contracts/workflows";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  chatThreadDraftContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import { initSentry } from "../../../lib/sentry.ts";
import { buildMockV2ModelsResponse } from "../../../mocks/handlers/api-models.ts";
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
import { accountModels } from "./chat-account-model-fixture.ts";
import {
  composerModelTrigger,
  findComposerEditor,
} from "./chat-composer-test-helpers.ts";
import {
  findButton,
  RUN_THREAD_ID,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { billing } from "./workspace-billing-fixtures.ts";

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

test("a signed-out connector redirect starts no billing or model reads", async () => {
  const requests: string[] = [];
  for (const route of [billingStatusContract.get, modelsV2Contract.list]) {
    context.mocks.api(route, ({ never }) => {
      requests.push(route.path);
      return never();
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

test.each([
  ["indicators", chatThreadsContract.indicators, { threads: {}, unreadAt: {} }],
  ["composer workflows", workflowsCollectionContract.composer, []],
] as const)(
  "a late %s response cannot reopen a disposed chat",
  async (_label, route, body) => {
    const app = createTestRuntime(context);
    mockChatLifecycle(app, { threadId: RUN_THREAD_ID });
    const started = app.mocks.deferred<void>();
    const release = app.mocks.deferred<void>();
    const delivered = app.mocks.deferred<void>();
    app.mocks.http.get("*" + route.path, async () => {
      started.resolve();
      await release.promise;
      delivered.resolve();
      return HttpResponse.json(body);
    });
    const page = await startPage({
      context: app,
      host: "app.okou.ai",
      path: RUN_PATH,
    });
    await page.content;
    if (route === workflowsCollectionContract.composer) {
      await fill(await findComposerEditor(), "/");
    }
    await started.promise;
    app.dispose();
    cleanup();
    release.resolve();
    await delivered.promise;
    await setupPage({
      context: createTestRuntime(context),
      path: "/workflows",
    });
    await expect(
      screen.findByRole("heading", { name: "Workflows" }),
    ).resolves.toBeInTheDocument();
  },
);

test.each([
  ["thread draft", chatThreadDraftContract.get, RUN_PATH],
  ["workspace draft", composerDraftContract.get, "/"],
] as const)(
  "disposing the app cancels a pending %s read without closing the document",
  async (_label, route, path) => {
    const app = createTestRuntime(context);
    mockChatLifecycle(app, { threadId: RUN_THREAD_ID });
    const started = app.mocks.deferred<AbortSignal>();
    app.mocks.api(route, ({ request, never }) => {
      started.resolve(request.signal);
      return never();
    });
    const page = await startPage({
      context: app,
      host: "app.okou.ai",
      path,
      featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: false },
    });
    await page.content;
    const request = await started.promise;
    expect(request.aborted).toBeFalsy();
    app.dispose();
    expect(window._okou?.rootSignal).toMatchObject({ aborted: false });
    expect(request.aborted).toBeTruthy();
  },
);

test("a replacement app keeps its account when billing and model refreshes arrive late", async () => {
  const app = createTestRuntime(context);
  app.mocks.data.org({ role: "admin", tier: "limited-free-1" });
  accountModels(app, ["claude-opus-5"], "claude-opus-5");
  mockChatLifecycle(app, {
    threadId: RUN_THREAD_ID,
    selectedModel: "claude-opus-5",
  });
  const billingRefresh = app.mocks.deferred<AbortSignal>();
  const modelsRefresh = app.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  let refreshing = false;
  app.mocks.api(billingStatusContract.get, async ({ request, respond }) => {
    if (!refreshing) {
      return respond(200, billing("limited-free-1"));
    }
    billingRefresh.resolve(request.signal);
    await release.promise;
    return respond(200, billing("limited-free-1"));
  });
  app.mocks.api(modelsV2Contract.list, async ({ request, respond }) => {
    if (!refreshing) {
      return respond(200, buildMockV2ModelsResponse());
    }
    modelsRefresh.resolve(request.signal);
    await release.promise;
    return respond(200, buildMockV2ModelsResponse());
  });
  await setupPage({ context: app, path: RUN_PATH, host: "app.okou.ai" });
  await screen.findByText("Top up from $5");
  await composerModelTrigger("Claude Opus 5");
  await waitFor(() => {
    expect(app.mocks.ably.hasSubscription("billing:changed")).toBeTruthy();
  });

  refreshing = true;
  app.mocks.ably.trigger("billing:changed", {});
  const [billingRequest, modelsRequest] = await Promise.all([
    billingRefresh.promise,
    modelsRefresh.promise,
  ]);
  expect(billingRequest.aborted).toBeFalsy();
  expect(modelsRequest.aborted).toBeFalsy();

  app.dispose();
  expect(window._okou?.rootSignal).toMatchObject({ aborted: false });
  cleanup();
  refreshing = false;
  const replacement = createTestRuntime(context);
  await setupPage({
    context: replacement,
    auth: null,
    host: "app.okou.ai",
    path: "/connectors/google-drive/redirecting?label=Google+Drive",
  });
  release.resolve();
  await expect(
    screen.findByRole("heading", { name: "Redirecting to Google Drive…" }),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Top up from $5")).toBeNull();
});

test("An organization 426 reloads the chat without reporting interrupted billing or model reads", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const reply = context.mocks.deferred<void>();
  const disconnect = context.mocks.deferred<void>();
  const reload = vi.spyOn(window.location, "reload").mockImplementation(() => {
    disconnect.resolve();
  });
  // Navigation can break both connections without an HTTP response.
  const pending = [billingStatusContract.get, modelsV2Contract.list].map(
    ({ path }) => {
      const started = context.mocks.deferred<AbortSignal>();
      context.mocks.http.get("*" + path, async ({ request }) => {
        started.resolve(request.signal);
        await disconnect.promise;
        return HttpResponse.error();
      });
      return started.promise;
    },
  );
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
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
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
