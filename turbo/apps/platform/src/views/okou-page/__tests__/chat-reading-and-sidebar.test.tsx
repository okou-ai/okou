import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { changeChatIndicators } from "../../../mocks/mock-helpers.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { holdResponseField } from "./browser-response-fixture.ts";
import {
  artifactFile,
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  findNamedLink,
  mockAttachmentChat,
  mockSplitAttachmentChats,
  SECOND_ATTACHMENT_THREAD_ID,
} from "./chat-attachment-test-helpers.ts";
import { mockChatGeometry } from "./chat-conversation-locator-test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import {
  createMessageExperienceHelpers,
  findComposer,
  findFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { buildRunModel } from "./chat-model-builders.ts";
import {
  closeModelPanel,
  findModelOption,
  openModelPanel,
} from "./chat-model-panel-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findButton,
  findEnabledButton,
  NEW_CHAT_PATH,
  promptEvent,
  publishRunUpdate,
  queryButton,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { installConnectedPersonalSubscriptions } from "./personal-subscription-fixtures.ts";

const context = testContext();
const { installRunChat } = createChatRunFixtures(context);

const ACTIVITY_SUMMARY_RUN_ID = "a0000000-0000-4000-a000-000000000611";
const SUMMARY = "Preparing the launch checklist...";

function finishedExchange(): MockChatEventInput[] {
  const earlierRunId = "a0000000-0000-4000-a000-000000000610";
  return [
    promptEvent({
      id: "notes-request",
      runId: earlierRunId,
      seqId: 1,
      text: "Gather the launch notes",
    }),
    assistantEvent({
      id: "notes-answer",
      runId: earlierRunId,
      seqId: 2,
      text: "Launch notes gathered",
    }),
    completedEvent({ id: "notes-complete", runId: earlierRunId, seqId: 3 }),
  ];
}

function checklistPrompt(): MockChatEventInput {
  return promptEvent({
    id: "checklist-request",
    runId: ACTIVITY_SUMMARY_RUN_ID,
    seqId: 4,
    text: "Prepare the launch checklist",
  });
}

function summaryFor(runId: string) {
  return {
    runId,
    messages: [{ id: "summary-1", text: "Preparing the launch checklist." }],
    status: "available" as const,
  };
}

test("A chat event starts demand for the newly active run", async () => {
  const chatEvents = finishedExchange();
  installRunChat({ chatEvents, activeRunIds: [ACTIVITY_SUMMARY_RUN_ID] });
  const summaryRequest: { latest: { thread: string; run: string } | null } = {
    latest: null,
  };
  context.mocks.api(
    chatThreadActivitySummaryContract.summarize,
    ({ params, body, respond }) => {
      summaryRequest.latest = { thread: params.id, run: body.runId };
      return respond(200, summaryFor(body.runId));
    },
  );
  await setupPage({ context, path: RUN_PATH });
  await readyChat();
  await expect(
    screen.findByText("Launch notes gathered"),
  ).resolves.toBeInTheDocument();

  chatEvents.push(checklistPrompt());
  publishRunUpdate();

  await expect(screen.findByText(SUMMARY)).resolves.toBeInTheDocument();
  expect(summaryRequest.latest).toStrictEqual({
    thread: RUN_THREAD_ID,
    run: ACTIVITY_SUMMARY_RUN_ID,
  });
});

async function startPendingSummary() {
  const active = [ACTIVITY_SUMMARY_RUN_ID];
  const events = [...finishedExchange(), checklistPrompt()];
  installRunChat({ activeRunIds: active, chatEvents: events });
  const boundary = holdResponseField(
    context,
    (url, value) => {
      return (
        url.pathname.endsWith("/activity-summary") &&
        value === ACTIVITY_SUMMARY_RUN_ID
      );
    },
    "runId",
  );
  context.mocks.api(
    chatThreadActivitySummaryContract.summarize,
    ({ body, respond }) => {
      return respond(200, summaryFor(body.runId));
    },
  );
  await setupPage({ context, path: RUN_PATH });
  await boundary.received.promise;
  await screen.findByText("Thinking...");
  return {
    complete: async () => {
      events.push(
        assistantEvent({
          id: "field-answer",
          runId: ACTIVITY_SUMMARY_RUN_ID,
          seqId: 5,
          text: "The overnight forecast is ready",
        }),
        completedEvent({
          id: "field-done",
          runId: ACTIVITY_SUMMARY_RUN_ID,
          seqId: 6,
        }),
      );
      active.splice(0);
      publishRunUpdate();
      changeChatIndicators();
      await screen.findByText("The overnight forecast is ready");
    },
    deliver: async () => {
      await act(async () => {
        boundary.release.resolve();
        await boundary.consumed.promise;
      });
    },
  };
}

