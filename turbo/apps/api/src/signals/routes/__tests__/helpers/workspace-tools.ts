import type { FirewallMcpRequest } from "@okouai/api-contracts/contracts/webhooks";
import { createFirewallApi, secretTemplate } from "./api-bdd-firewall";
import {
  mcpConnectorsContract,
  type ToolRequest,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { randomUUID } from "node:crypto";
import { expect } from "vitest";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../../lib/env";
import { joinAll } from "../../../utils";
import { mcpConnectorsRoutes } from "../../mcp-connectors";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import {
  createConnectorBddApi,
  mockDatadogConnectorOAuth,
  mockGmailConnectorOAuth,
} from "./api-bdd-connectors";
import { createChatFilesBddApi } from "./api-bdd-chat-files";
import { createChatCallbacksApi } from "./api-bdd-chat-callbacks";
import { createRunsApi } from "./api-bdd-runs";
import {
  createWorkflowsBddApi,
  mockGoogleCalendarConnectorOAuth,
  mockNotionConnectorOAuth,
} from "./api-bdd-workflows";
import {
  executionEnvironment,
  okouTokenFromExecution,
} from "./chat-events-fixture";
import { publicRunOwner } from "./public-run-owner";
import { purchaseUsagePacks } from "./public-usage-pack-checkout";

export function createWorkspaceToolsFixture(context: TestContext) {
  const headers = { authorization: "Bearer clerk-session" } as const;
  const target = { kind: "builtin", connectorSlug: "gmail" } as const;
  const sharedBySignal = new WeakMap<
    AbortSignal,
    {
      runs: ReturnType<typeof createRunsApi>;
      runnerGroup: Promise<string>;
      verifiedReplaySources: Set<string>;
    }
  >();

  function sharedState() {
    const signal = context.signal;
    let state = sharedBySignal.get(signal);
    if (!state) {
      const runs = createRunsApi(context);
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      createChatCallbacksApi(context).disableVapid();
      state = {
        runs,
        runnerGroup: runs.configureRunnerGroup({ maxConcurrent: 8 }),
        verifiedReplaySources: new Set(),
      };
      sharedBySignal.set(signal, state);
    }
    return state;
  }

  async function connectLegacyAccounts(actor: ApiTestUser) {
    const connectors = createConnectorBddApi(context);
    await joinAll([
      connectors.requestManualGrant(
        actor,
        "jira",
        "api-token",
        {
          apiToken: "jira-token",
          domain: "acme.atlassian.net",
          email: "jira@example.test",
        },
        { statuses: [200] },
      ),
      connectors.requestManualGrant(
        actor,
        "figma",
        "api-token",
        {
          accessToken: "figma-token",
        },
        { statuses: [200] },
      ),
    ]);
  }

  async function prepareWorkspace(
    scenario?: "mixed" | "team" | "legacy-accounts",
  ) {
    const bdd = createBddApi(context);
    const actor = { ...bdd.user(), orgId: "org_" + randomUUID() };
    const owner = publicRunOwner(context, actor);
    const { runs, runnerGroup: runnerGroupPromise } = sharedState();
    mockGmailConnectorOAuth({
      subject: actor.userId,
      email: actor.userId + "@example.test",
    });
    const connectGmail = () => {
      return createWorkflowsBddApi(context).connectConnector(actor, "gmail");
    };
    const [runnerGroup] = await joinAll([
      runnerGroupPromise,
      owner.run(async () => {
        if (scenario === "team") {
          mockEnv("ENV", "development");
          await purchaseUsagePacks(
            context,
            actor,
            [{ userId: actor.userId, usd: 20 }],
            { tier: "team", stripeTransport: "http" },
          );
          await bdd.requestReadOrg(actor, [200]);
          await connectGmail();
          return;
        }
        // These requests use the same member and independent providers.
        await joinAll([
          bdd.provisionWorkspace(actor),
          connectGmail(),
          scenario === "legacy-accounts" && connectLegacyAccounts(actor),
        ]);
      }),
    ]);
    return { actor, owner, runs, runnerGroup, scenario };
  }

  async function startTools({
    actor,
    owner,
    runs,
    runnerGroup,
    scenario,
  }: Awaited<ReturnType<typeof prepareWorkspace>>) {
    const mixedConnectors = scenario === "mixed";
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", runnerGroup);
    // Restore the active member after switching workspaces between setup and dispatch.
    await createBddApi(context).requestReadOrg(actor, [200]);
    const connects: Promise<void>[] = [];
    if (mixedConnectors) {
      mockGoogleCalendarConnectorOAuth();
      connects.push(
        createWorkflowsBddApi(context).connectConnector(
          actor,
          "google-calendar",
        ),
      );
      mockNotionConnectorOAuth();
      connects.push(
        createWorkflowsBddApi(context).connectConnector(actor, "notion"),
      );
    }
    if (mixedConnectors || scenario === "legacy-accounts") {
      const datadogDomain = mixedConnectors
        ? "us3.datadoghq.com"
        : "us5.datadoghq.com";
      mockDatadogConnectorOAuth(datadogDomain);
      connects.push(
        (async () => {
          const connectors = createConnectorBddApi(context);
          const started = await connectors.startOauth(
            actor,
            "datadog",
            "oauth",
          );
          const state = new URL(started.authorizationUrl).searchParams.get(
            "state",
          );
          if (!state) {
            throw new Error("Missing Datadog OAuth state");
          }
          await connectors.completeOauthCallback("datadog", {
            code: "dd-auth-code",
            state,
            domain: datadogDomain,
          });
        })(),
      );
    }
    if (connects.length > 0) {
      await joinAll(connects);
    }
    const sent = await owner.run(() => {
      return createChatFilesBddApi(context).requestSendEvent(
        actor,
        {
          prompt: "Use the Gmail tool",
          model: null,
          clientEventId: randomUUID(),
        },
        [201],
        {},
      );
    });
    if (sent.status !== 201) {
      throw new Error("Expected the entitled chat send to create a run");
    }
    const execution = await runs.nextReceivedExecution(runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    const run = { runId: execution.runId, threadId: sent.body.threadId };
    expect(executionEnvironment(execution)).not.toHaveProperty("GMAIL_TOKEN");
    if (mixedConnectors) {
      expect(executionEnvironment(execution)).toHaveProperty("NOTION_TOKEN");
      expect(executionEnvironment(execution).NOTION_TOKEN).not.toBe(
        "notion-access-token",
      );
      expect(execution.connectorRuntimeTargets).toContainEqual(
        expect.objectContaining({ kind: "builtin", connectorSlug: "notion" }),
      );
      expect(execution.connectorRuntimeTargets).toContainEqual(
        expect.objectContaining({
          kind: "builtin",
          connectorSlug: "google-calendar",
        }),
      );
    }
    const agent = {
      authorization: "Bearer " + okouTokenFromExecution(execution),
    };
    const api = setupApp({ context, routes: mcpConnectorsRoutes })(
      mcpConnectorsContract,
    );
    const list = await accept(api.list({ headers: agent }), [200]);
    const connection = list.body.connectors.find((item) => {
      return item.slug === "gmail";
    });
    if (!connection) {
      throw new Error("Missing Gmail MCP server");
    }
    const account = { slug: "gmail", connectionId: connection.connectionId };
    const invoke = { ...account, toolName: "create_filter" };
    const firewallGmail = (
      confirmation:
        | Omit<NonNullable<FirewallMcpRequest["confirmation"]>, "name">
        | undefined,
      statuses: (200 | 403 | 424)[],
    ) => {
      return createFirewallApi(context).requestFirewallAuth(
        { authorization: "Bearer " + execution.firewallToken },
        {
          authHeaders: {
            Authorization: "Bearer " + secretTemplate("GMAIL_TOKEN"),
          },
          matchedFirewall: {
            name: "gmail",
            connectorSlug: "gmail",
            sourceId: connection.connectionId,
            apiId: "gmail:0",
            base: connection.endpoint,
            routingVariables: {},
          },
          mcpRequest: {
            endpoint: connection.endpoint,
            ...(confirmation
              ? { confirmation: { name: invoke.toolName, ...confirmation } }
              : {}),
          },
        },
        statuses,
      );
    };
    const confirm = (
      input: Record<string, string>,
      toolName = invoke.toolName,
      message = "Allow operation?",
      requestBytes?: number,
    ) => {
      const body: ToolRequest = {
        ...account,
        action: "confirm",
        toolName,
        server: "gmail",
        arguments: input,
        prompt: {
          key: "decision",
          state: "provider-state",
          payload: {
            v: 1,
            source: "gmail",
            message,
            requestedSchema: {
              type: "object",
              properties: {
                approval_choice: {
                  type: "string",
                  enum: ["ALLOW_ONCE", "DENY_ONCE"],
                },
                label: { type: "string" },
              },
              required: ["approval_choice"],
            },
          },
        },
      };
      if (requestBytes !== undefined) {
        // A multibyte state can approach the byte budget within the character limit.
        body.prompt.state = "";
        const room = requestBytes - Buffer.byteLength(JSON.stringify(body));
        body.prompt.state = "字".repeat(Math.floor(room / 3));
      }
      return api.tools({ headers: agent, body });
    };
    const saveAnswer = async (
      requestId: string,
      content: Record<string, string>,
    ) => {
      const query = { threadId: run.threadId, requestId };
      const form = await accept(api.toolForm({ headers, query }), [200]);
      if (!("token" in form.body)) {
        throw new Error("Expected an unanswered tool request");
      }
      const body = {
        ...query,
        token: form.body.token,
        answer: { action: "accept" as const, content },
      };
      const saved = await accept(api.answerToolForm({ headers, body }), [200]);
      expect(saved.body.refused).toBe(content.approval_choice === "DENY_ONCE");
      const { verifiedReplaySources } = sharedState();
      if (!verifiedReplaySources.has(form.body.source)) {
        verifiedReplaySources.add(form.body.source);
        await accept(api.answerToolForm({ headers, body }), [404]);
        // A lost reply or an interrupted Chat callback must not require a new answer.
        const reopened = await accept(api.toolForm({ headers, query }), [200]);
        expect(reopened.body).toStrictEqual({
          payload: form.body.payload,
          callback: saved.body,
        });
      }
      return saved.body;
    };
    const resume = (requestId: string) => {
      return api.tools({
        headers: agent,
        body: { ...invoke, action: "resume", requestId },
      });
    };
    const answer = async (
      requestId: string,
      content: Record<string, string>,
    ) => {
      await saveAnswer(requestId, content);
      return resume(requestId);
    };
    return {
      api,
      connectors: list.body.connectors,
      firewallGmail,
      confirm,
      agent,
      invoke,
      answer,
      saveAnswer,
      resume,
      threadId: run.threadId,
      execution,
      runId: run.runId,
      runnerGroup,
      actor,
    };
  }

  return { headers, target, prepareWorkspace, startTools };
}
