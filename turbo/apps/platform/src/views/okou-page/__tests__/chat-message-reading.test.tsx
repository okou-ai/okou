import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  buildChatOptionsActionUrl,
  type ChatOptionsSpec,
} from "@okouai/api-contracts/validators/chat-options";
import userEvent from "@testing-library/user-event";
import {
  findComposer,
  findFastControl,
} from "./chat-message-experience-test-helpers.ts";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  mockAttachmentChat,
  mockSplitAttachmentChats,
  ATTACHMENT_THREAD_ID,
  SECOND_ATTACHMENT_THREAD_ID,
  ATTACHMENT_RUN_ID,
} from "./chat-attachment-test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import {
  findLink,
  RUN_PATH,
  RUN_THREAD_ID,
  findEnabledButton,
  promptEvent,
} from "./chat-run-test-fixtures.ts";
import { installCorrespondence } from "./correspondence-test-fixtures.ts";
import { mockChatLifecycle, mockThreadFollowups } from "./chat-test-helpers.ts";

const context = testContext();

const launchRun = "bad04caa-dbc6-43d7-a589-83a55e6723c0";
const checklistRun = "9c530ace-b8f9-448f-9bab-cde99b900f45";
const launchRequest = "1d6f4b2a-7c3e-4f8a-b9d0-5e2a6c8f1b34";
const checklistRequest = "8e3b5d71-2a9c-4e6f-a0b8-7c1d4f9e2a56";
const time = "2026-09-18T14:30:00.000Z";

function answered(
  reply: string,
  runId = launchRun,
  userEventId = launchRequest,
): MockChatEventInput[] {
  return [
    {
      id: userEventId,
      role: "user",
      content: "Prepare the launch outline",
      runId,
      createdAt: time,
    },
    {
      role: "assistant",
      content: reply,
      runId,
      createdAt: time,
      runLifecycleEvent: "completed",
    },
  ];
}

test("An example upgrade URL or an unrelated site keeps normal suggestions", async () => {
  const path = `/?settings=billing&billingView=plans&presentationPaywallRun=${launchRun}`;
  mockAttachmentChat(context, {
    chatEvents: answered(
      `Example: \`https://app.okou.ai${path}\` and [another site](https://example.com${path}).`,
    ),
  });
  mockThreadFollowups(context, {
    [launchRequest]: { kind: "talk", prompt: "Review the outline" },
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
  });
  await expect(screen.findByText("Review the outline")).resolves.toBeVisible();
});

test("chat-message-followups-002 offers the delayed suggestion in the chat the reader switched to", async () => {
  mockSplitAttachmentChats(
    context,
    {
      threadId: ATTACHMENT_THREAD_ID,
      title: "Launch outline",
      events: answered("Outline approved"),
    },
    {
      threadId: SECOND_ATTACHMENT_THREAD_ID,
      title: "Rollout checklist",
      events: answered(
        "The rollout checklist is ready",
        checklistRun,
        checklistRequest,
      ),
    },
  );
  const destinationFollowup = context.mocks.deferred<void>();
  mockThreadFollowups(
    context,
    {
      [launchRequest]: { kind: "talk", prompt: "Review the outline" },
      [checklistRequest]: { kind: "talk", prompt: "Check the rollout dates" },
    },
    { gates: { [checklistRequest]: destinationFollowup.promise } },
  );
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
  });
  await expect(screen.findByText("Review the outline")).resolves.toBeVisible();
  click(await findLink("Rollout checklist"));
  const answer = await screen.findByText("The rollout checklist is ready");
  const pane = answer.closest<HTMLElement>("[data-chat-thread-container-id]")!;
  const current = within(pane);
  expect(
    current.queryByText("Check the rollout dates"),
  ).not.toBeInTheDocument();
  destinationFollowup.resolve();
  await expect(
    current.findByText("Check the rollout dates"),
  ).resolves.toBeVisible();
  expect(
    pane.querySelector("[data-thinking-indicator]"),
  ).not.toBeInTheDocument();
});

const PRESENTATION_PROMPT = "Create a presentation outline";
const HANDOFF_PROMPT = "Summarize the handoff";

function installPlaceholderChats(delayCurrentFollowup: boolean) {
  mockSplitAttachmentChats(
    context,
    {
      threadId: ATTACHMENT_THREAD_ID,
      title: "Outline",
      events: answered("The outline is ready"),
    },
    {
      threadId: SECOND_ATTACHMENT_THREAD_ID,
      title: "Handoff response",
      events: answered("The handoff is ready", checklistRun, checklistRequest),
    },
  );
  const current = context.mocks.deferred<void>();
  mockThreadFollowups(
    context,
    {
      [launchRequest]: { kind: "talk", prompt: PRESENTATION_PROMPT },
      [checklistRequest]: { kind: "talk", prompt: HANDOFF_PROMPT },
    },
    delayCurrentFollowup ? { gates: { [launchRequest]: current.promise } } : {},
  );
  return () => {
    current.resolve();
  };
}

