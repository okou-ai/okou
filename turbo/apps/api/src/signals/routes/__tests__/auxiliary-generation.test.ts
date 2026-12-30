import { randomUUID } from "node:crypto";
import { readFile } from "node:fs/promises";
import { mockNow, now, withNowScopeForTest } from "../../../lib/time";
import type { UserMessageInputPart } from "@okouai/api-contracts/contracts/chat-threads";
import { mcpSendChatMessageOutputSchema } from "@okouai/api-contracts/contracts/mcp-chat-tools";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { sanitizeArtifactFilename } from "../../../lib/file-url";
import { createDeferredPromise } from "../../utils";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";
import { array, literal, object, string, union, enum as zEnum } from "zod";

import { transcribeContract } from "@okouai/api-contracts/contracts/transcribe";
import { VOICE_TRANSCRIPTION_MODEL } from "@okouai/api-contracts/contracts/voice-clips";
import { transcribeRoutes } from "../transcribe";
import { setupApp } from "../../../__tests__/test-helpers";
import { createRouteMocks } from "./helpers/route-test";
import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { DEV_SEED_SENTINEL_MANAGED_MODEL_KEY } from "../../../scripts/dev-seed-managed-model-key";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import {
  createBddIntegrationApi,
  mockSlackIdentityLookup,
} from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import {
  OPENROUTER_URL,
  type OpenRouterVoiceRequest,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";

function parseTitleRequest(value: unknown) {
  return object({
    model: string(),
    response_format: object({ type: literal("json_schema") }).optional(),
    messages: array(
      object({
        role: zEnum(["system", "user", "assistant"]),
        content: union([
          string(),
          array(
            union([
              object({ type: string(), text: string() }),
              object({ type: string(), image_url: object({ url: string() }) }),
              object({ type: string(), video_url: object({ url: string() }) }),
              object({
                type: string(),
                file: object({ filename: string(), file_data: string() }),
              }),
              object({
                type: string(),
                input_audio: object({ format: string(), data: string() }),
              }),
            ]),
          ),
        ]),
      }),
    ),
  }).parse(value);
}

describe("auxiliary generation outcomes", () => {
  const context = testContext();
  const immediateTitlePrompt = "Prepare the product launch checklist";

  async function readThreadLifecycleEvents(
    fixture: ReturnType<typeof createChatEventsFixture>,
    actor: ApiTestUser,
    threadId?: string,
  ) {
    const response = await fixture.chat.requestThreadEvents(actor, {}, [200]);
    if (response.status !== 200) {
      throw new Error("Expected chat thread events to load");
    }
    return threadId === undefined
      ? response.body.events
      : response.body.events.filter((event) => {
          return event.chatThreadId === threadId;
        });
  }

  function renamedTitles(
    events: Awaited<ReturnType<typeof readThreadLifecycleEvents>>,
  ): readonly string[] {
    return events.flatMap((event) => {
      return event.kind === "renamed" && event.title !== null
        ? [event.title]
        : [];
    });
  }

  async function createProSubscriptionMember(
    fixture: ReturnType<typeof createChatEventsFixture>,
  ) {
    const actor = fixture.bdd.user({ orgRole: "org:admin" });
    fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    fixture.chatCallbacks.disableVapid();
    mockClaudeCodeTokenEndpoint();

    let restoreExternal = captureConnectorExternalState(context);
    const owner = publicRunOwner(context, actor, {
      continueAcceptedOperations: true,
      restoreEnvironment: () => {
        restoreExternal();
      },
    });

    await owner.run(async () => {
      await Promise.all([
        fixture.api.configureRunnerGroup(),
        fixture.api.grantProEntitlement(actor),
      ]);
      await fixture.api.createPersonalModelProvider(actor, {
        type: "claude-code-oauth-token",
        secret: "bdd-personal-claude-token",
      });
    });
    restoreExternal = captureConnectorExternalState(context);

    return {
      actor,
      model: "claude-fable-5-1" as const,
      run: owner.run,
    };
  }

  async function createBuiltInChatMember(
    fixture: ReturnType<typeof createChatEventsFixture>,
    options: {
      readonly actor?: ApiTestUser;
      readonly runnerAlreadyConfigured?: boolean;
      readonly restoreExtra?: () => void;
    } = {},
  ) {
    const bdd = createBddApi(context);
    const actor = options.actor ?? bdd.user({ orgRole: "org:admin" });
    const storage = fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-openrouter-key");
    fixture.chatCallbacks.disableVapid();

    let restoreExternal = captureConnectorExternalState(context);
    const owner = publicRunOwner(context, actor, {
      continueAcceptedOperations: true,
      restoreEnvironment: () => {
        restoreExternal();
        options.restoreExtra?.();
      },
    });

    await owner.run(async () => {
      if (options.runnerAlreadyConfigured) {
        await bdd.bootstrapLimitedFreeOnboarding(actor);
      } else {
        await Promise.all([
          fixture.api.configureRunnerGroup(),
          bdd.bootstrapLimitedFreeOnboarding(actor),
        ]);
      }
    });
    restoreExternal = captureConnectorExternalState(context);

    return {
      actor,
      storage,
      run: owner.run,
    };
  }

  it(
    "pf-316 titles an MCP voice chat from its recordings when the input also has source metadata",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(readVoiceTitles("mcp")).resolves.toStrictEqual([
        "Quarterly renewal voice memo",
      ]);
    },
  );

  it(
    "auxiliary-generation-002 titles the thread without forwarding visitor location headers",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const member = await createProSubscriptionMember(fixture);

      const providerHeaders: Headers[] = [];
      fixture.chatCallbacks.mockOpenRouterCompletions((_body, headers) => {
        providerHeaders.push(headers);
        return "A usable summary";
      });

      const sent = await member.run(() => {
        return fixture.chat.requestSendEvent(
          member.actor,
          { prompt: immediateTitlePrompt, model: member.model },
          [201],
          {
            extraHeaders: {
              "CF-Region": "Demo Region",
              "CF-Region-Code": "ZZ",
              "CF-IPCountry": "DE",
            },
          },
        );
      });
      if (sent.status !== 201) {
        throw new Error("Expected chat send to be accepted");
      }

      const events = await readThreadLifecycleEvents(
        fixture,
        member.actor,
        sent.body.threadId,
      );
      expect(renamedTitles(events)).toStrictEqual(["A usable summary"]);
      expect(providerHeaders.length).toBeGreaterThan(0);
      for (const headers of providerHeaders) {
        expect(headers.get("authorization")).toBe(
          `Bearer ${DEV_SEED_SENTINEL_MANAGED_MODEL_KEY}`,
        );
        expect(headers.get("content-type")).toBe("application/json");
        expect(headers.get("x-openrouter-metadata")).toBe("enabled");
        expect(headers.get("x-proxy-token")).toBeNull();
        expect(headers.get("cf-region")).toBeNull();
        expect(headers.get("cf-region-code")).toBeNull();
        expect(headers.get("cf-ipcountry")).toBeNull();
      }
    },
  );

  it(
    "auxiliary-generation-002b routes through the configured OpenRouter proxy with its auth header",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const member = await createProSubscriptionMember(fixture);
      const proxyOrigin = "https://openrouter-proxy.example.test";
      const proxyToken = "test-openrouter-proxy-token";
      mockEnv("OPENROUTER_PROXY_URL", proxyOrigin);
      mockEnv("OPENROUTER_PROXY_TOKEN", proxyToken);

      const proxyHeaders: Headers[] = [];
      server.use(
        http.post(
          `${proxyOrigin}/api/v1/chat/completions`,
          async ({ request }) => {
            openRouterTextRequest(await request.json());
            proxyHeaders.push(request.headers);
            return openRouterTextResponse("A proxied summary");
          },
        ),
        http.post(OPENROUTER_URL, () => {
          return new HttpResponse("Direct endpoint must not be called", {
            status: 500,
          });
        }),
      );

      const sent = await member.run(() => {
        return fixture.chat.requestSendEvent(
          member.actor,
          { prompt: immediateTitlePrompt, model: member.model },
          [201],
          {
            extraHeaders: {
              "CF-Region": "Demo Region",
              "CF-Region-Code": "ZZ",
              "CF-IPCountry": "DE",
            },
          },
        );
      });
      if (sent.status !== 201) {
        throw new Error("Expected chat send to be accepted");
      }

      const events = await readThreadLifecycleEvents(
        fixture,
        member.actor,
        sent.body.threadId,
      );
      expect(renamedTitles(events)).toStrictEqual(["A proxied summary"]);
      expect(proxyHeaders.length).toBeGreaterThan(0);
      for (const headers of proxyHeaders) {
        expect(headers.get("authorization")).toBe(
          `Bearer ${DEV_SEED_SENTINEL_MANAGED_MODEL_KEY}`,
        );
        expect(headers.get("content-type")).toBe("application/json");
        expect(headers.get("x-openrouter-metadata")).toBe("enabled");
        expect(headers.get("x-proxy-token")).toBe(proxyToken);
        expect(headers.get("cf-region")).toBeNull();
        expect(headers.get("cf-region-code")).toBeNull();
        expect(headers.get("cf-ipcountry")).toBeNull();
      }
    },
  );

  it(
    "auxiliary-generation-002c fails closed without sending OpenRouter credentials when proxy config is incomplete",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const member = await createProSubscriptionMember(fixture);
      const proxyOrigin = "https://openrouter-proxy.example.test";
      mockEnv("OPENROUTER_PROXY_URL", proxyOrigin);
      mockEnv("OPENROUTER_PROXY_TOKEN", undefined);

      let outboundRequests = 0;
      server.use(
        http.post(`${proxyOrigin}/api/v1/chat/completions`, () => {
          outboundRequests += 1;
          return openRouterTextResponse("Should not reach proxy");
        }),
        http.post(OPENROUTER_URL, () => {
          outboundRequests += 1;
          return openRouterTextResponse("Should not reach direct");
        }),
      );

      const sent = await member.run(() => {
        return fixture.chat.requestSendEvent(
          member.actor,
          { prompt: immediateTitlePrompt, model: member.model },
          [201],
        );
      });
      if (sent.status !== 201) {
        throw new Error("Expected chat send to be accepted");
      }

      const events = await readThreadLifecycleEvents(
        fixture,
        member.actor,
        sent.body.threadId,
      );
      expect(renamedTitles(events)).toStrictEqual([]);
      expect(outboundRequests).toBe(0);
    },
  );

  it(
    "auxiliary-generation-003 keeps a member rename when a held title completion arrives later",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const member = await createProSubscriptionMember(fixture);
      const titleRequested = createDeferredPromise<void>(context.signal);
      const releaseTitle = createDeferredPromise<string>(context.signal);

      fixture.chatCallbacks.mockOpenRouterCompletions(async () => {
        if (!titleRequested.settled()) {
          titleRequested.resolve();
        }
        return await releaseTitle.promise;
      });

      const clientThreadId = randomUUID();
      const sending = member.run(() => {
        return fixture.chat.requestSendEvent(
          member.actor,
          {
            clientThreadId,
            prompt: immediateTitlePrompt,
            model: member.model,
          },
          [201],
        );
      });
      // The thread is committed while the original request is still waiting
      // for generation. A concurrent user rename must win.
      await titleRequested.promise;
      await fixture.chat.renameThread(
        member.actor,
        clientThreadId,
        "Member chosen title",
      );
      releaseTitle.resolve("Stale generated title");
      const sent = await sending;
      if (sent.status !== 201) {
        throw new Error("Expected chat send to be accepted");
      }
      expect(sent.body.threadId).toBe(clientThreadId);

      const events = await readThreadLifecycleEvents(
        fixture,
        member.actor,
        sent.body.threadId,
      );
      expect(renamedTitles(events)).toStrictEqual(["Member chosen title"]);
    },
  );

  it(
    "auxiliary-generation-004 leaves the thread untitled after an unavailable provider",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const member = await createProSubscriptionMember(fixture);
      const privatePayload = "private-upstream-unavailable-503-detail";

      fixture.chatCallbacks.mockOpenRouterCompletions(() => {
        return new HttpResponse(privatePayload, { status: 503 });
      });

      const sent = await member.run(() => {
        return fixture.chat.requestSendEvent(
          member.actor,
          { prompt: immediateTitlePrompt, model: member.model },
          [201],
        );
      });
      if (sent.status !== 201) {
        throw new Error("Expected chat send to be accepted");
      }

      const events = await readThreadLifecycleEvents(
        fixture,
        member.actor,
        sent.body.threadId,
      );
      expect(renamedTitles(events)).toStrictEqual([]);
      expect(events).toContainEqual(
        expect.objectContaining({
          kind: "created",
          chatThreadId: sent.body.threadId,
        }),
      );
      expect(JSON.stringify(events)).not.toContain(privatePayload);
    },
  );

  it(
    "auxiliary-generation-008 leaves the thread untitled after an exhausted token budget",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const member = await createProSubscriptionMember(fixture);
      const privatePayload = "private-truncated-partial-title-fragment";

      fixture.chatCallbacks.mockOpenRouterCompletions(() => {
        return { content: privatePayload, finishReason: "length" };
      });

      const sent = await member.run(() => {
        return fixture.chat.requestSendEvent(
          member.actor,
          { prompt: immediateTitlePrompt, model: member.model },
          [201],
        );
      });
      if (sent.status !== 201) {
        throw new Error("Expected chat send to be accepted");
      }

      const events = await readThreadLifecycleEvents(
        fixture,
        member.actor,
        sent.body.threadId,
      );
      expect(renamedTitles(events)).toStrictEqual([]);
      expect(events).toContainEqual(
        expect.objectContaining({
          kind: "created",
          chatThreadId: sent.body.threadId,
        }),
      );
      expect(JSON.stringify(events)).not.toContain(privatePayload);
    },
  );

  it(
    "auxiliary-generation-009 leaves the thread untitled after generated text that interprets to nothing",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const member = await createProSubscriptionMember(fixture);
      const privatePayload = "---";

      fixture.chatCallbacks.mockOpenRouterCompletions(() => {
        return privatePayload;
      });

      const sent = await member.run(() => {
        return fixture.chat.requestSendEvent(
          member.actor,
          { prompt: immediateTitlePrompt, model: member.model },
          [201],
        );
      });
      if (sent.status !== 201) {
        throw new Error("Expected chat send to be accepted");
      }

      const events = await readThreadLifecycleEvents(
        fixture,
        member.actor,
        sent.body.threadId,
      );
      expect(renamedTitles(events)).toStrictEqual([]);
      expect(events).toContainEqual(
        expect.objectContaining({
          kind: "created",
          chatThreadId: sent.body.threadId,
        }),
      );
      expect(JSON.stringify(events)).not.toContain(privatePayload);
    },
  );

  it(
    "auxiliary-generation-001 titles a Slack reply from its visible text and screenshot only",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const integrations = createBddIntegrationApi(context);
      const slackOrg = createPublicSlackOrgApi(context);
      const owner = fixture.bdd.user({ orgRole: "org:admin" });
      const channelId = "C_ATLAS_BILLING";

      const [installed] = await Promise.all([
        slackOrg.installOrg({
          actor: owner,
          withConnection: true,
        }),
        fixture.api.configureRunnerGroup(),
      ]);

      const member = await createBuiltInChatMember(fixture, {
        actor: owner,
        runnerAlreadyConfigured: true,
        restoreExtra: () => {
          context.mocks.slack.apiCall.mockResolvedValue({ ok: true });
          context.mocks.slack.chat.postMessage.mockResolvedValue({
            ok: true,
            ts: "1710000000.000000",
            channel: channelId,
          });
        },
      });

      const colleagueSlackUserId = "U_ATLAS_FINANCE";
      mockSlackIdentityLookup(context, {
        id: colleagueSlackUserId,
        team_id: installed.slackWorkspaceId,
        real_name: "Maya Lin",
        profile: { display_name: "Maya Lin" },
      });

      const threadTs = "1710000100.000100";
      const mentionTs = "1710000100.000200";
      mockSlackIdentityLookup(context, {
        id: "U_OKOU_BOT",
        team_id: installed.slackWorkspaceId,
        real_name: "Okou",
        profile: { display_name: "Okou" },
      });
      context.mocks.slack.conversations.history.mockResolvedValue({
        ok: true,
        messages: [
          {
            ts: "1710000000.000001",
            user: colleagueSlackUserId,
            text: "Build an interactive music box",
          },
        ],
      });
      context.mocks.slack.conversations.replies.mockResolvedValue({
        ok: true,
        messages: [
          {
            ts: threadTs,
            user: colleagueSlackUserId,
            text: "Review the Computers page",
          },
          {
            ts: mentionTs,
            user: installed.slackUserId,
            text: "<@U_OKOU_BOT> Please fix this",
          },
        ],
      });

      const screenshot = "atlas-invoice-screenshot";
      const url = "https://files.slack.com/invoice.png";
      const titleRequests = captureTitleRequests(
        "Fix duplicate payments in Atlas invoice exports",
      );
      server.use(
        http.get(url, () => {
          return new HttpResponse(screenshot, {
            headers: { "content-type": "image/png" },
          });
        }),
      );

      await member.run(() => {
        return integrations.postSlackEvent(installed.slackWorkspaceId, {
          type: "app_mention",
          user: installed.slackUserId,
          channel: channelId,
          channel_type: "channel",
          ts: mentionTs,
          thread_ts: threadTs,
          files: [
            {
              id: "F_ATLAS",
              name: "invoice.png",
              mimetype: "image/png",
              size: screenshot.length,
              url_private_download: url,
            },
          ],
          text: "<@U_OKOU_BOT> Please fix this",
        });
      });

      const events = await readThreadLifecycleEvents(fixture, member.actor);
      expect(renamedTitles(events)).toStrictEqual([
        "Fix duplicate payments in Atlas invoice exports",
      ]);
      expect(titleRequests.models).toStrictEqual([
        "deepseek/deepseek-v4.1-flash-1214",
      ]);
      expect(titleRequests.contents).toStrictEqual([
        [
          {
            type: "text",
            text: "[File: invoice.png]\n\n@Okou Please fix this",
          },
          {
            type: "image_url",
            image_url: {
              url: `data:image/png;base64,${Buffer.from(screenshot).toString("base64")}`,
            },
          },
        ],
      ]);
    },
  );

  function captureTitleRequests(title: string) {
    const models: string[] = [];
    const contents: unknown[] = [];
    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        const body = parseTitleRequest(await request.json());
        // Auto also asks for a structured estimate on the same endpoint.
        if (body.response_format) {
          return openRouterTextResponse(JSON.stringify({ kind: "none" }));
        }
        models.push(body.model);
        for (const content of body.messages) {
          if (content.role === "user") {
            contents.push(content.content);
          }
        }
        return openRouterTextResponse(title);
      }),
    );
    return { models, contents };
  }

  function privateUploader(
    fixture: ReturnType<typeof createChatEventsFixture>,
    member: Awaited<ReturnType<typeof createBuiltInChatMember>>,
  ) {
    const privateBucket = env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
    if (!privateBucket) {
      throw new Error("Expected R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
    }

    return async (filename: string, contentType: string, bytes: Buffer) => {
      const prepared = await fixture.chat.prepareUpload(member.actor, {
        filename,
        contentType,
        size: bytes.byteLength,
      });
      member.storage.addObject({
        bucket: privateBucket,
        key: `private-artifacts/${prepared.id}/${sanitizeArtifactFilename(filename)}`,
        body: bytes,
        contentType,
        size: bytes.byteLength,
      });
      await fixture.chat.completeUpload(member.actor, { id: prepared.id });
      return {
        id: prepared.id,
        mimeType: contentType,
        base64: bytes.toString("base64"),
      };
    };
  }

  function paidResult({
    transcript = "Send the report.",
    finish = "stop",
    cachedTokens = 0,
    outputTokens = 24,
  } = {}) {
    return HttpResponse.json({
      choices: [
        {
          finish_reason: finish,
          message: { content: JSON.stringify({ transcript }) },
        },
      ],
      usage: {
        prompt_tokens: 120,
        prompt_tokens_details: {
          audio_tokens: 95,
          cached_tokens: cachedTokens,
        },
        completion_tokens: outputTokens,
        completion_tokens_details: { reasoning_tokens: 5 },
      },
    });
  }

  async function paidClip(
    respond: (attempt: number) => Response | Promise<Response> = () => {
      return paidResult();
    },
  ) {
    const fixture = createChatEventsFixture(context);
    const member = await createBuiltInChatMember(fixture);
    const upload = privateUploader(fixture, member);
    // FFmpeg anullsrc at 16 kHz mono. Writing WebM to pipe:1 without -t
    // leaves duration absent, as with a streaming recorder.
    const recording = async (filename: string, mime: string) => {
      return upload(
        filename,
        mime,
        await readFile(
          new URL("./fixtures/voice/" + filename, import.meta.url),
        ),
      );
    };
    const clip = await recording("silence-2s.wav", "audio/wav");
    const client = setupApp({ context, routes: transcribeRoutes })(
      transcribeContract,
    );
    const requests: OpenRouterVoiceRequest[] = [];
    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        requests.push((await request.json()) as OpenRouterVoiceRequest);
        return await respond(requests.length);
      }),
    );
    const transcribe = (fileIds = [clip.id], operationId?: string) => {
      createRouteMocks(context).clerk.session(
        member.actor.userId,
        member.actor.orgId,
        member.actor.orgRole,
      );
      return client.transcribe({
        headers: { authorization: "Bearer clerk-session" },
        body: { model: VOICE_TRANSCRIPTION_MODEL, fileIds, operationId },
      });
    };
    const billing = createRunsApi(context);
    const credits = async () => {
      const personal = await billing.readUsagePackCredits(member.actor);
      const shared = await billing.readBillingStatus(member.actor);
      return personal.totalCredits + shared.credits;
    };
    return { transcribe, requests, clip, credits, recording };
  }

  it("retains a paid operation for reconciliation when a partial cache hit has no audio split", async () => {
    const { transcribe, requests, credits } = await paidClip(() => {
      return paidResult({ cachedTokens: 30 });
    });
    const before = await credits();
    await accept(transcribe(), [503]);
    await accept(transcribe(), [409]);
    expect(requests).toHaveLength(1);
    await expect(credits()).resolves.toBe(before);
  });

  it("transcribes a paid private clip once and replays the checkpoint for the same operation", async () => {
    const { transcribe, requests, clip, credits } = await paidClip();
    const before = await credits();
    const first = await accept(transcribe(), [200]);
    expect(first.body).toStrictEqual({ transcript: "Send the report." });
    expect((await accept(transcribe(), [200])).body).toStrictEqual(first.body);
    // Each of the audio, text and output categories rounds up to one credit.
    await expect(credits()).resolves.toBe(before - 3);
    expect(requests[0]?.max_tokens).toBeLessThanOrEqual(1024);
    expect(requests).toMatchObject([
      {
        model: VOICE_TRANSCRIPTION_MODEL,
        messages: [
          { role: "system" },
          {
            role: "user",
            content: [
              {
                type: "input_audio",
                input_audio: { format: "wav", data: clip.base64 },
              },
            ],
          },
        ],
        response_format: {
          type: "json_schema",
          json_schema: { name: "ordered_voice_transcript", strict: true },
        },
      },
    ]);
  });

  it("budgets compressed and streaming clips in playback order, including repeats", async () => {
    const transcript = "你好。 Hello! مرحباً. नमस्ते। ".repeat(120);
    const { transcribe, recording, requests } = await paidClip((attempt) => {
      return attempt === 1
        ? paidResult({ transcript: "" })
        : paidResult({ transcript, outputTokens: 4200 });
    });
    const short = await recording("stream-2s.webm", "audio/webm");
    const flac = await recording("silence-180s.flac", "audio/flac");
    const stream = await recording("stream-180s.webm", "audio/webm");
    expect((await accept(transcribe([short.id]), [200])).body.transcript).toBe(
      "",
    );
    const mixed = [flac, stream, flac];
    for (const clips of [[flac], [stream], mixed]) {
      const result = await accept(
        transcribe(
          clips.map((clip) => {
            return clip.id;
          }),
        ),
        [200],
      );
      expect(result.body.transcript).toBe(transcript);
    }
    const budgets = requests.map((request) => {
      return request.max_tokens;
    });
    expect(budgets[0]).toBeLessThanOrEqual(1024);
    expect(budgets[1]).toBeGreaterThanOrEqual(4200);
    expect(budgets[2]).toBeGreaterThanOrEqual(4200);
    expect(budgets[2]).toBeLessThan(12_000);
    expect(budgets[3]).toBeGreaterThan(budgets[1]! + budgets[2]!);
    expect(requests[3]?.messages[1].content).toMatchObject(
      mixed.map((clip) => {
        return { input_audio: { data: clip.base64 } };
      }),
    );
    const longRecording = Array.from({ length: 32 }, () => {
      return flac.id;
    });
    await accept(transcribe(longRecording), [200]);
    expect(requests[4]?.max_tokens).toBe(65_536);
  });

  it.each([
    ["a length finish with valid JSON", { finish: "length" }],
    ["runaway text despite stop", { transcript: "abc".repeat(65_520) }],
    ["excess completion usage despite stop", { outputTokens: 65_520 }],
  ] as const)(
    "retains %s without delivering, charging or replaying",
    async (_, result) => {
      const { transcribe, requests, credits } = await paidClip(() => {
        return paidResult(result);
      });
      const before = await credits();
      await accept(transcribe(), [503]);
      await accept(transcribe(), [409]);
      expect(requests).toHaveLength(1);
      expect(requests[0]?.max_tokens).toBeLessThanOrEqual(1024);
      await expect(credits()).resolves.toBe(before);
    },
  );

  it("holds a timed-out short transcription for reconciliation", async () => {
    const deadline = new AbortController();
    const { transcribe, requests, credits } = await paidClip(() => {
      deadline.abort(new DOMException("Provider timed out", "TimeoutError"));
      return paidResult();
    });
    const before = await credits();
    await withNowScopeForTest(
      () => {
        return accept(transcribe(), [503]);
      },
      {
        value: undefined,
        startDeadline(milliseconds) {
          expect(milliseconds).toBeLessThanOrEqual(45_000);
          return deadline.signal;
        },
      },
    );
    await accept(transcribe(), [409]);
    expect(requests).toHaveLength(1);
    await expect(credits()).resolves.toBe(before);
  });

  it("does not resend a paid request while its result is unknown", async () => {
    const started = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    const { transcribe, credits, requests } = await paidClip(async () => {
      started.resolve();
      await release.promise;
      return paidResult();
    });
    const before = await credits();
    const first = transcribe();
    await started.promise;
    const concurrent = await transcribe();
    release.resolve();
    const completed = await accept(first, [200]);
    expect(concurrent.status).toBe(409);
    expect((await accept(transcribe(), [200])).body).toStrictEqual(
      completed.body,
    );
    expect(requests).toHaveLength(1);
    await expect(credits()).resolves.toBe(before - 3);
  });

  it("holds an unsettled checkpoint past the usage key lifetime without replaying the model", async () => {
    const { transcribe, requests, credits } = await paidClip(() => {
      // Advance the billing clock after the provider has received the claim.
      mockNow(now() + 5 * 86_400_000);
      return paidResult();
    });
    const before = await credits();
    await withNowScopeForTest(async () => {
      await accept(transcribe(), [409]);
      await accept(transcribe(), [409]);
    });
    await expect(credits()).resolves.toBe(before);
    // Restoring the clock puts the checkpoint back inside the safe window.
    const recovered = await accept(transcribe(), [200]);
    expect(recovered.body.transcript).toBe("Send the report.");
    await withNowScopeForTest(async () => {
      mockNow(now() + 5 * 86_400_000);
      expect((await accept(transcribe(), [200])).body).toStrictEqual(
        recovered.body,
      );
    });
    await expect(credits()).resolves.toBe(before - 3);
    expect(requests).toHaveLength(1);
  });

  it("allows an explicit retry after a rate limit and settles only the completed attempt", async () => {
    const { transcribe, requests, credits, clip } = await paidClip(
      (attempt) => {
        return attempt === 1
          ? new HttpResponse(null, { status: 429 })
          : paidResult();
      },
    );
    const operation = randomUUID();
    const request = () => {
      return transcribe([clip.id], operation);
    };
    const before = await credits();
    await accept(request(), [503]);
    await expect(credits()).resolves.toBe(before);
    const completed = await accept(request(), [200]);
    expect((await accept(request(), [200])).body).toStrictEqual(completed.body);
    await accept(transcribe([clip.id, clip.id], operation), [409]);
    expect(requests).toHaveLength(2);
    await expect(credits()).resolves.toBe(before - 3);
  });

  async function requestAttachmentTitle(
    prompt: string,
    attachments: readonly (readonly [string, string, Buffer?])[],
  ) {
    const fixture = createChatEventsFixture(context);
    const member = await createBuiltInChatMember(fixture);
    const upload = privateUploader(fixture, member);
    const uploads: Extract<UserMessageInputPart, { type: "file" }>[] = [];
    for (const [filename, contentType, bytes] of attachments) {
      const file = await upload(
        filename,
        contentType,
        bytes ?? Buffer.from(filename),
      );
      uploads.push({
        type: "file",
        fileId: file.id,
        filenameSnapshot: filename,
        contentType,
      });
    }
    const requests = captureTitleRequests("Review release demo");
    const sent = await member.run(() => {
      return fixture.chat.requestSendEvent(
        member.actor,
        {
          prompt,
          model: null,
          hasTextContent: true,
          userMessage: {
            version: 1,
            parts: [
              { type: "additional_info", text: "Unrelated music box task" },
              { type: "text", text: prompt },
              ...uploads,
            ],
          },
        },
        [201],
      );
    });
    if (sent.status !== 201) {
      throw new Error("Expected chat send to be accepted");
    }
    const events = await readThreadLifecycleEvents(
      fixture,
      member.actor,
      sent.body.threadId,
    );
    expect(renamedTitles(events)).toStrictEqual(["Review release demo"]);
    return requests;
  }

  it("auxiliary-generation-010 titles a mixed attachment request using the uploaded media beyond the text prefix", async () => {
    const media = [
      ["screen.png", "image/png"],
      ["report.pdf", "application/pdf"],
      ["note.wav", "audio/wav"],
      ["demo.mp4", "video/mp4"],
    ] as const;
    const prompt =
      "Review these attachments. ".repeat(8) + "Focus on release risks.";
    const requests = await requestAttachmentTitle(prompt, [
      ["data.csv", "text/csv"],
      ...media,
      ["extra.png", "image/png"],
    ]);
    expect(requests.models).toStrictEqual(["google/gemini-3.1-flash-lite"]);
    expect(requests.contents).toStrictEqual([
      [
        { type: "text", text: expect.stringContaining(prompt) },
        {
          type: "image_url",
          image_url: {
            url: `data:image/png;base64,${Buffer.from("screen.png").toString("base64")}`,
          },
        },
        {
          type: "file",
          file: {
            filename: "attachment.pdf",
            file_data: `data:application/pdf;base64,${Buffer.from("report.pdf").toString("base64")}`,
          },
        },
        {
          type: "input_audio",
          input_audio: {
            format: "wav",
            data: Buffer.from("note.wav").toString("base64"),
          },
        },
        {
          type: "video_url",
          video_url: {
            url: `data:video/mp4;base64,${Buffer.from("demo.mp4").toString("base64")}`,
          },
        },
      ],
    ]);
  });

  it("auxiliary-generation-011 keeps the text request when the attachment exceeds the title budget", async () => {
    const prompt = "Check the product demo";
    const requests = await requestAttachmentTitle(prompt, [
      ["recording.mp4", "video/mp4", Buffer.alloc(10 * 1024 * 1024 + 1)],
    ]);
    expect(requests.models).toStrictEqual([
      "deepseek/deepseek-v4.1-flash-1214",
    ]);
    expect(requests.contents).toStrictEqual([
      `${prompt}\n\n[File: recording.mp4]`,
    ]);
  });

  async function readVoiceTitles(source: "web" | "mcp") {
    const fixture = createChatEventsFixture(context);
    const member = await createBuiltInChatMember(fixture);
    const uploadPrivateClip = privateUploader(fixture, member);
    const [uploadedFirst, uploadedSecond] = await Promise.all([
      uploadPrivateClip(
        "clip-one.wav",
        "audio/wav",
        Buffer.from("RIFF-first-voice-recording-payload"),
      ),
      uploadPrivateClip(
        "clip-two.webm",
        "audio/webm",
        Buffer.from("WEBM-second-voice-recording-payload"),
      ),
    ]);
    // Order clips descending by id so SQL/UUID ordering cannot mask clip order.
    const orderedClips =
      uploadedFirst.id.toLowerCase() > uploadedSecond.id.toLowerCase()
        ? [uploadedFirst, uploadedSecond]
        : [uploadedSecond, uploadedFirst];

    const capturedAudio: {
      readonly mimeType: string;
      readonly data: string;
    }[] = [];
    let capturedUserPrompt = "";
    let titleModel = "";

    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        const body = parseTitleRequest(await request.json());
        if (body.response_format) {
          return openRouterTextResponse(JSON.stringify({ kind: "none" }));
        }
        titleModel = body.model;
        const userContent = body.messages.find((entry) => {
          return entry.role === "user";
        });
        const textParts: string[] = [];
        const audioParts: {
          readonly mimeType: string;
          readonly data: string;
        }[] = [];
        for (const part of Array.isArray(userContent?.content)
          ? userContent.content
          : []) {
          if ("text" in part) {
            textParts.push(part.text);
          } else if ("input_audio" in part) {
            audioParts.push({
              mimeType: "audio/" + part.input_audio.format,
              data: part.input_audio.data,
            });
          }
        }
        capturedUserPrompt = textParts.join("\n");
        capturedAudio.push(...audioParts);

        const matchesExpectedOrder =
          audioParts.length === 2 &&
          audioParts[0]?.mimeType === orderedClips[0]?.mimeType &&
          audioParts[0]?.data === orderedClips[0]?.base64 &&
          audioParts[1]?.mimeType === orderedClips[1]?.mimeType &&
          audioParts[1]?.data === orderedClips[1]?.base64;

        return openRouterTextResponse(
          matchesExpectedOrder
            ? "Quarterly renewal voice memo"
            : "Unexpected clip ordering",
        );
      }),
    );

    const userMessage = {
      version: 1 as const,
      parts: [
        {
          type: "voice" as const,
          clips: orderedClips.map(({ id: fileId }) => {
            return { fileId };
          }),
        },
      ],
    };
    const threadId = await member.run(async () => {
      if (source === "mcp") {
        const mcp = createMcpWebApi(context);
        const sent = await mcp.call(
          mcp.authorize(member.actor)(),
          "send_chat_message",
          { userMessage },
        );
        expect(
          sent.isError,
          JSON.stringify(sent.structuredContent),
        ).toBeFalsy();
        return mcpSendChatMessageOutputSchema.parse(sent.structuredContent)
          .threadId;
      }
      const sent = await fixture.chat.requestSendEvent(
        member.actor,
        {
          prompt: "[Voice message: 2 clips]",
          model: null,
          userMessage,
          hasTextContent: true,
        },
        [201],
      );
      if (sent.status !== 201) {
        throw new Error("Expected voice-only chat send to be accepted");
      }
      return sent.body.threadId;
    });

    const events = await readThreadLifecycleEvents(
      fixture,
      member.actor,
      threadId,
    );
    if (source === "mcp") {
      const { events: messages } = await fixture.chat.listThreadEvents(
        member.actor,
        threadId,
      );
      expect(messages).toContainEqual(
        expect.objectContaining({
          eventType: "input.prompt",
          runId: expect.any(String),
          userMessage: expect.objectContaining({
            parts: expect.arrayContaining([
              expect.objectContaining({
                type: "voice",
                clips: orderedClips.map(({ id: fileId }) => {
                  return expect.objectContaining({ fileId });
                }),
              }),
              expect.objectContaining({
                kind: "mcp",
                type: "source",
                clientId: "mcp_test_client",
              }),
            ]),
          }),
        }),
      );
    }
    expect(titleModel).toBe("google/gemini-3.1-flash-lite");
    expect(capturedUserPrompt).toBe("[Voice message: 2 clips]");
    expect(capturedAudio).toStrictEqual(
      orderedClips.map((clip) => {
        return { mimeType: clip.mimeType, data: clip.base64 };
      }),
    );
    return renamedTitles(events);
  }

  it(
    "pf-059 titles a voice-only conversation from its private recordings in order",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(readVoiceTitles("web")).resolves.toStrictEqual([
        "Quarterly renewal voice memo",
      ]);
    },
  );
});
