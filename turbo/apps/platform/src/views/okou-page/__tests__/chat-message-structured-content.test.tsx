import type {
  FeedbackNotePart,
  UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  ATTACHMENT_THREAD_ID,
  SECOND_ATTACHMENT_THREAD_ID,
  findNamedLink,
  getNamedLink,
  mockSplitAttachmentChats,
  type AttachmentChatEvent,
} from "./chat-attachment-test-helpers.ts";

const context = testContext();
const sourceChat = "fafdf133-ca5d-4ed7-8b5b-1e170a99c239";
const reference = {
  type: "chat_thread",
  threadId: sourceChat,
  titleSnapshot: "Project Alpha",
} as const;

function entry(
  parts: UserMessageDocument["parts"],
  runId?: string,
): AttachmentChatEvent {
  return {
    role: "user",
    content: null,
    createdAt: "2026-09-11T11:00:00Z",
    runId,
    userMessage: { version: 1, parts },
  };
}
async function openReview(events: AttachmentChatEvent[]) {
  mockSplitAttachmentChats(
    context,
    { threadId: ATTACHMENT_THREAD_ID, title: "Review desk", events },
    {
      threadId: SECOND_ATTACHMENT_THREAD_ID,
      title: "Companion desk",
      // IndexedDB keys events by ID across both chats.
      events: [
        {
          ...entry([{ type: "text", text: "Companion checklist" }]),
          id: "companion-checklist",
        },
      ],
    },
  );
  await setupPage({ context, path: "/chats/" + SECOND_ATTACHMENT_THREAD_ID });
  await screen.findByText("Companion checklist");
  click(await findNamedLink("Review desk"));
}
async function messageAt(text: string) {
  return (await screen.findByText(text)).closest<HTMLElement>(
    '[data-role="user"]',
  )!;
}

test("chat-message-structured-content-002 associates each prompt with its own MCP client badge", async () => {
  const longName =
    "Quarterly reconciliation workstation for consolidated international reporting";
  const clients = [
    ["Audit bookings", "Claude Code"],
    ["Check receipts", undefined],
    ["Publish balances", longName],
  ] as const;
  await openReview(
    clients.map(([text, name], i) => {
      return entry([
        {
          type: "source",
          kind: "mcp",
          clientId: "internal-client-" + i,
          ...(name ? { clientName: name } : {}),
        },
        { type: "text", text },
      ]);
    }),
  );
  const named = await messageAt("Audit bookings");
  const badge = within(named).getByText("Claude Code");
  expect(
    badge.parentElement?.querySelector("svg[aria-hidden=true]"),
  ).toBeInTheDocument();
  expect(queryAllByRoleFast("link", named)).toHaveLength(0);
  expect(named).not.toHaveTextContent("internal-client-0");
  const fallback = within(await messageAt("Check receipts")).getByText("MCP");
  expect(fallback.parentElement?.querySelector("svg")).toBeInTheDocument();
  expect(
    within(await messageAt("Publish balances")).getByText(longName, {
      exact: true,
    }),
  ).toBeInTheDocument();
});

test("a fork links the first message to the precise source reply", async () => {
  const eventId = "d27b90d8-6b0e-49ef-9ce8-98fdf18584e7";
  await openReview([
    entry([
      {
        ...reference,
        type: "chat_fork",
        runId: "02820622-1539-4230-80e0-e613d36bd0d2",
        eventId,
      },
      { type: "text", text: "Compare both options" },
    ]),
  ]);
  const turn = await messageAt("Compare both options");
  const link = getNamedLink("Forked from Project Alpha", turn);
  expect(link).toHaveAttribute("href", `/chats/${sourceChat}#event-${eventId}`);
});

test("chat-message-structured-content-003 gives the delegated prompt a run anchor and links to the source run", async () => {
  const sourceRun = "02820622-1539-4230-80e0-e613d36bd0d2";
  const destination = "/chats/" + sourceChat + "#run-" + sourceRun;
  await openReview([
    entry(
      [
        {
          type: "chat_thread",

          threadId: sourceChat,
          runId: sourceRun,
          titleSnapshot: "Source thread",
        },
        { type: "text", text: "Verify the supplier balance" },
      ],
      sourceRun,
    ),
  ]);
  const turn = await messageAt("Verify the supplier balance");
  const link = getNamedLink("Source thread", turn);
  expect(link).toHaveAttribute("href", destination);
  expect(document.getElementById("run-" + sourceRun)).toContainElement(
    within(turn).getByText("Verify the supplier balance"),
  );
});

test("chat-message-structured-content-004 keeps both attributed quotations between the introduction and conclusion", async () => {
  const quotes = [
    "Estimate freight separately",
    "Confirm the delivery date",
  ] as const;
  await openReview([
    entry([
      { type: "text", text: "Open questions" },
      ...quotes.map((quote) => {
        return {
          type: "feedback" as const,
          quote,
          note: [reference],
        };
      }),
      { type: "text", text: "End of review" },
    ]),
  ]);
  const turn = await messageAt("Open questions");
  const group = within(turn).getByText(
    "Quoted 2 parts of your reply",
  ).parentElement!;
  for (const quote of quotes) {
    const row = within(group).getByText(quote, {
      selector: "blockquote",
    }).parentElement!;
    expect(getNamedLink("Project Alpha", row)).toHaveAttribute(
      "href",
      "/chats/" + sourceChat,
    );
  }
  expect(turn.textContent).toMatch(
    /Open questions.*Quoted 2 parts of your reply.*Estimate freight separately.*Project Alpha.*Confirm the delivery date.*Project Alpha.*End of review/s,
  );
});

