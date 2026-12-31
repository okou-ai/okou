import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { reviewId, reviewView } from "./chat-action-fixture.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { sessionOutputChannelName } from "@okouai/api-contracts/contracts/realtime";
import { sharedThreadVisibilityContract } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
  type MockChatEventInput,
} from "./chat-event-test-helpers.ts";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import {
  chatEventRowsResponse,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  continuityEventRow,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  publishRunUpdate,
  RUN_THREAD_ID,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  conversationEvents,
  mockChatGeometry,
  requiredElement,
  messageOffset,
  messageAnchor,
} from "./chat-conversation-locator-test-helpers.ts";
// Render real diagrams so a skipped page cannot silently decode the test image.
vi.mock("@okouai/mermaid-lite", async () => {
  return await import("mermaid-lite-real");
});

const context = testContext();
async function transcript() {
  context.mocks.browser.standaloneDisplayMode(true);
  mockChatGeometry();
  vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockImplementation(
    function (this: HTMLElement) {
      return Object.hasOwn(this.dataset, "scrollContainer") ? 390 : 0;
    },
  );
  vi.spyOn(HTMLElement.prototype, "scrollHeight", "get").mockImplementation(
    function (this: HTMLElement) {
      return Object.hasOwn(this.dataset, "scrollContainer")
        ? this.querySelectorAll("[data-chat-scroll-anchor-event-id]").length *
            240
        : 0;
    },
  );
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: conversationEvents(6),
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Locator answer 6");
  const pane = requiredElement("[data-scroll-container]");
  await waitFor(() => {
    expect(pane.scrollTop).toBe(pane.scrollHeight - pane.clientHeight);
  });
  return pane;
}
test("chat-scroll-002 revealing the transcript restores the visible tail message with a single adjustment", async () => {
  const pane = await transcript(),
    last = "Locator answer 6",
    position = messageOffset(last, pane);
  expect(position).toBeGreaterThanOrEqual(0);
  expect(position).toBeLessThan(pane.clientHeight);
  click(await findFastControl("button", "More actions"));
  click(
    await within(await screen.findByRole("menu")).findByText("Automations"),
  );
  const close = await findFastControl("button", "Close automations"),
    writes = vi.spyOn(HTMLElement.prototype, "scrollTop", "set");
  click(close);
  await waitFor(() => {
    expect(close).not.toBeInTheDocument();
    expect(messageOffset(last, pane)).toBe(position);
  });
  expect(
    writes.mock.contexts.filter((target) => {
      return target === pane;
    }),
  ).toHaveLength(1);
});
test("chat-scroll-016 the focused multiline draft and transcript tail survive three keyboard viewport cycles and layout resize", async () => {
  const viewport = Object.assign(new EventTarget(), {
      height: 600,
      width: 390,
      offsetTop: 0,
    }),
    previous = Object.getOwnPropertyDescriptor(window, "visualViewport");
  Object.defineProperty(window, "visualViewport", {
    configurable: true,
    value: viewport,
  });
  context.signal.addEventListener(
    "abort",
    () => {
      if (previous) {
        Object.defineProperty(window, "visualViewport", previous);
      } else {
        Reflect.deleteProperty(window, "visualViewport");
      }
    },
    { once: true },
  );
  const pane = await transcript();
  let height = 600;
  Object.defineProperty(pane, "clientHeight", {
    configurable: true,
    get() {
      return height;
    },
  });
  const editor = await findComposerEditor(),
    lines = ["Harbor plan", "Retain this next line"];
  await fill(editor, lines.join("\n"));
  editor.focus();
  async function read() {
    await waitFor(() => {
      expect(pane.scrollTop).toBe(pane.scrollHeight - pane.clientHeight);
      expect(editor).toHaveFocus();
      expect(
        Array.from(editor.querySelectorAll("p")).map((line) => {
          return line.textContent;
        }),
      ).toStrictEqual(lines);
    });
  }
  for (const reduction of [145, 175, 160]) {
    height = 600 - reduction;
    viewport.height = height;
    viewport.dispatchEvent(new Event("resize"));
    await read();
    viewport.offsetTop = 50;
    viewport.dispatchEvent(new Event("scroll"));
    await read();
    height = 600;
    viewport.height = height;
    viewport.offsetTop = 0;
    viewport.dispatchEvent(new Event("resize"));
    await read();
  }
  height = 550;
  fireEvent.resize(window);
  await read();
  expect(viewport.offsetTop).toBe(0);
});

