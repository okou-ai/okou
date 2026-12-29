import { randomUUID } from "node:crypto";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import {
  runnerBrowserContract,
  type RunnerBrowserIdentity,
} from "@okouai/api-contracts/contracts/runner-browser";
import { OFFICIAL_RUNNER_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/runner-primitives";

import { HttpResponse, http } from "msw";
import { object, record, strictObject, string, tuple, uuid } from "zod";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { now } from "../../../../lib/time";
import { browserRoutes } from "../../browser";
import { runnerBrowserRoutes } from "../../runner-browser";
import { createChatFilesBddApi } from "./api-bdd-chat-files";
import type { createRunsApi } from "./api-bdd-runs";
import { requireOrgId } from "./chat-events-fixture";

import { publicChatActor } from "./public-chat-actor";
import { createNativeWindowProvider } from "./browser-native-window";
import { TEST_BROWSER_EXTENSION } from "../../../../__tests__/browser-extension";

export const START = now();
export const MINUTE = 60_000;
export const PROVIDER_URL = "https://api.browser-use.com/api/v3";

export function runnerBrowserRequest(run: {
  runId: string;
  runnerIdentity: RunnerBrowserIdentity;
}) {
  return {
    headers: {
      authorization: `Bearer ${OFFICIAL_RUNNER_TOKEN_PREFIX}${env("OFFICIAL_RUNNER_SECRET")}`,
    },
    params: { runId: run.runId },
    body: { runnerIdentity: run.runnerIdentity },
  };
}

export function createBrowserFixtures(
  context: TestContext,
  model: "personal" | "auto" = "personal",
) {
  function profileProvider(
    beforeResponse?: () => Promise<void>,
    cdpProtocol: "https:" | "wss:" = "https:",
  ) {
    const native = createNativeWindowProvider(context);
    const cdpUrl = new URL(native.url);
    cdpUrl.protocol = cdpProtocol;
    const versionUrl = new URL(native.url);
    versionUrl.protocol = "https:";
    versionUrl.pathname += "/json/version";
    const sessionIds = new Set<string>();
    const stoppedSessionIds = new Set<string>();
    const sessionMetadata = new Map<string, Record<string, string>>();
    const sessionExtensionIds = new Map<string, string>();
    const sessionStartedAt = new Map<string, number>();
    const profiles = new Map<
      string,
      { readonly id: string; readonly name: string }
    >();
    const createdIds: string[] = [];
    const sessionRequests: unknown[] = [];
    function profile(id: string, name = "owned-provider-profile") {
      return {
        id,
        name,
        createdAt: new Date(START).toISOString(),
        updatedAt: new Date(START).toISOString(),
      };
    }
    const handlers = [
      native.handler,
      http.get(versionUrl.href, () => {
        return HttpResponse.json({ webSocketDebuggerUrl: native.url });
      }),
      http.post(`${PROVIDER_URL}/browsers`, async ({ request }) => {
        const input: unknown = await request.json();
        sessionRequests.push(input);
        const id = randomUUID();
        const startedAt = now();
        sessionStartedAt.set(id, startedAt);
        const { metadata, extensionIds } = object({
          metadata: record(string(), string()).optional(),
          extensionIds: tuple([uuid()]),
        }).parse(input);
        sessionMetadata.set(id, metadata ?? {});
        sessionExtensionIds.set(id, extensionIds[0]);
        sessionIds.add(id);
        const initialPage = {
          targetId: randomUUID(),
          windowId: 0,
          url: "about:blank",
        };
        native.targets.set(initialPage.targetId, initialPage);
        native.created.push(initialPage);
        return HttpResponse.json(
          {
            id,
            status: "active",
            startedAt: new Date(startedAt).toISOString(),
            timeoutAt: new Date(startedAt + 240 * MINUTE).toISOString(),
            finishedAt: null,
            liveUrl: "https://live.browser-use.com/owned-fixture",
            cdpUrl: cdpUrl.href,
            extensions: [{ ...TEST_BROWSER_EXTENSION, id: extensionIds[0] }],
          },
          { status: 201 },
        );
      }),
      http.get(`${PROVIDER_URL}/browsers`, ({ request }) => {
        const term = new URL(request.url).searchParams.get("metadata");
        const items = [...sessionMetadata]
          .filter(([, metadata]) => {
            return term === `okouInstanceId=${metadata.okouInstanceId}`;
          })
          .map(([id, metadata]) => {
            return { id, metadata };
          });
        return HttpResponse.json({
          items,
          totalItems: items.length,
          pageNumber: 1,
          pageSize: 2,
        });
      }),
      http.patch(`${PROVIDER_URL}/browsers/:id`, ({ params }) => {
        if (
          !sessionIds.has(String(params.id)) &&
          !stoppedSessionIds.has(String(params.id))
        ) {
          return;
        }
        sessionIds.delete(String(params.id));
        stoppedSessionIds.add(String(params.id));
        native.targets.clear();
        native.nativeWindowErrors.clear();
        const startedAt = sessionStartedAt.get(String(params.id)) ?? START;
        return HttpResponse.json({
          id: String(params.id),
          status: "stopped",
          startedAt: new Date(startedAt).toISOString(),
          timeoutAt: new Date(startedAt + 240 * MINUTE).toISOString(),
          finishedAt: new Date(START).toISOString(),
          liveUrl: null,
          cdpUrl: null,
        });
      }),
      http.get(`${PROVIDER_URL}/browsers/:id`, ({ params }) => {
        const active = sessionIds.has(String(params.id));
        if (!active && !stoppedSessionIds.has(String(params.id))) {
          return;
        }
        const startedAt = sessionStartedAt.get(String(params.id)) ?? START;
        return HttpResponse.json({
          id: String(params.id),
          status: active ? "active" : "stopped",
          startedAt: new Date(startedAt).toISOString(),
          timeoutAt: new Date(startedAt + 240 * MINUTE).toISOString(),
          finishedAt: active ? null : new Date(START).toISOString(),
          liveUrl: active ? "https://live.browser-use.com/owned-fixture" : null,
          cdpUrl: active ? cdpUrl.href : null,
          extensions: [
            {
              ...TEST_BROWSER_EXTENSION,
              id: sessionExtensionIds.get(String(params.id)),
            },
          ],
        });
      }),
      http.post(`${PROVIDER_URL}/profiles`, async ({ request }) => {
        const { name } = strictObject({ name: string() }).parse(
          await request.json(),
        );
        const id = randomUUID();
        profiles.set(id, { id, name });
        createdIds.push(id);
        await beforeResponse?.();
        return HttpResponse.json(profile(id, name), { status: 201 });
      }),
      http.get(`${PROVIDER_URL}/profiles/:id`, ({ params }) => {
        const stored = profiles.get(String(params.id));
        return stored
          ? HttpResponse.json(profile(stored.id, stored.name))
          : HttpResponse.json({ detail: "Profile missing" }, { status: 404 });
      }),
      http.delete(`${PROVIDER_URL}/profiles/:id`, ({ params }) => {
        profiles.delete(String(params.id));
        return new HttpResponse(null, { status: 204 });
      }),
    ];
    return {
      handlers,
      cdpUrl: cdpUrl.href,
      createdIds,
      profile,
      native,
      sessionIds,
      sessionRequests,
      stoppedSessionIds,
      sessionMetadata,
      sessionExtensionIds,
    };
  }

  function client() {
    return setupApp({ context, routes: browserRoutes })(browserContract);
  }

  const runner = setupApp({ context, routes: runnerBrowserRoutes })(
    runnerBrowserContract,
  );

  async function fixture(
    provider = profileProvider(),
    runner?: Parameters<
      ReturnType<typeof createRunsApi>["registerDirectRunner"]
    >[1],
  ) {
    mockEnv("OKOU_BROWSER_USE_API_KEY", "owner-profile-test-key");
    server.use(...provider.handlers);
    const runnerIdentity = runner?.runnerIdentity ?? {
      runnerId: randomUUID(),
      heartbeatGeneration: 7,
    };
    const owned = await publicChatActor(context, {
      clockTime: START,
      stripeTransport: "http",
      skipPersonalModel: model === "auto",
      optionalEnvironmentNames: ["OKOU_BROWSER_USE_API_KEY"],
      runner: { ...runner, runnerIdentity },
    });
    const featureActor = { ...owned.actor, orgId: requireOrgId(owned.actor) };
    const chat = createChatFilesBddApi(context);
    async function start(browserEnabled = true) {
      return await owned.run(async () => {
        const sent = await chat.sendAndLaunch(owned.actor, {
          model: model === "auto" ? null : owned.model,
          prompt: "Prepare my chat-owned Browser lifetime",
          cloudBrowserEnabled: browserEnabled,
        });
        const execution = await owned.executionInput(sent.runId);
        return { ...sent, runnerIdentity, execution, provider };
      });
    }
    return { owned, start, featureActor, provider, runnerIdentity };
  }

  type Chat = Awaited<ReturnType<Awaited<ReturnType<typeof fixture>>["start"]>>;

  async function open(chat: Pick<Chat, "runId" | "runnerIdentity">) {
    const result = await accept(runner.use(runnerBrowserRequest(chat)), [200]);
    return result.body.browser;
  }

  async function view(chat: Pick<Chat, "threadId">) {
    const result = await accept(
      client().get({
        headers: { authorization: "Bearer clerk-session" },
        params: { threadId: chat.threadId },
      }),
      [200],
    );
    return result.body.browser;
  }

  async function renew(chat: Chat) {
    const result = await accept(
      client().leaseByThread({
        headers: { authorization: "Bearer clerk-session" },
        params: { threadId: chat.threadId },
        body: {},
      }),
      [200],
    );
    return result.body.browser;
  }

  return { fixture, profileProvider, runner, open, view, renew };
}
