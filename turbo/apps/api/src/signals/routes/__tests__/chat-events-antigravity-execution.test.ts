import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE } from "@okouai/api-contracts/contracts/errors";
import {
  DISABLED_PAID_TOOLS_ENV_VAR,
  ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR,
  ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR,
} from "@okouai/api-contracts/contracts/paid-tools";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import {
  CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH,
  runnersSteerContract,
} from "@okouai/api-contracts/contracts/runners";
import { slackEventsContract } from "@okouai/api-contracts/contracts/slack-events";
import { slackInteractiveContract } from "@okouai/api-contracts/contracts/slack-interactive";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { VOICE_TRANSCRIPTION_MODEL } from "@okouai/api-contracts/contracts/voice-clips";
import { webhookTelemetryContract } from "@okouai/api-contracts/contracts/webhooks";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { beforeEach, describe, expect, it } from "vitest";
import { array, object, string, unknown as zUnknown } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { antigravityDeviceAuthRoutes } from "../model-provider-device-auth";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meModelProvidersListRoutes } from "../me-model-providers-list";
import { runnersRoutes } from "../runners";
import { slackEventsRoutes } from "../slack-events";
import { slackInteractiveRoutes } from "../slack-interactive";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { deliverOrganizationCreated } from "./helpers/api-bdd-webhooks";
import {
  CODEX_WEB_IMAGE_UPLOAD_PROMPT_SNIPPET,
  createChatEventsFixture,
  executionEnvironment,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import {
  deleteFeatureSwitchesForUser,
  updateFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import { setPaidToolDisabled } from "./helpers/paid-tools";
import { publicRunOwner } from "./helpers/public-run-owner";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";
import { mockSecretKmsHttp } from "./helpers/secret-kms-http";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";
import {
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";

const context = testContext();
const fixture = createChatEventsFixture(context);
const firewall = createFirewallApi(context);
const TOKEN_URL = "https://oauth2.googleapis.com/token";
const LOAD_CODE_ASSIST_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:loadCodeAssist$/;
const RETRIEVE_USER_QUOTA_SUMMARY_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:retrieveUserQuotaSummary$/;

const antigravityDeviceAuthApi = setupApp({
  context,
  routes: antigravityDeviceAuthRoutes,
})(antigravityDeviceAuthContract);
const runnersSteerApi = setupApp({
  context,
  routes: runnersRoutes,
})(runnersSteerContract);
const webhooksAgentTelemetryApi = setupApp({
  context,
  routes: webhooksAgentHealthUsageTelemetryRoutes,
})(webhookTelemetryContract);

/** Google issues the sign-in grant once and a fresh access token per run. */
function mockGoogle() {
  const refreshes: URLSearchParams[] = [];
  server.use(
    http.post(TOKEN_URL, async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (form.get("grant_type") === "refresh_token") {
        refreshes.push(form);
        return HttpResponse.json({
          access_token: "test-google-run-access",
          expires_in: 3599,
          token_type: "Bearer",
        });
      }
      return HttpResponse.json({
        access_token: "test-google-sign-in-access",
        refresh_token: "test-google-refresh",
        expires_in: 3599,
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/cclog https://www.googleapis.com/auth/experimentsandconfigs https://www.googleapis.com/auth/aicode",
      });
    }),
    http.get("https://www.googleapis.com/oauth2/v1/userinfo", () => {
      return HttpResponse.json({ id: "4242", email: "pilot@gmail.com" });
    }),
    http.post(LOAD_CODE_ASSIST_URL, () => {
      return HttpResponse.json({
        cloudaicompanionProject: "agy-project-1",
        currentTier: { id: "standard-tier", name: "Standard" },
        paidTier: { id: "g1-pro-tier", name: "Google AI Pro" },
      });
    }),
    http.post(RETRIEVE_USER_QUOTA_SUMMARY_URL, () => {
      return HttpResponse.json({
        groups: [
          {
            displayName: "Gemini",
            buckets: [
              {
                bucketId: "gemini-5h-primary",
                window: "5h",
                remainingFraction: 0.8,
                resetTime: "2026-12-08T00:00:00Z",
              },
            ],
          },
        ],
      });
    }),
  );
  return refreshes;
}

async function connectGoogleAccount(
  orgId: string,
  userId: string,
  options: {
    readonly mode?: "add" | "reconnect";
    readonly modelProviderId?: string;
  } = {},
): Promise<string> {
  createRouteMocks(context).clerk.session(userId, orgId);
  const headers = { authorization: "Bearer clerk-session" };
  const started = await accept(
    antigravityDeviceAuthApi.start({
      headers,
      body: {
        ...(options.mode ? { mode: options.mode } : {}),
        ...(options.modelProviderId
          ? { modelProviderId: options.modelProviderId }
          : {}),
      },
    }),
    [200],
  );
  const state = new URL(started.body.browserUrl).searchParams.get("state");
  const redirect = new URL("http://localhost:51121/oauth-callback");
  redirect.searchParams.set("state", state ?? "");
  redirect.searchParams.set("code", "4/0AeaYSHB-code");
  const completed = await accept(
    antigravityDeviceAuthApi.complete({
      headers,
      body: {
        sessionToken: started.body.sessionToken,
        authorizationCode: redirect.toString(),
      },
    }),
    [200],
  );
  return completed.body.provider.id;
}

function prepareAntigravityMember(
  options: { readonly afterRuns?: () => Promise<void> } = {},
) {
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", "agy-client.example");
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", "agy-client-secret");
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
  const refreshes = mockGoogle();
  const storage = fixture.chatCallbacks.acceptChatObjectStorage();
  fixture.api.acceptStorageDownloads();
  fixture.api.acceptTelemetryIngest();
  fixture.chatCallbacks.disableVapid();
  const actor = fixture.bdd.user({
    orgId: createUniqueStaffOrgIdFixture(),
  });
  const orgId = requireOrgId(actor);
  const owner = publicRunOwner(context, actor, {
    afterRuns: async () => {
      await options.afterRuns?.();
      await deleteFeatureSwitchesForUser(context, { ...actor, orgId });
    },
  });
  let connectedAccountId = "";
  const provision = async () => {
    const periodEnd = nowDate();
    periodEnd.setTime(now() + 30 * 24 * 60 * 60 * 1000);
    // The paid invoice uses the Stripe customer provisioned by organization.created.
    await deliverOrganizationCreated(context, actor);
    const [runnerGroup] = await Promise.all([
      fixture.api.configureRunnerGroup(),
      postSubscriptionInvoicePaid(context.signal, {
        orgId,
        userId: actor.userId,
        tier: "pro",
        customerId: apiTestStripeCustomerId(orgId),
        subscriptionId: generatedStripeSubscriptionId(),
        currentPeriodEnd: periodEnd,
      }),
      (async () => {
        await updateFeatureSwitchesForUser(
          context,
          { ...actor, orgId },
          { [FeatureSwitchKey.GeminiAntigravity]: true },
        );
        connectedAccountId = await connectGoogleAccount(orgId, actor.userId);
      })(),
    ]);
    return runnerGroup;
  };
  return {
    actor,
    orgId,
    owner,
    provision,
    refreshes,
    storage,
    accountId: () => {
      if (!connectedAccountId) {
        throw new Error(
          "Expected provision() to connect the Google AI account",
        );
      }
      return connectedAccountId;
    },
  };
}

describe("Antigravity execution", () => {
  beforeEach(mockSecretKmsHttp);

  it(
    "pf-049 launches agy with the selected model and a freshly minted credential",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, orgId, owner, provision, refreshes } =
        prepareAntigravityMember();
      await owner.run(async () => {
        await provision();
        await updateFeatureSwitchesForUser(
          context,
          { ...actor, orgId },
          {
            [FeatureSwitchKey.GeminiAntigravity]: false,
          },
        );
        const run = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "say hello from Gemini",
          runOptions: { reasoningEffort: "high" },
        });
        const { execution, sandboxHeaders } = await fixture.runExecution(
          run.runId,
        );
        owner.rememberExecution(run.runId, execution.sandboxToken);

        expect(execution.cliAgentType).toBe("antigravity");
        expect(execution.piModelConfig).toBeUndefined();
        const systemPrompt = execution.appendSystemPrompt ?? "";
        expect(systemPrompt).toContain(CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH);
        expect(systemPrompt).toContain("# Antigravity Runtime Overrides");
        expect(systemPrompt).toContain("<appDataDir>/brain/");
        expect(systemPrompt).toContain("ArtifactMetadata");
        expect(systemPrompt).toContain("file://");
        expect(systemPrompt).toContain("/artifact");
        expect(systemPrompt).toContain("active integration's `upload-file`");
        expect(systemPrompt).toContain("okou host");
        expect(
          systemPrompt.indexOf("# Antigravity Runtime Overrides"),
        ).toBeLessThan(systemPrompt.indexOf("# Restricted Explicit Content"));
        expect(systemPrompt).not.toContain(
          CODEX_WEB_IMAGE_UPLOAD_PROMPT_SNIPPET,
        );
        const environment = executionEnvironment(execution);
        expect(environment).toMatchObject({
          OKOU_ANTIGRAVITY_MODEL: "gemini-4-neon",
          OKOU_REASONING_EFFORT: "high",
        });
        expect(refreshes).toHaveLength(0);
        expect(JSON.stringify(execution)).not.toContain("test-google-refresh");
        expect(execution.secretConnectorMetadataMap ?? {}).toStrictEqual({});
        expect(execution.subscriptionUsageIdentity).toStrictEqual({
          userId: actor.userId,
          orgId,
          providerType: "antigravity",
          accountId: expect.any(String),
        });
        expect(
          execution.subscriptionUsageIdentity?.accountId?.length,
        ).toBeGreaterThan(0);
        expect(execution.firewalls).toContainEqual({
          kind: "builtin",
          name: "model-provider:antigravity",
        });
        expect(
          execution.networkPolicies?.["model-provider:antigravity"],
        ).toStrictEqual({
          allow: ["antigravity:cloud-code", "antigravity:userinfo"],
          deny: [
            "antigravity:quota-summary",
            "antigravity:cloud-code-extended",
            "antigravity:aicode-shadow",
          ],
          ask: [],
          unknownPolicy: "deny",
        });
        const firewallAuth = await firewall.requestFirewallAuth(
          { authorization: `Bearer ${execution.firewallToken}` },
          {
            authHeaders: {
              Authorization: `Bearer ${secretTemplate("ANTIGRAVITY_ACCESS_TOKEN")}`,
            },
          },
          [200],
        );
        expect(firewallAuth.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-sign-in-access" },
          refreshedConnectors: [],
        });
        expect(refreshes).toHaveLength(0);

        const forcedFirewallAuth = await firewall.requestFirewallAuth(
          { authorization: `Bearer ${execution.firewallToken}` },
          {
            authHeaders: {
              Authorization: `Bearer ${secretTemplate("ANTIGRAVITY_ACCESS_TOKEN")}`,
            },
            forceRefresh: true,
          },
          [200],
        );
        expect(forcedFirewallAuth.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-run-access" },
          refreshedConnectors: ["antigravity"],
        });
        expect(Object.fromEntries(refreshes[0] ?? [])).toMatchObject({
          grant_type: "refresh_token",
          refresh_token: "test-google-refresh",
          client_id: "agy-client.example",
          client_secret: "agy-client-secret",
        });

        const telemetryTs = nowDate().toISOString();
        const antigravityTelemetry = await accept(
          webhooksAgentTelemetryApi.send({
            headers: sandboxHeaders,
            body: {
              runId: run.runId,
              sandboxOperations: [
                {
                  ts: telemetryTs,
                  action_type: "cli_execution",
                  duration_ms: 120,
                  success: true,
                },
                {
                  ts: telemetryTs,
                  action_type: "agent_execute",
                  duration_ms: 250,
                  success: true,
                },
              ],
            },
          }),
          [200],
        );
        expect(antigravityTelemetry.body).toStrictEqual({
          success: true,
          id: run.runId,
        });

        const memory = execution.startupInputs.memory;
        if (!memory) {
          throw new Error("Expected member Memory for Antigravity Run");
        }
        for (let attempt = 0; attempt < 2; attempt += 1) {
          const completed = await fixture.webhooks.requestAgentComplete(
            {
              runId: run.runId,
              exitCode: 0,
              completion: {
                cliAgentType: "antigravity",
                cliAgentSessionId: `antigravity-memory-${run.runId}`,
                cliAgentSessionHistoryDisposition: "native_only",
                storageOutputs: [
                  {
                    name: "memory",
                    version: memory.versionId,
                    ...(memory.missingRootPolicy === undefined
                      ? {}
                      : { missingRootPolicy: memory.missingRootPolicy }),
                  },
                ],
              },
            },
            sandboxHeaders,
            [200],
          );
          expect(completed.body).toStrictEqual({
            success: true,
            status: "completed",
          });
        }
      });
    },
  );

  it(
    "pf-169 projects unified okou transcribe voice prompts across initial and steered antigravity inputs",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const privateBucket = env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
      if (!privateBucket) {
        throw new Error("Expected R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
      }
      const { actor, owner, provision, storage } = prepareAntigravityMember();
      await owner.run(async () => {
        await provision();
        const uploadVoiceClip = async (filename: string, payload: string) => {
          const bytes = Buffer.from(payload, "utf8");
          const prepared = await fixture.chat.prepareUpload(actor, {
            filename,
            contentType: "audio/wav",
            size: bytes.byteLength,
          });
          storage.addObject({
            bucket: privateBucket,
            key: `private-artifacts/${prepared.id}/${filename}`,
            body: bytes,
            contentType: "audio/wav",
            size: bytes.byteLength,
          });
          await fixture.chat.completeUpload(actor, { id: prepared.id });
          return prepared.id;
        };

        const [initialClipId, steerClipId] = await Promise.all([
          uploadVoiceClip("initial-note.wav", "RIFF-initial-voice-clip"),
          uploadVoiceClip("followup-note.wav", "RIFF-followup-voice-clip"),
        ]);

        const run = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "[Voice message: 1 clips]",
          userMessage: {
            version: 1,
            parts: [{ type: "voice", clips: [{ fileId: initialClipId }] }],
          },
        });
        const { execution } = await fixture.runExecution(run.runId);
        owner.rememberExecution(run.runId, execution.sandboxToken);

        expect(execution.cliAgentType).toBe("antigravity");

        expect(execution.voice?.fileIds).toStrictEqual([initialClipId]);
        expect(execution.prompt).toContain(execution.voice?.transcribePrompt);
        expect(execution.prompt).toContain(
          "[Voice message] The user spoke this part of their message to you. Run the command below before sending any visible reply or progress update to get their message in recording order.",
        );
        expect(execution.prompt).toContain(
          `okou transcribe ${VOICE_TRANSCRIPTION_MODEL} --file-id ${initialClipId}`,
        );

        const steeredSend = await fixture.chat.requestSendEvent(
          actor,
          {
            threadId: run.threadId,
            prompt: "[Voice message: 1 clips]",
            clientEventId: randomUUID(),
            hasTextContent: true,
            userMessage: {
              version: 1,
              parts: [{ type: "voice", clips: [{ fileId: steerClipId }] }],
            },
          },
          [201],
        );
        expect(steeredSend.status).toBe(201);

        const nextSteer = await accept(
          runnersSteerApi.next({
            headers: { authorization: `Bearer ${execution.sandboxToken}` },
            params: { runId: run.runId },
          }),
          [200],
        );
        const steeredInput = nextSteer.body.input;
        expect(steeredInput).toBeDefined();
        const steeredPrompt = steeredInput?.prompt ?? "";
        expect(steeredPrompt).toContain(
          "[Voice message] The user spoke this part of their message to you. Run the command below before sending any visible reply or progress update to get their message in recording order.",
        );
        expect(steeredPrompt).toContain(
          `okou transcribe ${VOICE_TRANSCRIPTION_MODEL} --file-id ${steerClipId}`,
        );
        if (steeredInput) {
          await accept(
            runnersSteerApi.steered({
              headers: { authorization: `Bearer ${execution.sandboxToken}` },
              params: { runId: run.runId, eventId: steeredInput.eventId },
              body: {},
            }),
            [200],
          );
        }
      });
    },
  );
  it(
    "pf-273 groups interleaved clips in one leading voice block before the ordered text during steering",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const bucket = env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
      if (!bucket) {
        throw new Error("Expected the private audio upload bucket");
      }
      const { actor, owner, provision, storage } = prepareAntigravityMember();
      await owner.run(async () => {
        await provision();
        async function upload(name: string, uploadBucket: string) {
          const filename = `${name}.wav`;
          const bytes = Buffer.from(`RIFF-${name}`);
          const prepared = await fixture.chat.prepareUpload(actor, {
            filename,
            contentType: "audio/wav",
            size: bytes.byteLength,
          });
          storage.addObject({
            bucket: uploadBucket,
            key: `private-artifacts/${prepared.id}/${filename}`,
            contentType: "audio/wav",
            size: bytes.byteLength,
            body: bytes,
          });
          await fixture.chat.completeUpload(actor, { id: prepared.id });
          return prepared.id;
        }
        const [run, first, second] = await Promise.all([
          fixture.sendChatRun(actor, {
            model: "gemini-4-neon",
            prompt: "Prepare the meeting notes",
          }),
          upload("morning", bucket),
          upload("afternoon", bucket),
        ]);
        const { execution } = await fixture.runExecution(run.runId);
        owner.rememberExecution(run.runId, execution.sandboxToken);
        expect(execution.cliAgentType).toBe("antigravity");
        const sent = await fixture.chat.requestSendEvent(
          actor,
          {
            threadId: run.threadId,
            prompt: "Add the morning brief and the afternoon agenda",
            clientEventId: randomUUID(),
            hasTextContent: true,
            userMessage: {
              version: 1,
              parts: [
                { type: "text", text: "Add the morning brief" },
                { type: "voice", clips: [{ fileId: first }] },
                { type: "text", text: "and the afternoon agenda" },
                { type: "voice", clips: [{ fileId: second }] },
              ],
            },
          },
          [201],
        );
        expect(sent.status).toBe(201);
        const headers = { authorization: `Bearer ${execution.sandboxToken}` };
        const steer = await accept(
          runnersSteerApi.next({ headers, params: { runId: run.runId } }),
          [200],
        );
        const input = steer.body.input;
        if (!input?.eventId) {
          throw new Error("The Runner should receive a steerable voice input");
        }
        expect(input.prompt.match(/\[Voice message\]/gu)).toHaveLength(1);
        expect(input.prompt).toMatch(/^\[Voice message\]/u);
        const command = `okou transcribe ${VOICE_TRANSCRIPTION_MODEL} --file-id ${first} --file-id ${second}`;
        expect(input.voice?.fileIds).toStrictEqual([first, second]);
        expect(input.voice?.transcribePrompt).toContain(command);
        expect(input.prompt).toContain(command);
        expect(input.prompt.indexOf(command)).toBeLessThan(
          input.prompt.indexOf("Add the morning brief"),
        );
        expect(input.prompt.indexOf("Add the morning brief")).toBeLessThan(
          input.prompt.indexOf("and the afternoon agenda"),
        );
        await accept(
          runnersSteerApi.steered({
            headers,
            params: { runId: run.runId, eventId: input.eventId },
            body: {},
          }),
          [200],
        );
      });
    },
  );

  it(
    "delivers surface-neutral Antigravity runtime overrides on Slack and omits them on non-Antigravity runs",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const slack = createPublicSlackOrgApi(context);
      const installedWorkspaceIds = new Set<string>();
      const { actor, orgId, owner, provision } = prepareAntigravityMember({
        afterRuns: async () => {
          for (const workspaceId of installedWorkspaceIds) {
            await slack.uninstallWorkspace(workspaceId);
          }
        },
      });
      await owner.run(async () => {
        const runnerGroup = await provision();
        const installed = await slack.installOrg({
          actor,
          withConnection: true,
        });
        installedWorkspaceIds.add(installed.slackWorkspaceId);
        createRouteMocks(context).clerk.session(actor.userId, orgId);
        await accept(
          setupApp({ context, routes: userModelPreferenceRoutes })(
            userModelPreferenceContract,
          ).update({
            headers: { authorization: "Bearer clerk-session" },
            body: { selectedModel: "gemini-4-neon", serviceTier: null },
          }),
          [200],
        );

        const timestamp = String(Math.floor(now() / 1000));
        const body = JSON.stringify({
          type: "event_callback",
          team_id: installed.slackWorkspaceId,
          event_id: `Ev${randomUUID().replaceAll("-", "")}`,
          event: {
            type: "app_mention",
            user: installed.slackUserId,
            channel: "C012ANTIGRAVITY",
            ts: `${timestamp}.000001`,
            text: "<@UBOT> Summarize the report and share the chart",
          },
        });
        await accept(
          setupApp({ context, routes: slackEventsRoutes })(
            slackEventsContract,
          ).post({
            body,
            extraHeaders: {
              "content-type": "application/json",
              ...createBddIntegrationApi(context).signedSlackIngressHeaders(
                body,
                timestamp,
              ),
            },
          }),
          [200],
        );

        const slackExecution =
          await createRunsApi(context).nextReceivedExecution(runnerGroup);
        owner.rememberExecution(
          slackExecution.runId,
          slackExecution.sandboxToken,
        );
        expect(slackExecution.cliAgentType).toBe("antigravity");
        const slackPrompt = slackExecution.appendSystemPrompt ?? "";
        const overridesStart = slackPrompt.indexOf(
          "# Antigravity Runtime Overrides",
        );
        const policyStart = slackPrompt.indexOf(
          "# Restricted Explicit Content",
        );
        expect(overridesStart).toBeGreaterThanOrEqual(0);
        expect(overridesStart).toBeLessThan(policyStart);
        const overridesSection = slackPrompt.slice(overridesStart, policyStart);
        expect(overridesSection).toContain(
          "active integration's `upload-file`",
        );
        expect(overridesSection).not.toContain("okou web upload-file");
        expect(slackExecution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
          "okou slack upload-file",
        );
        expect(slackPrompt).not.toContain(
          CODEX_WEB_IMAGE_UPLOAD_PROMPT_SNIPPET,
        );

        const nonAntigravityRun = await fixture.sendChatRun(actor, {
          model: "auto",
          prompt: "Confirm non-Antigravity prompts omit Antigravity overrides",
        });
        const {
          execution: nonAntigravityExecution,
          sandboxHeaders: nonAntigravitySandboxHeaders,
        } = await fixture.runExecution(nonAntigravityRun.runId);
        owner.rememberExecution(
          nonAntigravityRun.runId,
          nonAntigravityExecution.sandboxToken,
        );
        expect(nonAntigravityExecution.cliAgentType).not.toBe("antigravity");
        expect(nonAntigravityExecution.appendSystemPrompt ?? "").not.toContain(
          "# Antigravity Runtime Overrides",
        );

        const builtInTelemetry = await accept(
          webhooksAgentTelemetryApi.send({
            headers: nonAntigravitySandboxHeaders,
            body: {
              runId: nonAntigravityRun.runId,
              sandboxOperations: [
                {
                  ts: nowDate().toISOString(),
                  action_type: "cli_execution",
                  duration_ms: 95,
                  success: true,
                },
              ],
            },
          }),
          [200],
        );
        expect(builtInTelemetry.body).toStrictEqual({
          success: true,
          id: nonAntigravityRun.runId,
        });
      });
    },
  );

  it(
    "returns reconnect_required on invalid_grant and persisted needsReconnect, retries transient 503 once, bounds 429 and timeout without marking reconnect, and retains reconnect_required until completion",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, orgId, owner, provision } = prepareAntigravityMember();
      await owner.run(async () => {
        await provision();
        const run = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "check reconnect handling",
        });
        const { execution } = await fixture.runExecution(run.runId);
        owner.rememberExecution(run.runId, execution.sandboxToken);

        let refreshBehavior:
          "recover-after-503" | "503" | "429" | "timeout" | "invalid_grant" =
          "recover-after-503";
        let refreshCalls = 0;
        let transientRecoveryCalls = 0;
        let timeoutDeadline: AbortController | undefined;
        server.use(
          http.post(TOKEN_URL, async ({ request }) => {
            const form = new URLSearchParams(await request.text());
            if (form.get("grant_type") !== "refresh_token") {
              return new HttpResponse(null, { status: 400 });
            }
            refreshCalls += 1;
            if (refreshBehavior === "recover-after-503") {
              transientRecoveryCalls += 1;
              if (transientRecoveryCalls === 1) {
                return new HttpResponse("service unavailable", { status: 503 });
              }
              return HttpResponse.json({
                access_token: "recovered-after-503",
                expires_in: 3599,
                token_type: "Bearer",
              });
            }
            if (refreshBehavior === "503") {
              return new HttpResponse("service unavailable", { status: 503 });
            }
            if (refreshBehavior === "429") {
              return HttpResponse.json(
                { error: "rate_limit_exceeded" },
                { status: 429 },
              );
            }
            if (refreshBehavior === "timeout") {
              const deadline = timeoutDeadline;
              timeoutDeadline = undefined;
              context.mocks.abortSignal.timeout.mockReset();
              deadline?.abort(
                new DOMException("Google refresh timeout", "TimeoutError"),
              );
              expect(request.signal.aborted).toBeTruthy();
              return HttpResponse.json({
                access_token: "must-not-succeed-after-timeout",
                expires_in: 3599,
                token_type: "Bearer",
              });
            }
            return HttpResponse.json(
              { error: "invalid_grant" },
              { status: 400 },
            );
          }),
        );

        const firewallHeaders = {
          authorization: `Bearer ${execution.firewallToken}`,
        };
        const firewallBody = {
          authHeaders: {
            Authorization: `Bearer ${secretTemplate("ANTIGRAVITY_ACCESS_TOKEN")}`,
          },
        };
        const forcedBody = { ...firewallBody, forceRefresh: true };

        // Transient 503 on attempt 1 recovers on attempt 2.
        const recovered = await firewall.requestFirewallAuth(
          firewallHeaders,
          forcedBody,
          [200],
        );
        expect(recovered.body).toMatchObject({
          headers: { Authorization: "Bearer recovered-after-503" },
          refreshedConnectors: ["antigravity"],
        });
        expect(refreshCalls).toBe(2);

        // Persistent 503 exhausts both attempts and returns upstream_provider.
        refreshBehavior = "503";
        const transient = await firewall.requestFirewallAuth(
          firewallHeaders,
          forcedBody,
          [502],
        );
        expect(transient.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            connectors: ["antigravity"],
            failureReason: "upstream_provider",
          },
        });
        expect(refreshCalls).toBe(4);

        // HTTP 429 does not retry and keeps credentials intact.
        refreshBehavior = "429";
        const rateLimited = await firewall.requestFirewallAuth(
          firewallHeaders,
          forcedBody,
          [502],
        );
        expect(rateLimited.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            connectors: ["antigravity"],
            failureReason: "upstream_provider",
          },
        });
        expect(refreshCalls).toBe(5);

        // Per-attempt 15s deadline expires without retry or reconnect_required.
        refreshBehavior = "timeout";
        context.mocks.abortSignal.timeout.mockImplementation((milliseconds) => {
          if (milliseconds !== 15_000) {
            return undefined;
          }
          timeoutDeadline = new AbortController();
          return timeoutDeadline.signal;
        });
        const timedOut = await firewall.requestFirewallAuth(
          firewallHeaders,
          forcedBody,
          [502],
        );
        context.mocks.abortSignal.timeout.mockReset();
        expect(timedOut.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            connectors: ["antigravity"],
            failureReason: "upstream_provider",
          },
        });
        expect(refreshCalls).toBe(6);

        refreshBehavior = "invalid_grant";
        const rejected = await firewall.requestFirewallAuth(
          firewallHeaders,
          forcedBody,
          [502],
        );
        expect(rejected.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            connectors: ["antigravity"],
            failureReason: "reconnect_required",
          },
        });
        expect(refreshCalls).toBe(7);

        createRouteMocks(context).clerk.session(actor.userId, orgId);
        const sessionHeaders = { authorization: "Bearer clerk-session" };
        const listed = await accept(
          setupApp({ context, routes: meModelProvidersListRoutes })(
            personalModelProvidersMainContract,
          ).list({ headers: sessionHeaders }),
          [200],
        );
        const account = listed.body.modelProviders.find((provider) => {
          return provider.type === "antigravity";
        });
        expect(account).toMatchObject({
          type: "antigravity",
          needsReconnect: true,
          lastRefreshErrorCode: "invalid_grant",
        });

        const persistedReconnect = await firewall.requestFirewallAuth(
          firewallHeaders,
          firewallBody,
          [502],
        );
        expect(persistedReconnect.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            connectors: ["antigravity"],
            failureReason: "reconnect_required",
          },
        });
        expect(refreshCalls).toBe(7);

        if (!account) {
          throw new Error("Expected connected Antigravity account");
        }
        createRouteMocks(context).clerk.session(actor.userId, orgId);
        await accept(
          setupApp({ context, routes: meModelProviderAccountRoutes })(
            personalModelProviderAccountsByIdContract,
          ).delete({ params: { id: account.id }, headers: sessionHeaders }),
          [204],
        );

        const retainedReconnect = await firewall.requestFirewallAuth(
          firewallHeaders,
          firewallBody,
          [502],
        );
        expect(retainedReconnect.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            connectors: ["antigravity"],
            failureReason: "reconnect_required",
          },
        });
        expect(refreshCalls).toBe(7);

        await fixture.webhooks.requestAgentComplete(
          {
            runId: run.runId,
            exitCode: 1,
            failureReason: "reconnect_required",
          },
          { authorization: `Bearer ${execution.sandboxToken}` },
          [200],
        );
        const afterComplete = await firewall.requestFirewallAuth(
          firewallHeaders,
          firewallBody,
          [403],
        );
        expect(afterComplete.body).toMatchObject({
          error: { code: "FORBIDDEN" },
        });
      });
    },
  );

  it(
    "retains in-flight Antigravity credentials across account replacement and disconnect, and classifies retained invalid_grant as reconnect_required",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, orgId, owner, provision, accountId } =
        prepareAntigravityMember();
      await owner.run(async () => {
        await provision();

        let refreshCountA = 0;
        let refreshCountB = 0;
        let revokeAccountA = false;
        server.use(
          http.post(TOKEN_URL, async ({ request }) => {
            const form = new URLSearchParams(await request.text());
            if (form.get("grant_type") === "authorization_code") {
              return HttpResponse.json({
                access_token: "test-google-sign-in-b",
                refresh_token: "test-google-refresh-b",
                expires_in: 3599,
                scope:
                  "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/cclog https://www.googleapis.com/auth/experimentsandconfigs https://www.googleapis.com/auth/aicode",
              });
            }
            const refreshToken = form.get("refresh_token");
            if (refreshToken === "test-google-refresh") {
              refreshCountA += 1;
              if (revokeAccountA) {
                return HttpResponse.json(
                  { error: "invalid_grant" },
                  { status: 400 },
                );
              }
              return HttpResponse.json({
                access_token: `access-a-${refreshCountA}`,
                expires_in: 3599,
                token_type: "Bearer",
              });
            }
            if (refreshToken === "test-google-refresh-b") {
              refreshCountB += 1;
              return HttpResponse.json({
                access_token: `access-b-${refreshCountB}`,
                expires_in: 3599,
                token_type: "Bearer",
              });
            }
            return new HttpResponse(null, { status: 400 });
          }),
          http.get("https://www.googleapis.com/oauth2/v1/userinfo", () => {
            return HttpResponse.json({
              id: "9999",
              email: "replacement@gmail.com",
            });
          }),
        );

        const firewallBody = {
          authHeaders: {
            Authorization: `Bearer ${secretTemplate("ANTIGRAVITY_ACCESS_TOKEN")}`,
          },
        };
        const firstRun = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "first run bound to account A",
        });
        const { execution: firstExec } = await fixture.runExecution(
          firstRun.runId,
        );
        owner.rememberExecution(firstRun.runId, firstExec.sandboxToken);
        const firstHeaders = {
          authorization: `Bearer ${firstExec.firewallToken}`,
        };

        const initialA = await firewall.requestFirewallAuth(
          firstHeaders,
          firewallBody,
          [200],
        );
        expect(initialA.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-sign-in-access" },
          refreshedConnectors: [],
        });
        expect(refreshCountA).toBe(0);

        const refreshedA = await firewall.requestFirewallAuth(
          firstHeaders,
          { ...firewallBody, forceRefresh: true },
          [200],
        );
        expect(refreshedA.body).toMatchObject({
          headers: { Authorization: "Bearer access-a-1" },
          refreshedConnectors: ["antigravity"],
        });
        expect(refreshCountA).toBe(1);

        // Replace active account with account B while Run 1 is still active.
        const replacementAccountId = await connectGoogleAccount(
          orgId,
          actor.userId,
        );
        const sessionHeaders = { authorization: "Bearer clerk-session" };
        // Retired account A is hidden from Settings while replacement account B is active.
        createRouteMocks(context).clerk.session(actor.userId, orgId);
        await accept(
          setupApp({ context, routes: meModelProviderAccountRoutes })(
            personalModelProviderAccountsByIdContract,
          ).delete({ params: { id: accountId() }, headers: sessionHeaders }),
          [404],
        );
        createRouteMocks(context).clerk.session(actor.userId, orgId);
        const activeReplacement = await accept(
          setupApp({ context, routes: meModelProviderAccountRoutes })(
            personalModelProviderAccountsByIdContract,
          ).activate({
            params: { id: replacementAccountId },
            headers: sessionHeaders,
          }),
          [200],
        );
        expect(activeReplacement.body).toMatchObject({
          id: replacementAccountId,
          isActive: true,
        });

        // Run 1 keeps resolving its retained account A (cached and forced refresh).
        const retainedCachedA = await firewall.requestFirewallAuth(
          firstHeaders,
          firewallBody,
          [200],
        );
        expect(retainedCachedA.body).toMatchObject({
          headers: { Authorization: "Bearer access-a-1" },
          refreshedConnectors: [],
        });
        expect(refreshCountA).toBe(1);

        const retainedForcedA = await firewall.requestFirewallAuth(
          firstHeaders,
          { ...firewallBody, forceRefresh: true },
          [200],
        );
        expect(retainedForcedA.body).toMatchObject({
          headers: { Authorization: "Bearer access-a-2" },
          refreshedConnectors: ["antigravity"],
        });
        expect(refreshCountA).toBe(2);

        // Run 2 binds to replacement account B.
        const secondRun = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "second run bound to account B",
        });
        const { execution: secondExec } = await fixture.runExecution(
          secondRun.runId,
        );
        owner.rememberExecution(secondRun.runId, secondExec.sandboxToken);
        const secondHeaders = {
          authorization: `Bearer ${secondExec.firewallToken}`,
        };
        const initialB = await firewall.requestFirewallAuth(
          secondHeaders,
          firewallBody,
          [200],
        );
        expect(initialB.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-sign-in-b" },
          refreshedConnectors: [],
        });
        expect(refreshCountB).toBe(0);

        // Revoking retained account A surfaces reconnect_required (not upstream_provider)
        // and does not broadcast Settings invalidation for a retired disconnected account.
        await flushWaitUntilForTest();
        const realtimeCountBeforeRetainedReject = channelsPublishedTo(
          context.mocks,
          "runModelsChanged",
        ).length;
        revokeAccountA = true;
        const retainedInvalidGrant = await firewall.requestFirewallAuth(
          firstHeaders,
          { ...firewallBody, forceRefresh: true },
          [502],
        );
        await flushWaitUntilForTest();
        expect(retainedInvalidGrant.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            connectors: ["antigravity"],
            failureReason: "reconnect_required",
          },
        });
        expect(refreshCountA).toBe(3);
        expect(
          channelsPublishedTo(context.mocks, "runModelsChanged"),
        ).toHaveLength(realtimeCountBeforeRetainedReject);

        const retainedPersistedReconnect = await firewall.requestFirewallAuth(
          firstHeaders,
          firewallBody,
          [502],
        );
        expect(retainedPersistedReconnect.body).toMatchObject({
          error: {
            code: "TOKEN_REFRESH_FAILED",
            connectors: ["antigravity"],
            failureReason: "reconnect_required",
          },
        });
        expect(refreshCountA).toBe(3);

        // Disconnect account B while Run 2 is active: Run 2 still resolves its credential.
        createRouteMocks(context).clerk.session(actor.userId, orgId);
        await accept(
          setupApp({ context, routes: meModelProviderAccountRoutes })(
            personalModelProviderAccountsByIdContract,
          ).delete({
            params: { id: replacementAccountId },
            headers: sessionHeaders,
          }),
          [204],
        );
        const retainedB = await firewall.requestFirewallAuth(
          secondHeaders,
          firewallBody,
          [200],
        );
        expect(retainedB.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-sign-in-b" },
          refreshedConnectors: [],
        });

        await fixture.webhooks.requestAgentComplete(
          {
            runId: firstRun.runId,
            exitCode: 1,
            failureReason: "reconnect_required",
          },
          { authorization: `Bearer ${firstExec.sandboxToken}` },
          [200],
        );
        await fixture.webhooks.requestAgentComplete(
          {
            runId: secondRun.runId,
            exitCode: 0,
            completion: {
              cliAgentType: "antigravity",
              cliAgentSessionId: `antigravity-retained-${secondRun.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
          { authorization: `Bearer ${secondExec.sandboxToken}` },
          [200],
        );
        await firewall.requestFirewallAuth(firstHeaders, firewallBody, [403]);
        await firewall.requestFirewallAuth(secondHeaders, firewallBody, [403]);
      });
    },
  );

  it(
    "caches Antigravity access tokens across requests, honors forceRefresh and expiry buffer, and updates or clears cache on reconnect",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const baseTimeMs = Math.floor(now() / 1000) * 1000;
      mockNow(baseTimeMs);
      const { actor, orgId, owner, provision, accountId } =
        prepareAntigravityMember();
      await owner.run(async () => {
        await provision();

        const refreshTokensSeen: string[] = [];
        let refreshCount = 0;
        let reconnectResponseIndex = 0;
        server.use(
          http.post(TOKEN_URL, async ({ request }) => {
            const form = new URLSearchParams(await request.text());
            if (form.get("grant_type") === "authorization_code") {
              reconnectResponseIndex += 1;
              if (reconnectResponseIndex === 1) {
                return HttpResponse.json({
                  access_token: "test-google-sign-in-reconnected",
                  refresh_token: "test-google-refresh-reconnected",
                  expires_in: 600,
                  scope:
                    "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/cclog https://www.googleapis.com/auth/experimentsandconfigs https://www.googleapis.com/auth/aicode",
                });
              }
              return HttpResponse.json({
                access_token: "test-google-sign-in-no-expiry",
                refresh_token: "test-google-refresh-no-expiry",
                scope:
                  "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/cclog https://www.googleapis.com/auth/experimentsandconfigs https://www.googleapis.com/auth/aicode",
              });
            }
            refreshCount += 1;
            refreshTokensSeen.push(form.get("refresh_token") ?? "");
            return HttpResponse.json({
              access_token: `cached-google-access-${refreshCount}`,
              expires_in: 600,
              token_type: "Bearer",
            });
          }),
        );

        const run = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "verify token caching and cooldown",
        });
        const { execution } = await fixture.runExecution(run.runId);
        owner.rememberExecution(run.runId, execution.sandboxToken);

        const firewallHeaders = {
          authorization: `Bearer ${execution.firewallToken}`,
        };
        const firewallBody = {
          authHeaders: {
            Authorization: `Bearer ${secretTemplate("ANTIGRAVITY_ACCESS_TOKEN")}`,
          },
        };

        // First call reuses the initial sign-in access token cached during connect.
        const initialCached = await firewall.requestFirewallAuth(
          firewallHeaders,
          firewallBody,
          [200],
        );
        expect(initialCached.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-sign-in-access" },
          expiresAt: Math.floor(baseTimeMs / 1000) + 3539,
          refreshedConnectors: [],
          refreshedSecrets: [],
        });
        expect(refreshCount).toBe(0);

        // Explicit forceRefresh exchanges against Google and caches the refreshed access token.
        const first = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: true },
          [200],
        );
        expect(first.body).toMatchObject({
          headers: { Authorization: "Bearer cached-google-access-1" },
          expiresAt: Math.floor(baseTimeMs / 1000) + 540,
          refreshedConnectors: ["antigravity"],
          refreshedSecrets: ["ANTIGRAVITY_ACCESS_TOKEN"],
        });
        expect(refreshCount).toBe(1);

        // Cross-host calls and 401 cooldown retries (forceRefresh: false) hit cache.
        for (let attempt = 0; attempt < 2; attempt += 1) {
          const cached = await firewall.requestFirewallAuth(
            firewallHeaders,
            { ...firewallBody, forceRefresh: false },
            [200],
          );
          expect(cached.body).toMatchObject({
            headers: { Authorization: "Bearer cached-google-access-1" },
            expiresAt: Math.floor(baseTimeMs / 1000) + 540,
            refreshedConnectors: [],
            refreshedSecrets: [],
          });
        }
        expect(refreshCount).toBe(1);

        // Explicit forceRefresh bypasses cache and updates the cached token.
        const forced = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: true },
          [200],
        );
        expect(forced.body).toMatchObject({
          headers: { Authorization: "Bearer cached-google-access-2" },
          refreshedConnectors: ["antigravity"],
          refreshedSecrets: ["ANTIGRAVITY_ACCESS_TOKEN"],
        });
        expect(refreshCount).toBe(2);

        // Subsequent forceRefresh: false during 120s cooldown reuses the newly cached token.
        const afterForced = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: false },
          [200],
        );
        expect(afterForced.body).toMatchObject({
          headers: { Authorization: "Bearer cached-google-access-2" },
          refreshedConnectors: [],
          refreshedSecrets: [],
        });
        expect(refreshCount).toBe(2);

        // One second before the 60s expiry buffer still hits cache.
        mockNow(baseTimeMs + 539 * 1000);
        const beforeBuffer = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: false },
          [200],
        );
        expect(beforeBuffer.body).toMatchObject({
          headers: { Authorization: "Bearer cached-google-access-2" },
          refreshedConnectors: [],
          refreshedSecrets: [],
        });
        expect(refreshCount).toBe(2);

        // Advancing into the 60s expiry buffer triggers one fresh refresh.
        mockNow(baseTimeMs + 540 * 1000);
        const expired = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: false },
          [200],
        );
        expect(expired.body).toMatchObject({
          headers: { Authorization: "Bearer cached-google-access-3" },
          refreshedConnectors: ["antigravity"],
          refreshedSecrets: ["ANTIGRAVITY_ACCESS_TOKEN"],
        });
        expect(refreshCount).toBe(3);

        // Reconnecting with expires_in caches the new sign-in access token immediately.
        await connectGoogleAccount(orgId, actor.userId, {
          mode: "reconnect",
          modelProviderId: accountId(),
        });
        const afterReconnect = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: false },
          [200],
        );
        expect(afterReconnect.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-sign-in-reconnected" },
          refreshedConnectors: [],
        });
        expect(refreshCount).toBe(3);

        const afterReconnectForced = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: true },
          [200],
        );
        expect(afterReconnectForced.body).toMatchObject({
          headers: { Authorization: "Bearer cached-google-access-4" },
          refreshedConnectors: ["antigravity"],
        });
        expect(refreshCount).toBe(4);

        // Reconnecting without expires_in clears the stale cached access token so the new grant refreshes.
        await connectGoogleAccount(orgId, actor.userId, {
          mode: "reconnect",
          modelProviderId: accountId(),
        });
        const afterNoExpiryReconnect = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: false },
          [200],
        );
        expect(afterNoExpiryReconnect.body).toMatchObject({
          headers: { Authorization: "Bearer cached-google-access-5" },
          refreshedConnectors: ["antigravity"],
        });
        expect(refreshCount).toBe(5);
        expect(refreshTokensSeen).toStrictEqual([
          "test-google-refresh",
          "test-google-refresh",
          "test-google-refresh",
          "test-google-refresh-reconnected",
          "test-google-refresh-no-expiry",
        ]);

        // Overlapping reconnect while an Antigravity refresh is in flight must not be
        // overwritten by the stale refresh and adopts the reconnected cached token.
        const staleEntered = createDeferredPromise<void>(context.signal);
        const staleRelease = createDeferredPromise<void>(context.signal);
        server.use(
          http.post(TOKEN_URL, async ({ request }) => {
            const form = new URLSearchParams(await request.text());
            if (form.get("grant_type") === "authorization_code") {
              return HttpResponse.json({
                access_token: "test-google-sign-in-race-winner",
                refresh_token: "test-google-refresh-race-winner",
                expires_in: 600,
                scope:
                  "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/cclog https://www.googleapis.com/auth/experimentsandconfigs https://www.googleapis.com/auth/aicode",
              });
            }
            staleEntered.resolve();
            await staleRelease.promise;
            return HttpResponse.json({
              access_token: "stale-google-access-loser",
              expires_in: 600,
              token_type: "Bearer",
            });
          }),
        );
        const pendingRace = firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: true },
          [200],
        );
        await staleEntered.promise;
        await connectGoogleAccount(orgId, actor.userId, {
          mode: "reconnect",
          modelProviderId: accountId(),
        });
        staleRelease.resolve();
        const raceResult = await pendingRace;
        expect(raceResult.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-sign-in-race-winner" },
          refreshedConnectors: [],
        });
        const afterRace = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: false },
          [200],
        );
        expect(afterRace.body).toMatchObject({
          headers: { Authorization: "Bearer test-google-sign-in-race-winner" },
          refreshedConnectors: [],
        });
      });
    },
  );

  it(
    "classifies KMS decryption failures as TOKEN_ACCESS_RESOLUTION_FAILED and OAuth client misconfiguration as 500",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, owner, provision, refreshes } = prepareAntigravityMember();
      await owner.run(async () => {
        await provision();
        const run = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "verify decryption and client misconfiguration errors",
        });
        const { execution } = await fixture.runExecution(run.runId);
        owner.rememberExecution(run.runId, execution.sandboxToken);

        let failDecrypt = true;
        server.use(
          http.post("https://kms.us-west-2.amazonaws.com/", ({ request }) => {
            if (
              failDecrypt &&
              request.headers.get("x-amz-target") === "TrentService.Decrypt"
            ) {
              return HttpResponse.json(
                { __type: "InvalidCiphertextException" },
                {
                  status: 400,
                  headers: { "content-type": "application/x-amz-json-1.1" },
                },
              );
            }
            return undefined;
          }),
        );

        const firewallHeaders = {
          authorization: `Bearer ${execution.firewallToken}`,
        };
        const firewallBody = {
          authHeaders: {
            Authorization: `Bearer ${secretTemplate("ANTIGRAVITY_ACCESS_TOKEN")}`,
          },
        };

        // Decryption failure on cached access token -> TOKEN_ACCESS_RESOLUTION_FAILED.
        const cachedDecryptFailure = await firewall.requestFirewallAuth(
          firewallHeaders,
          firewallBody,
          [502],
        );
        expect(cachedDecryptFailure.body).toMatchObject({
          error: {
            code: "TOKEN_ACCESS_RESOLUTION_FAILED",
            connectors: ["antigravity"],
          },
        });
        expect(refreshes).toHaveLength(0);

        // Decryption failure on stored refresh token during forced refresh -> TOKEN_ACCESS_RESOLUTION_FAILED.
        const refreshDecryptFailure = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: true },
          [502],
        );
        expect(refreshDecryptFailure.body).toMatchObject({
          error: {
            code: "TOKEN_ACCESS_RESOLUTION_FAILED",
            connectors: ["antigravity"],
          },
        });
        expect(refreshes).toHaveLength(0);

        // Allow one forced refresh so KMS decryption works again.
        failDecrypt = false;
        await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: true },
          [200],
        );
        expect(refreshes).toHaveLength(1);

        // Missing server OAuth client configuration returns 500, not upstream_provider 502.
        failDecrypt = false;
        mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", undefined);
        const misconfigured = await firewall.requestFirewallAuth(
          firewallHeaders,
          { ...firewallBody, forceRefresh: true },
          [500],
        );
        expect(misconfigured.body).toStrictEqual({
          error: "Internal server error",
        });
        expect(refreshes).toHaveLength(1);
      });
    },
  );

  it(
    "explains Slack Antigravity reconnect and usage-limit failures and labels Google AI in the model picker",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const slack = createPublicSlackOrgApi(context);
      const installedWorkspaceIds = new Set<string>();
      const { actor, orgId, owner, provision, accountId } =
        prepareAntigravityMember({
          afterRuns: async () => {
            for (const workspaceId of installedWorkspaceIds) {
              await slack.uninstallWorkspace(workspaceId);
            }
          },
        });
      const slackRepliesSince = (startIndex: number) => {
        return context.mocks.slack.chat.postMessage.mock.calls
          .slice(startIndex)
          .map(([message]) => {
            return (
              object({ text: string().optional() }).parse(message).text ?? ""
            );
          })
          .join("\n");
      };
      await owner.run(async () => {
        const runnerGroup = await provision();
        const installed = await slack.installOrg({
          actor,
          withConnection: true,
        });
        installedWorkspaceIds.add(installed.slackWorkspaceId);
        context.mocks.slack.apiCall.mockResolvedValue({ ok: true });
        context.mocks.slack.chat.postMessage.mockResolvedValue({
          ok: true,
          ts: "1710000000.000001",
          channel: "C012AGYRECOVER",
        });
        context.mocks.slack.chat.getPermalink.mockResolvedValue({
          ok: true,
          permalink:
            "https://workspace.slack.com/archives/C012AGYRECOVER/p1710000000000001",
        });
        context.mocks.slack.views.open.mockResolvedValue({
          ok: true,
          view: { id: "V_AGY_MODEL_RECOVERY" },
        });
        context.mocks.slack.views.update.mockResolvedValue({ ok: true });
        server.use(
          http.get("https://slack.com/api/conversations.members", () => {
            return HttpResponse.json({
              ok: true,
              members: [installed.slackUserId, "UBOT"],
            });
          }),
          http.get("https://slack.com/api/conversations.info", () => {
            return HttpResponse.json({
              ok: true,
              channel: { id: "C012AGYRECOVER", is_im: false },
            });
          }),
          http.get("https://slack.com/api/users.conversations", () => {
            return HttpResponse.json({ ok: true, channels: [] });
          }),
        );

        const connectedId = accountId();
        const sessionHeaders = { authorization: "Bearer clerk-session" };
        createRouteMocks(context).clerk.session(actor.userId, orgId);
        await accept(
          setupApp({ context, routes: userModelPreferenceRoutes })(
            userModelPreferenceContract,
          ).update({
            headers: sessionHeaders,
            body: { selectedModel: "gemini-4-neon", serviceTier: null },
          }),
          [200],
        );

        const timestamp = String(Math.floor(now() / 1000));
        const mention = async (text: string, ts: string) => {
          const body = JSON.stringify({
            type: "event_callback",
            team_id: installed.slackWorkspaceId,
            event_id: `Ev${randomUUID().replaceAll("-", "")}`,
            event: {
              type: "app_mention",
              user: installed.slackUserId,
              channel: "C012AGYRECOVER",
              ts,
              text: `<@UBOT> ${text}`,
            },
          });
          await accept(
            setupApp({ context, routes: slackEventsRoutes })(
              slackEventsContract,
            ).post({
              body,
              extraHeaders: {
                "content-type": "application/json",
                ...createBddIntegrationApi(context).signedSlackIngressHeaders(
                  body,
                  timestamp,
                ),
              },
            }),
            [200],
          );
          await flushWaitUntilForTest();
        };
        await mention("Summarize the quarterly plan", `${timestamp}.000001`);

        const runsApi = createRunsApi(context);
        const first = await runsApi.nextReceivedExecution(runnerGroup);
        owner.rememberExecution(first.runId, first.sandboxToken);
        expect(first.cliAgentType).toBe("antigravity");

        const beforeReconnectFailure =
          context.mocks.slack.chat.postMessage.mock.calls.length;
        await fixture.webhooks.requestAgentComplete(
          {
            runId: first.runId,
            exitCode: 1,
            failureReason: "reconnect_required",
          },
          { authorization: `Bearer ${first.sandboxToken}` },
          [200],
        );
        await flushWaitUntilForTest();
        const reconnectReplies = slackRepliesSince(beforeReconnectFailure);
        expect(reconnectReplies).toContain(
          GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE,
        );
        expect(reconnectReplies).toContain("Reconnect Google AI:");

        const reconnectedId = await connectGoogleAccount(orgId, actor.userId, {
          mode: "reconnect",
          modelProviderId: connectedId,
        });
        await flushWaitUntilForTest();
        expect(reconnectedId).toBe(connectedId);

        await mention("Draft the launch notes", `${timestamp}.000002`);
        const second = await runsApi.nextReceivedExecution(runnerGroup);
        owner.rememberExecution(second.runId, second.sandboxToken);
        expect(second.cliAgentType).toBe("antigravity");

        const beforeUsageLimitFailure =
          context.mocks.slack.chat.postMessage.mock.calls.length;
        await fixture.webhooks.requestAgentComplete(
          {
            runId: second.runId,
            exitCode: 1,
            failureReason: "usage_limit",
          },
          { authorization: `Bearer ${second.sandboxToken}` },
          [200],
        );
        await flushWaitUntilForTest();
        const usageLimitReplies = slackRepliesSince(beforeUsageLimitFailure);
        expect(usageLimitReplies).toContain(
          "Your Google AI subscription has reached its usage limit.",
        );
        expect(usageLimitReplies).toContain("?settings=model");

        const buttons = array(object({ action_id: string(), value: string() }));
        const messageSchema = object({
          blocks: array(object({ elements: zUnknown().optional() })).optional(),
        });
        const switchAction = context.mocks.slack.chat.postMessage.mock.calls
          .slice(beforeUsageLimitFailure)
          .flatMap(([message]) => {
            const parsed = messageSchema.safeParse(message);
            return parsed.success ? (parsed.data.blocks ?? []) : [];
          })
          .flatMap((block) => {
            const parsed = buttons.safeParse(block.elements);
            return parsed.success ? parsed.data : [];
          })
          .find((button) => {
            return button.action_id === "switch_model";
          });
        if (!switchAction) {
          throw new Error(
            "Expected Slack usage_limit reply to include a switch_model action",
          );
        }
        const interactiveBody = new URLSearchParams({
          payload: JSON.stringify({
            type: "block_actions",
            trigger_id: "slack-antigravity-recovery-trigger",
            team: { id: installed.slackWorkspaceId },
            user: { id: installed.slackUserId },
            channel: { id: "C012AGYRECOVER" },
            actions: [switchAction],
          }),
        }).toString();
        await accept(
          setupApp({ context, routes: slackInteractiveRoutes })(
            slackInteractiveContract,
          ).post({
            body: interactiveBody,
            extraHeaders: {
              "content-type": "application/x-www-form-urlencoded",
              ...createBddIntegrationApi(context).signedSlackIngressHeaders(
                interactiveBody,
                timestamp,
              ),
            },
          }),
          [200],
        );
        await flushWaitUntilForTest();
        const modalJson = JSON.stringify(
          context.mocks.slack.views.update.mock.lastCall?.[0],
        );
        expect(modalJson).toContain("Your Google AI subscription");
        expect(modalJson).not.toContain("Your Claude subscription");
      });
    },
  );

  it(
    "sets OKOU_ENABLE_FRAMEWORK_WEB_SEARCH on Antigravity runs only while paid web-search is disabled",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, owner, provision } = prepareAntigravityMember();
      await owner.run(async () => {
        await provision();
        await Promise.all([
          setPaidToolDisabled(context, actor, "web-search", true),
          setPaidToolDisabled(context, actor, "image-generation", true),
        ]);

        const firstRun = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "Run Antigravity with paid web-search disabled",
        });
        const { execution: firstExec, sandboxHeaders: firstSandboxHeaders } =
          await fixture.runExecution(firstRun.runId);
        owner.rememberExecution(firstRun.runId, firstExec.sandboxToken);

        expect(firstExec.cliAgentType).toBe("antigravity");
        expect(firstExec.appendSystemPrompt ?? "").not.toContain(
          "okou data tools --family web-search",
        );
        expect(
          JSON.parse(
            firstExec.platformEnvironment[DISABLED_PAID_TOOLS_ENV_VAR] ?? "[]",
          ),
        ).toStrictEqual(["image-generation", "web-search"]);
        expect(
          firstExec.platformEnvironment[ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR],
        ).toBe("true");
        expect(
          firstExec.platformEnvironment[
            ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR
          ],
        ).toBeUndefined();
        expect(firstExec.environment ?? {}).not.toHaveProperty(
          ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR,
        );
        expect(firstExec.environment ?? {}).not.toHaveProperty(
          ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR,
        );

        await fixture.webhooks.requestAgentComplete(
          {
            runId: firstRun.runId,
            exitCode: 0,
            completion: {
              cliAgentType: "antigravity",
              cliAgentSessionId: `antigravity-web-search-${firstRun.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
          firstSandboxHeaders,
          [200],
        );
        await flushWaitUntilForTest();

        await setPaidToolDisabled(context, actor, "web-search", false);
        const secondRun = await fixture.sendChatRun(actor, {
          threadId: firstRun.threadId,
          prompt: "Run Antigravity after re-enabling paid web-search",
        });
        const { execution: secondExec, sandboxHeaders: secondSandboxHeaders } =
          await fixture.runExecution(secondRun.runId);
        owner.rememberExecution(secondRun.runId, secondExec.sandboxToken);

        expect(secondExec.cliAgentType).toBe("antigravity");
        expect(secondExec.appendSystemPrompt ?? "").toContain(
          "okou data tools --family web-search",
        );
        expect(
          secondExec.platformEnvironment[ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR],
        ).toBeUndefined();

        await fixture.webhooks.requestAgentComplete(
          {
            runId: secondRun.runId,
            exitCode: 0,
            completion: {
              cliAgentType: "antigravity",
              cliAgentSessionId: `antigravity-web-search-reenabled-${secondRun.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
          secondSandboxHeaders,
          [200],
        );
        await flushWaitUntilForTest();
      });
    },
  );

  it(
    "preserves the pinned Antigravity model and rejects with conflict reconnect after Google AI is disconnected",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, orgId, owner, provision, accountId } =
        prepareAntigravityMember();
      await owner.run(async () => {
        await provision();
        const initial = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "Occupy Antigravity thread before disconnect",
        });
        const { execution, sandboxHeaders } = await fixture.runExecution(
          initial.runId,
        );
        owner.rememberExecution(initial.runId, execution.sandboxToken);

        const queuedEventId = randomUUID();
        const queuedSend = await fixture.chat.requestSendEvent(
          actor,
          {
            threadId: initial.threadId,
            prompt: "Queued Antigravity follow-up before disconnect",
            clientEventId: queuedEventId,
          },
          [201],
        );
        expect(queuedSend.status).toBe(201);
        await flushWaitUntilForTest();

        createRouteMocks(context).clerk.session(actor.userId, orgId);
        await accept(
          setupApp({ context, routes: meModelProviderAccountRoutes })(
            personalModelProviderAccountsByIdContract,
          ).delete({
            params: { id: accountId() },
            headers: { authorization: "Bearer clerk-session" },
          }),
          [204],
        );

        await fixture.webhooks.requestAgentComplete(
          {
            runId: initial.runId,
            exitCode: 0,
            completion: {
              cliAgentType: "antigravity",
              cliAgentSessionId: `antigravity-disconnect-${initial.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
          sandboxHeaders,
          [200],
        );
        await flushWaitUntilForTest();

        const [metadataAfterQueued, historyAfterQueued] = await Promise.all([
          fixture.chat.readThreadMetadata(actor, initial.threadId),
          fixture.chat.listThreadEvents(actor, initial.threadId),
        ]);
        expect(metadataAfterQueued.selectedModel).toBe("gemini-4-neon");
        expect(historyAfterQueued.events).toContainEqual(
          expect.objectContaining({
            eventType: "input.rejected",
            revokesEventId: queuedEventId,
            error: "conflict",
          }),
        );
        expect(historyAfterQueued.events).toContainEqual(
          expect.objectContaining({
            eventType: "output.error",
            error: "conflict",
            content:
              "The selected subscription account is unavailable. Reconnect it before starting another run.",
          }),
        );

        const afterDisconnectEventId = randomUUID();
        const afterDisconnectSend = await fixture.chat.requestSendEvent(
          actor,
          {
            threadId: initial.threadId,
            prompt: "Direct follow-up after Google AI disconnect",
            clientEventId: afterDisconnectEventId,
          },
          [201],
        );
        expect(afterDisconnectSend.status).toBe(201);
        await flushWaitUntilForTest();

        const [metadataAfterDirect, historyAfterDirect] = await Promise.all([
          fixture.chat.readThreadMetadata(actor, initial.threadId),
          fixture.chat.listThreadEvents(actor, initial.threadId),
        ]);
        expect(metadataAfterDirect.selectedModel).toBe("gemini-4-neon");
        expect(historyAfterDirect.events).toContainEqual(
          expect.objectContaining({
            eventType: "input.rejected",
            revokesEventId: afterDisconnectEventId,
            error: "conflict",
          }),
        );
        expect(
          historyAfterDirect.events.filter((event) => {
            return (
              event.eventType === "output.error" &&
              event.error === "conflict" &&
              event.content ===
                "The selected subscription account is unavailable. Reconnect it before starting another run."
            );
          }),
        ).toHaveLength(2);
      });
    },
  );

  it(
    "admits antigravity:quota-summary and _sandboxSubscriptionUsage only when _sandboxSubscriptionUsage is enabled and quota cache is due",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, orgId, owner, provision } = prepareAntigravityMember();
      // Leave quota cache empty at sign-in so the account starts due.
      server.use(
        http.post(RETRIEVE_USER_QUOTA_SUMMARY_URL, () => {
          return HttpResponse.json({ error: "unavailable" }, { status: 503 });
        }),
      );
      await owner.run(async () => {
        await provision();

        await updateFeatureSwitchesForUser(
          context,
          { ...actor, orgId },
          { [FeatureSwitchKey.ChatRunActivity]: false },
        );

        // 1. Flag disabled: antigravity:quota-summary stays denied even though cache is empty.
        const runOff = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "Flag disabled run",
        });
        const off = await fixture.runExecution(runOff.runId);
        owner.rememberExecution(runOff.runId, off.execution.sandboxToken);
        expect(
          off.execution.networkPolicies?.["model-provider:antigravity"],
        ).toStrictEqual({
          allow: ["antigravity:cloud-code", "antigravity:userinfo"],
          deny: [
            "antigravity:quota-summary",
            "antigravity:cloud-code-extended",
            "antigravity:aicode-shadow",
          ],
          ask: [],
          unknownPolicy: "deny",
        });
        expect(off.execution.featureFlags).toBeUndefined();
        await fixture.webhooks.requestAgentComplete(
          { runId: runOff.runId, exitCode: 0 },
          off.sandboxHeaders,
          [200],
        );

        // 2. Flag enabled while cache is empty (due): admit antigravity:quota-summary and set _sandboxSubscriptionUsage.
        await updateFeatureSwitchesForUser(
          context,
          { ...actor, orgId },
          { [FeatureSwitchKey.SandboxSubscriptionUsage]: true },
        );
        const runDue = await fixture.sendChatRun(actor, {
          model: "gemini-4-neon",
          prompt: "Flag enabled due run",
        });
        const due = await fixture.runExecution(runDue.runId);
        owner.rememberExecution(runDue.runId, due.execution.sandboxToken);
        expect(
          due.execution.networkPolicies?.["model-provider:antigravity"],
        ).toStrictEqual({
          allow: [
            "antigravity:cloud-code",
            "antigravity:quota-summary",
            "antigravity:userinfo",
          ],
          deny: [
            "antigravity:cloud-code-extended",
            "antigravity:aicode-shadow",
          ],
          ask: [],
          unknownPolicy: "deny",
        });
        expect(due.execution.featureFlags).toStrictEqual({
          [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
        });
      });
    },
  );
});