test.each([
  ["A completed run cannot revive the previous indicator", true],
  ["A completed run stays ready while its last summary is withheld", false],
] as const)("%s", async (_title, deliver) => {
  const summary = await startPendingSummary();
  await summary.complete();
  if (deliver) {
    await summary.deliver();
  }
  const composer = await screen.findByRole("textbox", { name: "Message" });
  await fill(composer, "Send today’s field report");
  await waitFor(() => {
    expect(queryButton("Send")).toBeEnabled();
  });
  await expect(findButton("Send")).resolves.toBeVisible();
  expect(screen.queryByText("Thinking...")).toBeNull();
  expect(screen.queryByText(SUMMARY)).toBeNull();
});

test("An active run displays the same delivered summary", async () => {
  const summary = await startPendingSummary();
  await summary.deliver();
  await expect(screen.findByText(SUMMARY)).resolves.toBeVisible();
});

const BRIEF_FILE_ID = "e0000000-0000-4000-a000-000000000de1";

test("A new message keeps its attachment, text, and selected model together", async () => {
  const sendRequest: {
    latest: { prompt: string; userMessage?: UserMessageDocument } | null;
  } = { latest: null };
  installConnectedPersonalSubscriptions(context);
  context.mocks.data.availableRunModels(
    ["gpt-6-luna", "claude-sonnet-5"].map((model) => {
      return buildRunModel({ model });
    }),
  );
  installRunChat({
    selectedModel: null,
    onSendRequest: (body) => {
      sendRequest.latest = {
        prompt: body.prompt,
        userMessage: body.userMessage,
      };
    },
  });
  context.mocks.upload.success({
    id: BRIEF_FILE_ID,
    filename: "brief.txt",
    contentType: "text/plain",
    size: 512,
    url: artifactReferencePath(BRIEF_FILE_ID, "brief.txt"),
  });
  await setupPage({ context, path: NEW_CHAT_PATH });
  await readyChat();
  const models = await openModelPanel("Okou");
  click(await findModelOption("GPT 6 Luna", models));
  await closeModelPanel();
  const input = document.querySelector<HTMLInputElement>('input[type="file"]');
  fireEvent.change(input as HTMLInputElement, {
    target: {
      files: [
        new File(["Launch on Monday."], "brief.txt", { type: "text/plain" }),
      ],
    },
  });
  await expect(findButton("Remove brief.txt")).resolves.toBeVisible();

  await sendText("Review the launch brief.");

  await waitFor(() => {
    expect(sendRequest.latest?.prompt).toBe("Review the launch brief.");
  });
  expect(sendRequest.latest?.userMessage?.parts).toMatchObject([
    {
      type: "file",
      fileId: BRIEF_FILE_ID,
      filenameSnapshot: "brief.txt",
      contentType: "text/plain",
    },
    { type: "text", text: "Review the launch brief." },
    { type: "model", selectedModel: "gpt-6-luna" },
  ]);
});

