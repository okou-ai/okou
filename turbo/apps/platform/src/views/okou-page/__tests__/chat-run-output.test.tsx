import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { sessionOutputChannelName } from "@okouai/api-contracts/validators/realtime";
import { act, screen, waitFor } from "@testing-library/react";
import { test, expect } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { createChatEvent } from "../../../mocks/mock-helpers.ts";
import {
  chatEventRowsResponse,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
} from "./chat-event-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  findEnabledButton,
  promptEvent,
  assistantEvent,
  completedEvent,
  cancelledEvent,
  RUN_THREAD_ID,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";

const context = testContext();

async function conversation(chatForms = false) {
  const user = { id: "harbor-reader", fullName: "Harbor Reader" };
  const org = { id: "org_harbor", name: "Harbor" };
  const run = crypto.randomUUID(),
    event = crypto.randomUUID();
  const channel = sessionOutputChannelName(user.id, org.id, run);
  const events = [
    promptEvent({
      id: crypto.randomUUID(),
      seqId: 1,
      text: "Prepare the report",
      runId: run,
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    activeRunIds: [run],
    chatEvents: events,
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatForms]: chatForms },
    auth: {
      user,
      organization: { activeOrg: org, memberships: [{ id: org.id }] },
    },
  });
  await screen.findByText("Prepare the report");
  const subscribed = () => {
    return context.mocks.ably.hasSubscriptionOnChannel(channel, run);
  };
  await waitFor(() => {
    expect(subscribed()).toBeTruthy();
  });
  let index = 0;
  let nextSeqId = 2;
  const createdAt = "2026-08-01T10:00:02.000Z";
  return {
    subscribed,
    chunk(delta: string) {
      context.mocks.ably.triggerOnChannel(channel, run, {
        threadId: RUN_THREAD_ID,
        runId: run,
        eventId: event,
        runEventId: "report-event",
        createdAt,
        chunkIndex: index++,
        delta,
      });
    },
    nextBlock(
      text: string,
      blockEventId = crypto.randomUUID(),
      chunkIndex = 0,
    ) {
      context.mocks.ably.triggerOnChannel(channel, run, {
        threadId: RUN_THREAD_ID,
        runId: run,
        eventId: blockEventId,
        runEventId: crypto.randomUUID(),
        createdAt: "2026-08-01T10:00:03.000Z",
        chunkIndex,
        delta: text,
      });
      return blockEventId;
    },
    persist(text: string, persistedEventId = event) {
      events.push(
        assistantEvent({
          id: persistedEventId,
          runId: run,
          seqId: nextSeqId++,
          text,
          createdAt,
        }),
      );
      createChatEvent(RUN_THREAD_ID);
    },
    persistPrompt(text: string, promptRunId: string | undefined = run) {
      events.push(
        promptEvent({
          id: crypto.randomUUID(),
          seqId: nextSeqId++,
          text,
          runId: promptRunId,
        }),
      );
      createChatEvent(RUN_THREAD_ID);
    },
    queuePrompt(text: string, promptRunId: string | undefined = run) {
      events.push(
        promptEvent({
          id: crypto.randomUUID(),
          seqId: nextSeqId++,
          text,
          runId: promptRunId,
        }),
      );
    },
    rowsResponse(query: {
      readonly sinceSeqId: number;
      readonly limit?: number;
    }) {
      const remaining = mockChatEventRows(
        normalizeMockChatEvents(events, RUN_THREAD_ID),
      ).filter((row) => {
        return row.seqId > query.sinceSeqId;
      });
      const rows = remaining.slice(0, query.limit ?? 50);
      return chatEventRowsResponse(rows, query, {
        hasMore: rows.length < remaining.length,
      });
    },
    finish() {
      events.push(
        completedEvent({
          id: crypto.randomUUID(),
          runId: run,
          seqId: nextSeqId++,
        }),
      );
      createChatEvent(RUN_THREAD_ID);
    },
    cancel() {
      events.push(
        cancelledEvent({
          id: crypto.randomUUID(),
          runId: run,
          seqId: nextSeqId++,
        }),
      );
      createChatEvent(RUN_THREAD_ID);
    },
  };
}
function authorization() {
  const id = crypto.randomUUID(),
    attempt = crypto.randomUUID();
  const url = "https://app.okou.ai/actions/" + id;
  let reads = 0;
  let completed = false;
  context.mocks.api(chatActionsContract.get, ({ params, respond }) => {
    reads++;
    expect(params.actionId).toBe(id);
    return respond(200, {
      actionId: id,
      schemaVersion: 1,
      request: {
        actionType: "connector.authorize",
        arguments: { attemptId: attempt },
      },
      status: completed ? "completed" : "pending",
      continued: false,
      threadId: RUN_THREAD_ID,
      expiresAt: "2030-01-01T00:00:00Z",
      dialog: {
        title: "Review",
        description: "Verify",
        details: [],
        actions: [],
        reviewRequired: true,
        connectorTarget: { kind: "builtin", connectorSlug: "github" },
      },
    });
  });
  return {
    url,
    reads() {
      return reads;
    },
    complete() {
      completed = true;
    },
  };
}

