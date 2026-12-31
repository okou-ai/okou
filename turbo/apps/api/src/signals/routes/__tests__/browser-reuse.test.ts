import { randomUUID } from "node:crypto";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { HttpResponse, http } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { requestDeadline } from "../../../__tests__/deadline";
import { TEST_BROWSER_EXTENSION } from "../../../__tests__/browser-extension";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { clearMockNow, mockNow } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { browserRoutes } from "../browser";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { captureAblyPublications } from "./helpers/ably-publications";
import {
  createBrowserFixtures,
  MINUTE,
  PROVIDER_URL,
  START,
  runnerBrowserRequest,
} from "./helpers/browser-fixture";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";

const context = testContext();
const browserFixtures = createBrowserFixtures(context);
const sessionHeaders = Object.freeze({
  authorization: "Bearer clerk-session",
});

function browserClient() {
  return setupApp({ context, routes: browserRoutes })(browserContract);
}

function failedWindowCheck(
  operation: "reuse" | "lease",
  chat: Parameters<typeof browserFixtures.renew>[0],
  status: 502 | 503,
) {
  return operation === "reuse"
    ? accept(browserFixtures.runner.use(runnerBrowserRequest(chat)), [status])
    : accept(
        browserClient().leaseByThread({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
          body: {},
        }),
        [status],
      );
}

function requireActiveWindow(
  session: Awaited<ReturnType<typeof browserFixtures.view>>,
) {
  if (session.status !== "active") {
    throw new Error("Expected an active Browser session");
  }
  return session.window;
}

function findWindowTarget(
  provider: ReturnType<typeof browserFixtures.profileProvider>,
  windowId: number,
) {
  const target = [...provider.native.targets.values()].find((entry) => {
    return entry.windowId === windowId;
  });
  if (!target) {
    throw new Error(`Expected target in window ${String(windowId)}`);
  }
  return target;
}

function urlsInWindow(
  provider: ReturnType<typeof browserFixtures.profileProvider>,
  windowId: number,
) {
  return [...provider.native.targets.values()]
    .filter((entry) => {
      return entry.windowId === windowId;
    })
    .map((entry) => {
      return entry.url;
    });
}

function versionUrlFor(cdpUrl: string): string {
  const versionUrl = new URL(cdpUrl);
  versionUrl.protocol = "https:";
  versionUrl.pathname += "/json/version";
  return versionUrl.href;
}

function drainBrowserSessionChangedPublications(
  publications: ReturnType<typeof captureAblyPublications>,
) {
  return publications.splice(0).filter(({ name }) => {
    return name === "browserSessionChanged";
  });
}