function pagedTurn(turn: number, answer = "Locator answer " + turn) {
  const runId = "ae000000-0000-4000-a000-" + String(turn).padStart(12, "0");
  const seqId = 3 * turn - 2;
  const event = (seq: number) => {
    return {
      id: "af000000-0000-4000-a000-" + String(seq).padStart(12, "0"),
      seqId: seq,
      runId,
      createdAt: new Date(Date.UTC(2026, 9, 1, 11, 0, seq)).toISOString(),
    };
  };
  return [
    {
      ...event(seqId),
      role: "user" as const,
      content: "Locator question " + turn,
    },
    {
      ...event(seqId + 1),
      role: "assistant" as const,
      content: answer,
    },
    {
      ...event(seqId + 2),
      role: "assistant" as const,
      content: null,
      runLifecycleEvent: "completed" as const,
    },
  ];
}

function pagedTurns(
  turns: number,
  diagram?: { turn: number; markdown: string },
) {
  return Array.from({ length: turns }, (_, i) => {
    return pagedTurn(
      i + 1,
      diagram?.turn === i + 1 ? diagram.markdown : undefined,
    );
  }).flat();
}

async function openPagedHistory(
  events: MockChatEventInput[],
  height = () => {
    return 600;
  },
  width?: () => number,
  featureSwitches?: Partial<Record<FeatureSwitchKey, boolean>>,
) {
  mockChatGeometry(height, 100, width);
  context.mocks.api(chatThreadEventsContract.catchUp, ({ body, respond }) => {
    const rows = mockChatEventRows(
      normalizeMockChatEvents(events, RUN_THREAD_ID),
    );
    return respond(200, {
      events: Object.fromEntries(
        body.map(([thread, after]) => {
          return [
            thread,
            thread === RUN_THREAD_ID
              ? rows.filter((row) => {
                  return row.seqId > after;
                })
              : [],
          ];
        }),
      ),
      notFoundThreads: [],
    });
  });
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID, chatEvents: events });
  await setupPage({ context, path: RUN_PATH, featureSwitches });
  return requiredElement("[data-scroll-container]");
}

function expectTail(pane: HTMLElement) {
  return waitFor(() => {
    expect(pane.scrollTop).toBe(pane.scrollHeight - pane.clientHeight);
  });
}

function jumpToHistoryOffset(pane: HTMLElement, top: number) {
  // Happy DOM does not emit a scroll event after programmatic scrollTop
  // updates, so deliver the settled offset before the reader wheel gesture.
  fireEvent.scroll(pane);
  fireEvent.wheel(pane, { deltaY: top - pane.scrollTop });
  pane.scrollTop = top;
  fireEvent.scroll(pane);
  fireEvent(pane, new Event("scrollend"));
}

test("A long sent message stays uncollapsed when folding is disabled", async () => {
  mockChatGeometry();
  const text = "Please review these meeting notes. ".repeat(50).trim();
  const chatEvents = conversationEvents(5);
  chatEvents[4] = { ...chatEvents[4]!, content: text };
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID, chatEvents });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.CollapseLongUserMessages]: false },
  });
  await screen.findByText("Locator answer 5");
  const pane = requiredElement("[data-scroll-container]");
  await expectTail(pane);
  const message = messageAnchor(text, pane);
  expect(queryFastControl("button", "Show full message", message)).toBeNull();
  expect(message).toHaveTextContent(text);
});