test("Starting a new chat trims leading and trailing whitespace and blank lines from the sent message", async () => {
  const sendRequest: {
    latest: { prompt: string; userMessage?: UserMessageDocument } | null;
  } = { latest: null };
  installRunChat({
    onSendRequest: (body) => {
      sendRequest.latest = {
        prompt: body.prompt,
        userMessage: body.userMessage,
      };
    },
  });
  await setupPage({ context, path: NEW_CHAT_PATH });
  await readyChat();

  const composer = await screen.findByRole("textbox", { name: "Message" });
  const user = userEvent.setup({ delay: null });
  await user.click(composer);
  await user.keyboard(
    "  Line one{Shift>}{Enter}{Enter}{/Shift}Line two  {Shift>}{Enter}{Enter}{/Shift}",
  );
  click(await findEnabledButton("Send"));

  await waitFor(() => {
    expect(sendRequest.latest?.prompt).toBe("Line one\n\nLine two");
  });
  expect(sendRequest.latest?.userMessage?.parts).toStrictEqual([
    { type: "text", text: "Line one\n\nLine two" },
  ]);
});

const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);
const HISTORY_RESOURCES_THREAD_ID = "b0000000-0000-4000-a000-000000000e01";
const REFERENCE_TURN = 5;
const IMAGES = [
  {
    fileId: "e0000000-0000-4000-a000-000000000e11",
    filename: "storefront-before.png",
    url: "https://files.example.test/resolved/storefront-before.png",
  },
  {
    fileId: "e0000000-0000-4000-a000-000000000e12",
    filename: "storefront-after.png",
    url: "https://files.example.test/resolved/storefront-after.png",
  },
] as const;

function historyResourcesConversation(): MockChatEventInput[] {
  return Array.from({ length: 9 }, (_, turn) => {
    const runId = `d0000000-0000-4000-a000-0000000e10${String(turn).padStart(2, "0")}`;
    const question = `Question ${turn}`;
    return [
      {
        id: `question-${turn}`,
        role: "user" as const,
        content: question,
        runId,
        seqId: turn * 3 + 1,
        createdAt: "2026-11-21T08:00:00.000Z",
        ...(turn === REFERENCE_TURN
          ? {
              userMessage: {
                version: 1 as const,
                parts: [
                  ...IMAGES.map((image) => {
                    return {
                      type: "file" as const,
                      fileId: image.fileId,
                      filenameSnapshot: image.filename,
                      contentType: "image/png",
                    };
                  }),
                  { type: "text" as const, text: question },
                ],
              },
            }
          : {}),
      },
      {
        id: `answer-${turn}`,
        role: "assistant" as const,
        content: `Answer ${turn}`,
        runId,
        seqId: turn * 3 + 2,
        createdAt: "2026-11-21T08:00:01.000Z",
      },
      {
        id: `complete-${turn}`,
        role: "assistant" as const,
        content: null,
        runId,
        runLifecycleEvent: "completed" as const,
        seqId: turn * 3 + 3,
        createdAt: "2026-11-21T08:00:02.000Z",
      },
    ];
  }).flat();
}

test("A restored historical turn opens both saved attachments", async () => {
  installMessageExperienceChat({
    threadId: HISTORY_RESOURCES_THREAD_ID,
    chatEvents: historyResourcesConversation(),
  });
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    const image = IMAGES.find((candidate) => {
      return candidate.fileId === query.file_id;
    });
    if (!image) {
      return respond(404, {
        error: { code: "FILE_NOT_FOUND", message: "File not found" },
      });
    }
    return respond(200, {
      url: image.url,
      downloadUrl: `${image.url}?download=1`,
      expiresAt: "2099-01-01T00:00:00.000Z",
      publicUrl: null,
    });
  });
  mockChatGeometry();
  await setupPage({
    context,
    path: `/chats/${HISTORY_RESOURCES_THREAD_ID}`,
    host: "app.okou.ai",
  });
  await expect(screen.findByText("Answer 8")).resolves.toBeInTheDocument();
  expect(
    screen.queryByText(`Question ${REFERENCE_TURN}`),
  ).not.toBeInTheDocument();

  const viewport = document.querySelector<HTMLElement>(
    `[data-chat-thread-container-id="${HISTORY_RESOURCES_THREAD_ID}"] [data-scroll-container]`,
  );
  if (!viewport) {
    throw new Error("Missing conversation scroll viewport");
  }
  await waitFor(() => {
    expect(viewport.scrollTop).toBeGreaterThan(60);
  });
  fireEvent.scroll(viewport);
  fireEvent.wheel(viewport, { deltaX: 0, deltaY: -240 });
  viewport.scrollTop = 60;
  fireEvent.scroll(viewport);

  const question = await screen.findByText(`Question ${REFERENCE_TURN}`);
  const turn = question.closest<HTMLElement>(
    "[data-role='user']",
  ) as HTMLElement;
  const [before, after] = IMAGES;

  click(
    queryAllByRoleFast("link", turn).find((link) => {
      return link.getAttribute("aria-label") === `Preview ${before.filename}`;
    }) as HTMLElement,
  );

  const preview = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(
      within(preview).getByRole("img", { name: before.filename }),
    ).toHaveAttribute("src", before.url);
  });
  click(
    queryAllByRoleFast("button", preview).find((button) => {
      return button.getAttribute("aria-label") === `2 / 2 · ${after.filename}`;
    }) as HTMLElement,
  );
  await waitFor(() => {
    expect(
      within(preview).getByRole("img", { name: after.filename }),
    ).toHaveAttribute("src", after.url);
  });
});