test.each([false, true])(
  "The placeholder button and Tab both accept the follow-up (touch: %s)",
  async (touch) => {
    context.mocks.browser.matchMedia((query) => {
      return touch && query === "(pointer: coarse)";
    });
    mockAttachmentChat(context, {
      chatEvents: answered("The outline is ready"),
    });
    const requests = mockThreadFollowups(context, {
      [launchRequest]: { kind: "talk", prompt: PRESENTATION_PROMPT },
    });
    await setupPage({
      context,
      path: `/chats/${ATTACHMENT_THREAD_ID}`,
    });
    const user = userEvent.setup({ delay: null });
    const editor = await findComposer();
    await waitFor(() => {
      expect(editor).toHaveAttribute("aria-placeholder", PRESENTATION_PROMPT);
    });
    expect(requests).toContainEqual({
      threadId: ATTACHMENT_THREAD_ID,
      userEventId: launchRequest,
    });
    expect(screen.getByText(PRESENTATION_PROMPT)).toBeVisible();
    expect(screen.queryByRole("group", { name: "Keep going" })).toBeNull();
    const accept = await findFastControl("button", "Use this suggestion");
    expect(accept).toHaveTextContent(touch ? "Use" : "Tab");
    await user.click(accept);
    expect(editor).toHaveFocus();
    expect(editor.textContent).toBe(PRESENTATION_PROMPT);
    expect(accept).not.toBeInTheDocument();
    await fill(editor, "");
    await user.click(editor);
    await user.keyboard("{Shift>}{Tab}{/Shift}");
    await expect(
      findFastControl("button", "Use this suggestion"),
    ).resolves.toHaveFocus();
    await user.keyboard("{Enter}");
    expect(editor.textContent).toBe(PRESENTATION_PROMPT);
    expect(editor).toHaveFocus();
    await fill(editor, "");
    expect(editor.textContent).toBe("");
    await user.click(editor);
    editor.addEventListener(
      "keydown",
      (event) => {
        event.preventDefault();
      },
      {
        capture: true,
        once: true,
      },
    );
    await user.keyboard("{Tab}");
    expect(editor.textContent).toBe("");
    await user.keyboard("{Tab}");
    expect(editor.textContent).toBe(PRESENTATION_PROMPT);
    expect(editor).toHaveFocus();
    await user.keyboard(" please");
    expect(editor.textContent).toBe(`${PRESENTATION_PROMPT} please`);
    await user.keyboard("{Tab}");
    expect(editor).not.toHaveFocus();
  },
);

function optionsSpec(): ChatOptionsSpec {
  return {
    title: "Choose a report",
    options: [
      { id: "brief", label: "Brief", preview: "Executive summary" },
      { id: "full", label: "Full report", preview: "Detailed findings" },
    ],
    actions: [{ type: "confirm", label: "Use report" }],
  };
}
const optionsFence = [
  "```okou-options",
  JSON.stringify(optionsSpec()),
  "```",
].join("\n");

test.each(["fence", "link"])(
  "An options %s keeps a competing suggestion out of the composer and Tab",
  async (format) => {
    const reply =
      format === "fence"
        ? optionsFence
        : buildChatOptionsActionUrl({
            origin: "https://app.okou.ai",
            threadId: ATTACHMENT_THREAD_ID,
            requestId: crypto.randomUUID(),
            payload: { v: 1, ...optionsSpec() },
          });
    const sent = context.mocks.deferred<string>();
    mockAttachmentChat(context, {
      chatEvents: answered(reply),
      onSendRequest: (body) => {
        sent.resolve(body.prompt);
      },
    });
    mockThreadFollowups(context, {
      [launchRequest]: { kind: "talk", prompt: "I choose Brief" },
    });
    await setupPage({
      context,
      host: "app.okou.ai",
      path: "/chats/" + ATTACHMENT_THREAD_ID,
      featureSwitches: { [FeatureSwitchKey.ChatForms]: format === "fence" },
    });
    const card = await screen.findByTestId("options-action-card");
    const confirm = await findEnabledButton("Use report", card);
    click(within(card).getByRole("combobox"));
    click(await screen.findByText("Full report"));
    await screen.findByText("Detailed findings");
    const editor = await findComposer();
    expect(screen.queryByLabelText("Use this suggestion")).toBeNull();
    expect(screen.queryByText("I choose Brief")).toBeNull();
    const user = userEvent.setup({ delay: null });
    await user.click(editor);
    await user.keyboard("{Tab}");
    expect(editor).toHaveTextContent(/^$/u);
    click(confirm);
    await expect(sent.promise).resolves.toContain('"optionId":"full"');
    const receipt = await within(card).findByTestId(
      "options-action-card-confirmed",
    );
    expect(receipt).toHaveTextContent("Full report");
  },
);

