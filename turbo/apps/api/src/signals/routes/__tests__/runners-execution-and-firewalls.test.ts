import { randomUUID } from "node:crypto";
import { getRunnerModelProviderFirewalls } from "../../../lib/model-provider-firewalls";
import { runnersBuiltinFirewallCatalogContract } from "@okouai/api-contracts/contracts/runners";
import { AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME } from "@okouai/connectors/connector-catalog/artifacts/mcp-auth";
import { connectorCredentialPlaceholder } from "@okouai/connectors/firewall-metadata/credential-placeholder";
import {
  createRunnerRuntimeFirewallCatalog,
  projectRunnerConnectorFirewall,
  projectRunnerRuntimeFirewall,
} from "@okouai/connectors/firewall-metadata/runner-runtime-catalog";
import { describe, expect, it } from "vitest";
import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { API_TEST_CONNECTOR_CATALOG } from "../../../test-fixtures/connector-catalog";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { runnersRoutes } from "../runners";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import { secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { holdDownloadSigning } from "./helpers/hold-download-signing";
import { completePublicClaudeRun } from "./helpers/public-native-run";
import { publicRunOwner } from "./helpers/public-run-owner";

const NATIVE_CLAUDE_MODEL = "claude-fable-5-1";

function officialRunnerAuthHeaders() {
  return {
    authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
  };
}

function expectedRunnerFirewallCatalog() {
  return createRunnerRuntimeFirewallCatalog([
    ...API_TEST_CONNECTOR_CATALOG.connectors.flatMap((connector) => {
      const firewall = projectRunnerConnectorFirewall(connector);
      return firewall === null ? [] : [firewall];
    }),
    ...getRunnerModelProviderFirewalls().map(projectRunnerRuntimeFirewall),
  ]);
}

describe("Runner execution and builtin firewalls", () => {
  const context = testContext();
  const bdd = createBddApi(context);
  const runsApi = createRunsApi(context);
  const fixture = createChatEventsFixture(context);
  const builtinFirewallsApi = setupAppWithRoutes({
    context,
    routes: runnersRoutes,
  })(runnersBuiltinFirewallCatalogContract);

  async function dispatchChatRun(args: {
    readonly actor: ApiTestUser;
    readonly owner: ReturnType<typeof publicRunOwner>;
    readonly runnerGroup: string;
    readonly prompt: string;
    readonly threadId?: string;
    readonly model?: string | null;
  }) {
    const sent = await args.owner.run(() => {
      return fixture.chat.requestSendEvent(
        args.actor,
        {
          prompt: args.prompt,
          clientEventId: randomUUID(),
          ...(args.threadId === undefined ? {} : { threadId: args.threadId }),
          ...(args.model === undefined ? {} : { model: args.model }),
        },
        [201],
      );
    });
    if (sent.status !== 201) {
      throw new Error("Expected chat send to be accepted");
    }
    const execution = await runsApi.nextReceivedExecution(args.runnerGroup);
    args.owner.rememberExecution(execution.runId, execution.sandboxToken);
    return {
      runId: execution.runId,
      threadId: sent.body.threadId,
      execution,
    };
  }

  async function setupNativeBindingThread(options?: {
    readonly personalInstructionsAfterFirstDispatch?: string;
  }) {
    const actor = bdd.user();
    fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    fixture.chatCallbacks.disableVapid();
    mockClaudeCodeTokenEndpoint();
    const runnerGroupPromise = fixture.api.configureRunnerGroup();
    const owner = publicRunOwner(context, actor);

    const [runnerGroup] = await Promise.all([
      runnerGroupPromise,
      owner.run(async () => {
        await bdd.provisionWorkspace(actor);
        await Promise.all([
          bdd.completeOnboarding(actor),
          fixture.api.createPersonalModelProvider(actor, {
            type: "claude-code-oauth-token",
            secret: "bdd-personal-claude-token",
          }),
        ]);
      }),
    ]);

    const first = await dispatchChatRun({
      actor,
      owner,
      runnerGroup,
      model: NATIVE_CLAUDE_MODEL,
      prompt: "Initialize native Thread session",
    });
    const instructions = options?.personalInstructionsAfterFirstDispatch;
    await owner.run(async () => {
      await Promise.all([
        completePublicClaudeRun(
          context,
          { runId: first.runId, threadId: first.threadId },
          { authorization: `Bearer ${first.execution.sandboxToken}` },
          "Native session initialized",
        ),
        ...(instructions === undefined
          ? []
          : [bdd.updatePersonalInstructions(actor, instructions)]),
      ]);
    });

    return { actor, owner, runnerGroup, firstRun: first };
  }

  describe("Runner builtin firewall catalog", () => {
    it("runners-builtin-firewalls-003 publishes connector and model-provider builtin firewalls", async () => {
      const headers = officialRunnerAuthHeaders();
      const expectedCatalog = expectedRunnerFirewallCatalog();

      const resolved = await accept(
        builtinFirewallsApi.get({ headers }),
        [200],
      );

      expect(resolved.body.catalogDigest).toBe(expectedCatalog.catalogDigest);
      expect(resolved.body.catalogVersion).toBe(expectedCatalog.catalogVersion);
      expect(Object.keys(resolved.body.firewalls)).toStrictEqual(
        expect.arrayContaining([
          "github",
          "model-provider:claude-code-oauth-token",
          "model-provider:claude-code-oauth-usage",
        ]),
      );
      expect(resolved.body.firewalls.github?.name).toBe("github");
      expect(
        resolved.body.firewalls["model-provider:claude-code-oauth-token"]
          ?.apis[0],
      ).toStrictEqual({
        base: "https://api.anthropic.com/v1/messages",
        auth: {
          headers: {
            Authorization: `Bearer ${secretTemplate("CLAUDE_CODE_OAUTH_TOKEN")}`,
          },
        },
        permissions: [],
      });
      expect(
        resolved.body.firewalls["model-provider:claude-code-oauth-usage"]
          ?.apis[0],
      ).toStrictEqual({
        base: "https://api.anthropic.com/api/oauth/usage",
        auth: {
          headers: {
            Authorization: `Bearer ${secretTemplate("CLAUDE_CODE_OAUTH_TOKEN")}`,
          },
        },
        permissions: [
          {
            name: "claude-code:oauth-usage",
            rules: ["GET /"],
          },
        ],
      });
    });

    it("runners-builtin-firewalls-004 publishes the Codex OAuth backend API firewall to Runner", async () => {
      const resolved = await accept(
        builtinFirewallsApi.get({
          headers: officialRunnerAuthHeaders(),
        }),
        [200],
      );

      expect(
        resolved.body.firewalls["model-provider:codex-oauth-token"]?.apis,
      ).toStrictEqual([
        {
          base: "https://chatgpt.com/backend-api",
          auth: {
            headers: {
              Authorization: `Bearer ${secretTemplate("CHATGPT_ACCESS_TOKEN")}`,
              "ChatGPT-Account-ID": secretTemplate("CHATGPT_ACCOUNT_ID"),
            },
          },
          permissions: [
            {
              name: "codex:api",
              rules: [
                "GET /codex/responses",
                "POST /codex/responses",
                "GET /codex/models",
                "GET /wham/accounts/check",
                "GET /wham/usage",
              ],
            },
            {
              name: "codex:api-broad",
              rules: ["GET /{path*}", "POST /{path*}"],
            },
          ],
        },
        {
          base: "https://auth.openai.com",
          auth: { headers: {} },
          permissions: [],
        },
      ]);
    });

    it("runners-builtin-firewalls-008 serves the full generated builtin firewall catalog and supports ETag 304", async () => {
      const expectedCatalog = expectedRunnerFirewallCatalog();
      const resolved = await accept(
        builtinFirewallsApi.get({
          headers: officialRunnerAuthHeaders(),
        }),
        [200],
      );

      const parsed =
        runnersBuiltinFirewallCatalogContract.get.responses[200].parse(
          resolved.body,
        );
      expect(parsed.catalogDigest).toBe(expectedCatalog.catalogDigest);
      expect(parsed.catalogVersion).toBe(expectedCatalog.catalogVersion);
      expect(Object.keys(parsed.firewalls)).toStrictEqual(
        expectedCatalog.names,
      );
      expect(parsed.firewalls.github?.name).toBe("github");
      expect(
        parsed.firewalls["model-provider:claude-code-oauth-token"]?.apis[0],
      ).toStrictEqual({
        base: "https://api.anthropic.com/v1/messages",
        auth: {
          headers: {
            Authorization: `Bearer ${secretTemplate("CLAUDE_CODE_OAUTH_TOKEN")}`,
          },
        },
        permissions: [],
      });

      const etag = resolved.headers.get("etag");
      expect(etag).toBeTruthy();
      await accept(
        builtinFirewallsApi.get({
          headers: {
            ...officialRunnerAuthHeaders(),
            "if-none-match": etag ?? "",
          },
        }),
        [304],
      );
    });

    it("pf-170 publishes source-specific placeholders for authenticated MCP firewalls and omits them for public MCP", async () => {
      const resolved = await accept(
        builtinFirewallsApi.get({
          headers: officialRunnerAuthHeaders(),
        }),
        [200],
      );

      const oauthPlaceholder = connectorCredentialPlaceholder(
        "automatic-mcp-oauth",
        AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME,
      );
      const queryPlaceholder = connectorCredentialPlaceholder(
        "automatic-mcp-query",
        AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME,
      );
      expect(oauthPlaceholder).not.toBe(queryPlaceholder);
      expect(
        resolved.body.firewalls["automatic-mcp-oauth"]?.placeholders,
      ).toStrictEqual({
        [AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME]: oauthPlaceholder,
      });
      expect(
        resolved.body.firewalls["automatic-mcp-query"]?.placeholders,
      ).toStrictEqual({
        [AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME]: queryPlaceholder,
      });
      expect(resolved.body.firewalls["manual-mcp"]?.placeholders).toStrictEqual(
        {
          MCP_API_KEY: connectorCredentialPlaceholder(
            "manual-mcp",
            "MCP_API_KEY",
          ),
        },
      );
      expect(
        resolved.body.firewalls["public-mcp"]?.placeholders,
      ).toBeUndefined();
    });

    it("runners-builtin-firewalls-009 rejects CLI PAT authentication", async () => {
      const actor = bdd.user();
      const cli = await runsApi.createCliToken(actor);

      const rejected = await accept(
        builtinFirewallsApi.get({
          headers: { authorization: `Bearer ${cli.token}` },
        }),
        [401],
      );

      expect(rejected.body.error.code).toBe("UNAUTHORIZED");
    });
  });

  describe("Runner first-start Thread binding", () => {
    it(
      "runners-thread-binding-005 retains initialized native context after a failed outcome",
      { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
      async () => {
        const { actor, owner, runnerGroup, firstRun } =
          await setupNativeBindingThread();

        const second = await dispatchChatRun({
          actor,
          owner,
          runnerGroup,
          threadId: firstRun.threadId,
          prompt: "Second Run initializes a new native session before failing",
        });
        expect(second.execution.nativeContinuation).toMatchObject({
          sessionId: firstRun.threadId,
          generationRunId: firstRun.runId,
        });

        const secondHeaders = {
          authorization: `Bearer ${second.execution.sandboxToken}`,
        };
        const nextSessionId = `session-${randomUUID()}`;
        const initResponse = await owner.run(() => {
          return fixture.webhooks.requestAgentEvents(
            {
              runId: second.runId,
              events: [
                {
                  type: "system",
                  subtype: "init",
                  session_id: nextSessionId,
                  sequenceNumber: 0,
                },
              ],
            },
            secondHeaders,
            [200],
          );
        });
        expect(initResponse.status).toBe(200);

        const completeResponse = await owner.run(() => {
          return fixture.webhooks.requestAgentComplete(
            {
              runId: second.runId,
              exitCode: 1,
              error: "Execution failed after native initialization",
            },
            secondHeaders,
            [200],
          );
        });
        expect(completeResponse.status).toBe(200);
        await flushWaitUntilForTest();

        const third = await dispatchChatRun({
          actor,
          owner,
          runnerGroup,
          threadId: firstRun.threadId,
          prompt: "Resume native context after failed second Run",
        });
        expect(third.execution.nativeContinuation).toMatchObject({
          sessionId: nextSessionId,
          generationRunId: second.runId,
        });
      },
    );

    it(
      "runners-thread-binding-001 preserves native context when cancellation wins during execution preparation",
      { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
      async () => {
        const { actor, owner, runnerGroup, firstRun } =
          await setupNativeBindingThread({
            personalInstructionsAfterFirstDispatch: `Personal binding instructions ${randomUUID()}`,
          });

        const held = holdDownloadSigning(context);
        const cancelledClientEventId = randomUUID();
        const followUpSend = await owner.run(() => {
          return fixture.chat.requestSendEvent(
            actor,
            {
              threadId: firstRun.threadId,
              prompt: "Follow-up cancelled during execution preparation",
              clientEventId: cancelledClientEventId,
            },
            [201],
          );
        });
        expect(followUpSend.status).toBe(201);

        await held.waitForPending();

        const listed = await fixture.chat.listThreadEvents(
          actor,
          firstRun.threadId,
        );
        const pendingRunId = listed.events.find((event) => {
          return event.revokesEventId === cancelledClientEventId;
        })?.runId;
        if (!pendingRunId) {
          throw new Error("Expected follow-up send to admit a pending Run");
        }

        const beforeCancel = await fixture.api.readThreadRunOutcome(
          actor,
          firstRun.threadId,
          pendingRunId,
        );
        expect(beforeCancel.status).toBe("pending");

        const cancelResponse = await owner.run(() => {
          return fixture.api.requestCancelRun(actor, pendingRunId, [200]);
        });
        expect(cancelResponse.status).toBe(200);

        held.release();
        await flushWaitUntilForTest();

        expect(
          runsApi.receivedDispatches(runnerGroup).some((dispatch) => {
            return dispatch.executionContext.runId === pendingRunId;
          }),
        ).toBeFalsy();

        const [afterCancel, queue] = await Promise.all([
          fixture.api.readThreadRunOutcome(
            actor,
            firstRun.threadId,
            pendingRunId,
          ),
          fixture.api.readRunQueue(actor),
        ]);
        expect(afterCancel.status).toBe("cancelled");
        expect(queue.body.concurrency.active).toBe(0);

        const next = await dispatchChatRun({
          actor,
          owner,
          runnerGroup,
          threadId: firstRun.threadId,
          prompt: "Continue Thread after pre-dispatch cancel",
        });
        expect(next.execution.nativeContinuation).toMatchObject({
          sessionId: firstRun.threadId,
          generationRunId: firstRun.runId,
        });
      },
    );

    it(
      "runners-thread-binding-002 preserves the preceding native context when a waiting input is recalled",
      { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
      async () => {
        mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
        const { actor, owner, runnerGroup, firstRun } =
          await setupNativeBindingThread();

        const blocker = await dispatchChatRun({
          actor,
          owner,
          runnerGroup,
          model: NATIVE_CLAUDE_MODEL,
          prompt: "Occupy the single concurrent Run slot",
        });

        const waitingClientEventId = randomUUID();
        const waitingSend = await owner.run(() => {
          return fixture.chat.requestSendEvent(
            actor,
            {
              threadId: firstRun.threadId,
              prompt: "Waiting prompt to be recalled",
              clientEventId: waitingClientEventId,
            },
            [201],
          );
        });
        expect(waitingSend.status).toBe(201);
        await flushWaitUntilForTest();

        const recallSend = await owner.run(() => {
          return fixture.chat.requestSendEvent(
            actor,
            {
              threadId: firstRun.threadId,
              revokesEventId: waitingClientEventId,
              clientEventId: randomUUID(),
            },
            [201],
          );
        });
        expect(recallSend.status).toBe(201);
        await flushWaitUntilForTest();

        await owner.run(() => {
          return completePublicClaudeRun(
            context,
            { runId: blocker.runId, threadId: blocker.threadId },
            { authorization: `Bearer ${blocker.execution.sandboxToken}` },
            "Blocker completed",
          );
        });

        const next = await dispatchChatRun({
          actor,
          owner,
          runnerGroup,
          threadId: firstRun.threadId,
          prompt: "Continue Thread after recalling waiting input",
        });
        expect(next.execution.nativeContinuation).toMatchObject({
          sessionId: firstRun.threadId,
          generationRunId: firstRun.runId,
        });
      },
    );
  });
});