test("chat-message-plain-text-links-001 preserves the typed prompt and offers separate safe destinations in the prompt and note", async () => {
  const guide = "https://guides.example.org/approvals";
  const revision = "https://review.example.org/changes/27";
  const prompt = "Read **before signing** at " + guide;
  installRunChat({
    chatEvents: [
      {
        role: "user",
        content: null,
        createdAt: "2026-09-18T16:00:00Z",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: prompt },
            {
              type: "feedback",
              quote: "Use the revised totals.",
              note: [{ type: "text", text: "Revisions: " + revision }],
            },
          ],
        },
      },
    ],
  });
  await setupPage({ context, path: RUN_PATH });
  const quote = await screen.findByText("Use the revised totals.");
  const turn = quote.closest<HTMLElement>('[data-role="user"]')!;
  const [promptLink, noteLink] = queryAllByRoleFast("link", turn);
  expect(
    (promptLink?.previousSibling?.textContent ?? "") + promptLink?.textContent,
  ).toBe(prompt);
  expect(noteLink?.parentElement?.textContent).toBe("Revisions: " + revision);
  for (const [link, url] of [
    [promptLink, guide],
    [noteLink, revision],
  ] as const) {
    expect(link).toHaveTextContent(url);
    expect(link).toHaveAttribute("href", url);
    expect(link).toHaveAttribute("target", "_blank");
    expect((link as HTMLAnchorElement).rel.split(/\s+/)).toStrictEqual(
      expect.arrayContaining(["noopener", "noreferrer"]),
    );
  }
});

test.each([
  {
    id: "004",
    text: "Stored tokens: xhttps://guide.example.org/terms and 7https://files.example.org/notes",
  },
  {
    id: "005",
    text: "Examples: lab.example.org, ops@lab.example.org, javascript:void(0), data:text/plain,test and ftp://lab.example.org/export",
  },
])(
  "chat-message-plain-text-links-$id keeps the submitted examples as literal unlinked text",
  async ({ text }) => {
    installRunChat();
    await setupPage({ context, path: RUN_PATH });
    await sendText(text);
    const submitted = await screen.findByText(text);
    const message = submitted.closest<HTMLElement>('[data-role="user"]')!;
    expect(submitted.textContent).toBe(text);
    expect(queryAllByRoleFast("link", message)).toHaveLength(0);
  },
);

test("A long URL typed into chat keeps its full link target", async () => {
  const destination = "https://example.com/search?q=" + "x".repeat(100);
  installRunChat();
  await setupPage({ context, path: RUN_PATH });
  await sendText(destination);
  await waitFor(() => {
    const link = queryAllByRoleFast("link").find((candidate) => {
      return (
        candidate.closest('[data-role="user"]') &&
        candidate.getAttribute("href") === destination
      );
    });
    expect(link).toBeVisible();
    expect(link?.textContent).toBe(destination.slice(0, 77) + "...");
  });
});

