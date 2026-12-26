import { randomUUID } from "node:crypto";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import {
  RUNNER_BROWSER_CDP_URL_MAX_LENGTH,
  runnerBrowserContract,
  type RunnerBrowserIdentity,
} from "@okouai/api-contracts/contracts/runner-browser";
import type { runnerDispatchEnvelopeSchema } from "@okouai/api-contracts/contracts/runner-dispatch";
import { OFFICIAL_RUNNER_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/runner-primitives";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";
import type { infer as zInfer } from "zod";

import { TEST_BROWSER_EXTENSION } from "../../../__tests__/browser-extension";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { browserRoutes } from "../browser";
import { runnerBrowserRoutes } from "../runner-browser";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createBrowserFixtures,
  MINUTE,
  PROVIDER_URL,
  START,
} from "./helpers/browser-fixture";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";

const context = testContext();
const fixtures = createBrowserFixtures(context);
const runner = setupApp({ context, routes: runnerBrowserRoutes })(
  runnerBrowserContract,
);
const browser = setupApp({ context, routes: browserRoutes })(browserContract);
const sessionHeaders = Object.freeze({ authorization: "Bearer clerk-session" });

function runnerHeaders() {
  return {
    authorization: `Bearer ${OFFICIAL_RUNNER_TOKEN_PREFIX}${env("OFFICIAL_RUNNER_SECRET")}`,
  };
}

