import { randomUUID } from "node:crypto";
import {
  chatThreadMetadataContract,
  chatThreadModelSelectionContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  isV2ModelAvailable,
  modelsV2Contract,
} from "@okouai/api-contracts/contracts/models";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { chatThreadRoutes } from "../chat-threads";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { modelsV2Routes } from "../models";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { credentials } from "./helpers/codex-reset-credit-expiry";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const bdd = createBddApi(context);
const runCredentials = createRunExecutionCredentials(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

const app = setupApp({
  context,
  routes: [...chatThreadRoutes, ...meModelProvidersUpsertRoutes],
});
const threadsApi = app(chatThreadsContract);
const metadataApi = app(chatThreadMetadataContract);
const modelSelectionApi = app(chatThreadModelSelectionContract);
const providersApi = app(personalModelProvidersMainContract);

function signIn(user: ApiTestUser, orgIdOverride?: string) {
  createRouteMocks(context).clerk.session(
    user.userId,
    orgIdOverride ?? user.orgId,
    user.orgRole ?? "org:admin",
  );
  return headers;
}

async function connectClaude(user: ApiTestUser): Promise<void> {
  mockClaudeCodeTokenEndpoint();
  await createRunsApi(context).createPersonalModelProvider(user, {
    type: "claude-code-oauth-token",
    secret: `claude-token-${randomUUID()}`,
  });
}

async function connectCodex(user: ApiTestUser): Promise<void> {
  await accept(
    providersApi.upsert({
      headers: signIn(user),
      body: {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: { CODEX_AUTH_JSON: credentials().raw },
      },
    }),
    [201],
  );
}

async function readMetadata(user: ApiTestUser, threadId: string) {
  const response = await accept(
    metadataApi.get({
      headers: signIn(user),
      params: { id: threadId },
    }),
    [200],
  );
  return response.body;
}

async function readFeed(user: ApiTestUser, orgIdOverride?: string) {
  const response = await accept(
    threadsApi.events({
      headers: signIn(user, orgIdOverride),
      query: {},
    }),
    [200],
  );
  return response.body;
}

describe("POST /api/chat-threads/:id/model-selection", () => {
  it("separates a Run's chat selection from the personal CLI's new-chat default", async () => {
    const member = bdd.user();
    await connectCodex(member);
    const run = await runCredentials.forActor(member);
    const cli = await createRunsApi(context).createCliToken(member);
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const runHeaders = { authorization: `Bearer ${run.token}` };
    const cliHeaders = { authorization: `Bearer ${cli.token}` };
    const defaults = setupApp({
      context,
      routes: [...modelsV2Routes, ...userModelPreferenceRoutes],
    });
    const models = defaults(modelsV2Contract);
    const preferences = defaults(userModelPreferenceContract);
    const params = { id: run.threadId };
    const chatModel = "gpt-6-luna";

    async function catalog() {
      return (await accept(models.list({ headers: runHeaders }), [200])).body;
    }

    async function readChatModel() {
      const response = await accept(
        metadataApi.get({ headers: runHeaders, params }),
        [200],
      );
      return response.body.selectedModel;
    }

    const body = { selectedModel: "gpt-6-sol", serviceTier: null };
    const initial = await catalog();
    expect(initial.preference.selectedModel).toBe("auto");
    expect(initial.models.filter(isV2ModelAvailable)).toContainEqual(
      expect.objectContaining({ id: body.selectedModel }),
    );
    await accept(
      modelSelectionApi.update({
        headers: runHeaders,
        params,
        body: { model: chatModel },
      }),
      [204],
    );

    await accept(preferences.update({ headers: runHeaders, body }), [403]);
    expect((await catalog()).preference).toStrictEqual(initial.preference);
    await expect(readChatModel()).resolves.toBe(chatModel);

    await accept(preferences.update({ headers: cliHeaders, body }), [200]);
    expect((await catalog()).preference).toMatchObject(body);
    await expect(readChatModel()).resolves.toBe(chatModel);
  });

  it("rolls back both preference events on a partial collision and accepts a matching replay", async () => {
    const member = bdd.user();
    await connectClaude(member);
    const {
      body: { id },
    } = await accept(
      threadsApi.create({
        headers: signIn(member),
        body: { model: "claude-sonnet-5-5" },
      }),
      [201],
    );
    const eventId = randomUUID();
    const tierId = randomUUID();
    const change = (model: string, serviceTierEventId: string) => {
      return modelSelectionApi.update({
        headers: signIn(member),
        params: { id },
        body: { model, eventId, serviceTierEventId },
      });
    };
    await accept(change("claude-opus-5-5", eventId), [400]);
    await expect(readMetadata(member, id)).resolves.toMatchObject({
      selectedModel: "claude-sonnet-5-5",
    });
    await accept(change("claude-opus-5-5", tierId), [204]);
    await accept(change("claude-opus-5-5", tierId), [204]);
    await accept(change("claude-sonnet-5-5", randomUUID()), [400]);
    await expect(readMetadata(member, id)).resolves.toMatchObject({
      selectedModel: "claude-opus-5-5",
    });
    await expect(readFeed(member)).resolves.toMatchObject({
      events: [
        { kind: "created", seqId: 1 },
        { kind: "model_selection_updated", seqId: 2, id: eventId },
        { kind: "service_tier_updated", seqId: 3, id: tierId },
      ],
    });
  });
  it("chat-threads-model-selection-005 rejects an unavailable personal subscription without mutating selection", async () => {
    const member = bdd.user();
    await connectClaude(member);

    const created = await accept(
      threadsApi.create({
        headers: signIn(member),
        body: { title: "Unavailable personal", model: "claude-sonnet-5-5" },
      }),
      [201],
    );
    const threadId = created.body.id;

    const rejected = await accept(
      modelSelectionApi.update({
        headers: signIn(member),
        params: { id: threadId },
        body: { model: "gpt-6-luna" },
      }),
      [400],
    );
    expect(rejected.body.error.message).toMatch(/Okou/);
    expect(rejected.body.error.message).toMatch(/connect/i);

    expect((await readMetadata(member, threadId)).selectedModel).toBe(
      "claude-sonnet-5-5",
    );

    await accept(
      modelSelectionApi.update({
        headers: signIn(member),
        params: { id: threadId },
        body: { model: "claude-opus-5-5" },
      }),
      [204],
    );

    expect((await readMetadata(member, threadId)).selectedModel).toBe(
      "claude-opus-5-5",
    );
  });

  it("chat-threads-model-selection-003 refuses missing, foreign-owned and wrong-org targets without metadata or event effects", async () => {
    const owner = bdd.user();
    if (!owner.orgId) {
      throw new Error("Expected owner orgId");
    }
    const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    const otherOrgId = `org_${randomUUID()}`;
    await connectClaude(owner);

    const created = await accept(
      threadsApi.create({
        headers: signIn(owner),
        body: { title: "Owned thread", model: "claude-sonnet-5-5" },
      }),
      [201],
    );
    const threadId = created.body.id;

    const ownerMetadataBefore = await readMetadata(owner, threadId);
    const ownerFeedBefore = await readFeed(owner);
    const peerFeedBefore = await readFeed(peer);
    const otherOrgFeedBefore = await readFeed(owner, otherOrgId);

    await accept(
      modelSelectionApi.update({
        headers: signIn(owner),
        params: { id: randomUUID() },
        body: { model: null },
      }),
      [404],
    );
    await accept(
      modelSelectionApi.update({
        headers: signIn(peer),
        params: { id: threadId },
        body: { model: null },
      }),
      [404],
    );
    await accept(
      modelSelectionApi.update({
        headers: signIn(owner, otherOrgId),
        params: { id: threadId },
        body: { model: null },
      }),
      [404],
    );

    await expect(readMetadata(owner, threadId)).resolves.toStrictEqual(
      ownerMetadataBefore,
    );
    await expect(readFeed(owner)).resolves.toStrictEqual(ownerFeedBefore);
    await expect(readFeed(peer)).resolves.toStrictEqual(peerFeedBefore);
    await expect(readFeed(owner, otherOrgId)).resolves.toStrictEqual(
      otherOrgFeedBefore,
    );
  });

  it("chat-threads-model-selection-008 preserves each model's effort on a model switch", async () => {
    const member = bdd.user();
    await connectClaude(member);

    const created = await accept(
      threadsApi.create({
        headers: signIn(member),
        body: { title: "Effort switch", model: "claude-sonnet-5-5" },
      }),
      [201],
    );
    const threadId = created.body.id;

    await accept(
      modelSelectionApi.update({
        headers: signIn(member),
        params: { id: threadId },
        body: { model: "claude-sonnet-5-5", reasoningEffort: "extra" },
      }),
      [204],
    );

    await accept(
      modelSelectionApi.update({
        headers: signIn(member),
        params: { id: threadId },
        body: { model: "claude-opus-5-5" },
      }),
      [204],
    );

    const metadata = await readMetadata(member, threadId);
    expect(metadata.selectedModel).toBe("claude-opus-5-5");
    expect(metadata.modelSettings["claude-sonnet-5-5"]).toStrictEqual({
      effort: "extra",
    });
  });

  it("auto-run-routing-001 stores canonical Auto when a Pro member creates a thread with null model intent", async () => {
    const owner = bdd.user();
    await Promise.all([
      createRunsApi(context).grantProEntitlement(owner),
      connectClaude(owner),
    ]);
    const { body: created } = await accept(
      threadsApi.create({ headers: signIn(owner), body: { model: null } }),
      [201],
    );
    const [metadata, feed] = await Promise.all([
      readMetadata(owner, created.id),
      readFeed(owner),
    ]);
    expect(metadata.selectedModel).toBe("auto");
    expect(feed.events).toContainEqual(
      expect.objectContaining({
        kind: "created",
        chatThreadId: created.id,
        selectedModel: "auto",
      }),
    );
  });

  it("chat-events-effort-009 exposes Standard, Fast and cleared tier for direct OpenAI Astra", async () => {
    const member = bdd.user();
    await connectCodex(member);
    const model = "gpt-6-astra";
    const headers = signIn(member);
    const { body: created } = await accept(
      threadsApi.create({ headers, body: { model, serviceTier: null } }),
      [201],
    );
    await expect(readMetadata(member, created.id)).resolves.toMatchObject({
      selectedModel: model,
      serviceTier: null,
    });
    const params = { id: created.id };
    await accept(
      modelSelectionApi.update({
        headers,
        params,
        body: { model, codexServiceTier: "fast" },
      }),
      [204],
    );
    await expect(readMetadata(member, created.id)).resolves.toMatchObject({
      selectedModel: model,
      serviceTier: "priority",
    });
    await accept(
      modelSelectionApi.update({
        headers,
        params,
        body: { model, codexServiceTier: null },
      }),
      [204],
    );
    await expect(readMetadata(member, created.id)).resolves.toMatchObject({
      selectedModel: model,
      serviceTier: null,
    });
  });

  it("chat-threads-model-selection-004 saves and emits actual Codex Fast, preserves it for effort, and resets to standard", async () => {
    const owner = bdd.user();
    await connectClaude(owner);
    await connectCodex(owner);

    const created = await accept(
      threadsApi.create({
        headers: signIn(owner),
        body: { title: "Codex Fast", model: "gpt-6-luna" },
      }),
      [201],
    );
    const threadId = created.body.id;

    const fastModelEventId = randomUUID();
    const fastTierEventId = randomUUID();
    await accept(
      modelSelectionApi.update({
        headers: signIn(owner),
        params: { id: threadId },
        body: {
          model: "gpt-6-luna",
          codexServiceTier: "fast",
          eventId: fastModelEventId,
          serviceTierEventId: fastTierEventId,
        },
      }),
      [204],
    );
    const stage1 = await readMetadata(owner, threadId);
    expect(stage1.serviceTier).toBe("priority");

    const effortModelEventId = randomUUID();
    const effortTierEventId = randomUUID();
    await accept(
      modelSelectionApi.update({
        headers: signIn(owner),
        params: { id: threadId },
        body: {
          model: "gpt-6-luna",
          reasoningEffort: "high",
          eventId: effortModelEventId,
          serviceTierEventId: effortTierEventId,
        },
      }),
      [204],
    );
    const stage2 = await readMetadata(owner, threadId);
    expect(stage2.serviceTier).toBe("priority");

    const resetModelEventId = randomUUID();
    const resetTierEventId = randomUUID();
    await accept(
      modelSelectionApi.update({
        headers: signIn(owner),
        params: { id: threadId },
        body: {
          model: "gpt-6-luna",
          eventId: resetModelEventId,
          serviceTierEventId: resetTierEventId,
        },
      }),
      [204],
    );
    const stage3 = await readMetadata(owner, threadId);
    expect(stage3.serviceTier).toBeNull();

    const feedAfterReset = await readFeed(owner);
    const pairs = [
      {
        modelEventId: fastModelEventId,
        tierEventId: fastTierEventId,
        tier: "priority",
      },
      {
        modelEventId: effortModelEventId,
        tierEventId: effortTierEventId,
        tier: "priority",
      },
      {
        modelEventId: resetModelEventId,
        tierEventId: resetTierEventId,
        tier: null,
      },
    ] as const;
    for (const pair of pairs) {
      const idx = feedAfterReset.events.findIndex((event) => {
        return event.id === pair.modelEventId;
      });
      expect(idx).toBeGreaterThanOrEqual(0);
      expect(feedAfterReset.events[idx]).toMatchObject({
        id: pair.modelEventId,
        kind: "model_selection_updated",
        selectedModel: "gpt-6-luna",
      });
      expect(feedAfterReset.events[idx + 1]).toMatchObject({
        id: pair.tierEventId,
        kind: "service_tier_updated",
        serviceTier: pair.tier,
      });
    }

    await accept(
      modelSelectionApi.update({
        headers: signIn(owner),
        params: { id: threadId },
        body: { model: "gpt-6-luna", codexServiceTier: "fast" },
      }),
      [204],
    );
    const metadataBeforeSonnet = await readMetadata(owner, threadId);
    const feedBeforeSonnet = await readFeed(owner);

    const sonnetWithEffort = await accept(
      modelSelectionApi.update({
        headers: signIn(owner),
        params: { id: threadId },
        body: { model: "claude-sonnet-5-5", reasoningEffort: "high" },
      }),
      [400],
    );
    expect(sonnetWithEffort.body.error.message).toBe(
      "Fast mode is unavailable for this model route",
    );

    const sonnetWithFast = await accept(
      modelSelectionApi.update({
        headers: signIn(owner),
        params: { id: threadId },
        body: { model: "claude-sonnet-5-5", codexServiceTier: "fast" },
      }),
      [400],
    );
    expect(sonnetWithFast.body.error.message).toBe(
      "Fast mode is unavailable for this model route",
    );

    await expect(readMetadata(owner, threadId)).resolves.toStrictEqual(
      metadataBeforeSonnet,
    );
    await expect(readFeed(owner)).resolves.toStrictEqual(feedBeforeSonnet);
  });
});
