import type { FirewallMcpRequest } from "@okouai/api-contracts/contracts/webhooks";
import { createFirewallApi, secretTemplate } from "./api-bdd-firewall";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import {
  mcpConnectorsContract,
  type ToolRequest,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { randomUUID } from "node:crypto";
import { expect } from "vitest";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../../lib/env";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { connectorPermissionsRoutes } from "../../connector-permissions";
import { mcpConnectorsRoutes } from "../../mcp-connectors";
import { createBddApi } from "./api-bdd";
import {
  createConnectorBddApi,
  mockDatadogConnectorOAuth,
  mockGmailConnectorOAuth,
} from "./api-bdd-connectors";
import { createRunsApi } from "./api-bdd-runs";
import {
  createWorkflowsBddApi,
  mockGoogleCalendarConnectorOAuth,
  mockNotionConnectorOAuth,
} from "./api-bdd-workflows";
import {
  createChatEventsFixture,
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
      fixture: ReturnType<typeof createChatEventsFixture>;
      runnerGroup: Promise<string>;
      verifiedReplaySources: Set<string>;
    }
  >();

  function sharedState() {
    const signal = context.signal;
    let state = sharedBySignal.get(signal);
    if (!state) {
      const fixture = createChatEventsFixture(context);
      fixture.chatCallbacks.acceptChatObjectStorage();
      fixture.api.acceptStorageDownloads();
      fixture.api.acceptTelemetryIngest();
      fixture.chatCallbacks.disableVapid();
      state = {
        fixture,
        runnerGroup: fixture.api.configureRunnerGroup({ maxConcurrent: 8 }),
        verifiedReplaySources: new Set(),
      };
      sharedBySignal.set(signal, state);
    }
    return state;
  }

  async function prepareWorkspace({
    tier = "free",
    httpGrant = false,
  }: {
    tier?: "free" | "team";
    httpGrant?: boolean;
  } = {}) {
    const bdd = createBddApi(context);
    const actor = { ...bdd.user(), orgId: "org_" + randomUUID() };
    const owner = publicRunOwner(context, actor);
    const { fixture, runnerGroup: runnerGroupPromise } = sharedState();
    const [runnerGroup] = await Promise.all([
      runnerGroupPromise,
      owner.run(async () => {
        if (tier === "team") {
          mockEnv("ENV", "development");
          await purchaseUsagePacks(
            context,
            actor,
            [{ userId: actor.userId, usd: 20 }],
            { tier: "team", stripeTransport: "http" },
          );
          await bdd.requestReadOrg(actor, [200]);
          return;
        }
        await bdd.provisionWorkspace(actor);
      }),
    ]);
    mockGmailConnectorOAuth({
      subject: actor.userId,
      email: actor.userId + "@example.test",
    });
    await createWorkflowsBddApi(context).connectConnector(actor, "gmail");
    if (httpGrant) {
      const grants = setupApp({ context, routes: connectorPermissionsRoutes })(
        connectorPermissionsContract,
      );
      await accept(
        grants.apply({
          headers,
          body: {
            target,
            mode: "patch",
            grants: [
              { permission: "__unknown__", action: "allow" },
              { permission: "create_filter", action: "allow" },
              { permission: "messages.read", action: "allow" },
            ],
          },
        }),
        [200],
      );
    }
    return { actor, owner, fixture, runnerGroup };
  }

  async function startTools(
    {
      actor,
      owner,
      fixture,
      runnerGroup,
    }: Awaited<ReturnType<typeof prepareWorkspace>>,
    {
      mixedConnectors = false,
      datadogDomain,
    }: {
      mixedConnectors?: boolean;
      datadogDomain?: "us3.datadoghq.com" | "us5.datadoghq.com";
    } = {},
  ) {
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", runnerGroup);
    // Restore the active member for Clerk reads after the membership cache expires.
    await createBddApi(context).requestReadOrg(actor, [200]);
    const effectiveDatadogDomain =
      datadogDomain ?? (mixedConnectors ? "us3.datadoghq.com" : undefined);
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
    if (effectiveDatadogDomain) {
      mockDatadogConnectorOAuth(effectiveDatadogDomain);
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
            domain: effectiveDatadogDomain,
          });
        })(),
      );
    }
    if (connects.length > 0) {
      await Promise.all(connects);
    }
    const sent = await owner.run(() => {
      return fixture.chat.requestSendEvent(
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
    await flushWaitUntilForTest();
    const execution =
      await createRunsApi(context).nextReceivedExecution(runnerGroup);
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
        grant: form.body.payload.grant,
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
