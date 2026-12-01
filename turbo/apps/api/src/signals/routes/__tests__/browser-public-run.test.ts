import { browserUserActionsContract } from "@okouai/api-contracts/contracts/browser-user-actions";
import { randomUUID } from "node:crypto";

import {
  browserContract,
  type BrowserSession,
} from "@okouai/api-contracts/contracts/browser";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";

import { TEST_BROWSER_EXTENSION } from "../../../__tests__/browser-extension";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { browserRoutes } from "../browser";
import { browserUserActionRoutes } from "../browser-user-actions";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { controlBrowserDeadline } from "./helpers/browser-deadline";
import {
  createBrowserFixtures,
  MINUTE,
  PROVIDER_URL,
  START,
} from "./helpers/browser-fixture";
import { installBrowserWindowContentCommands } from "./helpers/browser-native-window";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const fixtures = createBrowserFixtures(context);
const client = setupApp({ context, routes: browserRoutes })(browserContract);

const SESSION = Object.freeze({ authorization: "Bearer clerk-session" });

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return SESSION;
}

function activeBrowser(browser: BrowserSession) {
  if (browser.status !== "active") {
    throw new Error(`Expected active Browser, got ${browser.status}`);
  }
  return browser;
}

const PASSWORD_NODE = 101;

function passwordCreateBody(pageTargetId: string) {
  return {
    kind: "input" as const,
    title: "Sign in to the test portal",
    reason: "Continue on the login page",
    callbackPrompt: "Continue after sign-in",
    pageTargetId,
    fields: [
      {
        key: "password",
        label: "Password",
        fieldKind: "password" as const,
        required: true,
        backendNodeId: PASSWORD_NODE,
      },
    ],
  };
}

function userActionsClient() {
  return setupApp({ context, routes: browserUserActionRoutes })(
    browserUserActionsContract,
  );
}

async function setupPasswordInputScene(login: string, siblingUrl: string) {
  const { owned, start, provider } = await fixtures.fixture();
  const [chatA, sibling] = await Promise.all([start(), start()]);
  const first = activeBrowser(await fixtures.open(chatA));
  provider.native.windowIds.push(17);
  const second = activeBrowser(await fixtures.open(sibling));
  expect(first.window).toMatchObject({ primaryWindowId: 0 });
  expect(second.window).toMatchObject({
    instanceId: first.window.instanceId,
    primaryWindowId: 17,
  });
  const tabs = [...provider.native.targets.values()];
  const targetA = tabs.find((tab) => {
    return tab.windowId === first.window.primaryWindowId;
  });
  const otherTab = tabs.find((tab) => {
    return tab.windowId === second.window.primaryWindowId;
  });
  if (!targetA || !otherTab) {
    throw new Error("Expected separate tabs in both native windows");
  }
  targetA.url = login;
  otherTab.url = siblingUrl;

  const pageSession = `page-${targetA.targetId}`;
  provider.native.command = ({ method, params, sessionId }) => {
    if (
      method === "Target.attachToTarget" &&
      params.targetId === targetA.targetId
    ) {
      return { sessionId: pageSession };
    }
    if (sessionId === pageSession) {
      if (method === "Page.getFrameTree") {
        return {
          frameTree: {
            frame: {
              id: "login-frame",
              loaderId: "login-document",
              url: targetA.url,
            },
          },
        };
      }
      if (method === "Page.createIsolatedWorld") {
        return { executionContextId: 1 };
      }
      if (
        method === "DOM.resolveNode" &&
        params.backendNodeId === PASSWORD_NODE
      ) {
        return { object: { objectId: "login-password" } };
      }
      if (
        method === "Runtime.callFunctionOn" &&
        params.objectId === "login-password" &&
        String(params.functionDeclaration).includes("supportedInputTypes")
      ) {
        return {
          result: {
            value: [
              {
                tagName: "INPUT",
                inputType: "password",
                connected: true,
                mainDocument: true,
                writable: true,
                siteRequired: false,
                multiple: false,
              },
            ],
          },
        };
      }
    }
    throw new Error(
      `Unexpected native command during password capture: ${method}`,
    );
  };
  return { owned, provider, chatA, targetA };
}