const card = () => {
  return screen.findByTestId("chat-action-card");
};
test("chat-session-output-stream-004 the same authorization card survives added paragraphs and finalization", async () => {
  const api = await conversation();
  const { url } = authorization();
  api.chunk(url + " ");
  const request = await card();
  api.chunk("Review this request.");
  await screen.findByText(/Review this request/);
  await expect(card()).resolves.toBe(request);
  api.chunk("\n\nWork can continue.");
  await screen.findByText("Work can continue.");
  await expect(card()).resolves.toBe(request);
  api.persist(url + " Review this request.\n\nWork can continue.");
  api.finish();
  await waitFor(() => {
    expect(api.subscribed()).toBeFalsy();
  });
  await expect(card()).resolves.toBe(request);
});

test("the table export menu stays open when the streamed reply finishes", async () => {
  const { downloads } = context.mocks.browser.blobDownload();
  const api = await conversation();
  const report =
    "| Service | Status |\n| --- | --- |\n| Checkout | Healthy |\n\nAll clear.";
  api.chunk(report);
  await screen.findByText("All clear.");
  await screen.findByText("Thinking...");
  click(await findFastControl("button", "Export"));
  await findFastControl("menuitem", "Export Excel");

  api.persist(report);
  api.finish();
  await waitFor(() => {
    expect(screen.queryByText("Thinking...")).not.toBeInTheDocument();
  });
  expect(screen.getByText("Checkout", { selector: "td" })).toBeInTheDocument();
  const excel = await findFastControl("menuitem", "Export Excel");
  expect(excel).toBeVisible();
  click(excel);
  expect(downloads).toMatchObject([{ filename: "Table.xlsx" }]);
});

test("chat-session-output-stream-006 closing a Markdown link presents authorization during the active run", async () => {
  const api = await conversation();
  const request = authorization();
  api.chunk("[Review access](" + request.url);
  await screen.findByText(/Review access/);
  expect(screen.queryByTestId("chat-action-card")).toBeNull();
  expect(request.reads()).toBe(0);
  api.chunk(")");
  await expect(card()).resolves.toBeVisible();
  await screen.findByText("Connect", { selector: "a" });
  expect(screen.getByText("Review access")).toBeInTheDocument();
  expect(screen.getAllByTestId("chat-action-card")).toHaveLength(1);
  expect(api.subscribed()).toBeTruthy();
});
test("chat-session-output-stream-009 the approval destination includes its final signature underscore", async () => {
  const api = await conversation();
  const link = "https://app.link.com/approve/harbor?signature=abc";
  api.chunk(link);
  await screen.findByText(link);
  api.chunk("_ ");
  const purchase = await findFastControl("link", link + "_");
  expect(screen.queryByTestId("chat-action-card")).toBeNull();
  expect(purchase).toHaveAttribute("href", link + "_");
  api.chunk("Review the order details.");
  await screen.findByText(/Review the order details/);
});
test("chat-session-output-stream-011 completing the run ends its live subscription after displaying the durable report", async () => {
  const api = await conversation();
  api.persist("The complete report");
  await screen.findByText("The complete report");
  expect(api.subscribed()).toBeTruthy();
  api.finish();
  await waitFor(() => {
    expect(api.subscribed()).toBeFalsy();
  });
  expect(screen.getByText("The complete report")).toBeVisible();
});