describe("Official Runner Browser connections", () => {
  it(
    "requires official Runner authentication for every operation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, start, provider } = await fixtures.fixture();
      const chat = await start();
      const cli = await createRunsApi(context).createCliToken(owned.actor);
      const params = { runId: chat.runId };
      const body = { runnerIdentity: chat.runnerIdentity };
      const instanceId = randomUUID();
      const denied = [
        { headers: {}, status: 401 },
        { headers: sessionHeaders, status: 401 },
        {
          headers: {
            authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
          },
          status: 401,
        },
        { headers: { authorization: `Bearer ${cli.token}` }, status: 401 },
      ] as const;

      for (const { headers, status } of denied) {
        const responses = await Promise.all([
          accept(runner.use({ params, body, headers }), [status]),
          accept(runner.create({ params, body, headers }), [status]),
          accept(
            runner.restart({ params, body: { ...body, instanceId }, headers }),
            [status],
          ),
        ]);
        for (const response of responses) {
          expect(response.headers.get("Cache-Control")).toBe("no-store");
        }
      }
      expect(provider.sessionIds.size).toBe(0);
    },
  );

  it(
    "adopts the exact Run assignment and keeps the signed-in viewer available",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      const { start, provider } = await fixtures.fixture();
      const chat = await start();
      const headers = runnerHeaders();
      const params = { runId: chat.runId };
      const body = { runnerIdentity: chat.runnerIdentity };

      const denied = await Promise.all([
        accept(
          runner.use({
            headers,
            params,
            body: {
              runnerIdentity: {
                ...chat.runnerIdentity,
                runnerId: randomUUID(),
              },
            },
          }),
          [404],
        ),
        accept(
          runner.create({
            headers,
            params,
            body: {
              runnerIdentity: {
                ...chat.runnerIdentity,
                heartbeatGeneration:
                  chat.runnerIdentity.heartbeatGeneration - 1,
              },
            },
          }),
          [404],
        ),
      ]);
      for (const response of denied) {
        expect(response.body.error.code).toBe("BROWSER_NOT_FOUND");
      }
      expect(provider.sessionIds.size).toBe(0);

      const opened = await accept(
        runner.create({ headers, params, body: { ...body, name: "Research" } }),
        [201],
      );
      const { window } = opened.body.browser;
      expect(opened.body.browser).toMatchObject({
        threadId: chat.threadId,
        name: "Research",
        status: "active",
        liveUrl: null,
      });
      expect(opened.body.cdpUrl).toBe(provider.cdpUrl);
      expect(opened.body.extension.runtimeId).toMatch(/^[a-p]{32}$/u);

      const used = await accept(runner.use({ headers, params, body }), [200]);
      expect(used.body).toStrictEqual(opened.body);
      expect(used.headers.get("Cache-Control")).toBe("no-store");
      expect(provider.sessionIds.size).toBe(1);

      const staleRestart = await accept(
        runner.restart({
          headers,
          params,
          body: {
            runnerIdentity: {
              ...chat.runnerIdentity,
              heartbeatGeneration: chat.runnerIdentity.heartbeatGeneration + 1,
            },
            instanceId: window.instanceId,
          },
        }),
        [404],
      );
      expect(staleRestart.body.error.code).toBe("BROWSER_NOT_FOUND");
      const viewer = await accept(
        browser.get({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
          query: { viewer: "native" },
        }),
        [200],
      );
      expect(viewer.body.browser.liveUrl).toBe(
        "https://live.browser-use.com/owned-fixture",
      );
      expect(viewer.body.viewer).toMatchObject({
        browser: { window },
        cdpUrl: provider.native.url,
      });

      const restarted = await accept(
        runner.restart({
          headers,
          params,
          body: { ...body, instanceId: window.instanceId },
        }),
        [200],
      );
      expect(restarted.body).toStrictEqual({ ok: true });
      expect(provider.sessionIds.size).toBe(0);
    },
  );

  it(
    "rejects Browser allocation when dispatch replaces the Runner during provisioning",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const allocating = createDeferredPromise<void>(context.signal);
      const releaseProvider = createDeferredPromise<void>(context.signal);
      let firstProfile = true;
      const provider = fixtures.profileProvider(async () => {
        if (firstProfile) {
          firstProfile = false;
          allocating.resolve();
          await releaseProvider.promise;
        }
      });
      const offers: RunnerBrowserIdentity[] = [];
      let originalUse: ReturnType<typeof runner.use> | undefined;
      const reply = async ({
        runnerId,
        heartbeatGeneration,
        executionContext: { runId },
      }: zInfer<typeof runnerDispatchEnvelopeSchema>) => {
        const identity = { runnerId, heartbeatGeneration };
        const first = offers.length === 0;
        offers.push(identity);
        if (first) {
          originalUse = runner.use({
            headers: runnerHeaders(),
            params: { runId },
            body: { runnerIdentity: identity },
          });
          await Promise.race([
            allocating.promise,
            originalUse.then(({ status }) => {
              throw new Error(`Browser returned ${status} before provisioning`);
            }),
          ]);
        }
        return HttpResponse.json({
          ...identity,
          runId,
          disposition: first ? "rejected" : "accepted",
        });
      };

      const { owned, start } = await fixtures.fixture(provider, { reply });
      await createRunsApi(context).registerDirectRunner(owned.runnerGroup, {
        runnerIdentity: { runnerId: randomUUID(), heartbeatGeneration: 8 },
        reply,
      });
      const chat = await start().finally(() => {
        releaseProvider.resolve();
      });
      const [first, winner] = offers;
      if (!first || !winner || !originalUse) {
        throw new Error("Expected dispatch to replace the first Runner");
      }

      const stale = await accept(originalUse, [409]);
      expect(stale.body.error.code).toBe("BROWSER_RECLAIMING");
      expect(provider.sessionRequests).toHaveLength(0);

      const accepted = await accept(
        runner.use({
          headers: runnerHeaders(),
          params: { runId: chat.runId },
          body: { runnerIdentity: winner },
        }),
        [200],
      );
      expect(accepted.body.browser.threadId).toBe(chat.threadId);
      expect(accepted.body.cdpUrl).toBe(provider.cdpUrl);
    },
  );

  it(
    "withholds credentials and leaves the window lease unchanged when the Run ends during provider I/O",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      const { start, provider } = await fixtures.fixture();
      const chat = await start();
      const opened = await fixtures.open(chat);
      mockNow(START + MINUTE);
      provider.native.beforeNativeWindowReply = async () => {
        provider.native.beforeNativeWindowReply = undefined;
        await createWebhookCallbackApi(context).requestAgentComplete(
          {
            runId: chat.runId,
            exitCode: 1,
            error: "Browser fixture Run ended",
          },
          { authorization: `Bearer ${chat.execution.sandboxToken}` },
          [200],
        );
      };

      const request = {
        headers: runnerHeaders(),
        params: { runId: chat.runId },
        body: { runnerIdentity: chat.runnerIdentity },
      };
      const interrupted = await accept(runner.use(request), [409]);
      expect(interrupted.body.error.code).toBe("BROWSER_RECLAIMING");
      const terminal = await accept(runner.use(request), [404]);
      expect(terminal.body.error.code).toBe("BROWSER_NOT_FOUND");
      const current = await fixtures.view(chat);
      expect(current).toMatchObject({
        status: "active",
        idleExpiresAt: opened.idleExpiresAt,
        updatedAt: opened.updatedAt,
      });
    },
  );

  it(
    "rejects an oversized provider CDP URL before admitting a Browser window",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      const { start, provider } = await fixtures.fixture();
      const chat = await start();
      const prefix = `${provider.cdpUrl}?token=`;
      const oversizedCdpUrl = `${prefix}${"x".repeat(RUNNER_BROWSER_CDP_URL_MAX_LENGTH + 1 - prefix.length)}`;
      const oversizedSession = (id: string) => {
        return {
          id,
          status: "active",
          startedAt: new Date(START).toISOString(),
          timeoutAt: new Date(START + 240 * MINUTE).toISOString(),
          finishedAt: null,
          liveUrl: "https://live.browser-use.com/owned-fixture",
          cdpUrl: oversizedCdpUrl,
          extensions: [
            {
              ...TEST_BROWSER_EXTENSION,
              id:
                provider.sessionExtensionIds.get(id) ??
                TEST_BROWSER_EXTENSION.id,
            },
          ],
        };
      };
      server.use(
        http.post(`${PROVIDER_URL}/browsers`, () => {
          const id = randomUUID();
          provider.sessionIds.add(id);
          return HttpResponse.json(oversizedSession(id), { status: 201 });
        }),
        http.get(`${PROVIDER_URL}/browsers/:id`, ({ params }) => {
          return HttpResponse.json(oversizedSession(String(params.id)));
        }),
      );

      const response = await accept(
        runner.use({
          headers: runnerHeaders(),
          params: { runId: chat.runId },
          body: { runnerIdentity: chat.runnerIdentity },
        }),
        [502],
      );
      expect(response.body.error.code).toBe("BROWSER_USE_INVALID_RESPONSE");
      expect(provider.native.connections).toBe(0);

      const current = await accept(
        browser.get({
          headers: sessionHeaders,
          params: { threadId: chat.threadId },
        }),
        [404],
      );
      expect(current.body.error.code).toBe("BROWSER_NOT_FOUND");
    },
  );
});