test("A long sent message expands and restores the reader's place when folding is enabled", async () => {
  mockChatGeometry();
  const text = "Please review these meeting notes. ".repeat(50).trim();
  const chatEvents = conversationEvents(5);
  chatEvents[4] = { ...chatEvents[4]!, content: text };
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID, chatEvents });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.CollapseLongUserMessages]: true },
  });
  await screen.findByText("Locator answer 5");
  const pane = requiredElement("[data-scroll-container]");
  await expectTail(pane);
  const message = messageAnchor(text, pane);
  const show = "Show full message";
  jumpToHistoryOffset(pane, 880);
  const start = messageOffset(text, pane);
  const open = await findFastControl("button", show, message);
  expect(open).toHaveAttribute("aria-expanded", "false");
  click(open);
  const close = await findFastControl("button", "Collapse", message);
  expect(close).toHaveAttribute("aria-expanded", "true");
  expect(message).toHaveTextContent(text);
  jumpToHistoryOffset(pane, 1200);
  expect(messageOffset(text, pane)).toBeLessThan(start);
  click(close);
  await waitFor(() => {
    expect(messageOffset(text, pane)).toBe(start);
    expect(queryFastControl("button", show, message)).toHaveAttribute(
      "aria-expanded",
      "false",
    );
  });
});

test.each([19, 20])(
  "Opening a %i-group transcript pins its latest answer",
  async (groups) => {
    const records = pagedTurns(10);
    const pane = await openPagedHistory(records.slice(20 - groups));
    await within(pane).findByText("Locator answer 10");
    expect(Boolean(within(pane).queryByText("Locator question 6"))).toBe(
      groups === 20,
    );
    await expectTail(pane);
  },
);

function historyWithRetries() {
  const events: MockChatEventInput[] = pagedTurns(7);
  // The failure notices disappear when the next prompt arrives. The six
  // consecutive bubbles then span three pages of the underlying history.
  for (let turn = 8; turn <= 12; turn++) {
    const [prompt, , end] = pagedTurn(turn);
    events.push(prompt, { ...end, runLifecycleEvent: "failed" });
  }
  return [...events, ...pagedTurn(13)];
}

test("Returning to the latest reply after retries keeps the transcript at the bottom", async () => {
  const pane = await openPagedHistory(historyWithRetries());
  const transcript = within(pane);
  const answer = "Locator answer 13";
  const earlier = "Locator question 8";
  await transcript.findByText(answer);
  await expectTail(pane);
  const initialOffset = messageOffset(answer, pane);

  fireEvent.scroll(pane);
  const deltaY = messageOffset("Locator question 12", pane);
  fireEvent.wheel(pane, { deltaY });
  pane.scrollTop += deltaY;
  fireEvent.scroll(pane);
  await transcript.findByText(earlier);
  await waitFor(() => {
    expect(messageOffset("Locator question 12", pane)).toBe(0);
  });

  fireEvent.wheel(pane, { deltaY: pane.scrollHeight });
  pane.scrollTop = pane.scrollHeight;
  fireEvent.scroll(pane);
  fireEvent(pane, new Event("scrollend"));
  await waitFor(() => {
    expect(transcript.queryByText(earlier)).not.toBeInTheDocument();
  });
  await expectTail(pane);
  expect(messageOffset(answer, pane)).toBe(initialOffset);
});

test("Sharing the last prompt after retries excludes a deselected group on the preceding page", async () => {
  const events = historyWithRetries();
  const submitted = context.mocks.deferred<string[]>();
  context.mocks.api(
    sharedThreadVisibilityContract.create,
    ({ body, respond }) => {
      submitted.resolve(body.eventIds);
      return respond(201, { id: crypto.randomUUID() });
    },
  );
  const pane = await openPagedHistory(events);
  await within(pane).findByText("Locator answer 13");
  click(await findFastControl("button", "Share messages"));
  const create = await findFastControl("button", "Create link");
  const transcript = within(pane);
  click(transcript.getByText("Locator question 13"));
  // The previous four prompts share a checkbox. Deselect them from the
  // other end of the group while leaving the final prompt selected.
  click(transcript.getByText("Locator question 12"));
  click(transcript.getByText("Locator question 9"));
  click(create);
  await expect(submitted.promise).resolves.toStrictEqual([pagedTurn(13)[0].id]);
});

