import { v5 as uuidv5 } from "uuid";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../../chat-actions";
import {
  mcpConnectorsContract,
  type ToolRequest,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import type { FirewallMcpRequest } from "@okouai/api-contracts/contracts/webhooks";
import { randomUUID } from "node:crypto";
import { expect, onTestFinished } from "vitest";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../../lib/env";
import { joinAll } from "../../../utils";
import { mcpConnectorsRoutes } from "../../mcp-connectors";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createChatCallbacksApi } from "./api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockDatadogConnectorOAuth,
  mockGmailConnectorOAuth,
} from "./api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./api-bdd-firewall";
import { createRunsApi } from "./api-bdd-runs";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import {
  createWorkflowsBddApi,
  mockGoogleCalendarConnectorOAuth,
  mockNotionConnectorOAuth,
} from "./api-bdd-workflows";
import {
  executionEnvironment,
  okouTokenFromExecution,
} from "./chat-events-fixture";
import { createFixtureOperationOwner } from "./fixture-operation-owner";

export function createWorkspaceToolsFixture(
  context: TestContext,
  slug: "gmail" | "google-gmail-mcp" = "gmail",
) {
  const standalone = slug === "google-gmail-mcp";
  const tokenName = standalone ? "GOOGLE_GMAIL_MCP_TOKEN" : "GMAIL_TOKEN";
  const headers = { authorization: "Bearer clerk-session" } as const;
  const target = { kind: "builtin", connectorSlug: slug } as const;
  const sharedBySignal = new WeakMap<
    AbortSignal,
    {
      runs: ReturnType<typeof createRunsApi>;
      runnerGroup: Promise<string>;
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
      };
      sharedBySignal.set(signal, state);
    }
    return state;
  }

  async function connectDatadog(
    actor: ApiTestUser,
    domain: "us3.datadoghq.com" | "us5.datadoghq.com",
  ) {
    mockDatadogConnectorOAuth(domain);
    const connectors = createConnectorBddApi(context);
    const started = await connectors.startOauth(actor, "datadog", "oauth");
    const state = new URL(started.authorizationUrl).searchParams.get("state");
    if (!state) {
      throw new Error("Missing Datadog OAuth state");
    }
    const callback = await connectors.completeOauthCallbackResult("datadog", {
      code: "dd-auth-code",
      state,
      domain,
    });
    expect(callback.body).toMatchObject({
      status: "success",
      username: domain,
    });
  }

  async function connectLegacyAccounts(actor: ApiTestUser) {
    const connectors = createConnectorBddApi(context);
    await joinAll([
      connectDatadog(actor, "us5.datadoghq.com"),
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
    scenario?: "mixed" | "team" | "legacy-accounts" | "notion",
  ) {
    const bdd = createBddApi(context);
    const actor = { ...bdd.user(), orgId: "org_" + randomUUID() };
    if (standalone) {
      createChatCallbacksApi(context).acceptChatObjectStorage();
      await createConnectorBddApi(context).updateFeatureSwitches(actor, {
        _googleOAuthRemediation: true,
      });
    }
    const owner = createFixtureOperationOwner();
    const { runs, runnerGroup: runnerGroupPromise } = sharedState();
    mockGmailConnectorOAuth({
      subject: actor.userId,
      email: actor.userId + "@example.test",
    });
    const workflows = createWorkflowsBddApi(context);
    const [runnerGroup] = await joinAll([
      runnerGroupPromise,
      owner.run(async () => {
        if (scenario === "notion") {
          mockNotionConnectorOAuth({
            ownerId: actor.userId,
            botId: randomUUID(),
          });
        }
        // These requests use the same member and independent providers.
        await joinAll([
          scenario === "team"
            ? runs.grantProEntitlement(actor, {
                tier: "team",
                stripeTransport: "http",
              })
            : bdd.provisionWorkspace(actor),
          workflows.connectConnector(actor, slug),
          scenario === "legacy-accounts" && connectLegacyAccounts(actor),
          scenario === "notion" && workflows.connectConnector(actor, "notion"),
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
    // Restore both the Clerk session and directory after a workspace switch.
    createBddApi(context).authenticate(actor);
    if (mixedConnectors) {
      const workflows = createWorkflowsBddApi(context);
      mockGoogleCalendarConnectorOAuth();
      await joinAll([
        workflows.connectConnector(actor, "google-calendar"),
        connectDatadog(actor, "us3.datadoghq.com"),
      ]);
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
    const run = { runId: execution.runId, threadId: sent.body.threadId };
    // Shared catalog tests finish the Run. Promotion tests own their entire database.
    if (standalone) {
      onTestFinished(async () => {
        // Consume each server-queued approval in the still active fixture run.
        const seen = new Set<string>();
        for (;;) {
          const { input } = await runs.nextSteerableInput(
            execution.sandboxToken,
            run.runId,
          );
          if (!input) {
            break;
          }
          expect(seen.has(input.eventId)).toBeFalsy();
          seen.add(input.eventId);
          await runs.declareSteeredInput(
            execution.sandboxToken,
            run.runId,
            input.eventId,
          );
        }
        await createWebhookCallbackApi(context).requestAgentComplete(
          { runId: run.runId, exitCode: 0, completion: {} },
          { authorization: "Bearer " + execution.sandboxToken },
          [200],
        );
      });
    }
    expect(executionEnvironment(execution)).not.toHaveProperty(tokenName);
    if (scenario === "notion") {
      expect(executionEnvironment(execution)).toHaveProperty("NOTION_TOKEN");
      expect(executionEnvironment(execution).NOTION_TOKEN).not.toBe(
        "notion-access-token",
      );
      expect(execution.connectorRuntimeTargets).toContainEqual(
        expect.objectContaining({ kind: "builtin", connectorSlug: "notion" }),
      );
    }
    if (mixedConnectors) {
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
      return item.slug === slug;
    });
    if (!connection) {
      throw new Error("Missing Gmail MCP server");
    }
    const account = { slug, connectionId: connection.connectionId };
    // Exercise a personal tool that is absent from each catalog's presets.
    const invoke = {
      ...account,
      toolName: standalone ? "create_label" : "create_filter",
    };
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
            Authorization: "Bearer " + secretTemplate(tokenName),
          },
          matchedFirewall: {
            name: slug,
            connectorSlug: slug,
            sourceId: connection.connectionId,
            apiId: slug + ":0",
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
        server: standalone ? "primary" : "gmail",
        arguments: input,
        prompt: {
          key: "decision",
          state: "provider-state",
          payload: {
            v: 1,
            source: slug,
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
      options?: { verifyReplay: true },
    ) => {
      const query = { threadId: run.threadId, requestId };
      const form = await accept(api.toolForm({ headers, query }), [200]);
      if (!("token" in form.body)) {
        throw new Error("Expected an unanswered tool request");
      }
      const actions = setupApp({ context, routes: chatActionsRoutes })(
        chatActionsContract,
      );
      const token = form.body.token;
      const submit = () => {
        return actions.decide({
          headers,
          params: { actionId: uuidv5("mcp.elicitation", requestId) },
          body: {
            choice: "respond",
            token,
            answer: { action: "accept", content },
          },
        });
      };
      const saved = await accept(submit(), [200]);
      const refused = content.approval_choice === "DENY_ONCE";
      expect(saved.body.status).toBe(refused ? "denied" : "approved");
      if (options?.verifyReplay) {
        expect((await accept(submit(), [200])).body).toStrictEqual(saved.body);
      }
      const reopened = await accept(api.toolForm({ headers, query }), [200]);
      if (!("callback" in reopened.body)) {
        throw new Error("Expected saved decision");
      }
      expect(reopened.body.payload).toStrictEqual(form.body.payload);
      expect(reopened.body.callback.refused).toBe(refused);
      return reopened.body.callback;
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