test("Streaming code stays copyable and gains syntax highlighting on closure or persistence", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  const wire = await conversation();
  const first = "```ts\nconst amount = 42;";
  const keyword = { selector: "pre code span" };
  wire.chunk(first);
  await waitFor(() => {
    expect(document.querySelector("pre code")).toHaveTextContent(
      "const amount = 42;",
    );
  });
  expect(screen.queryByText("const", keyword)).not.toBeInTheDocument();
  click(screen.getByLabelText("Copy to clipboard"));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual(["const amount = 42;\n"]);
  });

  const next = "\n```\n\n~~~ts\nlet total = amount;";
  wire.chunk(next);
  await screen.findByText("let total = amount;");
  expect(screen.getByText("const", keyword)).toBeInTheDocument();
  expect(screen.queryByText("let", keyword)).not.toBeInTheDocument();

  wire.persist(first + next);
  await screen.findByText("let", keyword);
  expect(screen.getByText("const", keyword)).toBeInTheDocument();
});

test("Plain streamed text becomes a mail link when the address arrives", async () => {
  const wire = await conversation();
  wire.chunk("Contact ops");
  await screen.findByText("Contact ops");
  wire.chunk("+team@example.org");
  const link = await findFastControl("link", "ops+team@example.org");
  expect(link).toHaveAttribute("href", "mailto:ops+team@example.org");
});

test("A completed reply replaces an abandoned live preview in the main response", async () => {
  const api = await conversation();
  api.nextBlock("I will check the");
  await expect(screen.findByText("I will check the")).resolves.toBeVisible();

  api.persist("The complete report");
  api.finish();

  await expect(screen.findByText("The complete report")).resolves.toBeVisible();
  expect(screen.queryByText("I will check the")).not.toBeInTheDocument();
});

