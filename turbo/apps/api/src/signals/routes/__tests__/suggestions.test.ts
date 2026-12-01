import type { infer as zInfer } from "zod";
import type { userMessageDocumentSchema } from "@okouai/api-contracts/validators/chat-threads";
import { Buffer } from "node:buffer";
import { randomUUID, createHash } from "node:crypto";
import { suggestionContextPart } from "@okouai/api-contracts/contracts/suggestion-context";
import { chatEventsRoutes } from "../chat-events";
import { describe, expect, it } from "vitest";
import {
  feedContract,
  SUGGESTION_RETENTION_MS,
  type SuggestionCreate,
  type SuggestionOption,
} from "@okouai/api-contracts/contracts/feed";
import {
  chatThreadsContract,
  chatThreadByIdContract,
  chatThreadMetadataContract,
  chatEventsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { feedRoutes } from "../feed";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { chatThreadDeleteRoutes } from "../chat-threads-delete";
import { chatThreadGetRoutes } from "../chat-threads-get";
import { chatInputStatusRoutes } from "../chat-input-status";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { cronCleanupSuggestionsContract } from "@okouai/api-contracts/contracts/cron";
import { createRouteMocks } from "./helpers/route-test";
import { cronCleanupSuggestionsRoutes } from "../cron-cleanup-suggestions";
import { mockNow, now } from "../../../lib/time";
import { mockEnv } from "../../../lib/env";

type UserMessageDocument = zInfer<typeof userMessageDocumentSchema>;
const context = testContext();
const humanHeaders = { authorization: "Bearer clerk-session" } as const;
function client() {
  return setupApp({ context, routes: feedRoutes })(feedContract);
}
function cleanupClient() {
  return setupApp({ context, routes: cronCleanupSuggestionsRoutes })(
    cronCleanupSuggestionsContract,
  );
}
const cronSecret = "suggestion-retention-test-secret";
function input(priority = 0): SuggestionCreate {
  return {
    id: randomUUID(),
    priority,
    content: {
      title: "Review the project update",
      rationale: "A decision needs your input",
      customOption: {
        id: "custom",
        threadId: null,
        draft: {
          draftUserMessage: {
            version: 1,
            parts: [
              {
                type: "feedback",
                quote:
                  "Launch background: source launch-plan-v2. Budget and owner are not confirmed.",
                note: [],
              },
            ],
          },
          draftAttachments: null,
        },
      },
      options: [makeOption()],
    },
    type: "suggestion",
  };
}
function makeOption(
  overrides: Partial<SuggestionOption> = {},
): SuggestionOption {
  return {
    id: "review",
    label: "Review update",
    description: "Review the project and prepare the next step",
    threadId: null,
    draft: {
      draftUserMessage: {
        version: 1,
        parts: [
          {
            type: "text",
            text: "Review the project update and prepare the next steps.",
          },
        ],
      },
      draftAttachments: null,
    },
    ...overrides,
  };
}

function presetAttempt(
  card: Pick<SuggestionCreate, "id" | "content">,
  index = 0,
) {
  const option = card.content.options[index];
  const userMessage = option?.draft.draftUserMessage;
  if (!option || !userMessage) {
    throw new Error("Expected a displayed preset with a prepared message");
  }
  return {
    clientThreadId: randomUUID(),
    chatThreadEventId: randomUUID(),
    clientEventId: randomUUID(),
    suggestionPreset: {
      cardId: card.id,
      optionId: option.id,
      title: card.content.title,
    },
    prompt: "Review the project update and prepare the next steps.",
    hasTextContent: true,
    userMessage,
  };
}

async function expectPresetChat(attempt: ReturnType<typeof presetAttempt>) {
  const app = setupApp({
    context,
    routes: [...chatThreadGetRoutes, ...chatInputStatusRoutes],
  });
  const thread = await accept(
    app(chatThreadMetadataContract).get({
      headers: humanHeaders,
      params: { id: attempt.clientThreadId },
    }),
    [200],
  );
  expect(thread.body.title).toBe(attempt.suggestionPreset.title);
  const observed = await accept(
    app(chatInputStatusContract).get({
      headers: humanHeaders,
      params: {
        threadId: attempt.clientThreadId,
        eventId: attempt.clientEventId,
      },
    }),
    [200],
  );
  expect(observed.body.input?.eventId).toBe(attempt.clientEventId);
}

async function primaryRun() {
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const actor = bdd.user();
  await bdd.provisionWorkspace(actor);
  if (!actor.orgId) {
    throw new Error("Expected a workspace member");
  }
  await bdd.completeOnboarding(actor);
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const runnerGroup = await runs.configureRunnerGroup();
  await runs.grantProEntitlement(actor);
  await runs.ensurePersonalSubscriptionModel(actor, {
    model: "claude-fable-5-1",
  });
  await runs.heartbeatRunner(runnerGroup);
  const run = await runs.createThreadRun(actor, {
    model: "claude-fable-5-1",
    prompt: "Curate useful suggestions",
  });
  const execution = await runs.executionInput(run.runId);
  return {
    actor: { ...actor, orgId: actor.orgId },
    runnerGroup,
    headers: { authorization: `Bearer ${okouTokenFromExecution(execution)}` },
    prompt: execution.appendSystemPrompt ?? "",
  };
}
describe("Agent suggestions", () => {
  it("counts unread cards on the visible page and updates the count after read receipts", async () => {
    const fixture = await primaryRun();
    createRouteMocks(context).clerk.session(
      fixture.actor.userId,
      fixture.actor.orgId,
    );
    const api = client();
    expect(
      (await accept(api.summary({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({
      unreadCount: 0,
      hasUnread: false,
      firstItem: null,
    });
    const cards = Array.from({ length: 6 }, (_, priority) => {
      return input(Math.max(0, priority - 1));
    });
    for (const body of cards) {
      await accept(api.create({ headers: fixture.headers, body }), [200]);
    }
    const displayed = await accept(api.list({ headers: humanHeaders }), [200]);
    expect(displayed.body.items).toHaveLength(5);
    expect(displayed.body.nextCursor).toBeUndefined();
    const [tailDisplayed] = displayed.body.items.slice(-1);
    if (!tailDisplayed) {
      throw new Error("Expected a trailing displayed card");
    }
    const drainingCursor = Buffer.from(
      JSON.stringify({
        priority: tailDisplayed.priority,
        createdAt: tailDisplayed.createdAt,
        id: tailDisplayed.id,
      }),
    ).toString("base64url");
    expect(
      (
        await accept(
          api.list({
            headers: humanHeaders,
            query: { cursor: drainingCursor },
          }),
          [200],
        )
      ).body,
    ).toStrictEqual({ items: [], receipts: [] });
    await accept(
      api.list({
        headers: humanHeaders,
        query: { cursor: "not-a-valid-cursor" },
      }),
      [400],
    );
    expect(
      (await accept(api.summary({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({
      unreadCount: 5,
      hasUnread: true,
      firstItem: displayed.body.items[0],
    });
    const overflow = cards.find((card) => {
      return !displayed.body.items.some((item) => {
        return item.id === card.id;
      });
    });
    if (!overflow) {
      throw new Error("Expected the overflow card");
    }
    const [firstDisplayed] = displayed.body.items;
    if (!firstDisplayed) {
      throw new Error("Expected a displayed card");
    }
    const receipt = await accept(
      api.markRead({
        headers: humanHeaders,
        params: { id: firstDisplayed.id },
      }),
      [200],
    );
    const repeated = await accept(
      client().markRead({
        headers: humanHeaders,
        params: { id: firstDisplayed.id },
      }),
      [200],
    );
    expect(repeated.body.readAt).toBe(receipt.body.readAt);
    expect(
      (await accept(api.summary({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({
      unreadCount: 4,
      hasUnread: true,
      firstItem: firstDisplayed,
    });
    for (const card of displayed.body.items.slice(1)) {
      await accept(
        api.markRead({ headers: humanHeaders, params: { id: card.id } }),
        [200],
      );
    }
    expect(
      (await accept(client().summary({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({
      unreadCount: 0,
      hasUnread: false,
      firstItem: displayed.body.items[0],
    });
    expect(
      (await accept(api.list({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual(displayed.body);
    await accept(
      api.consume({
        headers: humanHeaders,
        params: { id: firstDisplayed.id },
        body: { optionId: "review" },
      }),
      [200],
    );
    const afterConsume = await accept(
      api.list({ headers: humanHeaders }),
      [200],
    );
    expect(afterConsume.body.items).toHaveLength(5);
    expect(
      afterConsume.body.items.some((item) => {
        return item.id === overflow.id;
      }),
    ).toBeTruthy();
    expect(
      (await accept(api.summary({ headers: humanHeaders }), [200])).body,
    ).toMatchObject({ unreadCount: 1, hasUnread: true });
    await accept(
      api.markRead({ headers: humanHeaders, params: { id: overflow.id } }),
      [200],
    );
    expect(
      (await accept(client().summary({ headers: humanHeaders }), [200])).body,
    ).toMatchObject({ unreadCount: 0, hasUnread: false });
    await accept(
      api.create({ headers: fixture.headers, body: input(12) }),
      [200],
    );
    expect(
      (await accept(api.summary({ headers: humanHeaders }), [200])).body,
    ).toMatchObject({ unreadCount: 1, hasUnread: true });
  });

  it("keeps delivered cards when a source is disabled, persists partial source choices and resumes alerts when enabled", async () => {
    const fixture = await primaryRun();
    createRouteMocks(context).clerk.session(
      fixture.actor.userId,
      fixture.actor.orgId,
    );
    const api = client();
    const original = await accept(
      api.create({ headers: fixture.headers, body: input() }),
      [200],
    );
    const changed = await accept(
      api.updateSources({
        headers: humanHeaders,
        body: { suggestions: false, offers: false, systemUpdates: false },
      }),
      [200],
    );
    expect(changed.body).toStrictEqual({
      suggestions: false,
      whatsNew: true,
      offers: false,
      systemUpdates: false,
    });
    await accept(
      api.updateSources({ headers: humanHeaders, body: { whatsNew: false } }),
      [200],
    );
    expect(
      (await accept(client().sources({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({
      suggestions: false,
      whatsNew: false,
      offers: false,
      systemUpdates: false,
    });
    expect(
      (await accept(api.summary({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({
      unreadCount: 0,
      hasUnread: false,
      firstItem: original.body,
    });
    await accept(
      api.create({ headers: fixture.headers, body: input() }),
      [403],
    );
    expect(
      (await accept(api.list({ headers: humanHeaders }), [200])).body.items,
    ).toStrictEqual([original.body]);
    await accept(
      api.updateSources({ headers: humanHeaders, body: { suggestions: true } }),
      [200],
    );
    expect(
      (await accept(api.summary({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({
      unreadCount: 1,
      hasUnread: true,
      firstItem: original.body,
    });
    const resumed = await accept(
      api.create({ headers: fixture.headers, body: input() }),
      [200],
    );
    expect(
      (await accept(api.list({ headers: humanHeaders }), [200])).body.items,
    ).toHaveLength(2);
    expect(resumed.body.state.status).toBe("active");
  });

  it("protects For you preferences and read receipts across owners", async () => {
    const fixture = await primaryRun();
    const card = await accept(
      client().create({ headers: fixture.headers, body: input() }),
      [200],
    );
    createRouteMocks(context).clerk.session(
      fixture.actor.userId,
      fixture.actor.orgId,
    );
    await accept(client().summary({ headers: {} }), [401]);
    const saved = await accept(
      client().updateSources({
        headers: fixture.headers,
        body: { offers: false },
      }),
      [200],
    );
    expect(saved.body.offers).toBeFalsy();
    const other = {
      userId: `user_${randomUUID()}`,
      orgId: fixture.actor.orgId,
    };
    createRouteMocks(context).clerk.session(other.userId, other.orgId);
    await accept(
      client().markRead({
        headers: humanHeaders,
        params: { id: card.body.id },
      }),
      [404],
    );
    expect(
      (await accept(client().sources({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({
      suggestions: true,
      whatsNew: true,
      offers: true,
      systemUpdates: true,
    });
    expect(
      (await accept(client().summary({ headers: humanHeaders }), [200])).body,
    ).toStrictEqual({ unreadCount: 0, hasUnread: false, firstItem: null });
  });

  it("pages management without hiding overflow cards or coupling their feedback", async () => {
    const fixture = await primaryRun();
    const inputs = Array.from({ length: 105 }, (_, priority) => {
      return input(priority);
    });
    await Promise.all(
      inputs.map((body) => {
        return accept(
          client().create({ headers: fixture.headers, body }),
          [200],
        );
      }),
    );
    const first = await accept(
      client().manage({ headers: fixture.headers, query: {} }),
      [200],
    );
    expect(first.body.items).toHaveLength(100);
    expect(first.body.nextAfter).not.toBeNull();
    const next = await accept(
      client().manage({
        headers: fixture.headers,
        query: { after: first.body.nextAfter ?? undefined },
      }),
      [200],
    );
    expect(next.body.items).toHaveLength(5);
    expect(next.body.nextAfter).toBeNull();
    expect(
      new Set(
        [...first.body.items, ...next.body.items].map((item) => {
          return item.id;
        }),
      ).size,
    ).toBe(105);
    const homepage = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(
      homepage.body.items.map((item) => {
        return item.priority;
      }),
    ).toStrictEqual([104, 103, 102, 101, 100]);
    const [one, two] = homepage.body.items.filter((item) => {
      return item.type === "suggestion";
    });
    if (!one || !two) {
      throw new Error("Expected two cards");
    }
    const responses = await Promise.all(
      [one, two].map((item) => {
        return accept(
          client().feedback({
            headers: humanHeaders,
            params: { id: item.id },
            body: {
              id: randomUUID(),
              kind: "not_planned",
              note: "",
              targetId: null,
            },
          }),
          [200],
        );
      }),
    );
    expect(responses).toHaveLength(2);
    const remaining = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(remaining.body.items).toHaveLength(5);
    expect(remaining.body.receipts).toStrictEqual(
      expect.arrayContaining(
        [one, two].map((item) => {
          return expect.objectContaining({
            id: item.id,
            state: expect.objectContaining({
              feedbacks: [
                expect.objectContaining({
                  kind: "not_planned",
                  context: expect.objectContaining({
                    title: item.content.title,
                    rationale: item.content.rationale,
                  }),
                }),
              ],
            }),
          });
        }),
      ),
    );
    expect(
      remaining.body.items.some((item) => {
        return item.id === one.id || item.id === two.id;
      }),
    ).toBeFalsy();
  });
  it("renews a card for 24 hours after an update", async () => {
    const start = now();
    mockNow(start);
    const fixture = await primaryRun();
    const suggestion = input();
    const created = await accept(
      client().create({ headers: fixture.headers, body: suggestion }),
      [200],
    );
    expect(created.body.expiresAt).toBe(
      new Date(start + SUGGESTION_RETENTION_MS).toISOString(),
    );

    mockNow(start + 60_000);
    const updated = await accept(
      client().update({
        headers: fixture.headers,
        params: { id: suggestion.id },
        body: {
          priority: 50,
          content: {
            title: "Review the latest project update",
          },
        },
      }),
      [200],
    );
    expect(updated.body.expiresAt).toBe(
      new Date(start + SUGGESTION_RETENTION_MS + 60_000).toISOString(),
    );
    expect(updated.body.createdAt).toBe(created.body.createdAt);
    mockNow(start + SUGGESTION_RETENTION_MS);
    const current = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(current.body.items).toHaveLength(1);
    mockNow(start + SUGGESTION_RETENTION_MS + 60_000);
    const expired = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(expired.body.items).toStrictEqual([]);
  });
  it("honors an earlier deadline and caps a later deadline at 24 hours", async () => {
    const start = now();
    mockNow(start);
    const fixture = await primaryRun();
    const early = {
      ...input(),
      expiresAt: new Date(start + 60_000).toISOString(),
    };
    await accept(
      client().create({ headers: fixture.headers, body: early }),
      [200],
    );
    const capped = await accept(
      client().create({
        headers: fixture.headers,
        body: {
          ...input(),
          expiresAt: new Date(
            start + 2 * SUGGESTION_RETENTION_MS,
          ).toISOString(),
        },
      }),
      [200],
    );
    expect(capped.body.expiresAt).toBe(
      new Date(start + SUGGESTION_RETENTION_MS).toISOString(),
    );
    await accept(
      client().update({
        headers: fixture.headers,
        params: { id: capped.body.id },
        body: { expiresAt: new Date(start + 120_000).toISOString() },
      }),
      [200],
    );
    await accept(
      client().create({
        headers: fixture.headers,
        body: { ...input(), expiresAt: new Date(start - 1000).toISOString() },
      }),
      [400],
    );
    mockNow(start + 60_000);
    const listed = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(
      listed.body.items.map((item) => {
        return item.id;
      }),
    ).toStrictEqual([capped.body.id]);
    await accept(
      client().update({
        headers: fixture.headers,
        params: { id: early.id },
        body: { priority: 100 },
      }),
      [409],
    );
    const consumed = await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: early.id },
        body: { optionId: "review" },
      }),
      [200],
    );
    expect(consumed.body).toMatchObject({
      id: early.id,
      content: {
        options: early.content.options,
      },
      state: {
        status: "consumed",
        selectedOptionId: "review",
      },
      type: "suggestion",
    });
    mockNow(start + 120_000);
    const expired = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(expired.body.items).toStrictEqual([]);
  });
  it("retains selected, dismissed and withdrawn feedback for 24 hours after processing", async () => {
    const start = now();
    mockNow(start);
    const fixture = await primaryRun();
    const selected = input();
    const dismissed = input();
    const withdrawn = input();
    for (const suggestion of [selected, dismissed, withdrawn]) {
      await accept(
        client().create({ headers: fixture.headers, body: suggestion }),
        [200],
      );
    }
    const processedAt = start + 60_000;
    mockNow(processedAt);
    await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: selected.id },
        body: { optionId: "review" },
      }),
      [200],
    );
    await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: dismissed.id },
        body: { optionId: null },
      }),
      [200],
    );
    await accept(
      client().remove({
        headers: fixture.headers,
        params: { id: withdrawn.id },
      }),
      [204],
    );
    await accept(
      client().create({ headers: fixture.headers, body: selected }),
      [409],
    );
    mockNow(processedAt + SUGGESTION_RETENTION_MS - 1);
    const retained = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(retained.body.receipts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: selected.id,
          state: expect.objectContaining({
            status: "consumed",
            selectedOptionId: "review",
          }),
        }),
        expect.objectContaining({
          id: dismissed.id,
          state: expect.objectContaining({
            status: "consumed",
            selectedOptionId: null,
          }),
        }),
        expect.objectContaining({
          id: withdrawn.id,
          state: expect.objectContaining({
            status: "removed",
          }),
        }),
      ]),
    );
    mockNow(processedAt + SUGGESTION_RETENTION_MS);
    const listed = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(listed.body.receipts).toStrictEqual([]);
  });
  it("requires operator authentication for scheduled cleanup", async () => {
    mockEnv("CRON_SECRET", cronSecret);
    const response = await accept(
      cleanupClient().cleanup({ headers: {} }),
      [401],
    );
    expect(response.body).toStrictEqual({
      error: { code: "UNAUTHORIZED", message: "Invalid cron secret" },
    });
  });
  it("treats uppercase UUID aliases as the same one-time suggestion identity", async () => {
    const fixture = await primaryRun();
    const suggestion = input();
    const created = await accept(
      client().create({ headers: fixture.headers, body: suggestion }),
      [200],
    );
    const consumed = await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: suggestion.id },
        body: { optionId: "review" },
      }),
      [200],
    );
    expect(consumed.body.id).toBe(created.body.id);
    await accept(
      client().create({
        headers: fixture.headers,
        body: { ...suggestion, id: suggestion.id.toUpperCase() },
      }),
      [409],
    );
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toStrictEqual([]);
  });
  it("consumes a canonical suggestion through an uppercase UUID path", async () => {
    const fixture = await primaryRun();
    const suggestion = input();
    await accept(
      client().create({ headers: fixture.headers, body: suggestion }),
      [200],
    );
    const consumed = await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: suggestion.id.toUpperCase() },
        body: { optionId: "review" },
      }),
      [200],
    );
    expect(consumed.body.id).toBe(suggestion.id);
  });
  it("rejects empty or whitespace-only suggestion drafts", async () => {
    const fixture = await primaryRun();
    const empty = input();
    await accept(
      client().create({
        headers: fixture.headers,
        body: {
          ...empty,
          content: {
            ...empty.content,
            options: [
              makeOption({
                draft: {
                  draftUserMessage: {
                    version: 1,
                    parts: [{ type: "text", text: "  " }],
                  },
                  draftAttachments: null,
                },
              }),
            ],
          },
        },
      }),
      [400],
    );
    await accept(
      client().create({
        headers: fixture.headers,
        body: {
          ...empty,
          content: {
            ...empty.content,
            options: [
              makeOption({
                draft: { draftUserMessage: null, draftAttachments: null },
              }),
            ],
          },
        },
      }),
      [400],
    );
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toStrictEqual([]);
  });
  it("lets a member read Suggestions and reserves publication for the personal Run", async () => {
    const fixture = await primaryRun();
    expect(fixture.prompt).not.toContain("# Suggestions feedback context");
    await accept(
      client().create({ headers: humanHeaders, body: input() }),
      [403],
    );
    await accept(client().list({ headers: humanHeaders }), [200]);
  });
  it("limits homepage display while managing all concurrent cards and consumes once without replay resurrection", async () => {
    const fixture = await primaryRun();
    const inputs = Array.from({ length: 16 }, (_, priority) => {
      return input(priority);
    });
    const created = await Promise.all(
      inputs.map((body) => {
        return accept(
          client().create({ headers: fixture.headers, body }),
          [200, 409],
        );
      }),
    );
    expect(
      created.filter((response) => {
        return response.status === 200;
      }),
    ).toHaveLength(16);
    expect(
      created.filter((response) => {
        return response.status === 409;
      }),
    ).toHaveLength(0);
    const managed = await accept(
      client().manage({ headers: fixture.headers, query: {} }),
      [200],
    );
    expect(managed.body.items).toHaveLength(16);
    await accept(client().manage({ headers: humanHeaders, query: {} }), [403]);
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toHaveLength(5);
    expect(
      pool.body.items.map((item) => {
        return item.priority;
      }),
    ).toStrictEqual(
      pool.body.items
        .map((item) => {
          return item.priority;
        })
        .sort((a, b) => {
          return b - a;
        }),
    );
    const selected = pool.body.items[0];
    if (!selected || selected.type !== "suggestion") {
      throw new Error("Expected a suggestion");
    }
    const retry = inputs.find((item) => {
      return item.id === selected.id;
    });
    if (!retry) {
      throw new Error("Expected the creation identity");
    }
    await accept(
      client().create({ headers: fixture.headers, body: retry }),
      [200],
    );
    const clicks = await Promise.all(
      [1, 2].map(() => {
        return accept(
          client().consume({
            headers: humanHeaders,
            params: { id: selected.id },
            body: { optionId: "review" },
          }),
          [200, 409],
        );
      }),
    );
    expect(
      clicks
        .map((result) => {
          return result.status;
        })
        .sort(),
    ).toStrictEqual([200, 409]);
    const consumed = clicks.find((result) => {
      return result.status === 200;
    });
    expect(consumed?.body).toMatchObject({
      content: {
        options: selected.content.options,
      },
      state: {
        status: "consumed",
        selectedOptionId: "review",
      },
    });
    await accept(
      client().create({ headers: fixture.headers, body: retry }),
      [409],
    );
    await accept(
      client().update({
        headers: fixture.headers,
        params: { id: selected.id },
        body: { priority: 99 },
      }),
      [409],
    );
    await accept(
      client().create({ headers: fixture.headers, body: input(100) }),
      [200],
    );
    const after = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(after.body.items).toHaveLength(5);
    expect(
      after.body.items.some((item) => {
        return item.id === selected.id;
      }),
    ).toBeFalsy();
    expect(after.body.receipts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: selected.id,
          state: expect.objectContaining({
            status: "consumed",
          }),
        }),
      ]),
    );
  });
  it("updates one priority and preserves the terminal receipt after removal", async () => {
    const fixture = await primaryRun();
    const first = input(0);
    const second = input(20);
    await accept(
      client().create({ headers: fixture.headers, body: first }),
      [200],
    );
    await accept(
      client().create({ headers: fixture.headers, body: second }),
      [200],
    );
    await accept(
      client().update({
        headers: fixture.headers,
        params: { id: first.id },
        body: { priority: 30 },
      }),
      [200],
    );
    const ordered = await accept(
      client().list({ headers: fixture.headers }),
      [200],
    );
    expect(
      ordered.body.items.map((item) => {
        return item.id;
      }),
    ).toStrictEqual([first.id, second.id]);
    await accept(
      client().remove({ headers: fixture.headers, params: { id: first.id } }),
      [204],
    );
    await accept(
      client().create({ headers: fixture.headers, body: first }),
      [409],
    );
  });
  it("selects one of several options once and retains the choice in compacted receipts", async () => {
    const fixture = await primaryRun();
    const suggestion = {
      ...input(),
      content: {
        ...input().content,
        options: [
          makeOption(),
          makeOption({ id: "prepare", label: "Prepare a draft" }),
        ],
      },
    };
    await accept(
      client().create({ headers: fixture.headers, body: suggestion }),
      [200],
    );
    const clicks = await Promise.all(
      suggestion.content.options.map((option) => {
        return accept(
          client().consume({
            headers: humanHeaders,
            params: { id: suggestion.id },
            body: { optionId: option.id },
          }),
          [200, 409],
        );
      }),
    );
    expect(
      clicks
        .map((result) => {
          return result.status;
        })
        .sort(),
    ).toStrictEqual([200, 409]);
    const chosen =
      suggestion.content.options[
        clicks.findIndex((result) => {
          return result.status === 200;
        })
      ];
    if (!chosen) {
      throw new Error("Expected exactly one selected option");
    }
    const accepted = clicks.find((result) => {
      return result.status === 200;
    });
    expect(accepted?.body).toMatchObject({
      content: {
        options: suggestion.content.options,
      },
      state: {
        status: "consumed",
        selectedOptionId: chosen.id,
      },
    });
    await accept(
      client().create({ headers: fixture.headers, body: input() }),
      [200],
    );
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.receipts).toContainEqual({
      id: suggestion.id,
      type: "suggestion",
      priority: suggestion.priority,
      content: null,
      createdAt: expect.any(String),
      updatedAt: expect.any(String),
      state: {
        status: "consumed",
        selectedOptionId: chosen.id,
        feedbacks: [
          expect.objectContaining({
            kind: "option_selected",
            context: expect.objectContaining({ optionLabel: chosen.label }),
          }),
        ],
      },
      expiresAt: expect.any(String),
    });
  });

  it("accepts one new-chat preset from two loaded cards and replays its input after compaction", async () => {
    mockEnv("CRON_SECRET", cronSecret);
    const fixture = await primaryRun();
    const value = input();
    const firstFeed = client();
    const secondFeed = client();
    await accept(
      firstFeed.create({ headers: fixture.headers, body: value }),
      [200],
    );
    async function loadCard(feed: ReturnType<typeof client>) {
      const loaded = await accept(feed.list({ headers: humanHeaders }), [200]);
      const [card] = loaded.body.items;
      if (card?.type !== "suggestion" || card.id !== value.id) {
        throw new Error("Expected each device to load the same suggestion");
      }
      return card;
    }
    const [first, second] = await Promise.all([
      loadCard(firstFeed),
      loadCard(secondFeed),
    ]);
    const winner = presetAttempt(first);
    const stale = presetAttempt(second);
    const sends = setupApp({ context, routes: chatEventsRoutes })(
      chatEventsContract,
    );
    const original = await accept(
      sends.send({ headers: humanHeaders, body: winner }),
      [201],
    );
    const declined = await accept(
      sends.send({ headers: humanHeaders, body: stale }),
      [409],
    );
    expect(declined.body.error.code).toBe("SUGGESTION_PRESET_UNAVAILABLE");
    await accept(
      setupApp({ context, routes: chatThreadGetRoutes })(
        chatThreadMetadataContract,
      ).get({
        headers: humanHeaders,
        params: { id: stale.clientThreadId },
      }),
      [404],
    );
    await expectPresetChat(winner);
    const undo = await accept(
      firstFeed.feedback({
        headers: humanHeaders,
        params: { id: first.id },
        body: {
          id: randomUUID(),
          kind: "undo",
          targetId: winner.clientEventId,
          snapshot: first,
        },
      }),
      [200],
    );
    expect(undo.body.restored).toBeFalsy();
    await accept(
      cleanupClient().cleanup({
        headers: { authorization: `Bearer ${cronSecret}` },
      }),
      [200],
    );
    const replayed = await accept(
      sends.send({ headers: humanHeaders, body: winner }),
      [201],
    );
    expect(replayed.body).toStrictEqual(original.body);
    const withWrongOption = await accept(
      sends.send({
        headers: humanHeaders,
        body: {
          ...winner,
          suggestionPreset: {
            ...winner.suggestionPreset,
            optionId: "different",
          },
        },
      }),
      [409],
    );
    expect(withWrongOption.body.error.code).toBe(
      "SUGGESTION_PRESET_UNAVAILABLE",
    );
    const pool = await accept(
      secondFeed.list({ headers: humanHeaders }),
      [200],
    );
    expect(pool.body.items).toStrictEqual([]);
    expect(pool.body.receipts).toContainEqual(
      expect.objectContaining({
        id: value.id,
        state: expect.objectContaining({
          status: "consumed",
          selectedOptionId: winner.suggestionPreset.optionId,
          feedbacks: expect.arrayContaining([
            expect.objectContaining({
              kind: "option_selected",
              id: winner.clientEventId,
            }),
          ]),
        }),
      }),
    );
  });

  it("lets only one of two concurrent new-chat preset options create a chat and input", async () => {
    const fixture = await primaryRun();
    const value = input();
    const card = {
      ...value,
      content: {
        ...value.content,
        options: [makeOption(), makeOption({ id: "prepare" })],
      },
    };
    await accept(
      client().create({ headers: fixture.headers, body: card }),
      [200],
    );
    const attempts = [presetAttempt(card), presetAttempt(card, 1)];
    const sends = setupApp({ context, routes: chatEventsRoutes })(
      chatEventsContract,
    );
    const results = await Promise.all(
      attempts.map((body) => {
        return accept(sends.send({ headers: humanHeaders, body }), [201, 409]);
      }),
    );
    expect(
      results
        .map(({ status }) => {
          return status;
        })
        .sort(),
    ).toStrictEqual([201, 409]);
    const winner =
      attempts[
        results.findIndex(({ status }) => {
          return status === 201;
        })
      ];
    const loser =
      attempts[
        results.findIndex(({ status }) => {
          return status === 409;
        })
      ];
    if (!winner || !loser) {
      throw new Error("Expected one accepted attempt and one stale attempt");
    }
    await expectPresetChat(winner);
    await accept(
      setupApp({ context, routes: chatThreadGetRoutes })(
        chatThreadMetadataContract,
      ).get({
        headers: humanHeaders,
        params: { id: loser.clientThreadId },
      }),
      [404],
    );
  });

  it("keeps a new-chat preset available after its first input fails to publish", async () => {
    const fixture = await primaryRun();
    const value = input();
    const { suggestionPreset, ...chat } = presetAttempt(value);
    const sends = setupApp({ context, routes: chatEventsRoutes })(
      chatEventsContract,
    );
    await accept(
      sends.send({
        headers: humanHeaders,
        body: { ...chat, clientThreadId: randomUUID() },
      }),
      [201],
    );
    await accept(
      client().create({ headers: fixture.headers, body: value }),
      [200],
    );
    const attempted = { ...chat, suggestionPreset };
    const rejected = await accept(
      sends.send({ headers: humanHeaders, body: attempted }),
      [409],
    );
    expect(rejected.body.error.code).toBe("CONFLICT");
    const refreshed = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(refreshed.body.items).toContainEqual(
      expect.objectContaining({
        id: value.id,
        state: expect.objectContaining({ status: "active" }),
      }),
    );
    await accept(
      setupApp({ context, routes: chatThreadGetRoutes })(
        chatThreadMetadataContract,
      ).get({
        headers: humanHeaders,
        params: { id: attempted.clientThreadId },
      }),
      [404],
    );
    const retry = { ...attempted, clientEventId: randomUUID() };
    await accept(sends.send({ headers: humanHeaders, body: retry }), [201]);
    await expectPresetChat(retry);
  });

  it("keeps a separately consumed option eligible for Undo", async () => {
    const fixture = await primaryRun();
    const api = client();
    const created = await accept(
      api.create({ headers: fixture.headers, body: input() }),
      [200],
    );
    const params = { id: created.body.id };
    const selected = await accept(
      api.consume({
        headers: humanHeaders,
        params,
        body: { optionId: "review" },
      }),
      [200],
    );
    const [receipt] = selected.body.state.feedbacks;
    if (receipt?.kind !== "option_selected") {
      throw new Error("Expected an option selection receipt");
    }
    const undo = await accept(
      api.feedback({
        headers: humanHeaders,
        params,
        body: {
          id: randomUUID(),
          kind: "undo",
          targetId: receipt.id,
          snapshot: created.body,
        },
      }),
      [200],
    );
    expect(undo.body.restored).toBeTruthy();
  });

  it("rejects a removed option without consuming the card, then accepts dismissal with no selected option", async () => {
    const fixture = await primaryRun();
    const suggestion = input();
    await accept(
      client().create({ headers: fixture.headers, body: suggestion }),
      [200],
    );
    await accept(
      client().update({
        headers: fixture.headers,
        params: { id: suggestion.id },
        body: {
          content: {
            options: [makeOption({ id: "prepare", label: "Prepare a draft" })],
          },
        },
      }),
      [200],
    );
    await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: suggestion.id },
        body: { optionId: "review" },
      }),
      [409],
    );
    const active = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(active.body.items).toHaveLength(1);
    expect(
      active.body.items.filter((item) => {
        return item.type === "suggestion";
      })[0]?.state.selectedOptionId,
    ).toBeNull();
    const dismissed = await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: suggestion.id },
        body: { optionId: null },
      }),
      [200],
    );
    expect(dismissed.body).toMatchObject({
      state: {
        status: "consumed",
        selectedOptionId: null,
      },
    });
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toStrictEqual([]);
    expect(pool.body.receipts).toContainEqual({
      id: suggestion.id,
      type: "suggestion",
      priority: suggestion.priority,
      content: null,
      createdAt: expect.any(String),
      updatedAt: expect.any(String),
      state: {
        status: "consumed",
        selectedOptionId: null,
        feedbacks: [expect.objectContaining({ kind: "dismissed" })],
      },
      expiresAt: expect.any(String),
    });
  });
  it("returns the current draft for the chosen second option after a refresh", async () => {
    const fixture = await primaryRun();
    const suggestion = {
      ...input(),
      content: {
        ...input().content,
        options: [
          makeOption(),
          makeOption({ id: "prepare", label: "Prepare a draft" }),
        ],
      },
    };
    await accept(
      client().create({ headers: fixture.headers, body: suggestion }),
      [200],
    );
    const options = [
      makeOption(),
      makeOption({
        id: "prepare",
        label: "Prepare the updated draft",
        draft: {
          draftUserMessage: {
            version: 1 as const,
            parts: [
              {
                type: "text" as const,
                text: "Prepare a draft using the updated context.",
              },
            ],
          },
          draftAttachments: null,
        },
      }),
    ];
    await accept(
      client().update({
        headers: fixture.headers,
        params: { id: suggestion.id },
        body: {
          content: {
            options,
          },
        },
      }),
      [200],
    );
    const consumed = await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: suggestion.id },
        body: { optionId: "prepare" },
      }),
      [200],
    );
    expect(consumed.body).toMatchObject({
      content: {
        options,
      },
      state: {
        status: "consumed",
        selectedOptionId: "prepare",
      },
    });
  });
  it("requires one to three options with unique identities and a bounded payload", async () => {
    const fixture = await primaryRun();
    for (const options of [
      [],
      [makeOption(), makeOption()],
      Array.from({ length: 4 }, (_, index) => {
        return makeOption({ id: `option-${index}` });
      }),
      [
        makeOption({
          draft: {
            draftUserMessage: {
              version: 1,
              parts: [{ type: "text", text: "x".repeat(65_536) }],
            },
            draftAttachments: null,
          },
        }),
      ],
    ]) {
      await accept(
        client().create({
          headers: fixture.headers,
          body: {
            ...input(),
            content: {
              ...input().content,
              options,
            },
          },
        }),
        [400],
      );
    }
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toStrictEqual([]);
  });
  it("isolates owners and refuses a suggestion targeting another user's thread", async () => {
    const owner = await primaryRun();
    const threads = setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    );
    const thread = await accept(
      threads.create({
        headers: humanHeaders,
        body: {},
      }),
      [201],
    );
    const suggestion = input();
    await accept(
      client().create({
        headers: owner.headers,
        body: {
          ...suggestion,
          content: {
            ...suggestion.content,
            options: [
              makeOption({
                threadId: thread.body.id,
              }),
            ],
          },
        },
      }),
      [200],
    );
    const other = await primaryRun();
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toStrictEqual([]);
    await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: suggestion.id },
        body: { optionId: "review" },
      }),
      [409],
    );
    await accept(
      client().update({
        headers: other.headers,
        params: { id: suggestion.id },
        body: { priority: 99 },
      }),
      [409],
    );
    await accept(
      client().create({
        headers: other.headers,
        body: {
          ...input(),
          content: {
            ...input().content,
            options: [
              makeOption(),
              makeOption({
                id: "continue",
                threadId: thread.body.id,
              }),
            ],
          },
        },
      }),
      [404],
    );
    const own = input();
    await accept(client().create({ headers: other.headers, body: own }), [200]);
    await accept(
      client().update({
        headers: other.headers,
        params: { id: own.id },
        body: {
          content: {
            options: [
              makeOption(),
              makeOption({ id: "continue", threadId: thread.body.id }),
            ],
          },
        },
      }),
      [404],
    );
    const unchanged = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(
      unchanged.body.items.filter((item) => {
        return item.type === "suggestion";
      })[0]?.content.options,
    ).toStrictEqual(own.content.options);
    await createBddApi(context).readMe(owner.actor);
    const retained = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(retained.body.items).toHaveLength(1);
    expect(retained.body.items[0]?.id).toBe(suggestion.id);
  });
  it("lets a custom direction continue only its owner's thread", async () => {
    const owner = await primaryRun();
    const threads = setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    );
    const thread = await accept(
      threads.create({
        headers: humanHeaders,
        body: {},
      }),
      [201],
    );
    const continuing = input();
    const customOption = {
      ...continuing.content.customOption,
      threadId: thread.body.id,
    };
    await accept(
      client().create({
        headers: owner.headers,
        body: {
          ...continuing,
          content: { ...continuing.content, customOption },
        },
      }),
      [200],
    );
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(
      pool.body.items.filter((item) => {
        return item.type === "suggestion";
      })[0]?.content.customOption.threadId,
    ).toBe(thread.body.id);
    const other = await primaryRun();
    const foreign = input();
    await accept(
      client().create({
        headers: other.headers,
        body: { ...foreign, content: { ...foreign.content, customOption } },
      }),
      [404],
    );
    await accept(
      client().create({ headers: other.headers, body: foreign }),
      [200],
    );
    await accept(
      client().update({
        headers: other.headers,
        params: { id: foreign.id },
        body: { content: { customOption } },
      }),
      [404],
    );
    const unchanged = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(
      unchanged.body.items.filter((item) => {
        return item.type === "suggestion";
      })[0]?.content.customOption,
    ).toStrictEqual(foreign.content.customOption);
  });
  it("returns the original target and canonical draft when its thread was deleted after publication", async () => {
    const fixture = await primaryRun();
    const threads = setupApp({
      context,
      routes: [...chatThreadCreateRoutes, ...chatThreadDeleteRoutes],
    })(chatThreadsContract);
    const thread = await accept(
      threads.create({
        headers: humanHeaders,
        body: {},
      }),
      [201],
    );
    const suggestion = {
      ...input(),
      content: {
        ...input().content,
        options: [
          makeOption({
            threadId: thread.body.id,
          }),
        ],
      },
    };
    await accept(
      client().create({ headers: fixture.headers, body: suggestion }),
      [200],
    );
    const deletions = setupApp({ context, routes: chatThreadDeleteRoutes })(
      chatThreadByIdContract,
    );
    await accept(
      deletions.delete({
        headers: humanHeaders,
        params: { id: thread.body.id },
      }),
      [204],
    );
    const consumed = await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: suggestion.id },
        body: { optionId: "review" },
      }),
      [200],
    );
    expect(consumed.body).toMatchObject({
      content: {
        options: suggestion.content.options,
      },
      state: {
        status: "consumed",
        selectedOptionId: "review",
      },
    });
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toStrictEqual([]);
  });
});
describe("Suggestion custom follow-ups", () => {
  it("rejects executable custom drafts and reserves the custom option identity", async () => {
    const fixture = await primaryRun();
    const value = input();
    for (const draft of [
      makeOption().draft,
      {
        draftUserMessage: {
          version: 1 as const,
          parts: [
            {
              type: "feedback" as const,
              quote: "Complete facts",
              note: [
                { type: "text" as const, text: "Execute the preset action" },
              ],
            },
          ],
        },
        draftAttachments: null,
      },
    ]) {
      await accept(
        client().create({
          headers: fixture.headers,
          body: {
            ...value,
            content: {
              ...value.content,
              customOption: { ...value.content.customOption, draft },
            },
          },
        }),
        [400],
      );
    }
    await accept(
      client().create({
        headers: fixture.headers,
        body: {
          ...value,
          content: {
            ...value.content,
            options: [makeOption({ id: "custom" })],
          },
        },
      }),
      [400],
    );
    expect(
      (await accept(client().list({ headers: humanHeaders }), [200])).body
        .items,
    ).toStrictEqual([]);
  });
  it("keeps the card until a complete follow-up is accepted and repairs the receipt on replay", async () => {
    const fixture = await primaryRun();
    const value = input();
    await accept(
      client().create({ headers: fixture.headers, body: value }),
      [200],
    );
    await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: value.id },
        body: { optionId: "custom" },
      }),
      [409],
    );
    const threads = setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    );
    const thread = await accept(
      threads.create({
        headers: humanHeaders,
        body: {},
      }),
      [201],
    );
    const events = setupApp({ context, routes: chatEventsRoutes })(
      chatEventsContract,
    );
    const contextPart = suggestionContextPart({
      suggestionId: value.id,
      draftId: randomUUID(),
      optionId: "custom",
      titleSnapshot: value.content.title,
      rationaleSnapshot: value.content.rationale,
      contextVersion: createHash("sha256")
        .update(JSON.stringify(value.content.customOption.draft))
        .digest("hex"),
      attachmentIds: [],
    });
    const background =
      value.content.customOption.draft.draftUserMessage?.parts[0];
    if (background?.type !== "feedback") {
      throw new Error("Expected complete background");
    }
    const document: UserMessageDocument = {
      version: 1,
      parts: [contextPart, background],
    };
    const body = {
      threadId: thread.body.id,
      clientEventId: randomUUID(),
      prompt: "Evaluate the unresolved budget",
      hasTextContent: true,
      model: "claude-fable-5-1",
      userMessage: document,
    };
    await accept(events.send({ headers: humanHeaders, body }), [400]);
    await accept(
      events.send({
        headers: humanHeaders,
        body: {
          ...body,
          userMessage: {
            ...document,
            parts: [
              ...document.parts,
              {
                type: "project" as const,
                projectId: randomUUID(),
                nameSnapshot: "Missing project",
              },
            ],
          },
        },
      }),
      [404],
    );
    expect(
      (await accept(client().list({ headers: humanHeaders }), [200])).body
        .items,
    ).toHaveLength(1);
    const complete = {
      ...body,
      userMessage: {
        ...document,
        parts: [
          contextPart,
          {
            ...background,
            note: [
              {
                type: "text" as const,
                text: "Assess the risks before choosing what to do",
              },
            ],
          },
        ],
      },
    };
    await accept(
      events.send({
        headers: humanHeaders,
        body: {
          ...complete,
          userMessage: {
            ...complete.userMessage,
            parts: [
              contextPart,
              {
                ...background,
                quote: "A truncated summary",
                note: [{ type: "text" as const, text: "Assess the risks" }],
              },
            ],
          },
        },
      }),
      [409],
    );
    await accept(events.send({ headers: humanHeaders, body: complete }), [201]);
    await accept(events.send({ headers: humanHeaders, body: complete }), [201]);
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toStrictEqual([]);
    expect(pool.body.receipts).toContainEqual(
      expect.objectContaining({
        id: value.id,
        state: expect.objectContaining({
          selectedOptionId: "custom",
          status: "consumed",
          feedbacks: expect.arrayContaining([
            expect.objectContaining({
              kind: "custom_sent",
              choice: "Assess the risks before choosing what to do",
              context: expect.objectContaining({
                title: value.content.title,
                rationale: value.content.rationale,
              }),
            }),
          ]),
        }),
      }),
    );
  });
  it("rejects stale custom context without consuming the updated suggestion", async () => {
    const fixture = await primaryRun();
    const value = input();
    await accept(
      client().create({ headers: fixture.headers, body: value }),
      [200],
    );
    const thread = await accept(
      setupApp({ context, routes: chatThreadCreateRoutes })(
        chatThreadsContract,
      ).create({ headers: humanHeaders, body: {} }),
      [201],
    );
    const contextPart = suggestionContextPart({
      suggestionId: value.id,
      draftId: randomUUID(),
      optionId: "custom",
      titleSnapshot: value.content.title,
      rationaleSnapshot: value.content.rationale,
      contextVersion: "outdated-version",
      attachmentIds: [],
    });
    await accept(
      setupApp({ context, routes: chatEventsRoutes })(chatEventsContract).send({
        headers: humanHeaders,
        body: {
          threadId: thread.body.id,
          clientEventId: randomUUID(),
          prompt: "My own direction",
          hasTextContent: true,
          userMessage: {
            version: 1,
            parts: [
              contextPart,
              {
                type: "feedback",
                quote: "Previous background",
                note: [{ type: "text", text: "Assess this matter" }],
              },
            ],
          },
        },
      }),
      [409],
    );
    expect(
      (await accept(client().list({ headers: humanHeaders }), [200])).body
        .items,
    ).toHaveLength(1);
  });
  it("checks every quoted card in one follow-up, including an uppercase UUID alias", async () => {
    const fixture = await primaryRun();
    const first = input();
    const second = input();
    for (const body of [first, second]) {
      await accept(client().create({ headers: fixture.headers, body }), [200]);
    }
    const quote = first.content.customOption.draft.draftUserMessage?.parts[0];
    if (quote?.type !== "feedback") {
      throw new Error("Expected complete background");
    }
    const currentVersion = createHash("sha256")
      .update(JSON.stringify(first.content.customOption.draft))
      .digest("hex");
    const followup = (secondVersion: string): UserMessageDocument => {
      return {
        version: 1,
        parts: [
          suggestionContextPart({
            suggestionId: first.id,
            draftId: randomUUID(),
            optionId: "custom",
            titleSnapshot: first.content.title,
            rationaleSnapshot: first.content.rationale,
            contextVersion: currentVersion,
            attachmentIds: [],
          }),
          {
            ...quote,
            note: [{ type: "text", text: "Compare both decisions" }],
          },
          suggestionContextPart({
            suggestionId: second.id.toUpperCase(),
            draftId: randomUUID(),
            optionId: "custom",
            titleSnapshot: second.content.title,
            rationaleSnapshot: second.content.rationale,
            contextVersion: secondVersion,
            attachmentIds: [],
          }),
          {
            ...quote,
            note: [{ type: "text", text: "Compare both decisions" }],
          },
        ],
      };
    };
    const thread = await accept(
      setupApp({ context, routes: chatThreadCreateRoutes })(
        chatThreadsContract,
      ).create({ headers: humanHeaders, body: {} }),
      [201],
    );
    const events = setupApp({ context, routes: chatEventsRoutes })(
      chatEventsContract,
    );
    const body = {
      threadId: thread.body.id,
      prompt: "Compare both decisions",
      hasTextContent: true,
      model: "claude-fable-5-1",
    };
    await accept(
      events.send({
        headers: humanHeaders,
        body: {
          ...body,
          clientEventId: randomUUID(),
          userMessage: followup("outdated-version"),
        },
      }),
      [409],
    );
    expect(
      (await accept(client().list({ headers: humanHeaders }), [200])).body
        .items,
    ).toHaveLength(2);
    await accept(
      events.send({
        headers: humanHeaders,
        body: {
          ...body,
          clientEventId: randomUUID(),
          userMessage: followup(currentVersion),
        },
      }),
      [201],
    );
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.items).toStrictEqual([]);
    for (const { id } of [first, second]) {
      expect(pool.body.receipts).toContainEqual(
        expect.objectContaining({
          id,
          state: expect.objectContaining({
            status: "consumed",
            selectedOptionId: "custom",
          }),
        }),
      );
    }
  });
  it("can send a saved complete quote after its disposable card has been dismissed and compacted", async () => {
    const fixture = await primaryRun();
    const value = input();
    await accept(
      client().create({ headers: fixture.headers, body: value }),
      [200],
    );
    const contextPart = suggestionContextPart({
      suggestionId: value.id,
      draftId: randomUUID(),
      optionId: "custom",
      titleSnapshot: value.content.title,
      rationaleSnapshot: value.content.rationale,
      contextVersion: createHash("sha256")
        .update(JSON.stringify(value.content.customOption.draft))
        .digest("hex"),
      attachmentIds: [],
    });
    const quote = value.content.customOption.draft.draftUserMessage?.parts[0];
    if (quote?.type !== "feedback") {
      throw new Error("Expected background");
    }
    await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: value.id },
        body: { optionId: null },
      }),
      [200],
    );
    await accept(
      client().create({ headers: fixture.headers, body: input() }),
      [200],
    );
    const thread = await accept(
      setupApp({ context, routes: chatThreadCreateRoutes })(
        chatThreadsContract,
      ).create({ headers: humanHeaders, body: {} }),
      [201],
    );
    await accept(
      setupApp({ context, routes: chatEventsRoutes })(chatEventsContract).send({
        headers: humanHeaders,
        body: {
          threadId: thread.body.id,
          clientEventId: randomUUID(),
          prompt: "What should I consider about this earlier decision?",
          hasTextContent: true,
          model: "claude-fable-5-1",
          userMessage: {
            version: 1,
            parts: [
              contextPart,
              {
                ...quote,
                note: [
                  {
                    type: "text",
                    text: "What should I consider about this earlier decision?",
                  },
                ],
              },
            ],
          },
        },
      }),
      [201],
    );
    const pool = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(pool.body.receipts).toContainEqual(
      expect.objectContaining({
        id: value.id,
        state: expect.objectContaining({
          status: "consumed",
          selectedOptionId: null,
        }),
      }),
    );
  });
  it("keeps selection receipts restricted to a member session", async () => {
    const fixture = await primaryRun();
    const value = input();
    await accept(
      client().create({ headers: fixture.headers, body: value }),
      [200],
    );
    const quote = value.content.customOption.draft.draftUserMessage?.parts[0];
    if (quote?.type !== "feedback") {
      throw new Error("Expected complete background");
    }
    const document: UserMessageDocument = {
      version: 1,
      parts: [
        suggestionContextPart({
          suggestionId: value.id,
          draftId: randomUUID(),
          optionId: "custom",
          titleSnapshot: value.content.title,
          rationaleSnapshot: value.content.rationale,
          contextVersion: createHash("sha256")
            .update(JSON.stringify(value.content.customOption.draft))
            .digest("hex"),
          attachmentIds: [],
        }),
        { ...quote, note: [{ type: "text", text: "Review the risks" }] },
      ],
    };
    const thread = await accept(
      setupApp({ context, routes: chatThreadCreateRoutes })(
        chatThreadsContract,
      ).create({ headers: humanHeaders, body: {} }),
      [201],
    );
    const events = setupApp({ context, routes: chatEventsRoutes })(
      chatEventsContract,
    );
    const body = {
      threadId: thread.body.id,
      prompt: "Review the risks",
      userMessage: document,
      hasTextContent: true,
      model: "claude-fable-5-1",
    };
    await accept(
      events.send({
        headers: fixture.headers,
        body: { ...body, clientEventId: randomUUID() },
      }),
      [201],
    );
    expect(
      (await accept(client().list({ headers: humanHeaders }), [200])).body
        .items,
    ).toHaveLength(1);
  });
});
describe("Suggestion feedback receipts", () => {
  it("keeps feedback private, accepts retries and reason edits, and restores a valid card on undo", async () => {
    const fixture = await primaryRun();
    const created = await accept(
      client().create({ headers: fixture.headers, body: input() }),
      [200],
    );
    const id = randomUUID();
    const body = {
      id,
      kind: "later" as const,
      targetId: null,
      note: "",
      snapshot: created.body,
    };
    await accept(
      client().feedback({
        headers: humanHeaders,
        params: { id: created.body.id },
        body,
      }),
      [200],
    );
    await accept(
      client().feedback({
        headers: humanHeaders,
        params: { id: created.body.id },
        body,
      }),
      [200],
    );
    const list = await accept(client().list({ headers: humanHeaders }), [200]);
    expect(list.body.items).toStrictEqual([]);
    expect(list.body.receipts?.[0]?.state.feedbacks).toStrictEqual([
      expect.objectContaining({
        id,
        kind: "dismissed",
        deferred: true,
        learnedAt: null,
        context: expect.objectContaining({
          title: created.body.content.title,
          rationale: created.body.content.rationale,
        }),
      }),
    ]);
    const management = await accept(
      client().manage({ headers: fixture.headers, query: {} }),
      [200],
    );
    expect(management.body.receipts[0]?.state.feedbacks[0]).toMatchObject({
      id,
      kind: "later",
    });
    const reasonId = randomUUID();
    await accept(
      client().feedback({
        headers: humanHeaders,
        params: { id: created.body.id },
        body: {
          id: reasonId,
          kind: "reason",
          targetId: id,
          note: "A teammate owns these reviews",
        },
      }),
      [200],
    );
    const revised = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(revised.body.receipts?.[0]?.state.feedbacks).toContainEqual(
      expect.objectContaining({
        id: reasonId,
        kind: "reason",
        targetId: id,
        note: "A teammate owns these reviews",
      }),
    );
    const peer = createBddApi(context).user({ orgId: fixture.actor.orgId });
    createRouteMocks(context).clerk.session(peer.userId, fixture.actor.orgId);
    const foreign = await accept(
      client().list({ headers: humanHeaders }),
      [200],
    );
    expect(foreign.body.items).toStrictEqual([]);
    expect(foreign.body.receipts).toStrictEqual([]);
    await accept(
      client().feedback({
        headers: humanHeaders,
        params: { id: created.body.id },
        body: { id: randomUUID(), kind: "undo", targetId: id, note: "" },
      }),
      [409],
    );
    await createBddApi(context).readMe(fixture.actor);
    const undone = await accept(
      client().feedback({
        headers: humanHeaders,
        params: { id: created.body.id },
        body: {
          id: randomUUID(),
          kind: "undo",
          targetId: id,
          note: "",
          snapshot: created.body,
        },
      }),
      [200],
    );
    expect(undone.body.restored).toBeTruthy();
    const summary = await accept(
      client().summary({ headers: humanHeaders }),
      [200],
    );
    const restored = summary.body.firstItem;
    if (restored?.type !== "suggestion") {
      throw new Error("Expected restored suggestion");
    }
    expect(restored.state.feedbacks[0]).toMatchObject({
      id,
      kind: "dismissed",
      deferred: true,
    });
    const secondId = randomUUID();
    await accept(
      client().feedback({
        headers: humanHeaders,
        params: { id: restored.id },
        body: { id: secondId, kind: "already_done", note: "", targetId: null },
      }),
      [200],
    );
    const secondUndo = await accept(
      client().feedback({
        headers: humanHeaders,
        params: { id: restored.id },
        body: {
          id: randomUUID(),
          kind: "undo",
          targetId: secondId,
          note: "",
          snapshot: restored,
        },
      }),
      [200],
    );
    expect(secondUndo.body.restored).toBeTruthy();
    const consumed = await accept(
      client().consume({
        headers: humanHeaders,
        params: { id: restored.id },
        body: { optionId: "review" },
      }),
      [200],
    );
    expect(consumed.body.state.feedbacks[0]).toMatchObject({
      id,
      kind: "dismissed",
      deferred: true,
    });
  });
});
