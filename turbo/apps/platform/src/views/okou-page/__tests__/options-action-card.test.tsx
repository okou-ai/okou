import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import {
  buildChatOptionsActionUrl,
  formatChatOptionsSelectionMessage,
  type ChatOptionsPayload,
} from "@okouai/api-contracts/validators/chat-options";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findEnabledButton,
  promptEvent,
  queryButton,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";

const context = testContext();
const ORIGIN = "https://app.okou.ai";

type CallbackReceipt = {
  threadId?: string;
  prompt?: string;
  clientEventId?: string;
  userMessage?: {
    parts: readonly { readonly type: string; readonly text?: string }[];
  };
};

function emailStrategyPayload(): ChatOptionsPayload {
  return {
    v: 1,
    title: "Email strategy",
    note: "Highlighted text changes for each recipient.",
    options: [
      {
        id: "value-first",
        label: "Value first",
        description: "Share a useful, tailored deliverable up front.",
        preview: [
          "**{{Subject tailored to the company}}**",
          "",
          "Hi {{First name}},",
          "",
          "- {{Key deliverable}}",
          "",
          "Inline code `{{literal inline}}` stays plain.",
          "",
          "```txt",
          "{{literal block}}",
          "```",
          "",
          '<img src=x onerror="alert(1)"> <script>alert(1)</script>',
        ].join("\n"),
      },
      {
        id: "pilot-research",
        label: "Pilot research",
        description: "Study one concrete opportunity before offering a pilot.",
        preview:
          "**{{Pilot proposal}}**\n\nHi {{First name}}, let us test {{Specific workflow}}.",
      },
    ],
    actions: [
      { type: "feedback", label: "Optimize with my feedback" },
      { type: "confirm", label: "Draft emails" },
    ],
  };
}

function mockOptionsReceipt(requestId: string, answered = false) {
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    expect(params.threadId).toBe(RUN_THREAD_ID);
    expect(params.eventId).toBe(requestId);
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: answered ? "queued" : "unavailable",
      input: answered
        ? { eventId: requestId, seqId: 3, createdAt: new Date(0).toISOString() }
        : null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
}

async function openChatWithAssistantText(
  text: string,
  options?: {
    readonly extraEvents?: ReturnType<typeof promptEvent>[];
    readonly onSendRequest?: (body: CallbackReceipt) => void;
  },
) {
  const runId = crypto.randomUUID();
  const events = [
    assistantEvent({ id: "options-msg", runId, seqId: 1, text }),
    completedEvent({ id: "options-done", runId, seqId: 2 }),
    ...(options?.extraEvents ?? []),
  ];
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: events,
    ...(options?.onSendRequest ? { onSendRequest: options.onSendRequest } : {}),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
}

test("renders safe Markdown with {{...}} pills, switches options, and submits confirmation", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: emailStrategyPayload(),
  });

  mockOptionsReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(
    `Pick a strategy before drafting:\n\n${actionUrl}`,
    {
      onSendRequest: (body) => {
        sent.resolve(body);
      },
    },
  );

  const card = await screen.findByTestId("options-action-card");
  const view = within(card);
  await view.findByText("Email strategy");
  expect(
    view.getByText("Highlighted text changes for each recipient."),
  ).toBeInTheDocument();

  // Template variable pills render outside code spans/blocks, including bold and list items.
  const marks = card.querySelectorAll('mark[data-slot="template-variable"]');
  const markTexts = [...marks].map((node) => {
    return node.textContent;
  });
  expect(markTexts).toStrictEqual([
    "Subject tailored to the company",
    "First name",
    "Key deliverable",
  ]);
  expect(marks[0]?.closest("strong")).not.toBeNull();
  expect(marks[2]?.closest("li")).not.toBeNull();

  // Inline code and fenced code blocks keep literal {{...}} without highlighting.
  expect(view.getByText("{{literal inline}}").tagName).toBe("CODE");
  expect(card.textContent).toContain("{{literal block}}");

  // Raw HTML is escaped as literal text (no injected img or script elements).
  expect(card.querySelector("img")).toBeNull();
  expect(card.querySelector("script")).toBeNull();
  expect(card.textContent).toContain('<img src=x onerror="alert(1)">');

  // Switch dropdown option locally and verify preview updates immediately.
  const trigger = view.getByRole("combobox", { name: "Email strategy" });
  await waitFor(() => {
    expect(trigger).not.toBeDisabled();
  });
  click(trigger);
  const pilotOption = await screen.findByText("Pilot research");
  expect(
    screen.getByText("Study one concrete opportunity before offering a pilot."),
  ).toBeInTheDocument();
  click(pilotOption);

  await waitFor(() => {
    expect(card.textContent).toContain("Pilot proposal");
  });

  // Confirm selected option.
  click(await findEnabledButton("Draft emails", card));
  const receipt = await sent.promise;
  expect(receipt.threadId).toBe(RUN_THREAD_ID);
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain(`"requestId":"${requestId}"`);
  expect(receipt.prompt).toContain('"optionId":"pilot-research"');
  expect(receipt.prompt).toContain('"optionLabel":"Pilot research"');

  const status = await view.findByTestId("options-action-card-confirmed");
  expect(status).toHaveTextContent("Pilot research");
  expect(queryButton("Draft emails", card)).toBeNull();
  expect(queryButton("Optimize with my feedback", card)).toBeNull();
});

