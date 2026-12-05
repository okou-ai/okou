import {
  browserContract,
  type BrowserSession,
} from "@okouai/api-contracts/contracts/browser";
import { expect, onTestFinished, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { browserRoutes } from "../browser";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createBrowserFixtures, MINUTE } from "./helpers/browser-fixture";
import { installBrowserWindowContentCommands } from "./helpers/browser-native-window";
import {
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const fixtures = createBrowserFixtures(context);
const chat = createChatFilesBddApi(context);
const client = setupApp({ context, routes: browserRoutes })(browserContract);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function runBearer(execution: RunnerExecutionInput) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  return { authorization: `Bearer ${okouTokenFromExecution(execution)}` };
}

function windowOf(browser: BrowserSession) {
  if (browser.status !== "active") {
    throw new Error("Expected an active Browser window");
  }
  return browser.window;
}

async function open(
  actor: ApiTestUser,
  threadId: string,
  display?: { width: number; height: number; dpr: number },
) {
  const response = await accept(
    client.open({
      headers: session(actor),
      params: { threadId },
      body: display ? { initialDisplay: display } : {},
    }),
    [200],
  );
  return response.body.browser;
}

function displayProvider(scale = 1, zoom = 1) {
  const provider = fixtures.profileProvider();
  installBrowserWindowContentCommands(provider.native);
  const fallback = provider.native.command;
  provider.native.command = (command) => {
    if (command.method === "Page.getLayoutMetrics") {
      return {
        visualViewport: { clientWidth: 1000 * scale * zoom },
        cssVisualViewport: { clientWidth: 1000, zoom },
      };
    }
    if (!fallback) {
      throw new Error("Expected native Browser viewport commands");
    }
    return fallback(command);
  };
  return provider;
}

async function finish(execution: RunnerExecutionInput, failure = false) {
  const runId = execution.runId;
  await createWebhookCallbackApi(context).requestAgentComplete(
    failure
      ? {
          runId,
          exitCode: 1,
          error: "Temporary provider interruption",
          failureReason: "provider_server_error",
        }
      : {
          runId,
          exitCode: 0,
          completion: {
            cliAgentType: "claude-code",
            cliAgentSessionId: `browser-${runId}`,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();
}

test(
  "browser-display-001 opens a high-density viewer at its calibrated native size",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const provider = displayProvider(2, 1.25);
    const { owned, start } = await fixtures.fixture(provider);
    const run = await start();
    const opened = await open(owned.actor, run.threadId, {
      width: 390,
      height: 600,
      dpr: 3,
    });
    expect(provider.sessionRequests).toStrictEqual([
      expect.objectContaining({
        browserScreenWidth: 1170,
        browserScreenHeight: 1800,
      }),
    ]);
    expect(
      provider.native.contentsSizes.get(windowOf(opened).primaryWindowId),
    ).toStrictEqual({ width: 585, height: 900 });
  },
);

test(
  "browser-display-002 sizes only a new native window when two chats share the Browser",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const provider = displayProvider();
    const { owned, start } = await fixtures.fixture(provider);
    const first = await start();
    const firstWindow = windowOf(await fixtures.open(first));
    await finish(first.execution);
    const second = await start();
    const secondWindow = windowOf(
      await open(owned.actor, second.threadId, {
        width: 390,
        height: 600,
        dpr: 3,
      }),
    );
    expect(secondWindow.instanceId).toBe(firstWindow.instanceId);
    expect(secondWindow.primaryWindowId).not.toBe(firstWindow.primaryWindowId);
    expect(provider.sessionRequests).toHaveLength(1);
    expect(
      provider.native.contentsSizes.get(secondWindow.primaryWindowId),
    ).toStrictEqual({
      width: 1170,
      height: 1800,
    });
    const changes = new Map(provider.native.contentsSizes);
    const resizes = provider.native.commands.filter(({ method }) => {
      return method === "Browser.setContentsSize";
    }).length;
    const reopened = windowOf(
      await open(owned.actor, first.threadId, {
        width: 1000,
        height: 700,
        dpr: 1,
      }),
    );
    expect(reopened).toStrictEqual(firstWindow);
    expect(provider.native.contentsSizes).toStrictEqual(changes);
    expect(
      provider.native.commands.filter(({ method }) => {
        return method === "Browser.setContentsSize";
      }),
    ).toHaveLength(resizes);
  },
);

test(
  "browser-display-003 opens an oversized landscape viewer within the raster budget",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const provider = displayProvider();
    const { owned, start } = await fixtures.fixture(provider);
    const run = await start();
    const opened = await open(owned.actor, run.threadId, {
      width: 5000,
      height: 3000,
      dpr: 3,
    });
    expect(provider.sessionRequests).toStrictEqual([
      expect.objectContaining({
        browserScreenWidth: 3717,
        browserScreenHeight: 2229,
      }),
    ]);
    expect(
      provider.native.contentsSizes.get(windowOf(opened).primaryWindowId),
    ).toStrictEqual({ width: 3717, height: 2229 });
  },
);