test("A newer preview or persisted output clears an abandoned preview while the run is still active", async () => {
  const api = await conversation();
  const abandonedId = api.nextBlock("Abandoned single fragment");
  await expect(
    screen.findByText("Abandoned single fragment"),
  ).resolves.toBeInTheDocument();

  api.nextBlock("Fresh live draft");
  await expect(
    screen.findByText("Fresh live draft"),
  ).resolves.toBeInTheDocument();
  expect(
    screen.queryByText("Abandoned single fragment"),
  ).not.toBeInTheDocument();

  // A late non-zero chunk from the superseded preview must not disturb the current one.
  api.nextBlock(" late tail", abandonedId, 1);

  api.persist("Persisted step output", crypto.randomUUID());
  await expect(
    screen.findByText("Persisted step output"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Fresh live draft")).not.toBeInTheDocument();
  expect(
    screen.queryByText(/Abandoned single fragment|late tail/),
  ).not.toBeInTheDocument();
  expect(api.subscribed()).toBeTruthy();
});

test("A persisted follow-up prompt does not interrupt an active streaming preview", async () => {
  const api = await conversation();
  api.chunk("Drafting the summary");
  await expect(
    screen.findByText("Drafting the summary"),
  ).resolves.toBeInTheDocument();

  api.persistPrompt("Also include harbor totals");
  await expect(
    screen.findByText("Also include harbor totals"),
  ).resolves.toBeInTheDocument();

  api.chunk(" with harbor totals.");
  await expect(
    screen.findByText("Drafting the summary with harbor totals."),
  ).resolves.toBeInTheDocument();
});

test("A cancelled run clears an abandoned live preview", async () => {
  const api = await conversation();
  api.nextBlock("Interrupted partial reply");
  await expect(
    screen.findByText("Interrupted partial reply"),
  ).resolves.toBeInTheDocument();

  api.cancel();
  await waitFor(() => {
    expect(api.subscribed()).toBeFalsy();
  });
  expect(
    screen.queryByText("Interrupted partial reply"),
  ).not.toBeInTheDocument();
});

test("An overlapping sync re-delivering an already-merged output does not clear a newer live preview", async () => {
  const api = await conversation();
  const firstSyncStarted = context.mocks.deferred<void>();
  const releaseFirstSync = context.mocks.deferred<void>();
  const trailingSyncStarted = context.mocks.deferred<void>();
  const releaseTrailingSync = context.mocks.deferred<void>();

  let syncRequestCount = 0;
  context.mocks.api(
    chatThreadEventsContract.rows,
    async ({ query, respond }) => {
      syncRequestCount += 1;
      if (syncRequestCount === 1) {
        firstSyncStarted.resolve();
        await releaseFirstSync.promise;
      } else if (syncRequestCount === 2) {
        trailingSyncStarted.resolve();
        await releaseTrailingSync.promise;
      }
      return respond(200, api.rowsResponse(query));
    },
  );

  api.persist("Persisted step one", crypto.randomUUID());
  await firstSyncStarted.promise;

  // Trigger an overlapping sync while the first round is still in flight so
  // the second sync captures the same pre-merge afterSeqId cursor.
  createChatEvent(RUN_THREAD_ID);

  releaseFirstSync.resolve();
  await expect(
    screen.findByText("Persisted step one"),
  ).resolves.toBeInTheDocument();
  await trailingSyncStarted.promise;

  const nextPreviewId = api.nextBlock("Step two");
  await expect(screen.findByText("Step two")).resolves.toBeInTheDocument();

  api.queuePrompt("Keep going");
  releaseTrailingSync.resolve();
  await expect(screen.findByText("Keep going")).resolves.toBeInTheDocument();

  api.nextBlock(" keeps streaming.", nextPreviewId, 1);
  await expect(
    screen.findByText("Step two keeps streaming."),
  ).resolves.toBeInTheDocument();
});

test("chat-session-output-stream-010 closing the streamed PDF embed reveals its preview through completion", async () => {
  const wire = await conversation();
  const open = "![Port survey](https://a.okou.io/harbor7pdf.pdf";
  wire.chunk(open);
  await screen.findByText(/Port survey/);
  const preview = "Open pdf preview for harbor7pdf.pdf";
  expect(screen.queryByLabelText(preview)).not.toBeInTheDocument();
  wire.chunk(")");
  await expect(screen.findByLabelText(preview)).resolves.toBeInTheDocument();
  wire.persist(open + ")\n\nSurvey delivered.");
  wire.finish();
  await screen.findByText("Survey delivered.");
  expect(screen.getByLabelText(preview)).toBeInTheDocument();
});

test.each([
  ["session-output-stream-002", "delivered"],
  ["Withheld control", "withheld"],
] as const)(
  "%s The replacement run keeps streaming in the same conversation with the old attach %s",
  async (_case, schedule) => {
    const first = crypto.randomUUID();
    const member = "expense-reader",
      org = "expense-group";
    const channel = (id: string) => {
      return sessionOutputChannelName(member, org, id);
    };
    const obsolete = context.mocks.ably.deferSubscribeOnChannel(
      channel(first),
      first,
    );
    let attached = false;
    function finishAttachment() {
      if (!attached) {
        attached = true;
        obsolete.attach();
      }
    }
    const next = context.mocks.deferred<string>();
    const lifecycle = mockChatLifecycle(context, {
      onRunCreate(_body, runId) {
        next.resolve(runId);
      },
      threadId: RUN_THREAD_ID,
      activeRunIds: [first],
      chatEvents: [
        promptEvent({
          id: crypto.randomUUID(),
          seqId: 1,
          text: "Review invoice batch",
          runId: first,
        }),
      ],
    });
    try {
      await setupPage({
        context,
        path: RUN_PATH,
        auth: {
          user: { id: member, fullName: "Member" },
          organization: {
            activeOrg: { id: org, name: "Billing" },
            memberships: [{ id: org }],
          },
        },
      });
      await screen.findByText("Review invoice batch");
      await obsolete.started;
      lifecycle.completeRun("Invoice list complete");
      await screen.findByText("Invoice list complete");
      await fill(await findComposerEditor(), "Review the outstanding receipts");
      click(await findEnabledButton("Send"));
      const second = await next.promise;
      await waitFor(() => {
        return expect(
          context.mocks.ably.hasSubscriptionOnChannel(channel(second), second),
        ).toBeTruthy();
      });
      const emit = (id: string, index: number, text: string) => {
        context.mocks.ably.triggerOnChannel(channel(id), id, {
          threadId: RUN_THREAD_ID,
          runId: id,
          eventId: id,
          runEventId: "receipt",
          createdAt: "2026-11-03T11:00:00Z",
          chunkIndex: index,
          delta: text,
        });
      };
      if (schedule === "delivered") {
        finishAttachment();
      }
      await waitFor(() => {
        return expect(obsolete.completed()).toBe(schedule === "delivered");
      });
      emit(second, 0, "The invoice will ");
      await screen.findByText("The invoice will");
      expect(obsolete.completed()).toBe(schedule === "delivered");
      await waitFor(() => {
        return expect(
          context.mocks.ably.hasSubscriptionOnChannel(channel(first), first),
        ).toBeFalsy();
      });
      emit(first, 0, "Superseded old content");
      emit(second, 1, "settle tomorrow.");
      await screen.findByText("The invoice will settle tomorrow.");
      expect(screen.queryByText("Superseded old content")).toBeNull();
      expect(obsolete.completed()).toBe(schedule === "delivered");
      expect(
        context.mocks.ably.hasSubscriptionOnChannel(channel(second), second),
      ).toBeTruthy();
      click(await findFastControl("link", /^New chat/));
      await waitFor(() => {
        return expect(window.location.pathname).toBe("/");
      });
      await waitFor(() => {
        return expect(
          context.mocks.ably.hasSubscriptionOnChannel(channel(second), second),
        ).toBeFalsy();
      });
    } finally {
      finishAttachment();
    }
  },
);

test("A returning conversation reacquires live output after its reader left for Workflows", async () => {
  const session = await conversation();
  session.chunk("Ready at platform nine.");
  await screen.findByText("Ready at platform nine.");
  session.chunk(" Stand by.");
  click(await findFastControl("link", "Workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  await waitFor(() => {
    return expect(session.subscribed()).toBeFalsy();
  });
  window.history.back();
  await screen.findByText("Prepare the report");
  await waitFor(() => {
    return expect(session.subscribed()).toBeTruthy();
  });
  session.nextBlock("Depart from platform four.");
  await screen.findByText("Depart from platform four.");
  await expect(findComposerEditor()).resolves.toBeEnabled();
});

async function pendingReport() {
  const events = await conversation();
  events.chunk("Preparing the report.");
  await screen.findByText("Preparing the report.");
  return events;
}

test("chat-session-output-stream-002 A durable report ignores a late live fragment before completion", async () => {
  const events = await pendingReport();
  events.chunk(" Checking totals.");
  events.persist("The complete report");
  await screen.findByText("The complete report");
  act(() => {
    return events.chunk(" Additional figures.");
  });
  expect(screen.getByText("The complete report")).toBeInTheDocument();
  expect(screen.queryByText(/Additional figures/)).not.toBeInTheDocument();
  events.finish();
  await waitFor(() => {
    return expect(events.subscribed()).toBeFalsy();
  });
  expect(screen.getAllByText("The complete report")).toHaveLength(1);
  expect(
    screen.queryByText(/Preparing the report|Additional figures/),
  ).not.toBeInTheDocument();
});

test("A burst of 100 fragments shows the full ordered reply before persistence", async () => {
  const events = await pendingReport();
  const fragments = Array.from({ length: 99 }, (_, index) => {
    return ` Item ${index + 1}.`;
  });
  // Wait for the last fragment without formatting a DOM error on every
  // partial render while the realtime queue drains.
  const lastItem = fragments.at(-1)!;
  const rendered = context.mocks.deferred<void>();
  const observer = new MutationObserver(() => {
    if (!rendered.settled() && document.body.textContent.includes(lastItem)) {
      rendered.resolve();
    }
  });
  observer.observe(document.body, {
    childList: true,
    characterData: true,
    subtree: true,
  });
  try {
    for (const fragment of fragments) {
      events.chunk(fragment);
    }
    await rendered.promise;
  } finally {
    observer.disconnect();
  }

  const reply = "Preparing the report." + fragments.join("");
  expect(screen.getByText(reply)).toBeInTheDocument();
  expect(events.subscribed()).toBeTruthy();
});

test("Without a durable event the late fragment extends the visible report", async () => {
  const events = await pendingReport();
  events.chunk(" Additional figures.");
  await expect(
    screen.findByText("Preparing the report. Additional figures."),
  ).resolves.toBeVisible();
});

test("A partial authorization URL can already be followed before the terminating space", async () => {
  const events = await conversation();
  const { url } = authorization();
  const prefix = url.slice(0, -8);
  events.chunk(prefix);
  const early = await findFastControl("link", prefix);
  expect(early).toHaveAttribute("href", prefix);
  expect(screen.queryByTestId("chat-action-card")).not.toBeInTheDocument();
  events.chunk(url.slice(-8) + ".");
  await expect(findFastControl("link", url)).resolves.toHaveAttribute(
    "href",
    url,
  );
  expect(screen.queryByTestId("chat-action-card")).not.toBeInTheDocument();
  events.chunk(" Continue here.");
  await card();
  expect(screen.getAllByTestId("chat-action-card")).toHaveLength(1);
  events.persist(url + ". Continue here.");
  events.finish();
  await waitFor(() => {
    return expect(events.subscribed()).toBeFalsy();
  });
  await screen.findByText(/Continue here/);
  expect(screen.getAllByTestId("chat-action-card")).toHaveLength(1);
});

const delivery = "Message delivered without a Run";
test("chat-runless-delivery-001 an assistant delivery with no Run opens in its own conversation", async () => {
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      {
        createdAt: "2026-08-01T10:01:00Z",
        id: "local-delivery",
        role: "assistant",
        content: delivery,
        runId: undefined,
      },
    ],
  });
  await setupPage({ context, path: RUN_PATH });
  await expect(screen.findByText(delivery)).resolves.toBeInTheDocument();
});
test("chat-runless-delivery-003 only the earlier completed response offers its work history", async () => {
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      {
        createdAt: "2026-08-01T10:00:00Z",
        id: "q",
        role: "user",
        content: "Review launch",
        runId: "local-run",
      },
      {
        createdAt: "2026-08-01T10:00:04Z",
        id: "step",
        role: "assistant",
        content: "Inspecting launch notes",
        runId: "local-run",
      },
      {
        createdAt: "2026-08-01T10:00:20Z",
        id: "completed",
        role: "assistant",
        content: "Launch review completed",
        runId: "local-run",
        runLifecycleEvent: "completed",
      },
      {
        createdAt: "2026-08-01T10:01:00Z",
        id: "followup",
        role: "assistant",
        content: delivery,
        runId: undefined,
      },
    ],
  });
  await setupPage({ context, path: RUN_PATH });
  const earlier = await screen.findByText("Launch review completed");
  const later = await screen.findByText(delivery);
  expect(
    earlier.compareDocumentPosition(later) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  const response =
    earlier.closest("[data-chat-message-anchor]") ??
    earlier.closest("[data-role=assistant]")!;
  const followup = later.closest("[data-role=assistant]")!;
  expect(response).not.toContainElement(later);
  expect(
    response.querySelector('[aria-label*="work history" i]'),
  ).toBeInTheDocument();
  expect(followup.querySelector('[aria-label*="work history" i]')).toBeNull();
});

