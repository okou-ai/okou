import { randomUUID } from "node:crypto";
import {
  FEED_PAGE_SIZE,
  feedContract,
} from "@okouai/api-contracts/contracts/feed";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { feedRoutes } from "../feed";
import type { ApiTestUser } from "./helpers/api-bdd";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const feed = setupApp({ context, routes: feedRoutes })(feedContract);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function followupRun() {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const { runId } = await owner.sendChatRun(actor, {
    prompt: "Follow up on my meeting notes",
  });
  const execution = await owner.executionInput(runId);
  const headers = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  return { actor, headers };
}

async function suggestion(
  headers: { authorization: string },
  priority: number,
) {
  const id = randomUUID();
  await accept(
    feed.create({
      headers,
      body: {
        id,
        type: "suggestion",
        priority,
        content: {
          title: `Review item ${priority}`,
          rationale: "This item has a pending approval.",
          options: [
            {
              id: "review",
              label: "Review the item",
              description: "Discuss the pending approval.",
              threadId: null,
              draft: {
                draftAttachments: [],
                draftUserMessage: {
                  version: 1,
                  parts: [
                    { type: "text", text: "Review the pending approval" },
                  ],
                },
              },
            },
          ],
          customOption: {
            id: "custom",
            threadId: null,
            draft: {
              draftAttachments: [],
              draftUserMessage: {
                version: 1,
                parts: [
                  {
                    type: "feedback",
                    quote: "This item has a pending approval.",
                    note: [],
                  },
                ],
              },
            },
          },
        },
      },
    }),
    [200],
  );
  return id;
}

test(
  "suggestions-001 records reads without consuming displayed cards and counts unread on the first page",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, headers } = await followupRun();
    const user = session(actor);
    async function summary() {
      return (await accept(feed.summary({ headers: user }), [200])).body;
    }
    async function visible() {
      return (
        await accept(
          feed.list({ headers: user, query: { type: "suggestion" } }),
          [200],
        )
      ).body.items;
    }
    const overflow = await suggestion(headers, 0);
    for (let priority = 1; priority <= 10; priority += 1) {
      await suggestion(headers, priority);
    }
    const shown = await visible();
    expect(shown).toHaveLength(FEED_PAGE_SIZE);
    expect(
      shown.map((card) => {
        return card.id;
      }),
    ).not.toContain(overflow);
    await expect(summary()).resolves.toMatchObject({ hasUnread: true });
    for (const { id } of shown) {
      await accept(feed.markRead({ headers: user, params: { id } }), [200]);
    }
    await expect(summary()).resolves.toMatchObject({ hasUnread: false });
    const mark = () => {
      return accept(
        feed.markRead({ headers: user, params: { id: overflow } }),
        [200],
      );
    };
    const first = await mark();
    await expect(mark()).resolves.toMatchObject({ body: first.body });
    await expect(summary()).resolves.toMatchObject({ hasUnread: false });
    await expect(visible()).resolves.toMatchObject(shown);
    await suggestion(headers, 11);
    await expect(summary()).resolves.toMatchObject({ hasUnread: true });
  },
);

test(
  "pf-272 decrements the visible For you unread count as individual cards are read",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, headers } = await followupRun();
    const user = session(actor);
    for (let priority = 0; priority <= FEED_PAGE_SIZE; priority += 1) {
      await suggestion(headers, priority);
    }
    const page = await accept(
      feed.list({ headers: user, query: { type: "suggestion" } }),
      [200],
    );
    const [first, second] = page.body.items;
    if (!first || !second) {
      throw new Error("The For you page requires visible cards");
    }
    expect(page.body.items).toHaveLength(FEED_PAGE_SIZE);
    async function unread() {
      return (await accept(feed.summary({ headers: user }), [200])).body
        .unreadCount;
    }
    await expect(unread()).resolves.toBe(FEED_PAGE_SIZE);
    for (const [card, count] of [
      [first, FEED_PAGE_SIZE - 1],
      [second, FEED_PAGE_SIZE - 2],
    ] as const) {
      await accept(
        feed.markRead({ headers: user, params: { id: card.id } }),
        [200],
      );
      await expect(unread()).resolves.toBe(count);
    }
    await accept(
      feed.markRead({ headers: user, params: { id: second.id } }),
      [200],
    );
    await expect(unread()).resolves.toBe(FEED_PAGE_SIZE - 2);
  },
);