test("A paged conversation follows the growing reply through completion", async () => {
  const events = pagedTurns(15);
  const [prompt, reply, completed] = pagedTurn(
    16,
    "The shipment arrived at noon.",
  );
  events.push(prompt);
  const pane = await openPagedHistory(events);
  const transcript = within(pane);
  await transcript.findByText("Locator question 16");
  const { runId } = prompt;
  const channel = sessionOutputChannelName(
    "test-user-123",
    "org_default",
    runId,
  );
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(channel, runId),
    ).toBeTruthy();
  });
  const chunk = (chunkIndex: number, delta: string) => {
    context.mocks.ably.triggerOnChannel(channel, runId, {
      threadId: RUN_THREAD_ID,
      runId,
      eventId: reply.id,
      runEventId: "shipment",
      createdAt: reply.createdAt,
      chunkIndex,
      delta,
    });
  };

  chunk(0, "The shipment");
  await transcript.findByText("The shipment");
  chunk(1, " arrived");
  await transcript.findByText("The shipment arrived");
  await expectTail(pane);

  events.push(reply, completed);
  publishRunUpdate();
  await transcript.findByText("The shipment arrived at noon.");
  await expectTail(pane);
});

function controlRevealFrames() {
  let nextId = 0;
  const callbacks = new Map<number, FrameRequestCallback>();
  vi.spyOn(window, "requestAnimationFrame").mockImplementation((callback) => {
    const id = ++nextId;
    callbacks.set(id, callback);
    return id;
  });
  vi.spyOn(window, "cancelAnimationFrame").mockImplementation((id) => {
    callbacks.delete(id);
  });
  return {
    paint: async () => {
      await act(() => {
        const frame = [...callbacks];
        for (const [id, callback] of frame) {
          if (callbacks.delete(id)) {
            callback(performance.now());
          }
        }
      });
    },
  };
}

test("A tall transcript fills its visible history and remains pinned when a new reply arrives", async () => {
  const events = pagedTurns(26);
  let height = 600;
  const pane = await openPagedHistory(events, () => {
    return height;
  });
  const transcript = within(pane);
  await transcript.findByText("Locator answer 26");
  expect(transcript.queryByText("Locator answer 20")).toBeNull();
  expect(transcript.queryByText("Locator answer 13")).toBeNull();
  await expectTail(pane);
  await waitFor(() => {
    expect(context.mocks.ably.hasChannelSubscription()).toBeTruthy();
  });
  const frames = controlRevealFrames();
  height = 7200;
  fireEvent.resize(window);
  events.push(...pagedTurn(27));
  publishRunUpdate();
  await transcript.findByText("Locator answer 27");
  for (const turn of [20, 13]) {
    await frames.paint();
    await frames.paint();
    expect(transcript.getByText("Locator answer " + turn)).toBeVisible();
  }
  await frames.paint();
  await frames.paint();
  const leading = requiredElement('[data-transcript-spacer="before"]', pane);
  expect(leading.getBoundingClientRect().bottom).toBeLessThanOrEqual(0);
  expect(pane.scrollTop).toBe(pane.scrollHeight - pane.clientHeight);
  expect(transcript.queryByText("Locator answer 1")).toBeNull();
});

test("A Gmail card is still actionable when the original lookup finishes after scrolling back", async () => {
  const url = "/actions/" + reviewId;
  const action = reviewView(
    {
      actionType: "gmail.attachment",
      arguments: {
        connectionId: "0bc97d7a-816c-4aab-995b-d3f4894f32b0",
        messageId: "19a0b123abcde456",
        sender: "billing@example.com",
        filenames: ["invoice.pdf"],
      },
    },
    reviewId,
    {
      threadId: RUN_THREAD_ID,
      dialog: {
        title: "Review attachments",
        description: "invoice.pdf",
        details: [],
        reviewRequired: true,
        actions: [],
      },
    },
  );
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  let reads = 0;
  context.mocks.api(chatActionsContract.get, async ({ params, respond }) => {
    expect(params.actionId).toBe(reviewId);
    reads++;
    started.resolve();
    await release.promise;
    return respond(200, action);
  });
  const events = pagedTurns(28, {
    turn: 28,
    markdown: `[Review attachments](${url})`,
  });
  const pane = await openPagedHistory(events, undefined, undefined, {
    [FeatureSwitchKey.GoogleOAuthRemediation]: true,
  });
  const transcript = within(pane);
  await transcript.findByText("Review attachments");
  await expectTail(pane);
  await started.promise;
  try {
    jumpToHistoryOffset(pane, 0);
    await transcript.findByText("Locator question 1");
    expect(transcript.queryByText("Review attachments")).toBeNull();
    jumpToHistoryOffset(pane, pane.scrollHeight - pane.clientHeight);
    await transcript.findByText("Review attachments");
  } finally {
    release.resolve();
  }
  await transcript.findByText("invoice.pdf");
  await expect(findFastControl("link", "Review")).resolves.toHaveAttribute(
    "href",
    url,
  );
  expect(reads).toBe(1);
});