test("An earlier options card and a quoted example leave the next reply's suggestion available", async () => {
  mockAttachmentChat(context, {
    chatEvents: [
      ...answered(optionsFence),
      ...answered(
        optionsFence.replace(/^/gmu, "> "),
        checklistRun,
        checklistRequest,
      ),
    ],
  });
  mockThreadFollowups(context, {
    [checklistRequest]: { kind: "talk", prompt: HANDOFF_PROMPT },
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    featureSwitches: { [FeatureSwitchKey.ChatForms]: true },
  });
  await screen.findByTestId("options-action-card");
  await expect(screen.findByText(HANDOFF_PROMPT)).resolves.toBeVisible();
});

test("Tab accepts a follow-up that Enter can immediately send", async () => {
  const sent = context.mocks.deferred<string>();
  mockAttachmentChat(context, {
    chatEvents: answered("The outline is ready"),
    onSendRequest: (body) => {
      return sent.resolve(body.prompt);
    },
  });
  mockThreadFollowups(context, {
    [launchRequest]: { kind: "talk", prompt: PRESENTATION_PROMPT },
  });
  await setupPage({ context, path: `/chats/${ATTACHMENT_THREAD_ID}` });
  const user = userEvent.setup({ delay: null });
  const editor = await findComposer();
  await findFastControl("button", "Use this suggestion");
  await user.click(editor);
  await user.keyboard("{Tab}");
  expect(editor).toHaveTextContent(PRESENTATION_PROMPT);
  expect(editor).toHaveFocus();
  await user.keyboard("{Enter}");
  await expect(sent.promise).resolves.toBe(PRESENTATION_PROMPT);
});

test("An empty new chat shows a default placeholder without taking Tab", async () => {
  mockAttachmentChat(context);
  await setupPage({ context, path: "/" });
  const editor = await findComposer();
  await waitFor(() => {
    expect(editor).toHaveAttribute(
      "aria-placeholder",
      "Ask anything. Use / for actions and @ for context.",
    );
  });
  expect(editor).toHaveAccessibleName("Message");
  expect(screen.queryByLabelText("Use this suggestion")).toBeNull();
  expect(
    screen.getByText("Ask anything. Use / for actions and @ for context."),
  ).toBeInTheDocument();
  const user = userEvent.setup({ delay: null });
  await user.click(editor);
  await user.keyboard("{Tab}");
  expect(editor).not.toHaveFocus();
  expect(editor.textContent).toBe("");
});

test("A late follow-up preserves the current draft and appears when cleared", async () => {
  const deliverCurrentFollowup = installPlaceholderChats(true);
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
  });
  const editor = await findComposer();
  await fill(editor, "Review the estimates");
  deliverCurrentFollowup();
  await waitFor(() => {
    expect(editor).toHaveAttribute("aria-placeholder", PRESENTATION_PROMPT);
  });
  expect(editor.textContent).toBe("Review the estimates");
  expect(screen.queryByText(PRESENTATION_PROMPT)).toBeNull();
  await fill(editor, "");
  await expect(screen.findByText(PRESENTATION_PROMPT)).resolves.toBeVisible();
});

test("Switching threads uses the destination's follow-up for Tab", async () => {
  installPlaceholderChats(false);
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
  });
  await expect(screen.findByText(PRESENTATION_PROMPT)).resolves.toBeVisible();
  click(await findFastControl("link", "Handoff response"));
  const suggestion = await screen.findByText(HANDOFF_PROMPT);
  expect(suggestion).toBeVisible();
  const editor = await screen.findByPlaceholderText(HANDOFF_PROMPT);
  const user = userEvent.setup({ delay: null });
  await user.click(editor);
  await user.keyboard("{Tab}");
  expect(editor.textContent).toBe(HANDOFF_PROMPT);
});

