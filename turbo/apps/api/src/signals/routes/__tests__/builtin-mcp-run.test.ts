import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { builtinConnectorNoAuthGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import { MCP_ELICITATION_MAX_INVOCATION_BYTES } from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import { MCP_ELICITATION_MAX_MESSAGE_LENGTH } from "@okouai/api-contracts/validators/mcp-elicitation";
import { randomUUID } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { joinAll, settleIncludingAbort } from "../../utils";
import { auditEventsRoutes } from "../audit-events";
import { connectorCatalogRoutes } from "../connector-catalog";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { builtinConnectorsRoutes } from "../connectors";
import { mcpConnectorsRoutes } from "../mcp-connectors";
import { orgReadRoutes } from "../org-read";
import { runConnectorAccountRoutes } from "../run-connector-accounts";
import { createBddApi } from "./helpers/api-bdd";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import {
  createConnectorBddApi,
  mockGmailConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { connectorWhisper } from "./helpers/connector-inner-voice";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";
import { createWorkspaceToolsFixture } from "./helpers/workspace-tools";

describe("builtin MCP Run admission", () => {
  const context = testContext();

  it(
    "builtin-mcp-run-001 pins execution input, refreshes discovery and keeps MCP credentials behind firewall auth",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const firewall = createFirewallApi(context);
      const actor = fixture.bdd.user();
      const fixedClockMs = now();
      let accepted = captureConnectorExternalState(context);
      let previous: (() => void) | undefined;
      let restoreSetupWebhook: (() => void) | undefined;
      onTestFinished(() => {
        previous?.();
      });

      const owner = publicRunOwner(context, actor, {
        clockTime: fixedClockMs,
        continueAcceptedOperations: true,
        restoreEnvironment: () => {
          previous ??= captureConnectorExternalState(context);
          accepted();
          restoreSetupWebhook?.();
        },
      });
      function runOwned<T>(operation: () => Promise<T>) {
        return owner.run(() => {
          const pending = settleIncludingAbort(operation);
          accepted = captureConnectorExternalState(context);
          return pending.then((result) => {
            if (!result.ok) {
              throw result.error;
            }
            return result.value;
          });
        });
      }

      fixture.chatCallbacks.acceptChatObjectStorage();
      fixture.api.acceptStorageDownloads();
      fixture.api.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", undefined);
      fixture.chatCallbacks.disableVapid();
      mockClaudeCodeTokenEndpoint();

      const firstManualSecret = "manual-mcp-secret-initial";
      const secondManualSecret = "manual-mcp-secret-replacement";

      const noAuthClient = setupApp({
        context,
        routes: builtinConnectorsRoutes,
      })(builtinConnectorNoAuthGrantContract);

      const [publicResponse, firstManualResponse] = await Promise.all([
        runOwned(() => {
          return accept(
            noAuthClient.connect({
              headers: fixture.sessionHeaders(actor),
              params: { connectorSlug: "public-mcp" },
              body: {
                authMethod: "none",
                account: { intent: "add" },
              },
            }),
            [200],
          );
        }),
        runOwned(() => {
          return fixture.connectors.requestManualGrant(
            actor,
            "manual-mcp",
            "api-token",
            { apiKey: firstManualSecret },
            { statuses: [200] },
          );
        }),
        fixture.api.configureRunnerGroup(),
        runOwned(() => {
          return fixture.api.grantProEntitlement(actor, {
            onExternalStateReady: (restoreWebhook) => {
              restoreSetupWebhook = restoreWebhook;
            },
          });
        }),
        runOwned(() => {
          return fixture.api.createPersonalModelProvider(actor, {
            type: "claude-code-oauth-token",
            secret: "bdd-personal-claude-token",
          });
        }),
      ]);
      restoreSetupWebhook = undefined;

      const publicConnectionId = publicResponse.body.connectionId;
      if (firstManualResponse.status !== 200) {
        throw new Error("Expected initial manual MCP connection");
      }
      const firstManualId = firstManualResponse.body.connectionId;

      const run = await runOwned(() => {
        return fixture.sendChatRun(actor, {
          prompt: "Inspect authorized MCP tools",
          model: "claude-fable-5-1",
        });
      });

      const secondManualId = await runOwned(async () => {
        const added = await fixture.connectors.requestManualGrant(
          actor,
          "manual-mcp",
          "api-token",
          { apiKey: secondManualSecret },
          { statuses: [200] },
        );
        if (added.status !== 200) {
          throw new Error("Expected replacement manual MCP connection");
        }
        await fixture.connectors.setDefaultBuiltinConnectorAccount(
          actor,
          "manual-mcp",
          added.body.connectionId,
        );
        return added.body.connectionId;
      });

      const { execution, sandboxHeaders } = await runOwned(async () => {
        const claimed = await fixture.runExecution(run.runId);
        owner.rememberExecution(run.runId, claimed.execution.sandboxToken);
        return claimed;
      });

      expect(execution.firewalls).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            kind: "builtin",
            name: "public-mcp",
            sourceId: publicConnectionId,
          }),
          expect.objectContaining({
            kind: "builtin",
            name: "manual-mcp",
            sourceId: firstManualId,
          }),
        ]),
      );

      const serializedExecution = JSON.stringify(execution);
      expect(serializedExecution).not.toContain(firstManualSecret);
      expect(serializedExecution).not.toContain(secondManualSecret);
      expect(execution.environment).not.toHaveProperty("MCP_API_KEY");
      expect(execution.secretConnectorMap ?? {}).not.toHaveProperty(
        "MCP_API_KEY",
      );
      expect(execution.secretConnectorMetadataMap ?? {}).not.toHaveProperty(
        "MCP_API_KEY",
      );

      const hint = await connectorWhisper(context, sandboxHeaders);
      expect(hint).toContain("okou mcp list --json");
      expect(execution.networkPolicies?.["manual-mcp"]).toMatchObject({
        unknownPolicy: "allow",
      });

      const mcpClient = setupApp({ context, routes: mcpConnectorsRoutes })(
        mcpConnectorsContract,
      );
      const firewallHeaders = {
        authorization: `Bearer ${execution.firewallToken}`,
      };
      const matchedManualMcp = {
        name: "manual-mcp",
        apiId: "api-0",
        connectorSlug: "manual-mcp" as const,
        sourceId: firstManualId,
        routingVariables: {},
      };
      const authHeaders = {
        Authorization: `Bearer ${secretTemplate("MCP_API_KEY")}`,
      };

      const [discovery, initialAuth, unrelatedMappingAuth] = await Promise.all([
        runOwned(() => {
          return accept(
            mcpClient.list({
              headers: {
                authorization: `Bearer ${okouTokenFromExecution(execution)}`,
              },
            }),
            [200],
          );
        }),
        runOwned(() => {
          return firewall.requestFirewallAuth(
            firewallHeaders,
            {
              authHeaders,
              matchedFirewall: matchedManualMcp,
            },
            [200],
          );
        }),
        runOwned(() => {
          return firewall.requestFirewallAuth(
            firewallHeaders,
            {
              authHeaders,
              matchedFirewall: matchedManualMcp,
              secretConnectorMap: { MCP_API_KEY: "openai" },
              secretConnectorMetadataMap: {
                MCP_API_KEY: {
                  sourceType: "connector",
                  sourceId: secondManualId,
                },
              },
            },
            [200],
          );
        }),
      ]);

      expect(discovery.status).toBe(200);
      expect(discovery.body.connectors).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            slug: "public-mcp",
            connectionId: publicConnectionId,
            runtimeAvailable: true,
          }),
          expect.objectContaining({
            slug: "manual-mcp",
            server: "primary",
            connectionId: secondManualId,
            runtimeAvailable: true,
          }),
        ]),
      );

      expect(initialAuth.status).toBe(200);
      if (!("headers" in initialAuth.body)) {
        throw new Error("Expected firewall auth headers");
      }
      expect(initialAuth.body.headers).toStrictEqual({
        Authorization: `Bearer ${firstManualSecret}`,
      });
      expect(initialAuth.body.expiresAt).toBe(
        Math.floor(fixedClockMs / 1000) + 30,
      );

      expect(unrelatedMappingAuth.status).toBe(200);
      if (!("headers" in unrelatedMappingAuth.body)) {
        throw new Error("Expected unrelated firewall auth headers");
      }
      expect(unrelatedMappingAuth.body.headers).toStrictEqual({
        Authorization: `Bearer ${firstManualSecret}`,
      });

      await runOwned(() => {
        return fixture.connectors.deleteBuiltinConnectorAccount(
          actor,
          "manual-mcp",
          firstManualId,
        );
      });

      const deletedAuth = await runOwned(() => {
        return firewall.requestFirewallAuth(
          firewallHeaders,
          {
            authHeaders,
            matchedFirewall: matchedManualMcp,
          },
          [424],
        );
      });
      expect(deletedAuth.status).toBe(424);
      if (!("error" in deletedAuth.body)) {
        throw new Error("Expected CONNECTOR_NOT_CONFIGURED error");
      }
      expect(deletedAuth.body.error.code).toBe("CONNECTOR_NOT_CONFIGURED");
    },
  );
});