test("Jumping through resized history discards page heights measured at the previous width", async () => {
  // Of seven equal pages, the initial viewport mounts the last two.
  let width = 800;
  const pane = await openPagedHistory(pagedTurns(28), undefined, () => {
    return width;
  });
  const transcript = within(pane);
  await transcript.findByText("Locator answer 28");
  await expectTail(pane);
  const before = requiredElement('[data-transcript-spacer="before"]', pane);
  const after = requiredElement('[data-transcript-spacer="after"]', pane);
  const initialEstimate = before.getBoundingClientRect().height;
  const estimatedPageHeight = initialEstimate / 5;
  jumpToHistoryOffset(pane, 0);
  await transcript.findByText("Locator question 1");
  await waitFor(() => {
    expect(after.getBoundingClientRect().height).toBeGreaterThan(
      initialEstimate,
    );
  });
  width = 400;
  fireEvent.resize(window);
  // Seek halfway into the fourth page, with two pages offscreen on either side.
  const thirdPageTop = pane.scrollTop + after.getBoundingClientRect().top;
  jumpToHistoryOffset(pane, thirdPageTop + 1.5 * estimatedPageHeight);
  await transcript.findByText("Locator question 15");
  await waitFor(() => {
    expect(messageOffset("Locator question 15", pane)).toBe(0);
    // Only the head has been measured at the new width.
    expect(before.getBoundingClientRect().height).toBeGreaterThan(
      after.getBoundingClientRect().height,
    );
  });
});

test("Scrolling back to the beginning keeps that turn mounted until the reader returns to the new reply", async () => {
  const image = "https://diagram.example.test/freight.png";
  const decodedImages: string[] = [];
  vi.spyOn(HTMLImageElement.prototype, "decode").mockImplementation(function (
    this: HTMLImageElement,
  ) {
    decodedImages.push(this.src);
    return Promise.resolve();
  });
  const events = pagedTurns(26, {
    turn: 13,
    markdown:
      '```mermaid\nflowchart LR\n  Port@{ img: "' + image + '", h: 80 }\n```',
  });
  const pane = await openPagedHistory(events);
  await within(pane).findByText("Locator answer 26");
  const animatedReplies = () => {
    return Array.from(
      pane.querySelectorAll("picture > img[data-okou-avatar]"),
      (avatar) => {
        return avatar.closest('[data-role="assistant"]')?.textContent;
      },
    );
  };
  expect(animatedReplies()).toStrictEqual([
    expect.stringContaining("Locator answer 26"),
  ]);
  await expectTail(pane);
  const leading = requiredElement('[data-transcript-spacer="before"]', pane);
  const estimated = leading.getBoundingClientRect().height;
  expect(
    within(pane).queryByText("Locator question 1"),
  ).not.toBeInTheDocument();
  fireEvent.scroll(pane);
  fireEvent.wheel(pane, { deltaY: 48 - pane.scrollTop });
  pane.scrollTop = 48;
  fireEvent.scroll(pane);
  fireEvent(pane, new Event("scrollend"));
  await within(pane).findByText("Locator question 1");
  await waitFor(() => {
    expect(
      within(pane).queryByText("Locator answer 26"),
    ).not.toBeInTheDocument();
    expect(messageOffset("Locator question 1", pane)).toBeGreaterThan(-80);
    expect(messageOffset("Locator question 1", pane)).toBeLessThanOrEqual(0);
  });
  expect(animatedReplies()).toHaveLength(0);
  events.push(...pagedTurn(27));
  publishRunUpdate();
  await waitFor(() => {
    expect(
      document.querySelector('[data-locator-tick][data-turn-index="26"]'),
    ).toBeInTheDocument();
  });
  expect(within(pane).queryByText("Locator answer 27")).not.toBeInTheDocument();
  expect(messageOffset("Locator question 1", pane)).toBeGreaterThan(-80);
  expect(messageOffset("Locator question 1", pane)).toBeLessThanOrEqual(0);
  click(await findFastControl("button", "Scroll to bottom"));
  await within(pane).findByText("Locator answer 27");
  await expectTail(pane);
  expect(leading.getBoundingClientRect().height).toBeGreaterThan(estimated);
  expect(animatedReplies()).toStrictEqual([
    expect.stringContaining("Locator answer 27"),
  ]);
  expect(decodedImages).not.toContain(image);
});