test("an agent-only approval receipt does not add a user bubble to chat history", async () => {
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "user",
        content: null,
        createdAt: "2026-10-06T14:00:00Z",
        userMessage: {
          version: 1,
          parts: [{ type: "text", text: "Inspect the workstations" }],
        },
      },
      {
        role: "user",
        content: null,
        createdAt: "2026-10-06T14:01:00Z",
        userMessage: {
          version: 1,
          parts: [{ type: "additional_info", text: "Device access results" }],
        },
      },
      {
        role: "assistant",
        content: "Finished checking",
        createdAt: "2026-10-06T14:02:00Z",
      },
    ],
  });
  await setupPage({ context, path: "/chats/" + ATTACHMENT_THREAD_ID });
  await screen.findByText("Finished checking");
  expect(screen.getByText("Inspect the workstations")).toBeInTheDocument();
  expect(screen.queryByText("Device access results")).toBeNull();
  expect(document.querySelectorAll('[data-role="user"]')).toHaveLength(1);
});

test("chat-message-visualization-preferences-001 reads the format and chart choices on each saved request", async () => {
  const selected = (output: string, charts: string) => {
    return (
      "# Visualization Selection\n- User-selected output format: " +
      output +
      "\n- User-selected chart types: " +
      charts
    );
  };
  const legacy = (output: string, charts: string) => {
    return (
      "# Visualization\n- Preferred output format: " +
      output +
      "\n- Preferred chart types: " +
      charts
    );
  };
  const saved = [
    {
      request: "Present the margin analysis",
      note:
        legacy("presentation", "bar, line, pie") +
        "\n\n" +
        selected("presentation", "bar, line, pie"),
      label: "Presentation · Bar +2",
    },
    {
      request: "Create the board slides",
      note: selected("presentation", ""),
      label: "Presentation",
    },
    {
      request: "Compare the two series",
      note: selected("none", "line, pie"),
      label: "Line, Pie",
    },
    {
      request: "Review the entire portfolio",
      note: selected(
        "none",
        "bar, line, pie, scatter, area, stacked-bar, heatmap, bubble",
      ),
      label: "Bar +7",
    },
    {
      request: "Deliver the written brief",
      note: selected("report", ""),
      label: "Report",
    },
    {
      request: "Refresh last year's dashboard",
      note: legacy("website", "line, area"),
      label: "Website · Line, Area",
    },
    {
      request: "Reuse last year's chart selection",
      note: legacy("report", "pie, bar"),
      label: "Pie, Bar",
    },
    {
      request: "Use the original defaults",
      note: "# Presentation Generation Defaults\n- Slide count: Auto",
      label: "",
    },
    {
      request: "Clear the explicit choices",
      note: legacy("report", "") + "\n\n" + selected("none", ""),
      label: "",
    },
  ];
  mockAttachmentChat(context, {
    chatEvents: saved.map(({ request, note }) => {
      return {
        role: "user",
        content: null,
        createdAt: "2026-10-06T14:00:00Z",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: request },
            { type: "additional_info", text: note },
          ],
        },
      };
    }),
  });
  await setupPage({ context, path: "/chats/" + ATTACHMENT_THREAD_ID });
  for (const { request, label } of saved) {
    const prompt = await screen.findByText(request);
    const turn = prompt.closest<HTMLElement>('[data-role="user"]')!;
    const summaries = within(turn).queryAllByRole("group");
    expect(
      summaries.map((group) => {
        return group.textContent;
      }),
    ).toStrictEqual(label ? [label] : []);
  }
  const portfolio = screen
    .getByText("Review the entire portfolio")
    .closest<HTMLElement>('[data-role="user"]')!;
  expect(within(portfolio).getByRole("group")).toHaveAccessibleName(
    "Charts: Bar chart, Line chart, Pie chart, Scatter plot, Area chart, Stacked bar chart, Heatmap, Bubble chart",
  );
  expect(
    screen
      .getByText("Present the margin analysis")
      .closest('[data-role="user"]'),
  ).not.toHaveTextContent(
    /# Visualization|(?:Preferred|User-selected) (?:output format|chart types)/,
  );
});