test("a saved quote renders inline math and preserves surrounding text", async () => {
  const tex = String.raw`x_1`;
  await openReview([
    entry([
      {
        type: "feedback",
        quote: String.raw`**Given** \(x_1\) < value`,
        note: [{ type: "text", text: "Explain the subscript" }],
      },
    ]),
  ]);
  const turn = await messageAt("Explain the subscript");
  const formula = await within(turn).findByText(tex, {
    selector: "blockquote annotation",
  });
  expect(formula.closest("math")?.querySelector("msub")?.textContent).toBe(
    "x1",
  );
  const quote = formula.closest("blockquote");
  expect(quote).toHaveTextContent(/^\*\*Given\*\* .* < value$/);
});

test("history displays artifact-only messages and nested catalog references by title without inventing file links", async () => {
  const artifact = {
    type: "artifact",
    artifactId: "e534c539-693e-4efb-9b2d-3317970610c1",
    titleSnapshot: "Planning deck",
  } as const;
  await openReview([
    entry([
      { type: "text", text: "Compare the release plan" },
      artifact,
      { type: "feedback", quote: "Delivery milestones", note: [artifact] },
    ]),
    entry([
      {
        type: "artifact",
        artifactId: "cb6966ec-f544-4474-81be-6af5231a45f5",
        titleSnapshot: "Budget table",
      },
    ]),
  ]);
  const turn = await messageAt("Compare the release plan");
  const references = within(turn).getAllByText(artifact.titleSnapshot, {
    exact: true,
  });
  expect(references).toHaveLength(2);
  for (const reference of references) {
    expect(reference.closest("a")).toBeNull();
  }
  const artifactOnly = await messageAt("Budget table");
  expect(within(artifactOnly).getByText("Budget table")).toBeInTheDocument();
});

test("restored messages keep workspace and template references in order in both the prompt and the quoted note", async () => {
  const workspaceId = "7a9797ae-1684-4088-ad84-806cb5e0f118";
  const references = [
    {
      type: "workspace_skill",
      workspaceId,
      name: "review",
      path: ".claude/skills/review/SKILL.md",
      scope: "workspace",
    },
    { type: "text", text: " using " },
    {
      type: "workspace_file",
      workspaceId,
      path: "launch/brief.md",
      entryKind: "file",
    },
    { type: "text", text: " for " },
    {
      type: "template",
      titleSnapshot: "Launch page",
      template: {
        type: "website",
        selection: { websiteTemplateId: "editorial" },
      },
    },
  ] satisfies FeedbackNotePart[];
  await openReview([
    entry([
      ...references,
      {
        type: "feedback",
        quote: "Please check the deadline",
        note: references,
      },
    ]),
  ]);

  const turn = await messageAt("Please check the deadline");
  const instruction = "/review using @launch/brief.md for Launch page";
  expect(turn.textContent?.split("Please check the deadline")).toStrictEqual([
    expect.stringContaining(instruction),
    expect.stringContaining(instruction),
  ]);
});

test("chat-message-structured-content-008 keeps the original file and source in their chat while opening a companion", async () => {
  const file = "receipts-august.txt";
  const sourceRun = "382e6021-e0d9-4438-8828-f9f5fec471f3";
  const href = "/chats/" + sourceChat + "#run-" + sourceRun;
  await openReview([
    entry([
      { type: "text", text: "Reconcile these receipts" },
      {
        type: "chat_thread",

        threadId: sourceChat,
        runId: sourceRun,
        titleSnapshot: "Receipts intake",
      },
      {
        type: "file",
        fileId: "receipts-august",
        filenameSnapshot: file,
        contentType: "text/plain",
      },
    ]),
  ]);
  const origin = await messageAt("Reconcile these receipts");
  expect(within(origin).getByText(file)).toBeInTheDocument();
  expect(getNamedLink("Receipts intake", origin)).toHaveAttribute("href", href);
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Alt>}");
  await user.click(await findNamedLink("Companion desk"));
  await user.keyboard("{/Alt}");
  await waitFor(() => {
    for (const id of [ATTACHMENT_THREAD_ID, SECOND_ATTACHMENT_THREAD_ID]) {
      const pane = document.querySelector<HTMLElement>(
        `[data-chat-thread-container-id="${id}"]`,
      );
      expect(pane).toBeInTheDocument();
      const composer = within(pane!).getByRole("textbox", { name: "Message" });
      expect(composer).toHaveAttribute("contenteditable", "true");
      expect(composer).toBeEnabled();
    }
  });
  const originalPane = document.querySelector<HTMLElement>(
    `[data-chat-thread-container-id="${ATTACHMENT_THREAD_ID}"]`,
  )!;
  const retained = within(originalPane)
    .getByText("Reconcile these receipts")
    .closest<HTMLElement>('[data-role="user"]')!;
  expect(within(retained).getByText(file)).toBeInTheDocument();
  const destination = new URL(
    getNamedLink("Receipts intake", retained).getAttribute("href")!,
    location.href,
  );
  expect(destination.pathname + destination.hash).toBe(href);
  expect(Object.fromEntries(destination.searchParams)).toStrictEqual({
    pnl_type: "chat",
    pnl_threadId: SECOND_ATTACHMENT_THREAD_ID,
  });
  const companion = document.querySelector<HTMLElement>(
    `[data-chat-thread-container-id="${SECOND_ATTACHMENT_THREAD_ID}"]`,
  )!;
  await within(companion).findByText("Companion checklist");
  expect(within(companion).queryByText(file)).toBeNull();
  expect(within(companion).queryByText("Receipts intake")).toBeNull();
});