test("single-option confirm-only card hides select dropdown and renders one action button", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      title: "Summary plan",
      options: [
        {
          id: "only-plan",
          label: "Concise brief",
          preview: "Deliver a {{Length}} summary.",
        },
      ],
      actions: [{ type: "confirm", label: "Generate brief" }],
    },
  });

  mockOptionsReceipt(requestId, false);
  await openChatWithAssistantText(actionUrl);

  const card = await screen.findByTestId("options-action-card");
  const view = within(card);
  await view.findByText("Summary plan");
  expect(view.queryByRole("combobox")).toBeNull();
  await expect(
    findEnabledButton("Generate brief", card),
  ).resolves.toBeInTheDocument();
  expect(queryAllByRoleFast("button", card)).toHaveLength(1);
});

test("feedback button attaches dismissible composer context, syncs on option change, and sends context with message", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: emailStrategyPayload(),
  });

  mockOptionsReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(actionUrl, {
    onSendRequest: (body) => {
      sent.resolve(body);
    },
  });

  const card = await screen.findByTestId("options-action-card");
  const view = within(card);

  click(await findEnabledButton("Optimize with my feedback", card));

  const chip = await screen.findByTestId("composer-options-feedback-chip");
  expect(chip).toHaveTextContent("Email strategy");
  expect(chip).toHaveTextContent("Value first");
  expect(screen.getByText("Tell me what to change...")).toBeInTheDocument();

  // Switching the card dropdown updates the attached feedback chip in sync.
  click(view.getByRole("combobox", { name: "Email strategy" }));
  click(await screen.findByText("Pilot research"));
  await waitFor(() => {
    expect(
      screen.getByTestId("composer-options-feedback-chip"),
    ).toHaveTextContent("Pilot research");
  });

  // Dismissing and re-attaching works cleanly.
  click(within(chip).getByLabelText("Remove feedback context"));
  expect(screen.queryByTestId("composer-options-feedback-chip")).toBeNull();

  click(await findEnabledButton("Optimize with my feedback", card));
  await screen.findByTestId("composer-options-feedback-chip");

  // Type a feedback message in the composer and send it.
  const editor = document.querySelector('[contenteditable="true"]');
  expect(editor).not.toBeNull();
  await fill(editor!, "Make it shorter");
  const sendButton = await findEnabledButton("Send");
  click(sendButton);

  const receipt = await sent.promise;
  const additionalInfoPart = receipt.userMessage?.parts.find((part) => {
    return part.type === "additional_info";
  });
  expect(additionalInfoPart?.text).toContain("Card: Email strategy");
  expect(additionalInfoPart?.text).toContain(
    "Selected option: Pilot research (id: pilot-research)",
  );
  expect(additionalInfoPart?.text).toContain(`Request ID: ${requestId}`);

  await waitFor(() => {
    expect(screen.queryByTestId("composer-options-feedback-chip")).toBeNull();
  });
});

test("restores confirmed option label from transcript on reload", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: emailStrategyPayload(),
  });

  const confirmationMessage = formatChatOptionsSelectionMessage({
    requestId,
    title: "Email strategy",
    optionId: "pilot-research",
    optionLabel: "Pilot research",
  });

  await openChatWithAssistantText(actionUrl, {
    extraEvents: [
      promptEvent({
        id: requestId,
        seqId: 3,
        text: confirmationMessage,
      }),
    ],
  });

  const card = await screen.findByTestId("options-action-card");
  const view = within(card);
  const status = await view.findByTestId("options-action-card-confirmed");
  expect(status).toHaveTextContent("Pilot research");
  expect(card.textContent).toContain("Pilot proposal");
  expect(queryButton("Draft emails", card)).toBeNull();
});

test("cross-thread or tampered options URL renders unavailable action card", async () => {
  const requestId = crypto.randomUUID();
  const otherThreadUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: "550e8400-e29b-41d4-a716-446655449999",
    payload: emailStrategyPayload(),
  });

  await openChatWithAssistantText(otherThreadUrl);

  await expect(
    screen.findByTestId("unavailable-action-card"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByTestId("options-action-card")).toBeNull();
});