test("A late response from the previous chat leaves the current history and its reading position intact", async () => {
  mockChatGeometry();
  const old = continuityThread(897, 1, "Dispatch notes");
  const current = continuityThread(897, 2, "Freight ledger");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 897,
    threads: [old, current],
  });
  const dispatch = continuityEventRow(897, 1, old.id, "output.message", {
    runId: crypto.randomUUID(),
    payload: { content: "Dispatch confirmed" },
  });
  const ledger = mockChatEventRows(
    normalizeMockChatEvents(pagedTurns(16), current.id),
  );
  const requested = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const responded = context.mocks.deferred<void>();
  context.mocks.api(
    chatThreadEventsContract.rows,
    async ({ params, query, respond }) => {
      const previous = params.threadId === old.id;
      if (previous) {
        if (!requested.settled()) {
          requested.resolve();
        }
        await release.promise;
      }
      const rows = (previous ? [dispatch] : ledger).filter((row) => {
        return row.seqId > query.sinceSeqId;
      });
      const result = respond(200, chatEventRowsResponse(rows, query));
      if (previous && !responded.settled()) {
        responded.resolve();
      }
      return result;
    },
  );
  await setupPage({ context, ...pageOptions, path: "/" });
  click(await findFastControl("link", "Dispatch notes"));
  try {
    await requested.promise;
    click(await findFastControl("link", "Freight ledger"));
    await screen.findByText("Locator answer 16");
    const pane = requiredElement("[data-scroll-container]");
    await expectTail(pane);
    jumpToHistoryOffset(pane, 0);
    await within(pane).findByText("Locator question 1");
  } finally {
    release.resolve();
  }
  await responded.promise;
  ledger.push(
    ...mockChatEventRows(normalizeMockChatEvents(pagedTurn(17), current.id)),
  );
  publishRunUpdate(current.id);
  await waitFor(() => {
    expect(
      document.querySelector('[data-locator-tick][data-turn-index="16"]'),
    ).toBeInTheDocument();
  });
  const pane = requiredElement("[data-scroll-container]");
  expect(messageOffset("Locator question 1", pane)).toBe(0);
  expect(screen.queryByText("Dispatch confirmed")).toBeNull();
  click(await findFastControl("button", "Scroll to bottom"));
  await within(pane).findByText("Locator answer 17");
  await expectTail(pane);
  expect(location.pathname).toBe("/chats/" + current.id);
});

test("Closing Automations preserves a history reader's visible answer and distance from the bottom", async () => {
  const pane = await transcript();
  const answer = "Locator answer 5";
  await within(pane).findByText(answer);
  pane.scrollTop += messageOffset(answer, pane) - 73;
  fireEvent.scroll(pane);
  const at = messageOffset(answer, pane);
  const tail = pane.scrollHeight - pane.scrollTop - pane.clientHeight;
  expect(at).toBeGreaterThanOrEqual(0);
  expect(at).toBeLessThan(pane.clientHeight);
  expect(tail).toBeGreaterThan(0);
  click(await findFastControl("button", "More actions"));
  click(
    await within(await screen.findByRole("menu")).findByText("Automations"),
  );
  const close = await findFastControl("button", "Close automations");
  click(close);
  await waitFor(() => {
    expect(close).not.toBeInTheDocument();
    expect(messageOffset(answer, pane)).toBe(at);
    expect(pane.scrollHeight - pane.scrollTop - pane.clientHeight).toBe(tail);
  });
});