test("An options fence hides incomplete JSON and becomes a card before the reply is persisted", async () => {
  const api = await conversation(true);
  const source = [
    "Pick a direction.",
    "",
    "```okou-options",
    JSON.stringify({
      title: "Report plan",
      options: [
        { id: "short", label: "Summary", preview: "Start with {{results}}." },
        { id: "full", label: "Detailed plan", preview: "Explain the methods." },
      ],
      actions: [{ type: "confirm", label: "Generate report" }],
    }),
  ].join("\n");
  api.chunk(source);
  await screen.findByText("Pick a direction.");
  expect(document.body).not.toHaveTextContent("Report plan");
  expect(document.body).not.toHaveTextContent("okou-options");
  expect(screen.queryByTestId("options-action-card")).toBeNull();
  api.chunk("\n```");
  const live = await screen.findByTestId("options-action-card");
  expect(live).toHaveTextContent("Start with results.");
  await findEnabledButton("Generate report", live);
  click(screen.getByRole("combobox", { name: "Report plan" }));
  click(await screen.findByText("Detailed plan"));
  await screen.findByText("Explain the methods.");
  api.persist(source + "\n```\n\nNext steps.");
  api.finish();
  await screen.findByText("Next steps.");
  expect(screen.getAllByTestId("options-action-card")).toHaveLength(1);
  expect(screen.getByTestId("options-action-card")).toHaveTextContent(
    "Explain the methods.",
  );
});

test("the streaming page promotes an absolute action only after the boundary and rereads the receipt on return", async () => {
  const request = authorization();
  const { url } = request;
  const wire = await conversation();
  wire.chunk(url.slice(0, -9));
  await screen.findByText(url.slice(0, -9));
  expect(request.reads()).toBe(0);
  wire.chunk(url.slice(-9));
  await screen.findByText(url);
  expect(request.reads()).toBe(0);
  wire.chunk("\n\nReview now");
  const link = await screen.findByText("Connect", { selector: "a" });
  expect(link.getAttribute("href")).toBe(url);
  expect(request.reads()).toBe(1);
  link.addEventListener("click", (e) => {
    return e.preventDefault();
  });
  click(link);
  expect(screen.queryByText("Completed")).toBeNull();
  request.complete();
  window.dispatchEvent(new Event("focus"));
  await screen.findByText("Completed");
  expect(request.reads()).toBe(2);
  expect(screen.queryByText("Connect", { selector: "a" })).toBeNull();
});