test(
  "browser-display-007 uses the provider and native window defaults when the viewer supplies no geometry",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const provider = displayProvider();
    const { owned, start } = await fixtures.fixture(provider);
    const run = await start();
    const browser = await open(owned.actor, run.threadId);
    expect(provider.sessionRequests).toStrictEqual([
      expect.objectContaining({
        browserScreenWidth: 1440,
        browserScreenHeight: 900,
      }),
    ]);
    expect(
      provider.native.contentsSizes.get(windowOf(browser).primaryWindowId),
    ).toStrictEqual({
      width: 1440,
      height: 900,
    });
  },
);

test(
  "browser-context-008 keeps a Run credential scoped to its original thread and lifetime",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const provider = displayProvider();
    const { owned, start } = await fixtures.fixture(provider);
    const run = await start();
    const runWindow = windowOf(await fixtures.open(run));
    const manual = await chat.createThread(owned.actor, {
      title: "Manual notes",
    });
    const manualWindow = windowOf(await open(owned.actor, manual.id));
    expect(manualWindow.primaryWindowId).not.toBe(runWindow.primaryWindowId);
    const headers = runBearer(run.execution);
    const params = { threadId: manual.id };
    await accept(client.get({ headers, params }), [404]);
    await accept(client.open({ headers, params, body: {} }), [404]);
    await accept(client.leaseByThread({ headers, params, body: {} }), [404]);
    await accept(
      client.resizeByThread({ headers, params, body: { aspectRatio: 1.6 } }),
      [404],
    );
    await accept(client.close({ headers, params, body: {} }), [404]);
    await finish(run.execution, true);
    const ended = await accept(
      client.use({ headers: runBearer(run.execution), body: {} }),
      [409],
    );
    expect(ended.body.error.code).toBe("BROWSER_RUN_ENDED");
    expect(windowOf(await open(owned.actor, run.threadId))).toStrictEqual(
      runWindow,
    );
    expect(windowOf(await open(owned.actor, manual.id))).toStrictEqual(
      manualWindow,
    );
  },
);

test("browser-viewer-001 renews only the mounted HTTPS viewer without input evidence", async () => {
  const start = Date.parse("2026-12-01T08:00:00Z");
  mockNow(start);
  onTestFinished(clearMockNow);
  mockEnv("OKOU_BROWSER_USE_API_KEY", "browser-viewer-fixture-key");
  const provider = fixtures.profileProvider(undefined, "https:");
  server.use(...provider.handlers);
  const org = createAuthOrgBddApi(context);
  const owner = org.user();
  await org.provisionWorkspace(owner);
  context.mocks.ably.publish.mockResolvedValue(undefined);

  const [active, sibling] = await Promise.all([
    chat.createThread(owner, {}),
    chat.createThread(owner, {}),
  ]);
  const opened = await accept(
    client.open({
      headers: session(owner),
      params: { threadId: active.id },
      query: { viewer: "native" },
      body: {},
    }),
    [200],
  );
  expect(opened.body.viewer?.cdpUrl).toBe(provider.native.url);
  const siblingBrowser = await open(owner, sibling.id);
  const activeWindow = windowOf(opened.body.browser);
  const siblingWindow = windowOf(siblingBrowser);
  expect(siblingWindow.primaryWindowId).not.toBe(activeWindow.primaryWindowId);

  mockNow(start + 2 * MINUTE);
  const renewed = await accept(
    client.leaseByThread({
      headers: session(owner),
      params: { threadId: active.id },
      body: {},
    }),
    [200],
  );
  expect(renewed.body.browser).toMatchObject({
    threadId: active.id,
    window: activeWindow,
    idleExpiresAt: new Date(start + 12 * MINUTE).toISOString(),
  });
  const otherView = await fixtures.view({ threadId: sibling.id });
  expect(otherView).toMatchObject({
    threadId: sibling.id,
    window: siblingWindow,
    idleExpiresAt: siblingBrowser.idleExpiresAt,
  });
});