test.each(["layout change", "tap"])(
  "The transcript shows the incoming reply at the bottom after a %s without a reading gesture",
  async (cause) => {
    const history = pagedTurns(10);
    const pane = await openPagedHistory(history);
    const messages = within(pane);
    await messages.findByText("Locator answer 10");
    await expectTail(pane);
    await waitFor(() => {
      expect(context.mocks.ably.hasChannelSubscription()).toBeTruthy();
    });
    if (cause === "tap") {
      fireEvent.pointerDown(pane);
      fireEvent.pointerUp(pane);
    }
    const before = pane.scrollTop;
    pane.scrollTop = before - 80;
    fireEvent.scroll(pane);
    expect(queryFastControl("button", "Scroll to bottom")).toBeNull();
    const incoming = messages.findByText("The dispatch ledger is ready");
    history.push(...pagedTurn(11, "The dispatch ledger is ready"));
    publishRunUpdate();
    await expect(incoming).resolves.toBeVisible();
    await waitFor(
      () => {
        expect(pane.scrollTop).toBe(pane.scrollHeight - pane.clientHeight);
        expect(queryFastControl("button", "Scroll to bottom")).toBeNull();
      },
      { container: pane },
    );
  },
);

test("A completed turn delivered behind Automations stays accessible after the reader returns to history", async () => {
  context.mocks.browser.standaloneDisplayMode(true);
  const records = pagedTurns(26);
  const pane = await openPagedHistory(records);
  await within(pane).findByText("Locator answer 26");
  await expectTail(pane);
  fireEvent.scroll(pane);
  fireEvent.wheel(pane, { deltaY: 32 - pane.scrollTop });
  pane.scrollTop = 32;
  fireEvent.scroll(pane);
  fireEvent(pane, new Event("scrollend"));
  const anchor = "Locator question 1";
  await within(pane).findByText(anchor);
  const y = messageOffset(anchor, pane);
  click(await findFastControl("button", "More actions"));
  click(
    await within(await screen.findByRole("menu")).findByText("Automations"),
  );
  const close = await findFastControl("button", "Close automations");
  records.push(...pagedTurn(27, "Harbor inspection completed"));
  publishRunUpdate();
  await waitFor(() => {
    expect(
      document.querySelector('[data-locator-tick][data-turn-index="26"]'),
    ).toBeInTheDocument();
  });
  click(close);
  await waitFor(() => {
    expect(close).not.toBeInTheDocument();
    expect(messageOffset(anchor, pane)).toBe(y);
  });
  click(await findFastControl("button", "Scroll to bottom"));
  await expect(
    within(pane).findByText("Harbor inspection completed"),
  ).resolves.toBeVisible();
});

test("Avatar loading preserves a wheel movement before scroll delivery", async () => {
  const pane = await transcript();
  const reading = pane.scrollTop - 320;
  fireEvent.wheel(pane, { deltaY: -320 });
  pane.scrollTop = reading;
  fireEvent.scroll(pane);
  const avatar = requiredElement("img[data-okou-avatar]", pane);
  fireEvent.wheel(pane, { deltaY: 60 });
  pane.scrollTop = reading + 60;
  fireEvent.load(avatar);
  expect(pane.scrollTop).toBe(reading + 60);
});

test("Browsing history keeps the reading offset when the preceding page mounts", async () => {
  const pane = await openPagedHistory(pagedTurns(26));
  await within(pane).findByText("Locator answer 26");
  await expectTail(pane);
  const selector = "[data-chat-scroll-anchor-event-id]";
  const first = requiredElement(selector, pane);
  const delta =
    first.getBoundingClientRect().top - pane.getBoundingClientRect().top + 30;
  fireEvent.scroll(pane);
  fireEvent.wheel(pane, { deltaY: delta });
  pane.scrollTop += delta;
  fireEvent.scroll(pane);
  fireEvent(pane, new Event("scrollend"));
  await waitFor(() => {
    expect(pane.querySelector(selector)).not.toBe(first);
    expect(first).toBeInTheDocument();
    expect(
      first.getBoundingClientRect().top - pane.getBoundingClientRect().top,
    ).toBe(-30);
  });
});