const PROJECT_ID = "f0000000-0000-4000-a000-000000000e31";
const PROJECT_READING_RUN_ID = "d0000000-0000-4000-a000-000000000e31";

test("future Project references remain readable in a restored conversation and feedback", async () => {
  const project = {
    type: "project" as const,
    projectId: PROJECT_ID,
    nameSnapshot: "Original launch",
  };
  installRunChat({
    chatEvents: [
      {
        id: "project-request",
        role: "user",
        content: "Plan from Original launch",
        runId: PROJECT_READING_RUN_ID,
        seqId: 1,
        createdAt: "2026-11-21T10:00:00.000Z",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Plan from " },
            project,
            {
              type: "feedback",
              quote: "Check the schedule",
              note: [{ type: "text", text: "Compare with " }, project],
            },
          ],
        },
      },
      assistantEvent({
        id: "project-answer",
        runId: PROJECT_READING_RUN_ID,
        seqId: 2,
        text: "The schedule is on track.",
      }),
    ],
  });

  await setupPage({ context, path: RUN_PATH });
  await readyChat();

  const message = (
    await screen.findByText("Check the schedule", {
      selector: "[data-role='user'] *",
    })
  ).closest<HTMLElement>("[data-role='user']") as HTMLElement;
  const references = [...message.querySelectorAll("a")].filter((link) => {
    return link.textContent?.trim() === "Original launch";
  });
  expect(references.length).toBeGreaterThan(0);
  for (const reference of references) {
    expect(reference).toHaveAttribute("href", `/projects/${PROJECT_ID}`);
  }
});

test.each([
  ["005", "keyboard"],
  ["007", "title"],
])(
  "chat-rename-focus-%s dismissing Rename from the main conversation returns focus to the document",
  async (_id, entry) => {
    context.mocks.browser.matchMedia((q) => {
      return q.includes("min-width");
    });
    mockChatLifecycle(context, {
      threadId: RUN_THREAD_ID,
      threadTitle: "Field notes",
    });
    await setupPage({ context, path: RUN_PATH });
    const user = userEvent.setup({ delay: null });
    const title = await screen.findByTestId("chat-thread-header-title");
    if (entry === "title") {
      await user.dblClick(title);
    } else {
      await user.click(await findComposer());
      await user.keyboard("{F2}");
    }
    const dialog = await screen.findByRole("dialog", { name: "Rename chat" });
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
      expect(document.body).toHaveFocus();
    });
  },
);

test.each([
  ["001", "Enter"],
  ["002", "Escape"],
])(
  "chat-rename-focus-%s closing side-pane Rename leaves the body focused",
  async (_id, key) => {
    context.mocks.browser.matchMedia((q) => {
      return q.includes("min-width");
    });
    mockSplitAttachmentChats(
      context,
      { threadId: RUN_THREAD_ID, title: "Main planning", events: [] },
      {
        threadId: SECOND_ATTACHMENT_THREAD_ID,
        title: "Side notes",
        events: [],
      },
    );
    await setupPage({
      context,
      path:
        RUN_PATH + "?pnl_type=chat&pnl_threadId=" + SECOND_ATTACHMENT_THREAD_ID,
    });
    const title = await screen.findByText("Side notes", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    const pane = title.closest(
      "[data-chat-thread-container-id]",
    )! as HTMLElement;
    click(within(pane).getByRole("textbox", { name: "Message" }));
    await userEvent.keyboard("{F2}");
    const dialog = await screen.findByRole("dialog", { name: "Rename chat" });
    if (key === "Enter") {
      const name = within(dialog).getByRole("textbox");
      await fill(name, "Revised side notes");
    }
    await userEvent.keyboard("{" + key + "}");
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
      expect(document.body).toHaveFocus();
    });
    await userEvent.keyboard("{Enter}");
    expect(screen.queryByPlaceholderText("Search emoji")).toBeNull();
  },
);