describe("Shared Browser public consumers (R79)", () => {
  it(
    "browser-extensions-001 installs configured extensions before CDP and keeps the running instance",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const configuredExtensionId = randomUUID();
      const updatedExtensionId = randomUUID();
      mockEnv("OKOU_BROWSER_USE_EXTENSION_ID", `  ${configuredExtensionId}  `);

      const provider = fixtures.profileProvider();
      const { start } = await fixtures.fixture(provider);
      const chat = await start();

      const createStarted = createDeferredPromise<void>(context.signal);
      const releaseInstall = createDeferredPromise<void>(context.signal);
      let cdpDiscoveryCount = 0;
      const versionUrl = new URL(provider.native.url);
      versionUrl.protocol = "https:";
      versionUrl.pathname += "/json/version";

      server.use(
        http.get(versionUrl.href, () => {
          cdpDiscoveryCount += 1;
          return HttpResponse.json({
            webSocketDebuggerUrl: provider.native.url,
          });
        }),
        http.post(`${PROVIDER_URL}/browsers`, async ({ request }) => {
          const input: unknown = await request.json();
          provider.sessionRequests.push(input);
          createStarted.resolve();
          await releaseInstall.promise;

          const id = randomUUID();
          provider.sessionIds.add(id);
          provider.sessionExtensionIds.set(id, configuredExtensionId);
          const initialPage = {
            targetId: randomUUID(),
            windowId: 0,
            url: "about:blank",
          };
          provider.native.targets.set(initialPage.targetId, initialPage);
          provider.native.created.push(initialPage);

          return HttpResponse.json(
            {
              id,
              status: "active",
              startedAt: new Date(START).toISOString(),
              timeoutAt: new Date(START + 240 * MINUTE).toISOString(),
              finishedAt: null,
              liveUrl: "https://live.browser-use.com/owned-fixture",
              cdpUrl: provider.cdpUrl,
              extensions: [
                { ...TEST_BROWSER_EXTENSION, id: configuredExtensionId },
              ],
            },
            { status: 201 },
          );
        }),
      );

      const firstUsePromise = accept(
        client.use({
          headers: {
            authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
          },
          body: {},
        }),
        [200],
      );

      await createStarted.promise;
      expect(cdpDiscoveryCount).toBe(0);
      expect(provider.native.connections).toBe(0);

      releaseInstall.resolve();
      const firstUse = await firstUsePromise;
      expect(firstUse.body.browser.status).toBe("active");
      expect(cdpDiscoveryCount).toBeGreaterThanOrEqual(1);
      expect(provider.sessionRequests).toStrictEqual([
        expect.objectContaining({
          extensionIds: [configuredExtensionId],
        }),
      ]);

      mockEnv("OKOU_BROWSER_USE_EXTENSION_ID", updatedExtensionId);
      const secondUse = await accept(
        client.use({
          headers: {
            authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
          },
          body: {},
        }),
        [200],
      );
      expect(secondUse.body.browser.status).toBe("active");
      expect(provider.sessionRequests).toHaveLength(1);
    },
  );

  it(
    "browser-viewer-acquisition-001 gets presentation and viewer with one provider observation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const provider = fixtures.profileProvider();
      const { owned, start } = await fixtures.fixture(provider);
      const chat = await start();
      const opened = activeBrowser(await fixtures.open(chat));

      let sessionReads = 0;
      let cdpDiscoveryCount = 0;
      const versionUrl = new URL(provider.native.url);
      versionUrl.protocol = "https:";
      versionUrl.pathname += "/json/version";

      server.use(
        http.get(`${PROVIDER_URL}/browsers/:id`, ({ params }) => {
          sessionReads += 1;
          const id = String(params.id);
          return HttpResponse.json({
            id,
            status: "active",
            startedAt: new Date(START).toISOString(),
            timeoutAt: new Date(START + 240 * MINUTE).toISOString(),
            finishedAt: null,
            liveUrl: "https://live.browser-use.com/owned-fixture",
            cdpUrl: provider.cdpUrl,
            extensions: [
              {
                ...TEST_BROWSER_EXTENSION,
                id: provider.sessionExtensionIds.get(id),
              },
            ],
          });
        }),
        http.get(versionUrl.href, () => {
          cdpDiscoveryCount += 1;
          return HttpResponse.json({
            webSocketDebuggerUrl: provider.native.url,
          });
        }),
      );

      const acquired = await accept(
        client.get({
          headers: signIn(owned.actor),
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
        }),
        [200],
      );
      expect(acquired.headers.get("cache-control")).toBe("no-store");
      expect(activeBrowser(acquired.body.browser).window).toStrictEqual(
        opened.window,
      );
      expect(acquired.body.viewer).toMatchObject({
        cdpUrl: provider.native.url,
        browser: {
          status: "active",
          window: opened.window,
        },
      });
      expect(sessionReads).toBe(1);
      expect(cdpDiscoveryCount).toBe(1);
      expect(provider.sessionRequests).toHaveLength(1);

      const later = await accept(
        client.get({
          headers: signIn(owned.actor),
          params: { threadId: chat.threadId },
        }),
        [200],
      );
      expect(activeBrowser(later.body.browser).window).toStrictEqual(
        opened.window,
      );
    },
  );

  it(
    "browser-viewer-connection-001 retrieves a viewer connection for its signed-in owner",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const initialExtensionId = randomUUID();
      const laterExtensionId = randomUUID();
      mockEnv("OKOU_BROWSER_USE_EXTENSION_ID", initialExtensionId);

      const provider = fixtures.profileProvider();
      const { owned, start } = await fixtures.fixture(provider);
      const chat = await start();
      const opened = activeBrowser(await fixtures.open(chat));

      mockEnv("OKOU_BROWSER_USE_EXTENSION_ID", laterExtensionId);
      const peer = bdd.user({
        orgId: owned.actor.orgId,
        orgRole: "org:member",
      });

      const ownerResponse = await accept(
        client.get({
          headers: signIn(owned.actor),
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
        }),
        [200],
      );
      expect(ownerResponse.headers.get("cache-control")).toBe("no-store");
      expect(ownerResponse.body.viewer).toMatchObject({
        cdpUrl: provider.native.url,
        extension: {
          ...TEST_BROWSER_EXTENSION,
          id: initialExtensionId,
        },
        browser: {
          status: "active",
          liveUrl: "https://live.browser-use.com/owned-fixture",
          screenshotUrl: null,
          window: opened.window,
        },
      });

      const peerResponse = await accept(
        client.get({
          headers: signIn(peer),
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
        }),
        [404],
      );
      expect(peerResponse.body.error.code).toBe("BROWSER_NOT_FOUND");
    },
  );

  it(
    "browser-expiry-001 stops the last expired Browser after failed native window and restores only accepted URLs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const provider = fixtures.profileProvider();
      installBrowserWindowContentCommands(provider.native);
      const { owned, start } = await fixtures.fixture(provider);
      const chat = await start();
      const initial = activeBrowser(await fixtures.open(chat));

      const acceptedUrl = "https://example.com/accepted-page";
      const unsavedUrl = "https://example.com/unsaved-after-close";
      for (const target of provider.native.targets.values()) {
        if (target.windowId === initial.window.primaryWindowId) {
          target.url = acceptedUrl;
        }
      }
      await accept(
        client.close({
          headers: signIn(owned.actor),
          params: { threadId: chat.threadId },
          body: {},
        }),
        [200],
      );

      for (const target of provider.native.targets.values()) {
        if (target.windowId === initial.window.primaryWindowId) {
          target.url = unsavedUrl;
        }
      }
      provider.native.nativeWindowErrors.set(
        initial.window.primaryWindowId,
        "Native window unavailable",
      );

      mockNow(START + 11 * MINUTE);
      const restored = activeBrowser(await fixtures.open(chat));

      expect(provider.sessionIds.size).toBe(1);
      expect(provider.stoppedSessionIds.size).toBe(1);
      expect(provider.sessionRequests).toHaveLength(2);
      expect(provider.createdIds).toHaveLength(1);
      expect(restored.window.instanceId).not.toBe(initial.window.instanceId);

      const restoredUrls = [...provider.native.targets.values()]
        .filter((target) => {
          return target.windowId === restored.window.primaryWindowId;
        })
        .map((target) => {
          return target.url;
        });
      expect(restoredUrls).toStrictEqual([acceptedUrl]);
    },
  );

  it(
    "browser-admission-001 bounds a silent initial-window lookup and recovers through confirmed instance cleanup",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const provider = fixtures.profileProvider();
      const { owned, start } = await fixtures.fixture(provider);
      const chat = await start();
      const expireDeadline = controlBrowserDeadline(context);

      provider.native.windowReply = "withhold";
      provider.native.onWithheldReply = () => {
        expireDeadline();
      };

      const runHeaders = {
        authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
      };
      const timedOut = await accept(
        client.use({ headers: runHeaders, body: {} }),
        [503],
      );
      expect(timedOut.body.error.code).toBe("BROWSER_USE_TIMEOUT");
      expect(provider.sessionRequests).toHaveLength(1);
      expect(provider.stoppedSessionIds.size).toBe(0);

      provider.native.windowReply = "reply";
      provider.native.onWithheldReply = undefined;

      const immediateRetry = await accept(
        client.use({ headers: runHeaders, body: {} }),
        [409],
      );
      expect(immediateRetry.status).toBe(409);
      expect(provider.sessionRequests).toHaveLength(1);
      expect(provider.native.windowIds).toHaveLength(0);

      mockNow(START + 2 * MINUTE);
      const recovered = await accept(
        client.use({ headers: runHeaders, body: {} }),
        [200],
      );
      const active = activeBrowser(recovered.body.browser);
      expect(provider.stoppedSessionIds.size).toBe(1);
      expect(provider.sessionRequests).toHaveLength(2);
      expect(provider.sessionIds.size).toBe(1);

      const viewed = activeBrowser(
        await accept(
          client.get({
            headers: signIn(owned.actor),
            params: { threadId: chat.threadId },
          }),
          [200],
        ).then((response) => {
          return response.body.browser;
        }),
      );
      expect(viewed.window.primaryWindowId).toBe(active.window.primaryWindowId);
    },
  );

  it(
    "browser-reuse-009 preserves the original window when the provider omits its connection",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      const { owned, start, provider } = await fixtures.fixture();
      const chat = await start();
      const original = activeBrowser(await fixtures.open(chat));
      const [providerSessionId] = provider.sessionIds;
      if (!providerSessionId) {
        throw new Error("Expected the Browser provider to create a session");
      }
      let connectionUnavailable = true;
      let readCount = 0;
      const missingConnection = http.get(
        `${PROVIDER_URL}/browsers/${providerSessionId}`,
        () => {
          if (!connectionUnavailable) {
            return;
          }
          readCount += 1;
          return HttpResponse.json({
            id: providerSessionId,
            status: "active",
            startedAt: new Date(START).toISOString(),
            timeoutAt: new Date(START + 240 * MINUTE).toISOString(),
            finishedAt: null,
            liveUrl: original.liveUrl,
            cdpUrl: null,
            extensions: [TEST_BROWSER_EXTENSION],
          });
        },
      );
      server.use(missingConnection);

      mockNow(START + MINUTE);
      await accept(
        client.use({
          headers: {
            authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
          },
          body: {},
        }),
        [409],
      );

      expect(readCount).toBe(1);
      expect(provider.sessionRequests).toHaveLength(1);
      expect(provider.stoppedSessionIds.size).toBe(0);
      connectionUnavailable = false;
      signIn(owned.actor);
      const recovered = activeBrowser(await fixtures.view(chat));
      expect(recovered.window).toStrictEqual(original.window);
      expect(recovered.idleExpiresAt).toBe(original.idleExpiresAt);
    },
  );
  it(
    "browser-input-001 keeps two requests from the same window independently pending",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const privateCode = "private-page-code-for-request";
      const scene = await setupPasswordInputScene(
        `https://auth.example.test/login?code=${privateCode}`,
        "https://auth.example.test/other-window",
      );
      const api = userActionsClient();
      const headers = {
        authorization: `Bearer ${okouTokenFromExecution(scene.chatA.execution)}`,
      };
      const createRequest = () => {
        return accept(
          api.create({
            headers,
            body: passwordCreateBody(scene.targetA.targetId),
          }),
          [201],
        );
      };
      const [first, second] = await Promise.all([
        createRequest(),
        createRequest(),
      ]);
      const firstToken = first.body.action.requestToken;
      const secondToken = second.body.action.requestToken;
      expect(firstToken).not.toBe(secondToken);

      for (const response of [first, second]) {
        expect(JSON.stringify(response.body)).not.toContain(privateCode);
        expect(response.body.action).not.toHaveProperty("window");
      }
      const actions = await Promise.all(
        [firstToken, secondToken].map((requestToken) => {
          return accept(
            api.get({
              headers: signIn(scene.owned.actor),
              params: { requestToken },
            }),
            [200],
          );
        }),
      );
      expect(
        actions.map((result) => {
          return result.body.state;
        }),
      ).toStrictEqual(["pending", "pending"]);
    },
  );

  it(
    "browser-input-011 keeps an input request pending when its window lookup fails",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const scene = await setupPasswordInputScene(
        "https://auth.example.test/login",
        "https://auth.example.test/another-profile",
      );
      const api = userActionsClient();
      const created = await accept(
        api.create({
          headers: {
            authorization: `Bearer ${okouTokenFromExecution(scene.chatA.execution)}`,
          },
          body: passwordCreateBody(scene.targetA.targetId),
        }),
        [201],
      );
      const { requestToken } = created.body.action;

      const beforeFailure = scene.provider.native.commands.length;
      const providerError = "Private provider lookup detail";
      scene.provider.native.windowErrors.set(
        scene.targetA.targetId,
        providerError,
      );
      const preflight = await accept(
        api.preflight({
          headers: signIn(scene.owned.actor),
          params: { requestToken },
          body: {},
        }),
        [502],
      );
      expect(JSON.stringify(preflight.body)).not.toContain(providerError);
      const stored = await accept(
        api.get({
          headers: signIn(scene.owned.actor),
          params: { requestToken },
        }),
        [200],
      );
      expect(stored.body.state).toBe("pending");
      const afterFailure = scene.provider.native.commands.slice(beforeFailure);
      expect(
        afterFailure.some(({ method }) => {
          return method === "Runtime.callFunctionOn";
        }),
      ).toBeFalsy();
    },
  );
});
