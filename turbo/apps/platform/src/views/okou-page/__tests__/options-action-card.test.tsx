import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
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

function reportStructurePayload(): ChatOptionsPayload {
  return {
    v: 1,
    title: "Report structure",
    note: "Highlighted parts adapt to your source data.",
    options: [
      {
        id: "executive",
        label: "Executive brief",
        description: "Lead with conclusions and key metrics.",
        preview: [
          "**{{Report title}}**",
          "",
          "Summary for {{Audience}},",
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
        id: "deep-dive",
        label: "Deep dive",
        description: "Walk through methodology and full breakdown.",
        preview:
          "**{{Deep dive title}}**\n\n1. Context\n2. {{Detailed analysis}}\n3. Recommendations",
      },
    ],
    actions: [
      {
        type: "prefill",
        label: "Adjust this plan",
        text: "For {{option}}, please adjust: ",
      },
      { type: "confirm", label: "Generate report" },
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
    readonly chatForms?: boolean;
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
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: {
      [FeatureSwitchKey.ChatForms]: options?.chatForms ?? false,
    },
  });
}

async function expectSelectionBubble() {
  const title = await screen.findByText("Report structure", {
    selector: '[data-role="user"] dt',
  });
  const bubble = title.closest<HTMLElement>('[data-slot="chat-user-message"]')!;
  expect(
    within(bubble).getByText("Deep dive", { selector: "dd" }),
  ).toBeVisible();
  expect(bubble).not.toHaveTextContent(/Selected|requestId|optionId|```json/u);
}

test("renders safe Markdown with {{...}} pills, switches options, and submits confirmation", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: reportStructurePayload(),
  });

  mockOptionsReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(
    `Pick a structure before generating:\n\n${actionUrl}`,
    {
      onSendRequest: (body) => {
        sent.resolve(body);
      },
    },
  );

  const card = await screen.findByTestId("options-action-card");
  const view = within(card);
  await view.findByText("Report structure");
  expect(
    view.getByText("Highlighted parts adapt to your source data."),
  ).toBeInTheDocument();

  // Template variable pills render outside code spans/blocks, including bold and list items.
  const marks = card.querySelectorAll('mark[data-slot="template-variable"]');
  const markTexts = [...marks].map((node) => {
    return node.textContent;
  });
  expect(markTexts).toStrictEqual([
    "Report title",
    "Audience",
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
  const trigger = view.getByRole("combobox", { name: "Report structure" });
  await waitFor(() => {
    expect(trigger).not.toBeDisabled();
  });
  click(trigger);
  const deepDiveOption = await screen.findByText("Deep dive");
  expect(
    screen.getByText("Walk through methodology and full breakdown."),
  ).toBeInTheDocument();
  click(deepDiveOption);

  await waitFor(() => {
    expect(card.textContent).toContain("Deep dive title");
  });

  // Confirm selected option.
  click(await findEnabledButton("Generate report", card));
  const receipt = await sent.promise;
  expect(receipt.threadId).toBe(RUN_THREAD_ID);
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain(`"requestId":"${requestId}"`);
  expect(receipt.prompt).toContain('"optionId":"deep-dive"');
  expect(receipt.prompt).toContain('"optionLabel":"Deep dive"');
  expect(receipt.userMessage?.parts).toStrictEqual([
    { type: "additional_info", text: receipt.prompt },
    { type: "text", text: "Report structure\nDeep dive" },
  ]);
  await expectSelectionBubble();

  const status = await view.findByTestId("options-action-card-confirmed");
  expect(status).toHaveTextContent("Deep dive");
  expect(queryButton("Generate report", card)).toBeNull();
  expect(queryButton("Adjust this plan", card)).toBeNull();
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

test("prefill button inserts option text into the composer without auto-sending and replaces prior prefill", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: reportStructurePayload(),
  });

  mockOptionsReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  let sendCount = 0;
  await openChatWithAssistantText(actionUrl, {
    onSendRequest: (body) => {
      sendCount += 1;
      sent.resolve(body);
    },
  });

  const card = await screen.findByTestId("options-action-card");
  const view = within(card);
  const editor = document.querySelector('[contenteditable="true"]');
  expect(editor).not.toBeNull();

  // Clicking prefill inserts resolved text into the composer without sending.
  click(await findEnabledButton("Adjust this plan", card));
  await waitFor(() => {
    expect(editor?.textContent).toContain(
      "For Executive brief, please adjust:",
    );
  });
  expect(sendCount).toBe(0);

  // Switching the dropdown and clicking prefill again replaces the previous prefill in place.
  click(view.getByRole("combobox", { name: "Report structure" }));
  click(await screen.findByText("Deep dive"));
  click(await findEnabledButton("Adjust this plan", card));
  await waitFor(() => {
    expect(editor?.textContent).toContain("For Deep dive, please adjust:");
  });
  expect(editor?.textContent).not.toContain("Executive brief");
  expect(sendCount).toBe(0);

  // User edits and submits normally.
  await fill(editor!, "For Deep dive, please adjust: keep it under 2 pages");
  click(await findEnabledButton("Send"));

  const receipt = await sent.promise;
  expect(receipt.prompt).toContain(
    "For Deep dive, please adjust: keep it under 2 pages",
  );
});

test("restores confirmed option label from transcript on reload", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: reportStructurePayload(),
  });

  const confirmationMessage = formatChatOptionsSelectionMessage({
    requestId,
    title: "Report structure",
    optionId: "deep-dive",
    optionLabel: "Deep dive",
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

  await screen.findByText(/"optionId"/u, { selector: '[data-role="user"] *' });
  expect(screen.queryByText("Deep dive", { selector: "dd" })).toBeNull();
  const card = await screen.findByTestId("options-action-card");
  const view = within(card);
  const status = await view.findByTestId("options-action-card-confirmed");
  expect(status).toHaveTextContent("Deep dive");
  expect(card.textContent).toContain("Deep dive title");
  expect(queryButton("Generate report", card)).toBeNull();
});

test("restores and copies a structured option answer on reload", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  const requestId = crypto.randomUUID();
  const actionUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: reportStructurePayload(),
  });
  const text = "Report structure\nDeep dive";
  const receipt = formatChatOptionsSelectionMessage({
    requestId,
    title: "Report structure",
    optionId: "deep-dive",
    optionLabel: "Deep dive",
  });
  await openChatWithAssistantText(actionUrl, {
    extraEvents: [
      {
        ...promptEvent({ id: requestId, seqId: 3, text }),
        userMessage: {
          version: 1,
          parts: [
            { type: "additional_info", text: receipt },
            { type: "text", text },
            presentationPreferenceContextPart({ format: "pptx" }),
          ],
        },
      },
    ],
  });
  await expectSelectionBubble();
  const status = await screen.findByTestId("options-action-card-confirmed");
  expect(status).toHaveTextContent("Deep dive");
  const user = document.querySelector<HTMLElement>('[data-role="user"]')!;
  click(await findEnabledButton("Copy message", user));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([text]);
  });
});

test("cross-thread or tampered options URL renders unavailable action card", async () => {
  const requestId = crypto.randomUUID();
  const otherThreadUrl = buildChatOptionsActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: "550e8400-e29b-41d4-a716-446655449999",
    payload: reportStructurePayload(),
  });

  await openChatWithAssistantText(otherThreadUrl);

  await expect(
    screen.findByTestId("unavailable-action-card"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByTestId("options-action-card")).toBeNull();
});

// Shared with the Android receipt test. Two identical cards need separate IDs.
const planJson =
  '{"title":"Plan","options":[{"id":"one","label":"Brief","preview":"First preview"}],"actions":[{"type":"confirm","label":"Use brief"}]}';
const planFence = ["```okou-options", planJson, "```"].join("\n");

test("A stored choice locks only its own options fence and another can still be submitted", async () => {
  const first = "ed4b2e02-c794-330a-a197-1e544a8e2740";
  const second = "ad93b704-a78d-30b2-98f2-424743d5b1de";
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(
    [planFence, "Choose again", planFence].join("\n\n"),
    {
      chatForms: true,
      extraEvents: [
        promptEvent({
          id: first,
          seqId: 3,
          text: formatChatOptionsSelectionMessage({
            requestId: first,
            title: "Plan",
            optionId: "one",
            optionLabel: "Brief",
          }),
        }),
      ],
      onSendRequest: (body) => {
        sent.resolve(body);
      },
    },
  );
  const cards = await screen.findAllByTestId("options-action-card");
  expect(cards).toHaveLength(2);
  const confirmed = await within(cards[0]!).findByTestId(
    "options-action-card-confirmed",
  );
  expect(confirmed).toHaveTextContent("Brief");
  click(await findEnabledButton("Use brief", cards[1]!));
  const receipt = await sent.promise;
  expect(receipt.clientEventId).toBe(second);
  expect(receipt.prompt).toContain('"optionId":"one"');
  expect(receipt.prompt).toContain('"optionLabel":"Brief"');
});

test("Ordinary code, nested examples and malformed or unfinished options stay literal", async () => {
  await openChatWithAssistantText(
    [
      planFence.replace("okou-options", "json"),
      "````md\n" + planFence + "\n````",
      planFence.replace(/^/gmu, "> "),
      planFence.replace('"confirm"', '"send"'),
      planFence.replace('{"title"', '{"requestId":"untrusted","title"'),
      "```okou-options\n{bad json}\n```",
      "```okou-options\n" + planJson,
    ].join("\n\n"),
    { chatForms: true },
  );
  await screen.findByText(/bad json/u);
  expect(document.body).toHaveTextContent("First preview");
  expect(document.body).toHaveTextContent("untrusted");
  expect(screen.queryByTestId("options-action-card")).toBeNull();
});

test("The chat forms switch gates options fences", async () => {
  await openChatWithAssistantText(planFence);
  await screen.findByText(/First preview/u);
  expect(screen.queryByTestId("options-action-card")).toBeNull();
});