async function openArtifact() {
  const file = artifactFile("estuary.md", { contentType: "text/markdown" });
  context.mocks.http.get(file.url, () => {
    return new Response("# Estuary notes", {
      headers: { "Content-Type": "text/markdown" },
    });
  });
  mockAttachmentChat(context, {
    artifacts: [file],
    chatEvents: [
      {
        role: "assistant",
        content: "[Read the estuary notes](" + file.url + ")",
        createdAt: "2026-08-10T10:00:00Z",
        runId: ATTACHMENT_RUN_ID,
        runEventId: "estuary-report",
        sequenceNumber: 1,
      },
    ],
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
  });
  const link = await findNamedLink("Read the estuary notes");
  click(link);
  const seam = await screen.findByRole("separator", { name: "Resize sidebar" });
  const parent = seam.parentElement;
  if (!parent) {
    throw new Error("Missing workspace pane");
  }
  vi.spyOn(parent, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 1600, 900),
  );
  const capture = new Set<number>();
  Object.defineProperties(seam, {
    setPointerCapture: {
      configurable: true,
      value: (id: number) => {
        return capture.add(id);
      },
    },
    releasePointerCapture: {
      configurable: true,
      value: (id: number) => {
        return capture.delete(id);
      },
    },
    hasPointerCapture: {
      configurable: true,
      value: (id: number) => {
        return capture.has(id);
      },
    },
  });
  return { seam, link };
}

function touch(
  handle: HTMLElement,
  phase: "pointerdown" | "pointermove" | "pointerup",
  id: number,
  x: number,
  primary = true,
) {
  fireEvent(
    handle,
    new PointerEvent(phase, {
      bubbles: true,
      isPrimary: primary,
      pointerType: "touch",
      pointerId: id,
      clientX: x,
      button: 0,
      buttons: phase === "pointerup" ? 0 : 1,
    }),
  );
}

function mask() {
  return document.querySelector("[data-chat-thread-sidebar-resize-mask]");
}

function close() {
  return findFastControl("button", "Close artifact");
}

test("chat-thread-sidebar-resize-001 releasing the primary touch fixes the artifact width at 600 pixels", async () => {
  const { seam } = await openArtifact();
  touch(seam, "pointerdown", 11, 1150);
  expect(seam.hasPointerCapture(11)).toBeTruthy();
  expect(mask()).toBeInTheDocument();
  touch(seam, "pointermove", 11, 1000);
  await waitFor(() => {
    expect(seam).toHaveAttribute("aria-valuenow", "600");
  });
  touch(seam, "pointerup", 11, 1000);
  expect(mask()).toBeNull();
  expect(seam.hasPointerCapture(11)).toBeFalsy();
  touch(seam, "pointermove", 11, 860);
  expect(seam).toHaveAttribute("aria-valuenow", "600");
  click(await close());
  await waitFor(() => {
    expect(seam).not.toBeInTheDocument();
  });
});

test("chat-thread-sidebar-resize-004 a second contact cannot move or release the primary resize", async () => {
  const { seam } = await openArtifact();
  touch(seam, "pointerdown", 32, 900, false);
  expect(mask()).toBeNull();
  touch(seam, "pointerdown", 31, 1100);
  expect(mask()).toBeInTheDocument();
  const initial = seam.getAttribute("aria-valuenow");
  touch(seam, "pointermove", 32, 760, false);
  touch(seam, "pointerup", 32, 760, false);
  expect(seam.getAttribute("aria-valuenow")).toBe(initial);
  expect(mask()).toBeInTheDocument();
  expect(seam.hasPointerCapture(31)).toBeTruthy();
  touch(seam, "pointerup", 31, 1100);
  expect(mask()).toBeNull();
});

test("chat-thread-sidebar-resize-005 closing the artifact during a held touch releases capture before reopening", async () => {
  const { seam, link } = await openArtifact();
  touch(seam, "pointerdown", 41, 1160);
  expect(seam.hasPointerCapture(41)).toBeTruthy();
  expect(mask()).toBeInTheDocument();
  click(await close());
  await waitFor(() => {
    expect(seam).not.toBeInTheDocument();
    expect(mask()).toBeNull();
    expect(seam.hasPointerCapture(41)).toBeFalsy();
  });
  click(link);
  await screen.findByRole("separator", { name: "Resize sidebar" });
  expect(mask()).toBeNull();
});