describe("builtin MCP tool approvals", () => {
  const context = testContext();
  const actions = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const slug = "google-gmail-mcp";
  const { headers, target, prepareWorkspace, startTools } =
    createWorkspaceToolsFixture(context, slug);
  type ToolRun = Awaited<ReturnType<typeof startTools>>;
  const grants = setupApp({ context, routes: connectorPermissionsRoutes })(
    connectorPermissionsContract,
  );
  const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
    connectorCatalogContract,
  );
  const inventory = setupApp({ context, routes: runConnectorAccountRoutes })(
    runConnectorAccountsContract,
  );
  const audit = setupApp({ context, routes: auditEventsRoutes })(
    auditEventsContract,
  );
  const presets = [
    "create_draft",
    "create_filter",
    "get_draft",
    "trash_message",
    "trash_thread",
  ];

  async function requestGrant(run: ToolRun) {
    const { invoke, api, agent } = run;
    const call = {
      ...invoke,
      action: "call" as const,
      arguments: { id: "original" },
    };
    const local = await accept(
      api.tools({ headers: agent, body: call }),
      [200],
    );
    expect(local.body).toMatchObject({
      kind: "approval",
      source: "okou",
      verifyToolOn: "primary",
    });
    if (local.body.kind !== "approval") {
      throw new Error("Expected member authorization");
    }

    return { requestId: local.body.requestId, arguments: call.arguments };
  }

  function syncTools(
    run: ToolRun,
    selected: { slug: string; connectionId: string },
  ) {
    return createRunsApi(context).syncConnectorRuntime(run.runId, {
      targets: [
        {
          kind: "builtin",
          connectorSlug: selected.slug,
          sourceId: selected.connectionId,
        },
      ],
    });
  }

  async function resetGmail() {
    const saved = await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "replace",
          grants: [],
        },
      }),
      [200],
    );
    expect(saved.body.grants).toStrictEqual([]);
  }

  it("rejects oversized Gmail invocations and answers without consuming a pending confirmation", async () => {
    const run = await startTools(await prepareWorkspace());
    const { api, agent, threadId, invoke } = run;
    const question = "x".repeat(MCP_ELICITATION_MAX_MESSAGE_LENGTH);
    const call = {
      ...invoke,
      action: "call" as const,
      toolName: "get_draft",
      arguments: { id: "x".repeat(MCP_ELICITATION_MAX_INVOCATION_BYTES - 512) },
    };
    expect(Buffer.byteLength(JSON.stringify(call))).toBeLessThan(
      MCP_ELICITATION_MAX_INVOCATION_BYTES,
    );
    await accept(api.tools({ headers: agent, body: call }), [400]);
    const budget = MCP_ELICITATION_MAX_INVOCATION_BYTES / 2;
    const id = "x".repeat(
      budget - Buffer.byteLength(JSON.stringify({ id: "" })),
    );
    // The request can fit while the account binding and one-time token do not.
    const limit = MCP_ELICITATION_MAX_INVOCATION_BYTES;
    const oversized = await accept(
      run.confirm({ id }, call.toolName, question, limit - 1),
      [400],
    );
    expect(oversized.body.error.message).toContain("256 KiB");
    const atLimit = await accept(
      run.confirm({ id }, call.toolName, question, limit - 2048),
      [200],
    );
    if (
      atLimit.body.kind !== "approval" ||
      atLimit.body.source !== "provider"
    ) {
      throw new Error("Expected Google confirmation");
    }
    const questionForm = await accept(
      api.toolForm({
        headers,
        query: { threadId, requestId: atLimit.body.requestId },
      }),
      [200],
    );
    expect(questionForm.body.payload).toMatchObject({
      message: question,
      toolContext: expect.stringContaining("google-gmail-mcp · get_draft · "),
    });
    if (!("token" in questionForm.body)) {
      throw new Error("Expected a pending provider confirmation");
    }
    // An oversized answer cannot consume the form. A shorter one still works below.
    const tooLarge = await accept(
      api.answerToolForm({
        headers,
        body: {
          threadId,
          requestId: atLimit.body.requestId,
          token: questionForm.body.token,
          answer: {
            action: "accept",
            content: {
              approval_choice: "ALLOW_ONCE",
              label: "字".repeat(2000),
            },
          },
        },
      }),
      [400],
    );
    expect(tooLarge.body.error.message).toContain("256 KiB");
    const saved = await accept(
      actions.decide({
        headers,
        params: { actionId: new URL(atLimit.body.actionUrl).pathname.slice(9) },
        body: {
          choice: "respond",
          token: questionForm.body.token,
          answer: {
            action: "accept",
            content: { approval_choice: "ALLOW_ONCE" },
          },
        },
      }),
      [200],
    );
    expect(saved.body.status).toBe("approved");
  });

  it("binds Gmail confirmations to one invocation and expires the member grant at its deadline", async () => {
    const run = await startTools(await prepareWorkspace());
    const { api, agent, invoke, answer, saveAnswer, resume, threadId } = run;
    const local = await requestGrant(run);
    const query = { threadId, requestId: local.requestId };
    await joinAll([
      accept(api.toolForm({ headers: agent, query }), [403]),
      // The Run cannot answer a member confirmation via direct MCP continuation.
      accept(
        api.consumeElicitation({
          headers: agent,
          body: {
            requestId: query.requestId,
            binding: {
              connectionId: invoke.connectionId,
              connectorTarget: target,
              endpoint: "https://gmailmcp.googleapis.com/mcp/v1",
              toolName: invoke.toolName,
              protocolEra: "modern",
            },
            answer: { action: "accept", content: { duration: "always" } },
          },
        }),
        [404],
      ),
      accept(
        api.toolForm({ headers, query: { ...query, threadId: randomUUID() } }),
        [404],
      ),
      accept(
        api.tools({
          headers: agent,
          body: { ...invoke, action: "resume", requestId: query.requestId },
        }),
        [409],
      ),
    ]);
    const ready = await accept(
      answer(local.requestId, { duration: "1h" }),
      [200],
    );
    expect(ready.body).toMatchObject({
      kind: "ready",
      server: "primary",
      arguments: local.arguments,
    });
    const permitted = await run.firewallGmail(undefined, [200]);
    expect(permitted.body).toMatchObject({
      mcpAdmitted: true,
      headers: { Authorization: "Bearer gmail-access-token" },
    });
    const provider = await accept(run.confirm(local.arguments), [200]);
    expect(provider.body).toMatchObject({
      kind: "approval",
      source: "provider",
    });
    await accept(api.toolForm({ headers, query }), [404]);
    await accept(resume(local.requestId), [409]);
    if (provider.body.kind !== "approval") {
      throw new Error("Expected Google confirmation");
    }
    expect(
      (
        await accept(
          answer(provider.body.requestId, { approval_choice: "DENY_ONCE" }),
          [200],
        )
      ).body.kind,
    ).toBe("refused");
    await accept(resume(provider.body.requestId), [409]);
    const next = await accept(run.confirm(local.arguments), [200]);
    if (next.body.kind !== "approval" || next.body.source !== "provider") {
      throw new Error("Expected Google confirmation");
    }
    const { requestId } = next.body;
    // A free-text value that starts with "deny_" is not a refusal.
    const content = { approval_choice: "ALLOW_ONCE", label: "deny_list" };
    await saveAnswer(requestId, content, { verifyReplay: true });
    await accept(
      api.tools({
        headers: agent,
        body: {
          ...invoke,
          toolName: "get_draft",
          action: "resume",
          requestId,
        },
      }),
      [409],
    );
    const resumed = await accept(resume(requestId), [200]);
    expect(resumed.body).toMatchObject({
      kind: "ready",
      server: "primary",
      arguments: local.arguments,
      replay: {
        key: "decision",
        state: "provider-state",
        answer: { action: "accept", content },
      },
    });
    const continuation = {
      arguments: local.arguments,
      inputResponses: { decision: { action: "accept", content } },
      requestState: "provider-state",
    };
    // Only one of two identical requests can consume a member's provider answer.
    const send = () => {
      return run.firewallGmail(
        { ...continuation, confirmationId: requestId },
        [200, 403],
      );
    };
    const results = await joinAll([send(), send()]);
    expect(
      results
        .map((r) => {
          return r.status;
        })
        .sort(),
    ).toStrictEqual([200, 403]);
    await accept(
      api.toolForm({ headers, query: { threadId, requestId } }),
      [404],
    );
    await accept(resume(requestId), [409]);
    const another = await accept(run.confirm(local.arguments), [200]);
    if (another.body.kind !== "approval") {
      throw new Error("Expected a provider prompt");
    }
    await saveAnswer(another.body.requestId, content);
    await run.firewallGmail(
      {
        ...continuation,
        confirmationId: another.body.requestId,
        arguments: { id: "changed" },
      },
      [403],
    );
    await run.firewallGmail(
      { ...continuation, confirmationId: another.body.requestId },
      [200],
    );
    const grantedAgain = await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [
            { permission: "get_draft", action: "deny" },
            { permission: "create_label", action: "allow", expiresIn: "7d" },
          ],
        },
      }),
      [200],
    );
    const deadline = grantedAgain.body.grants[0]?.expiresAt;
    if (!deadline) {
      throw new Error("Expected a grant deadline");
    }
    const retained = await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [{ permission: "create_label", action: "allow" }],
        },
      }),
      [200],
    );
    expect(retained.body.grants).toStrictEqual(grantedAgain.body.grants);
    const history = await accept(
      audit.list({ headers, query: { action: "permission.changed" } }),
      [200],
    );
    expect(
      history.body.events.flatMap(({ details }) => {
        return (
          details.permissions?.filter((grant) => {
            return grant.expiresAt === deadline;
          }) ?? []
        );
      }),
    ).toStrictEqual([
      { permission: "create_label", action: "allow", expiresAt: deadline },
    ]);
    mockNow(Date.parse(deadline) - 1);
    const gmail = "https://gmailmcp.googleapis.com/mcp/v1";
    await expect(syncTools(run, invoke)).resolves.toMatchObject([
      {
        state: "available",
        nextSyncAt: deadline,
        networkPolicy: {
          mcpTools: {
            [gmail]: ["create_label", "trash_message", "trash_thread"],
          },
        },
      },
    ]);
    expect(
      (await accept(grants.get({ headers, query: target }), [200])).body.grants,
    ).toStrictEqual(grantedAgain.body.grants);
    mockNow(Date.parse(deadline));
    await expect(syncTools(run, invoke)).resolves.toMatchObject([
      {
        state: "available",
        networkPolicy: {
          mcpTools: { [gmail]: ["trash_message", "trash_thread"] },
        },
      },
    ]);
    expect(
      (await accept(grants.get({ headers, query: target }), [200])).body.grants,
    ).toStrictEqual([
      { permission: "create_label", action: "deny", expiresAt: null },
      { permission: "get_draft", action: "deny", expiresAt: null },
    ]);
    await resetGmail();
    const afterReset = await accept(
      catalog.permissions({ headers, params: { connectorSlug: slug } }),
      [200],
    );
    expect(
      afterReset.body.permissions.permissions.map(({ name }) => {
        return name;
      }),
    ).not.toContain("create_label");
    await accept(
      grants.apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [{ permission: "create_label", action: "allow" }],
        },
      }),
      [400],
    );
    clearMockNow();
  });

  it("keeps Gmail approvals valid across Notion grants and scopes shared HTTP and MCP tools to their server", async () => {
    const run = await startTools(await prepareWorkspace("notion"));
    const { api, agent, invoke, saveAnswer, answer, connectors } = run;
    const pendingGmail = await requestGrant(run);
    // Changing another connector must leave the pending Gmail form valid.
    const notion = connectors.find((item) => {
      return item.slug === "notion";
    });
    if (!notion) {
      throw new Error("Expected a Notion tool connector");
    }
    const account = { slug: notion.slug, connectionId: notion.connectionId };
    expect(connectors).toStrictEqual(
      expect.arrayContaining(
        ["notes", "tasks"].map((id) => {
          return expect.objectContaining({
            ...account,
            server: id,
            endpoint: "https://mcp.notion.com/" + id,
          });
        }),
      ),
    );
    const {
      body: { permissions },
    } = await accept(
      catalog.permissions({ headers, params: { connectorSlug: notion.slug } }),
      [200],
    );
    expect(
      permissions.permissions
        .map(({ name }) => {
          return name;
        })
        .sort(),
    ).toStrictEqual(["read_comment", "read_content", "read_page"]);
    expect(permissions.permissionCount).toBe(3);
    expect(permissions.supportsUnknownEndpoints).toBeUndefined();
    await expect(syncTools(run, account)).resolves.toMatchObject([
      {
        state: "available",
        networkPolicy: {
          deny: expect.arrayContaining(["read_page"]),
          mcpTools: {
            "https://mcp.notion.com/mcp": [],
            "https://mcp.notion.com/comments": ["read_comment"],
          },
        },
      },
    ]);
    await accept(
      api.tools({
        headers: agent,
        body: {
          ...account,
          connectionId: invoke.connectionId,
          action: "call",
          server: "pages",
          toolName: "read_page",
          arguments: {},
        },
      }),
      [404],
    );
    expect(connectors).toContainEqual(
      expect.objectContaining({
        ...account,
        server: "comments",
        toolPermissions: {
          presets: ["read_comment", "read_page"],
          allowed: ["read_comment"],
        },
      }),
    );
    await accept(
      grants.apply({
        headers,
        body: {
          target: notion.target,
          mode: "patch",
          grants: [
            { permission: "read_content", action: "deny" },
            { permission: "read_comment", action: "deny" },
            { permission: "__unknown__", action: "deny" },
          ],
        },
      }),
      [200],
    );
    const ambiguous = {
      ...account,
      action: "call" as const,
      toolName: "read_page",
      arguments: {},
    };
    await joinAll([
      accept(api.tools({ headers: agent, body: ambiguous }), [409]),
      accept(
        api.tools({ headers: agent, body: { ...ambiguous, toolName: "find" } }),
        [409],
      ),
      accept(
        api.tools({
          headers: agent,
          body: { ...ambiguous, server: "missing" },
        }),
        [404],
      ),
    ]);
    const readPage = { ...ambiguous, server: "pages" };
    const pending = await accept(
      api.tools({ headers: agent, body: readPage }),
      [200],
    );
    if (pending.body.kind !== "approval" || pending.body.source !== "okou") {
      throw new Error("Expected a member approval for read_page");
    }
    // The shared HTTP rule must refresh even before Chat resumes the tool.
    context.mocks.runnerControl.mockClear();
    const callback = await saveAnswer(
      pending.body.requestId,
      { duration: "always" },
      { verifyReplay: true },
    );
    expect(callback.message).toContain(
      `okou mcp call --elicitation-id ${pending.body.requestId} -- builtin:notion read_page`,
    );
    expect(
      context.mocks.runnerControl.mock.calls.filter(([action]) => {
        return action === "connector-runtime/wake";
      }),
    ).toStrictEqual([
      [
        "connector-runtime/wake",
        { runIds: [run.runId], targets: [notion.target] },
      ],
    ]);
    await expect(syncTools(run, account)).resolves.toMatchObject([
      {
        state: "available",
        networkPolicy: {
          allow: expect.arrayContaining(["read_page"]),
          deny: expect.arrayContaining(["read_content"]),
          mcpTools: {
            "https://mcp.notion.com/mcp": ["read_page"],
            "https://mcp.notion.com/comments": ["read_page"],
          },
        },
      },
    ]);
    const auth = await createFirewallApi(context).requestFirewallAuth(
      { authorization: "Bearer " + run.execution.firewallToken },
      {
        authHeaders: {
          Authorization: "Bearer " + secretTemplate("NOTION_TOKEN"),
        },
        secretConnectorMap: { NOTION_TOKEN: "notion" },
        secretConnectorMetadataMap: {
          NOTION_TOKEN: {
            sourceType: "connector",
            sourceId: notion.connectionId,
          },
        },
      },
      [200],
    );
    expect(auth.body).toMatchObject({
      headers: { Authorization: "Bearer notion-access-token" },
    });
    // Each direct transport resolves the selected account without relying
    // on a global environment alias supplied by the HTTP client.
    await joinAll(
      ["notes", "tasks"].map(async (id, index) => {
        const directAuth = await createFirewallApi(context).requestFirewallAuth(
          { authorization: "Bearer " + run.execution.firewallToken },
          {
            authHeaders: {
              Authorization: "Bearer " + secretTemplate("NOTION_TOKEN"),
            },
            matchedFirewall: {
              name: notion.slug,
              connectorSlug: notion.slug,
              sourceId: notion.connectionId,
              apiId: "api-" + (index + 2),
              base: "https://mcp.notion.com/" + id,
              routingVariables: {},
            },
          },
          [200],
        );
        expect(directAuth.body).toMatchObject({
          headers: { Authorization: "Bearer notion-access-token" },
        });
      }),
    );
    const otherRoute = await accept(
      api.tools({ headers: agent, body: { ...readPage, server: "comments" } }),
      [200],
    );
    expect(otherRoute.body).toMatchObject({
      kind: "ready",
      server: "comments",
    });
    const endpoint = "https://mcp.notion.com/comments";
    const authRequest = {
      authHeaders: { Authorization: "Token " + secretTemplate("NOTION_TOKEN") },
      matchedFirewall: {
        name: notion.slug,
        connectorSlug: notion.slug,
        sourceId: notion.connectionId,
        base: endpoint,
        apiId: "api-2",
        routingVariables: {},
      },
    };
    const host = { authorization: "Bearer " + run.execution.firewallToken };
    const firewall = createFirewallApi(context);
    await firewall.requestFirewallAuth(host, authRequest, [424]);
    const admission = await firewall.requestFirewallAuth(
      host,
      {
        ...authRequest,
        mcpRequest: { endpoint },
      },
      [200],
    );
    expect(admission.body).toMatchObject({
      mcpAdmitted: true,
      headers: { Authorization: "Token notion-access-token" },
    });
    await firewall.requestFirewallAuth(
      host,
      { ...authRequest, mcpRequest: { endpoint: endpoint + "?redirect" } },
      [403],
    );
    const updated = await accept(api.list({ headers: agent }), [200]);
    expect(updated.body.connectors).toContainEqual(
      expect.objectContaining({
        ...account,
        server: "pages",
        toolPermissions: { presets: ["read_page"], allowed: ["read_page"] },
      }),
    );
    const page = await accept(
      api.tools({
        headers: agent,
        body: {
          ...account,
          action: "resume",
          toolName: "read_page",
          requestId: pending.body.requestId,
        },
      }),
      [200],
    );
    expect(page.body).toMatchObject({
      kind: "ready",
      server: "pages",
      arguments: {},
    });

    // The shared name grants both routes, but a provider answer can resume
    // only on the server that requested it.
    const request = await accept(
      api.tools({
        headers: agent,
        body: {
          ...account,
          action: "confirm",
          server: "pages",
          toolName: "read_page",
          arguments: {},
          prompt: {
            key: "choice",
            payload: {
              v: 1,
              message: "Read the page?",
              requestedSchema: {
                type: "object",
                properties: {
                  approval_choice: {
                    type: "string",
                    enum: ["ALLOW_ONCE", "DENY_ONCE"],
                  },
                },
                required: ["approval_choice"],
              },
            },
          },
        },
      }),
      [200],
    );
    if (request.body.kind !== "approval") {
      throw new Error("Missing provider confirmation");
    }
    const confirmationId = request.body.requestId;
    const approvedContent = { approval_choice: "ALLOW_ONCE" };
    await saveAnswer(confirmationId, approvedContent);
    const operation = {
      confirmation: {
        name: "read_page",
        arguments: {},
        confirmationId,
        inputResponses: {
          choice: { action: "accept", content: approvedContent },
        },
      },
    };
    await firewall.requestFirewallAuth(
      host,
      { ...authRequest, mcpRequest: { endpoint, ...operation } },
      [403],
    );
    const pages = "https://mcp.notion.com/mcp";
    await firewall.requestFirewallAuth(
      host,
      {
        authHeaders: {
          Authorization: "Bearer " + secretTemplate("NOTION_TOKEN"),
        },
        matchedFirewall: {
          ...authRequest.matchedFirewall,
          base: pages,
          apiId: "api-4",
        },
        mcpRequest: { endpoint: pages, ...operation },
      },
      [200],
    );

    const ready = await accept(
      answer(pendingGmail.requestId, { duration: "1h" }),
      [200],
    );
    expect(ready.body).toMatchObject({
      kind: "ready",
      server: "primary",
      arguments: pendingGmail.arguments,
    });
    const [gmail, expanded] = await joinAll([
      accept(grants.get({ headers, query: target }), [200]),
      accept(
        inventory.list({ headers: agent, query: { include: "permissions" } }),
        [200],
      ),
    ]);
    expect(gmail.body.grants).toMatchObject([
      { permission: "create_label", action: "allow" },
    ]);
    const metadata = expanded.body.permissionMetadata;
    expect(metadata).toContainEqual(permissions);
    expect(
      metadata?.flatMap((detail) => {
        return detail.permissions.some(({ name }) => {
          return name === "create_label";
        })
          ? [detail.connectorSlug]
          : [];
      }),
    ).toStrictEqual([slug]);
    await resetGmail();
    expect(
      (await accept(grants.get({ headers, query: notion.target }), [200])).body
        .grants,
    ).toHaveLength(4);
    const restored = await accept(
      grants.apply({
        headers,
        body: { target: notion.target, mode: "replace", grants: [] },
      }),
      [200],
    );
    expect(restored.body.grants).toStrictEqual([]);
    await expect(syncTools(run, account)).resolves.toMatchObject([
      {
        state: "available",
        networkPolicy: {
          deny: expect.arrayContaining(["read_page"]),
          mcpTools: {
            "https://mcp.notion.com/mcp": [],
            "https://mcp.notion.com/comments": ["read_comment"],
          },
        },
      },
    ]);
    const again = await accept(
      api.tools({ headers: agent, body: readPage }),
      [200],
    );
    expect(again.body).toMatchObject({ kind: "approval", source: "okou" });
  });

  it("requires Team reverification for grants and isolates approvals across members and accounts", async () => {
    const run = await startTools(await prepareWorkspace("team"));
    expect(run.execution.platformEnvironment.OKOU_WORKSPACE_MCP_ONLY).toBe("1");
    const { api, actor, threadId, invoke, agent, answer, resume } = run;
    const detail = async () => {
      const response = await accept(
        catalog.permissions({
          headers,
          params: { connectorSlug: slug },
        }),
        [200],
      );
      return response.body.permissions;
    };
    // Personal permissions are scoped to this member.
    expect(
      (await detail()).permissions
        .map((tool) => {
          return tool.name;
        })
        .sort(),
    ).toStrictEqual(presets);
    const prompt = await accept(
      run.confirm({ id: "review" }, "get_draft"),
      [200],
    );
    if (prompt.body.kind !== "approval" || prompt.body.source !== "provider") {
      throw new Error("Expected Google confirmation");
    }
    const questionForm = await accept(
      api.toolForm({
        headers,
        query: { threadId, requestId: prompt.body.requestId },
      }),
      [200],
    );
    if (!("token" in questionForm.body)) {
      throw new Error("Expected a pending provider confirmation");
    }
    const result = await accept(
      api.tools({
        headers: agent,
        body: {
          ...invoke,
          action: "call",
          arguments: { id: "review" },
        },
      }),
      [200],
    );
    if (result.body.kind !== "approval") {
      throw new Error("Expected a permission request");
    }
    const query = { threadId, requestId: result.body.requestId };
    const grant = { slug: invoke.slug, toolName: invoke.toolName };
    for (const { requestId, actionUrl, source } of [prompt.body, result.body]) {
      const url = new URL(actionUrl);
      expect(url.pathname + url.search + url.hash).toMatch(
        /^\/actions\/[0-9a-f-]{36}$/u,
      );
      const parsed = await accept(
        actions.get({ headers, params: { actionId: url.pathname.slice(9) } }),
        [200],
      );
      expect(parsed.body).toMatchObject({
        threadId,
        request: {
          actionType: "mcp.elicitation",
          arguments: {
            elicitationId: requestId,
            payload: {
              v: 1,
              confirmation: "member",
              ...(source === "okou" ? { grant } : {}),
            },
          },
        },
      });
    }
    const form = await accept(api.toolForm({ headers, query }), [200]);
    if (!("token" in form.body)) {
      throw new Error("Expected an unanswered tool request");
    }
    expect(form.body.source).toBe("okou");
    expect(form.body.payload.grant).toStrictEqual(grant);
    expect(form.body.payload.message).toContain("all your accounts and chats");
    expect(JSON.stringify(form.body.payload)).not.toContain("review");
    expect(JSON.stringify(form.body.payload)).not.toContain(
      invoke.connectionId,
    );
    expect(form.body.payload.toolContext).toBeUndefined();
    const body = { ...query, token: form.body.token, grant };
    const approval = {
      ...body,
      answer: { action: "accept" as const, content: { duration: "always" } },
    };
    // Another tool can have exactly the same duration options.
    for (const other of [
      undefined,
      { ...grant, slug: "drive" },
      { ...grant, toolName: "create_filter" },
    ]) {
      await accept(
        api.answerToolForm({ headers, body: { ...approval, grant: other } }),
        [409],
      );
    }
    await accept(
      api.answerToolForm({
        headers,
        body: {
          threadId,
          requestId: prompt.body.requestId,
          token: questionForm.body.token,
          grant,
          answer: {
            action: "accept",
            content: { approval_choice: "ALLOW_ONCE" },
          },
        },
      }),
      [409],
    );
    // Both the member session and the matching one-time token are required.
    await accept(api.answerToolForm({ headers: agent, body: approval }), [403]);
    await accept(
      api.answerToolForm({
        headers,
        body: { ...approval, token: randomUUID() },
      }),
      [404],
    );
    const org = setupApp({ context, routes: orgReadRoutes })(orgContract);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      "org:admin",
    );
    await accept(
      org.setReverification({ headers, body: { enabled: true } }),
      [200],
    );
    const blocked = await accept(
      api.answerToolForm({ headers, body: approval }),
      [403],
    );
    expect(blocked.body.error.code).toBe("REVERIFICATION_REQUIRED");
    // The provider's question needs a member session but grants no access and skips reverification.
    const accepted = await accept(
      actions.decide({
        headers,
        params: { actionId: new URL(prompt.body.actionUrl).pathname.slice(9) },
        body: {
          choice: "respond",
          token: questionForm.body.token,
          answer: {
            action: "accept",
            content: { approval_choice: "ALLOW_ONCE" },
          },
        },
      }),
      [200],
    );
    expect(accepted.body.status).toBe("approved");
    const declined = await accept(
      actions.decide({
        headers,
        params: { actionId: new URL(result.body.actionUrl).pathname.slice(9) },
        body: {
          choice: "respond",
          token: form.body.token,
          answer: { action: "decline" },
        },
      }),
      [200],
    );
    expect(declined.body.status).toBe("denied");
    await accept(api.toolForm({ headers: agent, query }), [403]);
    const reopened = await accept(api.toolForm({ headers, query }), [200]);
    expect(reopened.body).toMatchObject({
      payload: form.body.payload,
      callback: { refused: true },
    });
    const resumed = await accept(
      api.tools({
        headers: agent,
        body: { ...invoke, action: "resume", requestId: query.requestId },
      }),
      [200],
    );
    expect(resumed.body.kind).toBe("refused");

    // A new request after verification can create a member-only permission.
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return {
          userId: actor.userId,
          orgId: actor.orgId,
          orgRole: "org:admin",
          has: ({ reverification }: { reverification: string }) => {
            return reverification === "moderate";
          },
        };
      },
    });
    const call = {
      ...invoke,
      action: "call" as const,
      arguments: { id: "member" },
    };
    const request = async () => {
      const { body } = await accept(
        api.tools({ headers: agent, body: call }),
        [200],
      );
      if (body.kind !== "approval" || body.source !== "okou") {
        throw new Error("Expected member approval");
      }
      const query = { threadId, requestId: body.requestId };
      const form = await accept(api.toolForm({ headers, query }), [200]);
      if (!("token" in form.body)) {
        throw new Error("Expected an unanswered form");
      }
      const { token } = form.body;
      const submit = (duration: string) => {
        return actions.decide({
          headers,
          params: { actionId: new URL(body.actionUrl).pathname.slice(9) },
          body: {
            choice: "respond",
            token,
            answer: { action: "accept", content: { duration } },
          },
        });
      };
      return { submit, requestId: body.requestId };
    };
    const local = await request();
    const earlierAccount = await request();
    expect(
      (await accept(grants.get({ headers, query: target }), [200])).body.grants,
    ).toStrictEqual([]);
    const at = now();
    mockNow(at);
    // Two submissions race. Only the accepted answer may set the duration.
    const results = await joinAll([local.submit("1h"), local.submit("24h")]);
    const winner = results.find((result) => {
      return result.status === 200;
    });
    expect(winner).toBeDefined();
    for (const response of results) {
      if (response.status === 200) {
        expect(response.body).toStrictEqual(winner?.body);
      } else {
        expect([404, 409]).toContain(response.status);
      }
    }
    const log = await accept(
      audit.list({ headers, query: { action: "verification.checked" } }),
      [200],
    );
    const decisions = log.body.events.map(({ details, outcome }) => {
      return [details.operation, outcome];
    });
    expect(decisions).toContainEqual(["connectorPermissions", "denied"]);
    expect(decisions).toContainEqual(["connectorPermissions", "success"]);
    const { body: snapshot } = await accept(
      grants.get({ headers, query: target }),
      [200],
    );
    const expiresAt = snapshot.grants[0]?.expiresAt;
    expect([
      new Date(at + 3_600_000).toISOString(),
      new Date(at + 86_400_000).toISOString(),
    ]).toContain(expiresAt);
    const ready = await accept(resume(local.requestId), [200]);
    expect(ready.body.kind).toBe("ready");
    const provider = await accept(run.confirm({ id: "review" }), [200]);
    if (
      provider.body.kind !== "approval" ||
      provider.body.source !== "provider"
    ) {
      throw new Error("Expected a Google confirmation");
    }
    const readRules = async () => {
      const response = await accept(
        inventory.list({ headers: agent, query: {} }),
        [200],
      );
      return response.body.permissionGrants;
    };
    const [saved, inventoryBefore] = await joinAll([
      accept(grants.get({ headers, query: target }), [200]),
      readRules(),
    ]);
    expect(saved.body.grants).toStrictEqual([
      {
        permission: invoke.toolName,
        action: "allow",
        expiresAt,
      },
    ]);
    expect(inventoryBefore).toStrictEqual([
      {
        target,
        permission: invoke.toolName,
        action: "allow",
        expiresAt,
      },
    ]);
    const summaryCount = async () => {
      const response = await accept(
        catalog.get({ headers, params: { connectorSlug: slug } }),
        [200],
      );
      return response.body.connector.permissionSummary.permissionCount;
    };
    const [personal, count, listing] = await joinAll([
      detail(),
      summaryCount(),
      accept(catalog.list({ headers }), [200]),
    ]);
    expect(count).toBe(presets.length + 1);
    expect(
      listing.body.connectors.find((entry) => {
        return entry.slug === slug;
      })?.permissionSummary.permissionCount,
    ).toBe(presets.length + 1);
    expect(
      personal.permissions
        .map((tool) => {
          return tool.name;
        })
        .sort(),
    ).toStrictEqual([...presets, invoke.toolName].sort());
    expect(personal.categories?.categories[invoke.toolName]).toBe("Other");

    // Turning off Team verification must not share the grant or the pending form.
    await accept(
      org.setReverification({ headers, body: { enabled: false } }),
      [200],
    );
    const second = { ...createBddApi(context).user(), orgId: actor.orgId };
    const workflows = createWorkflowsBddApi(context);
    await createConnectorBddApi(context).updateFeatureSwitches(second, {
      _googleOAuthRemediation: true,
    });
    mockGmailConnectorOAuth({
      subject: second.userId,
      email: second.email,
    });
    await workflows.connectConnector(second, slug);
    const sessions = createRouteMocks(context).clerk;
    sessions.session(second.userId, second.orgId, second.orgRole);
    const [other, otherCount] = await joinAll([detail(), summaryCount()]);
    expect(otherCount).toBe(presets.length);
    expect(other.permissions).not.toContainEqual(
      expect.objectContaining({ name: invoke.toolName }),
    );
    expect(other.categories?.categories).not.toHaveProperty(invoke.toolName);
    await accept(
      api.toolForm({
        headers,
        query: { threadId, requestId: provider.body.requestId },
      }),
      [404],
    );
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    // An additional account shares grants but cannot reuse an earlier approval.
    mockGmailConnectorOAuth({
      subject: randomUUID(),
      email: randomUUID() + "@example.test",
    });
    await workflows.connectConnector(actor, slug);
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    await accept(earlierAccount.submit("always"), [409]);
    await expect(readRules()).resolves.toStrictEqual(inventoryBefore);
    await accept(
      answer(provider.body.requestId, { approval_choice: "ALLOW_ONCE" }),
      [409],
    );
  });
});
