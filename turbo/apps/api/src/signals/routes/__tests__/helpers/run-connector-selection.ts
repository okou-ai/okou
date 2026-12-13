import { randomUUID } from "node:crypto";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import type { ConnectorAccountSelection } from "@okouai/api-contracts/contracts/connector-accounts";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import { webhookCompleteContract } from "@okouai/api-contracts/contracts/webhooks";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../../lib/env";
import { singleton } from "../../../../lib/singleton";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { settleIncludingAbort } from "../../../utils";
import { chatEventsRoutes } from "../../chat-events";
import { runConnectorAccountRoutes } from "../../run-connector-accounts";
import { webhooksAgentCompleteRoutes } from "../../webhooks-agent-complete";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createChatCallbacksApi } from "./api-bdd-chat-callbacks";
import { createRunsApi } from "./api-bdd-runs";
import { deliverOrganizationCreated } from "./api-bdd-webhooks";
import {
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./chat-events-fixture";
import { captureConnectorExternalState } from "./public-connector-actor";
import { createRouteMocks } from "./route-test";

export interface ThreadRunSelectionOptions {
  /** Bootstrap the organization via `organization.created` if not yet provisioned (default true). */
  readonly bootstrapOrg?: boolean;
  /** Optional explicit model name passed to `POST /api/chat-events` (defaults to `null`). */
  readonly model?: string | null;
}

const bootstrappedBySignal = singleton(() => {
  return new WeakMap<AbortSignal, Set<string>>();
});
const onboardedBySignal = singleton(() => {
  return new WeakMap<AbortSignal, Set<string>>();
});

function signalSet(
  store: WeakMap<AbortSignal, Set<string>>,
  signal: AbortSignal,
): Set<string> {
  let entries = store.get(signal);
  if (!entries) {
    entries = new Set();
    store.set(signal, entries);
  }
  return entries;
}

/**
 * Drives thread-scoped connector account selection and inspection through the
 * active public Run API (`PUT /api/run/connector-accounts/current` and
 * `GET /api/run/connector-accounts`) without leaking runner groups or mock state.
 */
export function createRunConnectorSelectionHelper(context: TestContext) {
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const chatCallbacks = createChatCallbacksApi(context);
  const app = setupApp({
    context,
    routes: [
      ...chatEventsRoutes,
      ...runConnectorAccountRoutes,
      ...webhooksAgentCompleteRoutes,
    ],
  });
  const chatEventsApi = app(chatEventsContract);
  const runConnectorAccountsApi = app(runConnectorAccountsContract);
  const agentCompleteApi = app(webhookCompleteContract);

  async function withThreadRun<T>(
    actor: Pick<ApiTestUser, "userId" | "orgId"> & {
      readonly orgRole?: ApiTestUser["orgRole"];
    },
    threadId: string,
    operation: (run: {
      readonly headers: { readonly authorization: string };
      readonly runId: string;
      readonly execution: RunnerExecutionInput;
      readonly api: typeof runConnectorAccountsApi;
    }) => Promise<T>,
    options: ThreadRunSelectionOptions = {},
  ): Promise<T> {
    if (!actor.orgId) {
      throw new Error("A Run connector selection requires an organization");
    }
    const orgId = actor.orgId;
    const role = actor.orgRole ?? "org:member";
    const restoreExternal = captureConnectorExternalState(context);
    let execution: RunnerExecutionInput | undefined;
    const outcome = await settleIncludingAbort(async () => {
      chatCallbacks.acceptChatObjectStorage();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      chatCallbacks.disableVapid();
      const shouldBootstrap = options.bootstrapOrg ?? true;
      if (shouldBootstrap && options.model === undefined) {
        mockOptionalEnv("OPENROUTER_API_KEY", undefined);
      }
      const orgs = signalSet(bootstrappedBySignal(), context.signal);
      const onboarded = signalSet(onboardedBySignal(), context.signal);
      if (shouldBootstrap && !orgs.has(orgId)) {
        await deliverOrganizationCreated(context, {
          userId: actor.userId,
          orgId,
        });
        orgs.add(orgId);
        onboarded.add(`${orgId}:${actor.userId}`);
      }
      const actorKey = `${orgId}:${actor.userId}`;
      if (shouldBootstrap && !onboarded.has(actorKey)) {
        await bdd.completeOnboarding(
          bdd.user({ userId: actor.userId, orgId, orgRole: role }),
        );
        onboarded.add(actorKey);
      }
      const runnerGroup = await runs.configureRunnerGroup();
      createRouteMocks(context).clerk.session(actor.userId, orgId, role);
      await accept(
        chatEventsApi.send({
          headers: { authorization: "Bearer clerk-session" },
          body: {
            threadId,
            prompt: "Select thread connector account",
            model: options.model ?? null,
            clientEventId: randomUUID(),
            userMessage: {
              version: 1,
              parts: [
                { type: "text", text: "Select thread connector account" },
              ],
            },
            hasTextContent: true,
          },
        }),
        [201],
      );
      execution = await runs.nextReceivedExecution(runnerGroup);
      const token = okouTokenFromExecution(execution);
      return await operation({
        headers: { authorization: `Bearer ${token}` },
        runId: execution.runId,
        execution,
        api: runConnectorAccountsApi,
      });
    });
    const cleanup = execution
      ? await settleIncludingAbort(async () => {
          const active = execution;
          if (!active) {
            return;
          }
          const cliAgentType =
            active.cliAgentType === "pi" ||
            active.cliAgentType === "codex" ||
            active.cliAgentType === "claude-code"
              ? active.cliAgentType
              : "claude-code";
          await accept(
            agentCompleteApi.complete({
              headers: { authorization: `Bearer ${active.sandboxToken}` },
              body: {
                runId: active.runId,
                exitCode: 0,
                completion: {
                  cliAgentType,
                  cliAgentSessionId:
                    active.piSessionId ?? `sel-cli-${active.runId}`,
                  cliAgentSessionHistoryDisposition: "native_only",
                },
              },
            }),
            [200],
          );
          await flushWaitUntilForTest();
        })
      : ({ ok: true, value: undefined } as const);
    restoreExternal();
    if (!outcome.ok) {
      throw outcome.error;
    }
    if (!cleanup.ok) {
      throw cleanup.error;
    }
    return outcome.value;
  }

  async function select(
    actor: Pick<ApiTestUser, "userId" | "orgId"> & {
      readonly orgRole?: ApiTestUser["orgRole"];
    },
    threadId: string,
    selections:
      ConnectorAccountSelection | readonly ConnectorAccountSelection[],
    options?: ThreadRunSelectionOptions,
  ) {
    const list = Array.isArray(selections) ? selections : [selections];
    return await withThreadRun(
      actor,
      threadId,
      async ({ headers, api }) => {
        const results = [];
        for (const selection of list) {
          const updated = await accept(
            api.select({ headers, body: selection }),
            [200],
          );
          results.push(updated.body);
        }
        return results;
      },
      options,
    );
  }

  async function readInventory(
    actor: Pick<ApiTestUser, "userId" | "orgId"> & {
      readonly orgRole?: ApiTestUser["orgRole"];
    },
    threadId: string,
    options?: ThreadRunSelectionOptions,
  ) {
    return await withThreadRun(
      actor,
      threadId,
      async ({ headers, api }) => {
        return (await accept(api.list({ headers, query: {} }), [200])).body;
      },
      options,
    );
  }

  return {
    withThreadRun,
    select,
    readInventory,
  };
}