test("chat-thread-link-chips-001 preserves the destination and authored label of chat references in the transcript", async () => {
  const path = "/chats/0cc5555b-52a2-4b68-80f7-b30145551234";
  const chat = `https://app.okou.ai${path}`;
  const deep = path + "?view=notes#decision";
  const deepUrl = `https://app.okou.ai${deep}`;
  const external = "https://studio.example.com/calendar";
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "user",
        content: `Read ${chat} and start at ${deepUrl} alongside ${external}`,
        runId: ATTACHMENT_RUN_ID,
        seqId: 1,
        createdAt: "2026-08-02T02:00:00Z",
      },
      {
        role: "assistant",
        content: `See ${chat}, [Decision notes](${deep}) and [Calendar](${external}). Literal: \`${chat}\``,
        runId: ATTACHMENT_RUN_ID,
        seqId: 2,
        createdAt: "2026-08-02T02:10:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${ATTACHMENT_THREAD_ID}` });
  const label = await screen.findByLabelText("Open chat Decision notes");
  const reply = label.closest<HTMLElement>("[data-role='assistant']")!;
  const message = await screen.findByText(chat, {
    selector: "[data-role='user'] a span",
  });
  const userTurn = message.closest<HTMLElement>("[data-role='user']")!;
  for (const turn of [userTurn, reply]) {
    const scoped = within(turn);
    expect(scoped.getByLabelText(`Open chat ${chat}`)).toHaveAttribute(
      "href",
      path,
    );
    const outbound = queryAllByRoleFast("link", turn).find((link) => {
      return link.getAttribute("href") === external;
    });
    expect(outbound).toHaveAttribute("target", "_blank");
    expect(outbound?.getAttribute("rel")?.split(/\s+/)).toStrictEqual(
      expect.arrayContaining(["noopener", "noreferrer"]),
    );
  }
  expect(
    within(userTurn).getByLabelText(`Open chat ${deepUrl}`),
  ).toHaveAttribute("href", deep);
  expect(label).toHaveTextContent("Decision notes");
  expect(label).toHaveAttribute("href", deep);
  const code = within(reply).getByText(chat, { selector: "code" });
  expect(code.closest("a")).toBeNull();
  expect(queryAllByRoleFast("link", reply)).toHaveLength(3);
});

const peer = "6e06ce72-c28d-42b2-b958-5828787cce82";

const memberRun = "0857bfa2-44f3-4e13-b200-2a97717357b2";

async function readCorrespondence(doc: UserMessageDocument) {
  const clipboard = context.mocks.browser.clipboardWrite();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      {
        ...promptEvent({
          id: crypto.randomUUID(),
          runId: memberRun,
          seqId: 1,
          text: "Recorded correspondence",
        }),
        userMessage: doc,
      },
    ],
  });
  const display = installCorrespondence(context, RUN_THREAD_ID, () => {
    return doc;
  });
  await setupPage({ context, path: RUN_PATH });
  click(await findEnabledButton("Copy message"));
  const item = await waitFor(() => {
    const copied = clipboard.writes.at(-1)?.[0];
    if (!copied) {
      throw new Error("Waiting for the copied message");
    }
    return copied;
  });
  const prompt = await (await item.getType("text/plain")).text();
  return { prompt, display: await display() };
}

test.each([
  ["draft with note", "draft", ["Budget sign-off"], ["Add the updated figure"]],
  ["sent correspondence", "sent", ["Release approved"], [""]],
  [
    "two draft excerpts",
    "draft",
    ["Delivery date", "Warranty period"],
    ["", "Use two years"],
  ],
] as const)(
  "user-message-document-006 Forwarding %s preserves its source and the order of its quotes",
  async (_case, status, quotes, notes) => {
    const source = {
      type: "mail",
      status,
      id: "local-correspondence",
      ...(status === "sent" ? { sentId: "local-sent-receipt" } : {}),
    } as const;
    const parts: UserMessageDocument["parts"] = [
      {
        type: "chat_thread",
        threadId: peer,
        runId: memberRun,
        titleSnapshot: "Source launch plan",
      },
    ];
    for (const [i, quote] of quotes.entries()) {
      const note = notes[i];
      parts.push({
        type: "feedback",
        source,
        quote,
        note: note ? [{ type: "text", text: note }] : [],
      });
    }
    const { prompt, display } = await readCorrespondence({ version: 1, parts });
    for (const text of [prompt, display]) {
      expect(text).toContain("Source launch plan");
      expect(text).toContain("local-correspondence");
      expect(text.includes("local-sent-receipt")).toBe(status === "sent");
      const positions = quotes.map((quote) => {
        return text.indexOf(quote);
      });
      expect(
        positions.every((p) => {
          return p >= 0;
        }),
      ).toBeTruthy();
      expect(positions).toStrictEqual(
        [...positions].sort((a, b) => {
          return a - b;
        }),
      );
      expect(text.includes("2 parts")).toBe(quotes.length === 2);
      for (const note of notes.filter(Boolean)) {
        expect(text).toContain(note);
      }
    }
  },
);