describe("Browser reuse, expiry, and viewer acquisition", () => {
  it(
    "browser-reuse-004 opens a new run window without probing an unrelated live sibling",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const chatB = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);

      provider.native.nativeWindowErrors.set(
        windowA.primaryWindowId,
        "Window A health check failed",
      );

      const commandsBefore = provider.native.commands.length;
      const openedB = await browserFixtures.open(chatB);
      const commandsDuringB = provider.native.commands.slice(commandsBefore);
      const windowB = requireActiveWindow(openedB);
      const readA = await browserFixtures.view(chatA);

      expect(windowB.instanceId).toBe(windowA.instanceId);
      expect(windowB.primaryWindowId).not.toBe(windowA.primaryWindowId);
      expect(
        commandsDuringB.some((command) => {
          return command.method === "Browser.getWindowBounds";
        }),
      ).toBeFalsy();
      expect(requireActiveWindow(readA)).toStrictEqual(windowA);
      expect(provider.sessionRequests).toHaveLength(1);
    },
  );

  it(
    "browser-reclaim-011 recovers a renewal after a lost reply and reuses the window past its original deadline",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);
      findWindowTarget(provider, windowA.primaryWindowId).url =
        "https://a.example.test/working";

      mockNow(START + 9 * MINUTE);
      const api = browserClient();
      const headers = {
        authorization: `Bearer ${okouTokenFromExecution(chatA.execution)}`,
      };
      // Verify the server succeeded, then discard the reply before recovery.
      await accept(api.lease({ headers, body: {} }), [200]);

      mockNow(START + 11 * MINUTE);
      const current = await accept(api.current({ headers }), [200]);
      expect(current.body.browser).toMatchObject({
        window: windowA,
        idleExpiresAt: new Date(START + 19 * MINUTE).toISOString(),
      });
      const replay = await accept(api.lease({ headers, body: {} }), [200]);
      expect(replay.body.browser).toMatchObject({
        window: windowA,
        idleExpiresAt: new Date(START + 21 * MINUTE).toISOString(),
      });
      const reusedA = await browserFixtures.open(chatA);

      expect(requireActiveWindow(reusedA)).toStrictEqual(windowA);
      expect(urlsInWindow(provider, windowA.primaryWindowId)).toStrictEqual([
        "https://a.example.test/working",
      ]);
      expect(provider.sessionRequests).toHaveLength(1);
    },
  );

  it(
    "browser-reuse-005 opens a new chat window without probing an unrelated live sibling",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);

      const createdB = await accept(
        setupApp({ context, routes: chatThreadCreateRoutes })(
          chatThreadsContract,
        ).create({ headers: sessionHeaders, body: {} }),
        [201],
      );
      const threadB = createdB.body.id;

      provider.native.nativeWindowErrors.set(
        windowA.primaryWindowId,
        "Window A health check failed",
      );

      const commandsBefore = provider.native.commands.length;
      const openedB = await accept(
        browserClient().open({
          headers: sessionHeaders,
          params: { threadId: threadB },
          body: {},
        }),
        [200],
      );
      const commandsDuringB = provider.native.commands.slice(commandsBefore);
      const windowB = requireActiveWindow(openedB.body.browser);
      const readA = await browserFixtures.view(chatA);

      expect(windowB.instanceId).toBe(windowA.instanceId);
      expect(windowB.primaryWindowId).not.toBe(windowA.primaryWindowId);
      expect(
        commandsDuringB.some((command) => {
          return command.method === "Browser.getWindowBounds";
        }),
      ).toBeFalsy();
      expect(requireActiveWindow(readA)).toStrictEqual(windowA);
      expect(provider.sessionRequests).toHaveLength(1);
    },
  );

  it(
    "browser-reuse-006 recovers a confirmed stopped provider without reusing its old instance",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);

      for (const sessionId of provider.sessionIds) {
        provider.sessionIds.delete(sessionId);
        provider.stoppedSessionIds.add(sessionId);
      }
      provider.native.targets.clear();

      const recovered = await browserFixtures.open(chatA);
      const recoveredWindow = requireActiveWindow(recovered);
      const readA = await browserFixtures.view(chatA);

      expect(recoveredWindow.instanceId).not.toBe(windowA.instanceId);
      expect(provider.sessionRequests).toHaveLength(2);
      expect(requireActiveWindow(readA)).toStrictEqual(recoveredWindow);
    },
  );

  it(
    "browser-reuse-007 returns a provider failure without retrying or reclaiming the live binding",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);
      const originalExpiry = openedA.idleExpiresAt;

      let failRead = true;
      let providerReads = 0;
      server.use(
        http.get(`${PROVIDER_URL}/browsers/:id`, () => {
          if (failRead) {
            providerReads += 1;
            return HttpResponse.json(
              { detail: "Provider session lookup unavailable" },
              { status: 503 },
            );
          }
          return undefined;
        }),
        ...provider.handlers,
      );

      mockNow(START + MINUTE);
      const failed = await accept(
        browserFixtures.runner.use(runnerBrowserRequest(chatA)),
        [502],
      );
      expect(failed.body.error).toStrictEqual({
        code: "BROWSER_USE_ERROR",
        message:
          "The browser session lookup failed. Retry opening the browser.",
      });
      expect(providerReads).toBe(1);
      expect(provider.sessionRequests).toHaveLength(1);
      expect(provider.stoppedSessionIds.size).toBe(0);

      failRead = false;
      const readA = await browserFixtures.view(chatA);
      expect(requireActiveWindow(readA)).toStrictEqual(windowA);
      expect(readA.idleExpiresAt).toBe(originalExpiry);
    },
  );

  it(
    "browser-reuse-008 returns a native failure without retrying or reclaiming the live binding",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);
      const originalExpiry = openedA.idleExpiresAt;

      let watching = false;
      let providerReads = 0;
      server.use(
        http.get(`${PROVIDER_URL}/browsers/:id`, () => {
          if (watching) {
            providerReads += 1;
          }
          return undefined;
        }),
        ...provider.handlers,
      );

      mockNow(START + MINUTE);
      provider.native.windowBoundsError = {
        code: -32_000,
        message: "Native bounds error",
      };
      watching = true;
      const failed = await accept(
        browserFixtures.runner.use(runnerBrowserRequest(chatA)),
        [502],
      );
      watching = false;

      expect(failed.status).toBe(502);
      expect(providerReads).toBe(1);
      expect(provider.sessionRequests).toHaveLength(1);
      expect(provider.stoppedSessionIds.size).toBe(0);

      provider.native.windowBoundsError = undefined;
      const readA = await browserFixtures.view(chatA);
      expect(requireActiveWindow(readA)).toStrictEqual(windowA);
      expect(readA.idleExpiresAt).toBe(originalExpiry);
    },
  );

  it.each([
    [
      "lease",
      1006,
      "The browser window check was interrupted. The lease was not extended. Retry the renewal.",
    ],
    [
      "reuse",
      1006,
      "The browser window check was interrupted. Retry opening the browser.",
    ],
    [
      "reuse",
      1011,
      "The browser window check failed. Retry opening the browser.",
    ],
  ] as const)(
    "browser-reuse-010 %s preserves the binding without replaying a window check after close %i",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (operation, code, message) => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);

      mockNow(START + MINUTE);
      let activeSocket: Pick<WebSocket, "close"> | undefined;
      provider.native.onSocketConnection = (socket) => {
        activeSocket = socket;
      };
      provider.native.windowReply = "withhold";
      provider.native.onWithheldReply = () => {
        activeSocket?.close(code, "private-close-reason-secret");
      };

      const commandsBefore = provider.native.commands.length;
      const failed = await failedWindowCheck(operation, chatA, 502);
      const commandsDuringUse = provider.native.commands.slice(commandsBefore);

      expect(failed.body.error).toStrictEqual({
        code: "BROWSER_USE_SHARED_OPERATION_FAILED",
        message,
      });
      expect(commandsDuringUse).toHaveLength(1);
      expect(commandsDuringUse[0]).toMatchObject({
        method: "Browser.getWindowBounds",
      });
      expect(provider.sessionRequests).toHaveLength(1);
      expect(provider.stoppedSessionIds.size).toBe(0);

      provider.native.windowReply = "reply";
      provider.native.onWithheldReply = undefined;
      provider.native.onSocketConnection = undefined;

      const readA = await browserFixtures.view(chatA);
      const reusedA = await browserFixtures.open(chatA);
      expect(requireActiveWindow(readA)).toStrictEqual(windowA);
      expect(readA.idleExpiresAt).toBe(openedA.idleExpiresAt);
      expect(requireActiveWindow(reusedA)).toStrictEqual(windowA);
    },
  );

  it(
    'browser-expiry-006 preserves a healthy logical window on CDP failure: {"code":-32000,"message":"Native health unavailable"}',
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);
      const originalExpiry = openedA.idleExpiresAt;
      expect(windowA.primaryWindowId).toBe(0);

      mockNow(START + 9 * MINUTE);
      provider.native.windowBoundsError = {
        code: -32_000,
        message: "Native health unavailable",
      };

      const failedUse = await accept(
        browserFixtures.runner.use(runnerBrowserRequest(chatA)),
        [502],
      );
      expect(failedUse.status).toBe(502);

      const readA = await browserFixtures.view(chatA);
      expect(requireActiveWindow(readA)).toStrictEqual(windowA);
      expect(readA.idleExpiresAt).toBe(originalExpiry);
      expect(provider.stoppedSessionIds.size).toBe(0);

      provider.native.windowBoundsError = undefined;
      const renewedA = await browserFixtures.renew(chatA);
      expect(requireActiveWindow(renewedA)).toStrictEqual(windowA);
      expect(provider.sessionRequests).toHaveLength(1);
    },
  );

  it("browser-lease-001 distinguishes failed checks and preserves the original window and expiry until retry", async () => {
    mockNow(START);
    onTestFinished(() => {
      clearMockNow();
    });

    const { start, provider } = await browserFixtures.fixture();
    const chat = await start();
    const opened = await browserFixtures.open(chat);
    const window = requireActiveWindow(opened);
    const api = browserClient();
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
    };
    mockNow(START + 9 * MINUTE);
    server.use(
      http.get(
        `${PROVIDER_URL}/browsers/:id`,
        () => {
          return HttpResponse.json({ status: "private-provider-input" });
        },
        { once: true },
      ),
      http.get(
        `${PROVIDER_URL}/browsers/:id`,
        () => {
          return HttpResponse.json(
            { detail: "private-provider-error" },
            { status: 502 },
          );
        },
        { once: true },
      ),
    );
    const lookup = await accept(api.lease({ headers, body: {} }), [502]);
    expect(lookup.body.error).toStrictEqual({
      code: "BROWSER_USE_SHARED_OPERATION_FAILED",
      message:
        "The browser session lookup failed. The lease was not extended. Retry the renewal.",
    });
    const upstream = await accept(api.lease({ headers, body: {} }), [502]);
    expect(upstream.body.error).toStrictEqual({
      code: "BROWSER_USE_ERROR",
      message: lookup.body.error.message,
    });

    provider.native.windowBoundsError = {
      code: -32_000,
      message: "private-window-detail",
    };
    const check = await accept(
      api.leaseByThread({
        headers: sessionHeaders,
        params: { threadId: chat.threadId },
        body: {},
      }),
      [502],
    );
    expect(check.body.error).toStrictEqual({
      code: "BROWSER_USE_SHARED_OPERATION_FAILED",
      message:
        "The browser window check failed. The lease was not extended. Retry the renewal.",
    });

    provider.native.windowBoundsError = undefined;
    await expect(browserFixtures.view(chat)).resolves.toMatchObject({
      window,
      idleExpiresAt: opened.idleExpiresAt,
    });
    await expect(browserFixtures.renew(chat)).resolves.toMatchObject({
      window,
      idleExpiresAt: new Date(START + 19 * MINUTE).toISOString(),
    });
    expect(provider.sessionRequests).toHaveLength(1);
  });

  it.each([
    [
      "lease",
      "The browser window check timed out. The lease was not extended. Retry the renewal.",
    ],
    ["reuse", "The browser window check timed out. Retry opening the browser."],
  ] as const)(
    "browser-expiry-008 %s leaves the window and expiry unchanged on native check timeout",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (operation, message) => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chatA = await start();
      const openedA = await browserFixtures.open(chatA);
      const windowA = requireActiveWindow(openedA);

      mockNow(START + MINUTE);
      const commandsBefore = provider.native.commands.length;
      const deadline = requestDeadline(15_000);
      provider.native.windowReply = "withhold";
      provider.native.onWithheldReply = deadline.expire;

      const timedOut = await deadline.run(() => {
        return failedWindowCheck(operation, chatA, 503);
      });
      expect(timedOut.body.error).toStrictEqual({
        code: "BROWSER_USE_TIMEOUT",
        message,
      });
      expect(provider.native.commands.slice(commandsBefore)).toHaveLength(1);

      provider.native.windowReply = "reply";
      provider.native.onWithheldReply = undefined;

      await expect(browserFixtures.view(chatA)).resolves.toMatchObject({
        window: windowA,
        idleExpiresAt: openedA.idleExpiresAt,
      });
      const renewedA = await browserFixtures.renew(chatA);
      expect(requireActiveWindow(renewedA)).toStrictEqual(windowA);
      expect(renewedA.idleExpiresAt).toBe(
        new Date(START + 11 * MINUTE).toISOString(),
      );
      expect(provider.sessionRequests).toHaveLength(1);
      expect(provider.stoppedSessionIds.size).toBe(0);
    },
  );

  it(
    "browser-viewer-acquisition-002 open acquires presentation and viewer with one provider observation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const publications = captureAblyPublications(context);
      const { owned, start, provider } = await browserFixtures.fixture();
      let watching = false;
      let providerSessionReads = 0;
      let discoveryCalls = 0;
      server.use(
        http.get(`${PROVIDER_URL}/browsers/:id`, () => {
          if (watching) {
            providerSessionReads += 1;
          }
          return undefined;
        }),
        http.get(versionUrlFor(provider.native.url), () => {
          if (watching) {
            discoveryCalls += 1;
          }
          return undefined;
        }),
        ...provider.handlers,
      );

      const chat = await start();
      const opened = await browserFixtures.open(chat);
      const windowA = requireActiveWindow(opened);
      publications.splice(0);

      const operationId = randomUUID();
      watching = true;
      const response = await accept(
        browserClient().open({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
          body: { operationId },
        }),
        [200],
      );
      watching = false;

      const laterRead = await browserFixtures.view(chat);

      expect(response.headers.get("cache-control")).toBe("no-store");
      expect(requireActiveWindow(response.body.browser)).toStrictEqual(windowA);
      expect(response.body.viewer).toMatchObject({
        browser: response.body.browser,
        cdpUrl: provider.native.url,
      });
      expect(providerSessionReads).toBe(1);
      expect(discoveryCalls).toBe(1);
      expect(provider.sessionRequests).toHaveLength(1);
      expect(
        drainBrowserSessionChangedPublications(publications),
      ).toStrictEqual([
        {
          channel: `user-org:${owned.actor.userId}:${owned.actor.orgId}:member`,
          name: "browserSessionChanged",
          data: { threadId: chat.threadId, operationId },
        },
      ]);
      expect(requireActiveWindow(laterRead)).toStrictEqual(windowA);
    },
  );

  it(
    "browser-reuse-011 pure runner reuse extends the active window without emitting browserSessionChanged",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const publications = captureAblyPublications(context);
      const { owned, start } = await browserFixtures.fixture();
      const chat = await start();
      const request = runnerBrowserRequest(chat);
      const created = await accept(browserFixtures.runner.use(request), [200]);
      const windowA = requireActiveWindow(created.body.browser);
      expect(
        drainBrowserSessionChangedPublications(publications),
      ).toStrictEqual([
        {
          channel: `user-org:${owned.actor.userId}:${owned.actor.orgId}:member`,
          name: "browserSessionChanged",
          data: { threadId: chat.threadId },
        },
      ]);

      mockNow(START + MINUTE);
      const reused = await accept(browserFixtures.runner.use(request), [200]);
      expect(requireActiveWindow(reused.body.browser)).toStrictEqual(windowA);
      expect(reused.body.browser.idleExpiresAt).toBe(
        new Date(START + 11 * MINUTE).toISOString(),
      );
      expect(
        drainBrowserSessionChangedPublications(publications),
      ).toStrictEqual([]);

      const renamed = await accept(
        browserFixtures.runner.create({
          ...request,
          body: { ...request.body, name: "Renamed browser" },
        }),
        [201],
      );
      expect(renamed.body.browser.name).toBe("Renamed browser");
      expect(
        drainBrowserSessionChangedPublications(publications),
      ).toStrictEqual([
        {
          channel: `user-org:${owned.actor.userId}:${owned.actor.orgId}:member`,
          name: "browserSessionChanged",
          data: { threadId: chat.threadId },
        },
      ]);
    },
  );

  it(
    "browser-viewer-acquisition-003 read acquisition does not create a missing Browser and preserves stopped presentation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chat = await start();

      const missingRead = await accept(
        browserClient().get({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
        }),
        [404],
      );
      expect(missingRead.status).toBe(404);
      expect(provider.sessionRequests).toStrictEqual([]);

      await browserFixtures.open(chat);
      for (const sessionId of provider.sessionIds) {
        provider.sessionIds.delete(sessionId);
        provider.stoppedSessionIds.add(sessionId);
      }

      const stoppedRead = await accept(
        browserClient().get({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
        }),
        [200],
      );
      expect(stoppedRead.body.browser.status).toBe("suspended");
      expect(stoppedRead.body.browser.liveUrl).toBeNull();
      expect(stoppedRead.body.browser.idleExpiresAt).toBeNull();
      expect(stoppedRead.body.viewer).toBeNull();
      expect(provider.sessionRequests).toHaveLength(1);
    },
  );

  it(
    "browser-viewer-acquisition-005 native open correlates its expired-window retirement and final publication",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const publications = captureAblyPublications(context);
      const { owned, start } = await browserFixtures.fixture();
      const chat = await start();
      const opened = await browserFixtures.open(chat);
      const windowA = requireActiveWindow(opened);
      publications.splice(0);

      mockNow(START + 11 * MINUTE);
      const operationId = randomUUID();
      const reopened = await accept(
        browserClient().open({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
          body: { operationId },
        }),
        [200],
      );

      const viewerWindow = reopened.body.viewer?.browser.window;
      if (!viewerWindow) {
        throw new Error("Expected viewer window in native open response");
      }
      expect(viewerWindow.instanceId).not.toBe(windowA.instanceId);
      expect(
        drainBrowserSessionChangedPublications(publications),
      ).toStrictEqual([
        {
          channel: `user-org:${owned.actor.userId}:${owned.actor.orgId}:member`,
          name: "browserSessionChanged",
          data: { threadId: chat.threadId, operationId },
        },
        {
          channel: `user-org:${owned.actor.userId}:${owned.actor.orgId}:member`,
          name: "browserSessionChanged",
          data: { threadId: chat.threadId, operationId },
        },
      ]);
    },
  );

  it(
    "browser-viewer-acquisition-006 keeps viewer credentials exclusive to signed-in callers",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chat = await start();
      const api = browserClient();
      const params = { threadId: chat.threadId };
      const runHeaders = {
        authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
      };
      const request = runnerBrowserRequest(chat);
      const created = await accept(
        browserFixtures.runner.create({
          ...request,
          body: { ...request.body, name: "Browser" },
        }),
        [201],
      );
      const windowA = created.body.browser.window;
      const used = await accept(browserFixtures.runner.use(request), [200]);
      for (const connection of [created.body, used.body]) {
        expect(connection.cdpUrl).toBe(provider.cdpUrl);
        expect(connection.extension).toMatchObject(TEST_BROWSER_EXTENSION);
        expect(connection.browser).toMatchObject({
          window: windowA,
          liveUrl: null,
        });
      }

      const runViewerGet = await accept(
        api.get({
          headers: runHeaders,
          params,
          query: { viewer: "native" },
        }),
        [403],
      );
      expect(runViewerGet.body.error.code).toBe(
        "BROWSER_VIEWER_SESSION_REQUIRED",
      );

      const runViewerOpen = await accept(
        api.open({
          headers: runHeaders,
          params,
          query: { viewer: "native" },
          body: {},
        }),
        [403],
      );
      expect(runViewerOpen.body.error.code).toBe(
        "BROWSER_VIEWER_SESSION_REQUIRED",
      );

      const runGet = await accept(
        api.get({ headers: runHeaders, params }),
        [200],
      );
      const runCurrent = await accept(
        api.current({ headers: runHeaders }),
        [200],
      );
      const runLease = await accept(
        api.lease({ headers: runHeaders, body: {} }),
        [200],
      );
      const runThreadLease = await accept(
        api.leaseByThread({ headers: runHeaders, params, body: {} }),
        [200],
      );
      const runOpen = await accept(
        api.open({ headers: runHeaders, params, body: {} }),
        [200],
      );
      const runResize = await accept(
        api.resizeByThread({
          headers: runHeaders,
          params,
          body: { aspectRatio: 1.5 },
        }),
        [200],
      );
      for (const { body } of [
        runGet,
        runCurrent,
        runLease,
        runThreadLease,
        runOpen,
        runResize,
      ]) {
        expect(body.browser).toMatchObject({ window: windowA, liveUrl: null });
        expect(body).not.toHaveProperty("cdpUrl");
        expect(body).not.toHaveProperty("extension");
        expect(body).not.toHaveProperty("viewer");
      }

      const viewer = {
        headers: sessionHeaders,
        params,
        query: { viewer: "native" },
      } as const;
      const ownerGet = await accept(api.get(viewer), [200]);
      const ownerOpen = await accept(api.open({ ...viewer, body: {} }), [200]);
      const ownerLease = await accept(
        api.leaseByThread({ headers: sessionHeaders, params, body: {} }),
        [200],
      );
      const ownerResize = await accept(
        api.resizeByThread({
          headers: sessionHeaders,
          params,
          body: { aspectRatio: 1.5 },
        }),
        [200],
      );
      for (const { body } of [ownerGet, ownerOpen, ownerLease, ownerResize]) {
        expect(body.browser.liveUrl).toBe(
          "https://live.browser-use.com/owned-fixture",
        );
      }
      for (const { body } of [ownerGet, ownerOpen]) {
        expect(body.viewer).toMatchObject({
          browser: { window: windowA },
          cdpUrl: provider.native.url,
          extension: TEST_BROWSER_EXTENSION,
        });
      }
    },
  );

  it(
    "browser-viewer-connection-002 reuses provider WSS without requiring HTTPS discovery",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chat = await start();
      await browserFixtures.open(chat);

      server.use(
        http.get(`${PROVIDER_URL}/browsers/:id`, ({ params }) => {
          return HttpResponse.json({
            id: String(params.id),
            status: "active",
            startedAt: new Date(START).toISOString(),
            timeoutAt: new Date(START + 240 * MINUTE).toISOString(),
            finishedAt: null,
            liveUrl: null,
            cdpUrl: provider.native.url,
            extensions: [TEST_BROWSER_EXTENSION],
          });
        }),
        http.get(versionUrlFor(provider.native.url), () => {
          return HttpResponse.json({
            webSocketDebuggerUrl: "https://invalid.example",
          });
        }),
        ...provider.handlers,
      );

      const viewerResponse = await accept(
        browserClient().get({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
        }),
        [200],
      );
      const ordinaryResponse = await accept(
        browserClient().get({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
        }),
        [200],
      );

      expect(viewerResponse.body.browser.status).toBe("active");
      expect(viewerResponse.body.browser.liveUrl).toBeNull();
      expect(viewerResponse.body.viewer).toStrictEqual({
        browser: viewerResponse.body.browser,
        cdpUrl: provider.native.url,
        extension: TEST_BROWSER_EXTENSION,
      });
      expect(ordinaryResponse.body.browser).toStrictEqual(
        viewerResponse.body.browser,
      );
    },
  );

  it(
    "browser-viewer-connection-005 rejects an untrusted discovery endpoint without returning provider payloads",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const { start, provider } = await browserFixtures.fixture();
      const chat = await start();
      await browserFixtures.open(chat);

      server.use(
        http.get(versionUrlFor(provider.native.url), () => {
          return HttpResponse.json({
            webSocketDebuggerUrl: "wss://untrusted.example/private-token",
          });
        }),
        ...provider.handlers,
      );

      const response = await accept(
        browserClient().get({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
        }),
        [502],
      );

      expect(response.body.error.code).toBe("BROWSER_USE_DISCOVERY_ERROR");
      expect(response.body.error.message).toBe(
        "Managed browser provider could not connect the viewer",
      );
      expect(JSON.stringify(response.body)).not.toContain("private-token");
    },
  );
});
