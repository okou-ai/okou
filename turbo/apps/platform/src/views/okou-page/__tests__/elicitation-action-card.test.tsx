import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { connectorPermissionsResponse } from "../../../__tests__/connector-permissions.ts";
import { mockNow } from "../../../lib/time.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import {
  mcpConnectorsContract,
  type ToolAnswer,
  type ToolConfirmation,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import {
  chatEventsContract,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  buildElicitationActionUrl,
  type McpElicitationPayload,
  toolCallbackMessage,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import { mockAuthorizationCallbackThread } from "./authorization-callback-test-helpers.ts";
import {
  continuityEventRow,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { requiredElement } from "./chat-conversation-locator-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findEnabledButton,
  findLink,
  promptEvent,
  publishRunUpdate,
  queryButton,
  RUN_PATH,
  RUN_THREAD_ID,
  sendText,
} from "./chat-run-test-fixtures.ts";

const context = testContext();
const ORIGIN = "https://app.okou.ai";

async function expectSubmitted(view: ReturnType<typeof within>) {
  await expect(view.findByRole("status")).resolves.toHaveTextContent(
    "Response submitted",
  );
}

type CallbackReceipt = {
  threadId?: string;
  prompt?: string;
  clientEventId?: string;
};

function googleApprovalPayload(): McpElicitationPayload {
  return {
    v: 1,
    title: "Confirm Gmail draft send",
    source: "google-workspace",
    message: "Allow sending the release summary email to team@example.com?",
    requestedSchema: {
      type: "object",
      properties: {
        decision: {
          type: "string",
          title: "Decision",
          enum: ["allow", "deny"],
          enumNames: ["Allow once", "Don't allow"],
        },
        note: {
          type: "string",
          title: "Optional note",
          maxLength: 100,
        },
      },
      required: ["decision"],
    },
  };
}

function workspaceApprovalPayload(
  persistent = false,
  source: "google-drive" | "google-gmail-mcp" = "google-drive",
  defaultChoice?: string,
): ToolConfirmation["payload"] {
  const gmail = source === "google-gmail-mcp";
  return {
    v: 1,
    source,
    toolContext: gmail
      ? "google-gmail-mcp · search_threads · primary · user@example.com"
      : "google-drive · share · drive · user@example.com",
    message: gmail
      ? "Allow searching your inbox for the launch plan?"
      : "Share launch plan with team@example.com?",
    requestedSchema: {
      type: "object",
      properties: {
        approval_choice: {
          type: "string",
          title: gmail ? "Search your inbox?" : "Share file?",
          default: defaultChoice,
          enum: persistent
            ? [
                gmail ? "ALLOW_TOOL_ALWAYS" : "ALLOW_RESOURCE_ALWAYS",
                "DENY_ONCE",
                "ALLOW_ONCE",
              ]
            : ["DENY_ONCE", "ALLOW_ONCE"],
          enumNames: persistent
            ? [
                gmail ? "Always allow this tool" : "Always allow this file",
                "Don't allow",
                "Allow once",
              ]
            : ["Don't allow", "Allow once"],
        },
      },
      required: ["approval_choice"],
    },
  };
}

function mockElicitationReceipt(
  requestId: string,
  result: boolean | Promise<boolean> = false,
) {
  context.mocks.api(
    chatInputStatusContract.get,
    async ({ params, respond }) => {
      expect(params.threadId).toBe(RUN_THREAD_ID);
      expect(params.eventId).toBe(requestId);
      const answered = await result;
      return respond(200, {
        threadId: params.threadId,
        eventId: params.eventId,
        status: answered ? "queued" : "unavailable",
        input: answered
          ? {
              eventId: requestId,
              seqId: 3,
              createdAt: new Date(0).toISOString(),
            }
          : null,
        replacement: null,
        runId: null,
        terminal: null,
      });
    },
  );
}

async function openChatWithAssistantText(
  text: string,
  onSendRequest?: (body: CallbackReceipt) => void,
  chatForms = true,
  remediation = false,
) {
  const runId = crypto.randomUUID();
  const events = [
    assistantEvent({ id: "elicitation-msg", runId, seqId: 1, text }),
    completedEvent({ id: "elicitation-done", runId, seqId: 2 }),
  ];
  const lifecycle = createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: events,
    ...(onSendRequest ? { onSendRequest } : {}),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: {
      [FeatureSwitchKey.ChatForms]: chatForms,
      [FeatureSwitchKey.GoogleOAuthRemediation]: remediation,
    },
  });
  return lifecycle;
}

test("inline elicitation card validates required fields and submits accept intent with deduplicated clientEventId", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: googleApprovalPayload(),
  });

  mockElicitationReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(
    `Please confirm this action:\n\n${actionUrl}`,
    (body) => {
      sent.resolve(body);
    },
  );

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByText("Confirm Gmail draft send");
  expect(view.getByText("google-workspace")).toBeInTheDocument();
  expect(view.getByText("Don't allow")).toBeInTheDocument();

  click(await findEnabledButton("Submit", card));
  await view.findByText("This field is required");
  expect(sent.settled()).toBeFalsy();

  click(view.getByText("Allow once"));
  await fill(view.getByLabelText("Optional note"), "已确认发送");
  click(await findEnabledButton("Submit", card));

  const receipt = await sent.promise;
  expect(receipt.threadId).toBe(RUN_THREAD_ID);
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain(`"elicitationId":"${requestId}"`);
  expect(receipt.prompt).toContain('"action":"accept"');
  expect(receipt.prompt).toContain('"decision":"allow"');
  expect(receipt.prompt).toContain('"note":"已确认发送"');

  await expectSubmitted(view);
  expect(queryButton("Submit", card)).toBeNull();
});

test("a negative choice is editable until Submit and sends its original value as an answer", async () => {
  const requestId = crypto.randomUUID();
  const url = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      source: "google-workspace",
      message: "Allow access to this file?",
      requestedSchema: {
        type: "object",
        properties: {
          approval_choice: {
            type: "string",
            title: "Access",
            enum: ["ALLOW_ONCE", "ALLOW_RESOURCE_ALWAYS", "DENY_ONCE"],
            enumNames: ["Allow once", "Always allow this file", "Don't allow"],
          },
        },
        required: ["approval_choice"],
      },
    },
  });
  mockElicitationReceipt(requestId);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(url, (body) => {
    sent.resolve(body);
  });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await findEnabledButton("Decline to answer", card);
  expect(queryButton("Submit", card)).toBeDisabled();
  click(view.getByText("Always allow this file"));
  await findEnabledButton("Submit", card);
  click(view.getByText("Don't allow"));
  expect(sent.settled()).toBeFalsy();
  click(await findEnabledButton("Submit", card));
  const receipt = await sent.promise;
  expect(receipt.prompt).toContain(
    `{"elicitationId":"${requestId}","action":"accept","content":{"approval_choice":"DENY_ONCE"}}`,
  );
  await expectSubmitted(view);
});

test("cancel request omits the draft, bypasses validation and uses the original event ID", async () => {
  const requestId = crypto.randomUUID();
  const url = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: googleApprovalPayload(),
  });
  mockElicitationReceipt(requestId);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(url, (body) => {
    sent.resolve(body);
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await fill(view.getByLabelText("Optional note"), "unfinished draft");
  click(await findEnabledButton("Submit", card));
  await view.findByText("This field is required");
  click(await findEnabledButton("Cancel request", card));
  expect(view.queryByText("This field is required")).toBeNull();
  const receipt = await sent.promise;
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain(
    `{"elicitationId":"${requestId}","action":"cancel"}`,
  );
  expect(receipt.prompt).not.toContain("unfinished draft");
  await expectSubmitted(view);
  expect(queryButton("Cancel request", card)).toBeNull();
});

test("inline elicitation card submits decline intent without requiring form inputs and clears validation errors immediately", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: googleApprovalPayload(),
  });

  mockElicitationReceipt(requestId, false);
  const sendGate = context.mocks.deferred<void>();
  const sent = context.mocks.deferred<CallbackReceipt>();
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "elicitation-decline-msg",
        runId,
        seqId: 1,
        text: actionUrl,
      }),
      completedEvent({ id: "elicitation-decline-done", runId, seqId: 2 }),
    ],
  });
  context.mocks.api(chatEventsContract.send, async ({ body, respond }) => {
    sent.resolve(body);
    await sendGate.promise;
    return respond(201, { threadId: RUN_THREAD_ID });
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByText("Confirm Gmail draft send");

  click(await findEnabledButton("Submit", card));
  await view.findByText("This field is required");

  const declineButton = await findEnabledButton("Decline to answer", card);
  click(declineButton);
  expect(view.queryByText("This field is required")).toBeNull();

  const receipt = await sent.promise;
  expect(declineButton).toHaveAttribute("aria-busy", "true");
  expect(receipt.threadId).toBe(RUN_THREAD_ID);
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain(`"elicitationId":"${requestId}"`);
  expect(receipt.prompt).toContain('"action":"decline"');

  sendGate.resolve();
  await expectSubmitted(view);
});

test("existing inline forms stay on one page when chat forms are disabled", async () => {
  const requestId = crypto.randomUUID();
  const url = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      message: "Choose a layout and explain why.",
      requestedSchema: {
        type: "object",
        properties: {
          q1: { type: "string", title: "Layout", enum: ["Compact", "Full"] },
          q2: { type: "string", title: "Notes" },
        },
        required: ["q1", "q2"],
      },
    },
  });
  mockElicitationReceipt(requestId);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(
    url,
    (body) => {
      sent.resolve(body);
    },
    false,
  );
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await findEnabledButton("Submit", card);
  expect(queryButton("Next", card)).toBeNull();
  click(view.getByText("Compact"));
  await fill(view.getByLabelText("Notes"), "Fits on mobile");
  click(await findEnabledButton("Submit", card));
  expect((await sent.promise).prompt).toContain(
    '"content":{"q1":"Compact","q2":"Fits on mobile"}',
  );
  await expectSubmitted(view);
  await screen.findByText("Layout", { selector: '[data-role="user"] dt' });
  expect(screen.getByText("Compact", { selector: "dd" })).toBeInTheDocument();
  expect(
    screen.getByText("Fits on mobile", { selector: "dd" }),
  ).toBeInTheDocument();
  expect(screen.queryByText(/elicitationId/u)).toBeNull();
});

function questionUrl(title: string, requestId = crypto.randomUUID()) {
  return buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      message: "Answer below or reply in chat with your own response.",
      requestedSchema: {
        type: "object",
        properties: {
          q1: { type: "string", title, enum: ["Device owner", "Caller"] },
        },
        required: ["q1"],
      },
    },
  });
}

test("only the last question survives folding, until the next visible input", async () => {
  const first = crypto.randomUUID();
  const runId = crypto.randomUUID();
  const requestId = crypto.randomUUID();
  mockElicitationReceipt(requestId);
  const acknowledgement = context.mocks.deferred<void>();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    sendGate: acknowledgement.promise,
    chatEvents: [
      assistantEvent({
        id: "old",
        runId: first,
        seqId: 1,
        text: questionUrl("An older turn"),
      }),
      completedEvent({ id: "old-done", runId: first, seqId: 2 }),
      promptEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 3,
        text: "Check the devices.",
      }),
      assistantEvent({
        id: "work",
        runId,
        seqId: 4,
        text: "Checked the access list.",
      }),
      assistantEvent({
        id: "earlier",
        runId,
        seqId: 5,
        text: questionUrl("Replaced question"),
      }),
      assistantEvent({
        id: "main",
        runId,
        seqId: 6,
        text: "Two people share this device.",
      }),
      assistantEvent({
        id: "last",
        runId,
        seqId: 7,
        text: questionUrl("Whose setting applies?", requestId),
      }),
      completedEvent({ id: "done", runId, seqId: 8 }),
    ],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatForms]: true },
  });
  const card = await screen.findByTestId("elicitation-action-card");
  expect(card.closest("[data-chat-run-status-tail]")).toBeInTheDocument();
  expect(within(card).getByText("Whose setting applies?")).toBeInTheDocument();
  expect(screen.getByText("Two people share this device.")).toBeInTheDocument();
  click(await findEnabledButton("Expand work history"));
  await screen.findByText("Checked the access list.");
  expect(screen.getAllByTestId("elicitation-action-card")).toHaveLength(1);
  await sendText("Let the caller decide.");
  await screen.findByText("Let the caller decide.", {
    selector: '[data-role="user"] *',
  });
  expect(screen.queryByTestId("elicitation-action-card")).toBeNull();
  expect(screen.getByText("Two people share this device.")).toBeInTheDocument();
  acknowledgement.resolve();
});

test("a previous text receipt renders the question and selected answer in the user bubble", async () => {
  const runId = crypto.randomUUID();
  const requestId = crypto.randomUUID();
  const receipt = JSON.stringify({
    elicitationId: requestId,
    action: "accept",
    content: { q1: "Caller" },
  });
  const text =
    'Submitted response for "form request": Caller.\n\n```json\n' +
    receipt +
    "\n```";
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "question",
        runId,
        seqId: 1,
        text: questionUrl("Whose setting applies?", requestId),
      }),
      completedEvent({ id: "done", runId, seqId: 2 }),
      promptEvent({
        id: requestId,
        runId: crypto.randomUUID(),
        seqId: 3,
        text,
      }),
    ],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatForms]: true },
  });
  await screen.findByText("Whose setting applies?", {
    selector: '[data-role="user"] dt',
  });
  expect(screen.getByText("Caller", { selector: "dd" })).toBeInTheDocument();
  expect(screen.queryByText(/elicitationId/u)).toBeNull();
  expect(screen.queryByTestId("elicitation-action-card")).toBeNull();
});

test("a failed run shows recovery in place of the pending question", async () => {
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "main",
        runId,
        seqId: 1,
        text: "Two devices are available.",
      }),
      assistantEvent({
        id: "question",
        runId,
        seqId: 2,
        text: questionUrl("Which device?"),
      }),
      {
        id: "error",
        runId,
        seqId: 3,
        role: "assistant",
        runLifecycleEvent: "failed",
        createdAt: "2026-08-01T10:00:03Z",
        content: null,
        error: "Run failed",
        failureReason: "execution_timeout",
      },
    ],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatForms]: true },
  });
  await screen.findByText("Time limit reached");
  expect(screen.getByText("Two devices are available.")).toBeInTheDocument();
  expect(screen.queryByTestId("elicitation-action-card")).toBeNull();
});

test("skipping all questions sends no partial answers and leaves a read-only reply", async () => {
  const requestId = crypto.randomUUID();
  const url = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      message: "Choose a device and add a note.",
      requestedSchema: {
        type: "object",
        properties: {
          device: {
            type: "string",
            title: "Device",
            enum: ["Phone", "Desktop"],
          },
          notes: { type: "string", title: "Notes" },
        },
        required: ["device", "notes"],
      },
    },
  });
  mockElicitationReceipt(requestId);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(url, (body) => {
    sent.resolve(body);
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await findEnabledButton("More options", card);
  click(view.getByText("Phone"));
  await fill(await view.findByLabelText("Notes"), "unsent");
  expect(view.getByText("Submit")).toBeInTheDocument();
  await userEvent.click(await findEnabledButton("More options", card));
  await userEvent.click(
    await screen.findByText("Skip all", { selector: '[role="menuitem"]' }),
  );
  const receipt = await sent.promise;
  expect(receipt.prompt).toContain(
    JSON.stringify({ elicitationId: requestId, action: "decline" }),
  );
  expect(JSON.stringify(receipt)).not.toContain("unsent");
  expect(JSON.stringify(receipt)).not.toContain("Phone");
  await screen.findByText("Device", { selector: '[data-role="user"] dt' });
  expect(screen.getAllByText("Skipped", { selector: "dd" })).toHaveLength(2);
  expect(screen.queryByTestId("elicitation-action-card")).toBeNull();
});

test("a skipped question clears only its own answer and write-ins survive navigation", async () => {
  const requestId = crypto.randomUUID();
  const url = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      message: "Choose your filters",
      requestedSchema: {
        type: "object",
        properties: {
          region: { type: "string", title: "Region", enum: ["Asia", "Europe"] },
          platforms: {
            type: "array",
            title: "Platforms",
            items: { type: "string", enum: ["YouTube", "Instagram"] },
            maxItems: 2,
          },
          budget: { type: "integer", title: "Budget", default: 100 },
          notes: { type: "string", title: "Notes" },
        },
      },
    },
  });
  mockElicitationReceipt(requestId);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(url, (body) => {
    sent.resolve(body);
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await findEnabledButton("Skip question", card);
  await fill(view.getByPlaceholderText("Or type your own answer"), "Europe");
  click(view.getByText("Asia"));
  click(view.getByText("YouTube"));
  await fill(view.getByPlaceholderText("Add another answer"), "TikTok");
  click(await findEnabledButton("Back", card));
  const input = view.getByPlaceholderText("Or type your own answer");
  expect(input).toHaveValue("");
  await fill(input, "Canada");
  expect(view.getByRole("radio", { name: "Asia" })).toHaveAttribute(
    "aria-checked",
    "false",
  );
  await userEvent.type(input, "{Enter}");
  expect(view.getByPlaceholderText("Add another answer")).toHaveValue("TikTok");
  click(view.getByText("Instagram"));
  click(await findEnabledButton("Next", card));
  await view.findByText("Select at most 2");
  click(view.getByText("Instagram"));
  click(await findEnabledButton("Next", card));
  click(await findEnabledButton("Skip question", card));
  click(await findEnabledButton("Back", card));
  expect(view.getByLabelText("Budget")).toHaveValue(null);
  click(await findEnabledButton("Skip question", card));
  const notes = view.getByLabelText("Notes");
  await userEvent.type(notes, "Draft{Enter}");
  expect(sent.settled()).toBeFalsy();
  click(await findEnabledButton("Clear answer", card));
  expect(notes).toHaveValue("");
  click(await findEnabledButton("Submit answers", card));
  const receipt = await sent.promise;
  expect(receipt.prompt).toContain(
    '"content":{"region":"Canada","platforms":["YouTube","TikTok"]}',
  );
  await screen.findByText("Canada", { selector: "dd" });
  expect(
    screen.getByText("YouTube TikTok", { selector: "dd" }),
  ).toBeInTheDocument();
  expect(screen.getAllByText("Skipped", { selector: "dd" })).toHaveLength(2);
});

test("inline questions advance on pointer choices, retain corrections and send only the final response", async () => {
  const requestId = crypto.randomUUID();
  const message = "Answer below or reply in chat with your own response.";
  const url = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      message,
      requestedSchema: {
        type: "object",
        properties: {
          q1: { type: "string", title: "Device", enum: ["Phone", "Desktop"] },
          q2: { type: "string", title: "Optional note" },
          q3: { type: "string", title: "Layout", enum: ["Compact", "Full"] },
        },
        required: ["q1", "q3"],
      },
    },
  });
  mockElicitationReceipt(requestId);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(url, (body) => {
    sent.resolve(body);
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await findEnabledButton("More options", card);
  expect(queryButton("Cancel request", card)).toBeNull();
  expect(card.closest("[data-chat-run-status-tail]")).toBeInTheDocument();
  expect(view.queryByText("Action required")).toBeNull();
  expect(view.queryByText(message)).toBeNull();
  expect(view.getByText("1 / 3")).toBeInTheDocument();
  expect(queryButton("Next", card)).toBeDisabled();
  expect(queryButton("Skip question", card)).toBeNull();
  expect(queryButton("Decline to answer", card)).toBeNull();
  expect(queryButton("Submit", card)).toBeNull();
  click(view.getByText("Phone"));
  await view.findByLabelText("Optional note");
  click(await findEnabledButton("Skip question", card));
  expect(view.getByText("3 / 3")).toBeInTheDocument();
  click(view.getByText("Compact"));
  click(await findEnabledButton("Back", card));
  await fill(view.getByLabelText("Optional note"), "Looks good");
  click(await findEnabledButton("Back", card));
  const [phone, desktop] = queryAllByRoleFast("radio", card);
  expect(phone).toHaveAccessibleName("Phone");
  expect(phone).toHaveAttribute("aria-checked", "true");
  phone!.focus();
  await userEvent.keyboard("{ArrowDown}");
  expect(desktop).toHaveAccessibleName("Desktop");
  expect(desktop).toHaveAttribute("aria-checked", "true");
  expect(view.getByText("1 / 3")).toBeInTheDocument();
  click(await findEnabledButton("Next", card));
  expect(view.getByLabelText("Optional note")).toHaveValue("Looks good");
  click(await findEnabledButton("Next", card));
  expect(queryAllByRoleFast("radio", card)[0]).toHaveAttribute(
    "aria-checked",
    "true",
  );
  click(view.getByText("Full"));
  expect(sent.settled()).toBeFalsy();
  click(await findEnabledButton("Submit", card));
  const receipt = await sent.promise;
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain(
    '"content":{"q1":"Desktop","q2":"Looks good","q3":"Full"}',
  );
  const device = await screen.findByText("Device", {
    selector: '[data-role="user"] dt',
  });
  const answer = within(device.closest("dl")!);
  expect(answer.getByText("Desktop")).toBeInTheDocument();
  expect(answer.getByText("Looks good")).toBeInTheDocument();
  expect(answer.getByText("Full")).toBeInTheDocument();
  expect(screen.queryByTestId("elicitation-action-card")).toBeNull();
  expect(screen.queryByText(/Submitted response for/u)).toBeNull();
  expect(screen.queryByText(/elicitationId/u)).toBeNull();
});

test("inline elicitation card supports multi-select, boolean, and integer validation", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      title: "Configure release sync",
      message: "Choose targets and retry budget.",
      requestedSchema: {
        type: "object",
        properties: {
          targets: {
            type: "array",
            title: "Targets",
            minItems: 1,
            items: {
              anyOf: [
                { const: "web", title: "Web app" },
                { const: "ios", title: "iOS app" },
              ],
            },
          },
          retries: {
            type: "integer",
            title: "Max retries",
            minimum: 1,
            maximum: 5,
            default: 2,
          },
          notify: {
            type: "boolean",
            title: "Notify team",
            default: false,
          },
        },
        required: ["targets", "retries"],
      },
    },
  });

  mockElicitationReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(actionUrl, (body) => {
    sent.resolve(body);
  });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByText("Configure release sync");

  expect(view.queryByLabelText(/Max retries/)).toBeNull();
  click(await findEnabledButton("Next", card));
  await view.findByText("Select at least 1");
  expect(view.getByRole("group", { name: "Targets" })).toHaveAttribute(
    "aria-invalid",
    "true",
  );
  expect(sent.settled()).toBeFalsy();

  click(view.getByText("Web app"));
  click(await findEnabledButton("Next", card));
  await fill(view.getByLabelText(/Max retries/), "9");
  click(await findEnabledButton("Next", card));
  await view.findByText("Must be at most 5");
  click(await findEnabledButton("Back", card));
  expect(view.getByRole("checkbox", { name: "Web app" })).toHaveAttribute(
    "aria-checked",
    "true",
  );
  click(await findEnabledButton("Next", card));
  expect(view.getByLabelText(/Max retries/)).toHaveValue(9);
  await fill(view.getByLabelText(/Max retries/), "3");
  click(await findEnabledButton("Next", card));
  expect(sent.settled()).toBeFalsy();
  click(view.getByText("Notify team"));
  click(await findEnabledButton("Submit", card));

  const receipt = await sent.promise;
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain('"targets":["web"]');
  expect(receipt.prompt).toContain('"retries":3');
  expect(receipt.prompt).toContain('"notify":true');
  await screen.findByText("Web app", { selector: "dd" });
  expect(screen.getByText("3", { selector: "dd" })).toBeInTheDocument();
  expect(screen.getByText("Yes", { selector: "dd" })).toBeInTheDocument();
});

test("invalid or wrong-thread elicitation URL renders unavailable action card in chat", async () => {
  const otherThreadUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId: crypto.randomUUID(),
    threadId: crypto.randomUUID(),
    payload: googleApprovalPayload(),
  });

  await openChatWithAssistantText(otherThreadUrl);
  await screen.findByText("Action unavailable");
  expect(
    screen.queryByTestId("elicitation-action-card"),
  ).not.toBeInTheDocument();
});

function grantTarget() {
  return { slug: "gmail", toolName: "create_filter" };
}

function grantPayload(): ToolConfirmation["payload"] {
  return {
    v: 1,
    grant: grantTarget(),
    message: "Allow this tool?",
    requestedSchema: {
      type: "object",
      properties: {
        duration: {
          type: "string",
          enum: ["1h", "24h", "7d", "always"],
          default: "1h",
        },
      },
      required: ["duration"],
    },
  };
}

function mockPendingGrant() {
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "okou",
      payload: grantPayload(),
    });
  });
}

function memberConfirmationUrl(
  requestId: string,
  threadId: string,
  target?: ReturnType<typeof grantTarget>,
) {
  return buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId,
    payload: { v: 1, confirmation: "member", grant: target },
  });
}

function memberConfirmationPath(
  requestId: string,
  threadId: string,
  target?: ReturnType<typeof grantTarget>,
) {
  const url = new URL(memberConfirmationUrl(requestId, threadId, target));
  return url.pathname + url.search;
}

test("inline member confirmation automatically loads the saved prompt and sends only the continuation to Chat", async () => {
  const requestId = crypto.randomUUID();
  const token = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  const link = memberConfirmationUrl(requestId, threadId);
  const reads: unknown[] = [];
  const answers: unknown[] = [];
  context.mocks.api(mcpConnectorsContract.toolForm, ({ query, respond }) => {
    reads.push(query);
    return respond(200, {
      token,
      source: "provider",
      payload: googleApprovalPayload(),
    });
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body);
      return respond(200, { message: "Resume the saved tool", refused: false });
    },
  );
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(
    [link, link].join("\n\nSame request\n\n"),
    (body) => {
      sent.resolve(body);
    },
  );
  const cards = await screen.findAllByTestId("elicitation-action-card");
  expect(cards).toHaveLength(2);
  const card = cards[0]!;
  const view = within(card);
  await view.findByText("Confirm Gmail draft send");
  click(await findEnabledButton("Review permissions", card));
  const review = within(await screen.findByRole("dialog"));
  click(await review.findByText("Allow once"));
  expect(review.getByText("Confirm Gmail draft send")).toBeInTheDocument();
  expect(answers).toHaveLength(0);
  expect(reads).toStrictEqual([{ requestId, threadId }]);
  await userEvent.keyboard("{Escape}");
  click(await findEnabledButton("Review permissions", cards[1]!));
  const reopened = await screen.findByRole("dialog");
  const [selected] = queryAllByRoleFast("radio", reopened);
  expect(selected).toHaveAccessibleName("Allow once");
  expect(selected).toHaveAttribute("aria-checked", "true");
  click(await findEnabledButton("Submit", reopened));
  await expect(sent.promise).resolves.toMatchObject({
    clientEventId: requestId,
    prompt: "Resume the saved tool",
  });
  expect(answers).toStrictEqual([
    {
      requestId,
      threadId,
      token,
      answer: { action: "accept", content: { decision: "allow" } },
    },
  ]);
  await view.findByText("Permissions allowed");
  await within(cards[1]!).findByText("Permissions allowed");
});

test("a missing member confirmation is unavailable on display", async () => {
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(404, { error: { code: "NOT_FOUND", message: "Expired" } });
  });
  await openChatWithAssistantText(
    memberConfirmationUrl(crypto.randomUUID(), RUN_THREAD_ID),
  );
  const card = await screen.findByTestId("elicitation-action-card");
  await within(card).findByText("Action unavailable");
  expect(queryButton("Submit", card)).toBeNull();
});

test("an expired grant becomes unavailable in place when the decision is rejected", async () => {
  const requestId = crypto.randomUUID();
  const expired = { error: { code: "NOT_FOUND", message: "Expired" } } as const;
  let writes = 0;
  const sends: CallbackReceipt[] = [];
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return writes
      ? respond(404, expired)
      : respond(200, {
          token: crypto.randomUUID(),
          source: "okou",
          payload: grantPayload(),
        });
  });
  context.mocks.api(mcpConnectorsContract.answerToolForm, ({ respond }) => {
    writes++;
    return respond(404, expired);
  });
  await openChatWithAssistantText(
    memberConfirmationUrl(requestId, RUN_THREAD_ID, grantTarget()),
    (body) => {
      sends.push(body);
    },
  );
  const card = await screen.findByTestId("elicitation-action-card");
  click(await findEnabledButton("Deny", card));
  await within(card).findByText("Action unavailable");
  expect(screen.getByTestId("elicitation-action-card")).toBe(card);
  expect(queryButton("Allow and continue", card)).toBeNull();
  expect(queryButton("Deny", card)).toBeNull();
  expect(writes).toBe(1);
  expect(sends).toHaveLength(0);
});

test("a failed automatic read retries inside the same card without a second status request", async () => {
  let reads = 0;
  let receipts = 0;
  context.mocks.api(chatInputStatusContract.get, ({ respond }) => {
    receipts++;
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Unexpected receipt" },
    });
  });
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    reads++;
    if (reads === 1) {
      return respond(500, {
        error: { code: "INTERNAL_SERVER_ERROR", message: "Unavailable" },
      });
    }
    return respond(200, {
      token: crypto.randomUUID(),
      source: "provider",
      payload: googleApprovalPayload(),
    });
  });
  await openChatWithAssistantText(
    memberConfirmationUrl(crypto.randomUUID(), RUN_THREAD_ID),
  );
  const card = await screen.findByTestId("elicitation-action-card");
  click(await findEnabledButton("Retry", card));
  click(await findEnabledButton("Review permissions", card));
  await within(await screen.findByRole("dialog")).findByText("Allow once");
  expect(reads).toBe(2);
  expect(receipts).toBe(0);
});

test("a known member receipt skips the authenticated read", async () => {
  const requestId = crypto.randomUUID();
  const runId = crypto.randomUUID();
  let reads = 0;
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    reads++;
    return respond(404, { error: { code: "NOT_FOUND", message: "Expired" } });
  });
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "request",
        runId,
        seqId: 1,
        text: memberConfirmationUrl(requestId, RUN_THREAD_ID),
      }),
      completedEvent({ id: "done", runId, seqId: 2 }),
      promptEvent({
        id: requestId,
        runId: crypto.randomUUID(),
        seqId: 3,
        text: "Resume the saved operation",
      }),
    ],
  });
  await setupPage({ context, host: "app.okou.ai", path: RUN_PATH });
  await screen.findByText("Request answered");
  expect(reads).toBe(0);
});

test("a tool grant appears before verification and a mismatched tool cannot be approved", async () => {
  const gate = context.mocks.deferred<void>();
  context.mocks.api(mcpConnectorsContract.toolForm, async ({ respond }) => {
    await gate.promise;
    return respond(200, {
      token: crypto.randomUUID(),
      source: "okou",
      payload: grantPayload(),
    });
  });
  await openChatWithAssistantText(
    memberConfirmationUrl(crypto.randomUUID(), RUN_THREAD_ID, {
      ...grantTarget(),
      toolName: "create_label",
    }),
  );
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  expect(view.getByText("Create a label")).toBeInTheDocument();
  expect(view.getByLabelText("Permission duration")).toBeInTheDocument();
  expect(queryButton("Allow and continue", card)).toBeNull();
  gate.resolve();
  await view.findByText("Action unavailable");
  expect(queryButton("Allow and continue", card)).toBeNull();
  expect(screen.getByTestId("elicitation-action-card")).toBe(card);
});

test("changing a tool grant duration updates only copies of that request until explicit approval", async () => {
  const requestId = crypto.randomUUID();
  const target = grantTarget();
  const url = memberConfirmationUrl(requestId, RUN_THREAD_ID, target);
  const other = memberConfirmationUrl(
    crypto.randomUUID(),
    RUN_THREAD_ID,
    target,
  );
  const answers: ToolAnswer[] = [];
  const messages: CallbackReceipt[] = [];
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: false, required: false });
  });
  mockPendingGrant();
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body);
      return respond(200, {
        message: "Resume filter creation",
        refused: false,
      });
    },
  );
  await openChatWithAssistantText([url, other, url].join("\n\n"), (body) => {
    messages.push(body);
  });
  const cards = await screen.findAllByTestId("elicitation-action-card");
  expect(cards).toHaveLength(3);
  const first = within(cards[0]!);
  const sibling = within(cards[1]!);
  const copy = within(cards[2]!);
  await findEnabledButton("Allow and continue", cards[0]!);
  await findEnabledButton("Allow and continue", cards[1]!);
  click(first.getByLabelText("Permission duration"));
  click(await screen.findByRole("option", { name: "24 hours" }));
  expect(copy.getByLabelText("Permission duration")).toHaveTextContent(
    "24 hours",
  );
  click(copy.getByLabelText("Permission duration"));
  click(await screen.findByRole("option", { name: "7 days" }));
  expect(first.getByLabelText("Permission duration")).toHaveTextContent(
    "7 days",
  );
  expect(sibling.getByLabelText("Permission duration")).toHaveTextContent(
    "1 hour",
  );
  expect(answers).toStrictEqual([]);
  expect(messages).toStrictEqual([]);

  click(await findEnabledButton("Allow and continue", cards[0]!));
  await copy.findByText("Permissions updated");
  expect(answers).toMatchObject([
    {
      threadId: RUN_THREAD_ID,
      requestId,
      grant: target,
      answer: { action: "accept", content: { duration: "7d" } },
    },
  ]);
  expect(messages).toMatchObject([
    { clientEventId: requestId, prompt: "Resume filter creation" },
  ]);
});

test("a Gmail draft request shows its scope, saves the selected duration and reports the active grant", async () => {
  mockNow(new Date("2026-12-22T03:00:00.000Z"), context.signal);
  const grant = { slug: "google-gmail-mcp", toolName: "create_draft" };
  const requestId = crypto.randomUUID();
  const answers: unknown[] = [];
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: false, required: false });
  });
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "okou",
      payload: { ...grantPayload(), grant },
    });
  });
  context.mocks.api(connectorPermissionsContract.get, ({ respond, query }) => {
    return respond(
      200,
      connectorPermissionsResponse(query, [
        {
          action: "allow",
          permission: grant.toolName,
          expiresAt: "2026-12-23T03:00:00.000Z",
        },
      ]),
    );
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body.answer);
      return respond(200, { message: "Resume " + requestId, refused: false });
    },
  );
  await openChatWithAssistantText(
    memberConfirmationUrl(requestId, RUN_THREAD_ID, grant),
  );
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByText("Gmail permissions");
  expect(view.getByText("Create email drafts")).toBeInTheDocument();
  expect(view.getByText("All your accounts and chats")).toBeInTheDocument();
  const details = await findEnabledButton("View permission details", card);
  click(details);
  const popover = await screen.findByRole("dialog");
  expect(popover).toHaveTextContent("Create email drafts");
  expect(popover).toHaveTextContent(
    "This covers every action with this name across all your accounts and chats in this workspace.",
  );
  expect(popover).not.toHaveTextContent("google-gmail-mcp");
  expect(popover).not.toHaveTextContent("create_draft");
  await userEvent.keyboard("{Escape}");
  click(view.getByLabelText("Permission duration"));
  click(await screen.findByText("24 hours"));
  click(await findEnabledButton("Allow and continue", card));
  await view.findByText("Permissions updated");
  await view.findByText("Expires in 24 hours");
  expect(answers).toStrictEqual([
    { action: "accept", content: { duration: "24h" } },
  ]);
  expect(queryButton("Deny", card)).toBeNull();
});

type GrantReceiptKind = "plain" | "queued" | "claimed" | "mixed";

function grantReceiptDocument(
  kind: GrantReceiptKind,
  text: string,
  decision: string,
): UserMessageDocument {
  if (kind === "plain") {
    return { version: 1, parts: [{ type: "text", text }] };
  }
  const parts: UserMessageDocument["parts"] = [
    { type: "additional_info", text },
    { type: "text", text: decision },
  ];
  if (kind === "mixed") {
    parts.push({ type: "text", text: "This was an example." });
  }
  parts.push(presentationPreferenceContextPart({ format: null }));
  if (kind === "claimed") {
    parts.push({ type: "model", selectedModel: "gpt-6-luna" });
  }
  return { version: 1, parts };
}

async function reopenGrantReceipt(
  choice: "allow" | "refuse" | "mismatch",
  kind: GrantReceiptKind,
) {
  const requestId = crypto.randomUUID();
  const runId = crypto.randomUUID();
  const text =
    choice === "refuse"
      ? "Declined the gmail tool create_filter. Do not retry."
      : "Do not start a new call. Resume the saved operation once with " +
        `okou mcp call --elicitation-id ${requestId} -- builtin:gmail ${choice === "allow" ? "create_filter" : "other_tool"}`;
  const nextRun = crypto.randomUUID();
  const decision =
    choice === "refuse"
      ? "I declined this request."
      : "I approved this request.";
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "request",
        runId,
        seqId: 1,
        text: memberConfirmationUrl(requestId, RUN_THREAD_ID, grantTarget()),
      }),
      completedEvent({ id: "done", runId, seqId: 2 }),
      {
        ...promptEvent({ id: requestId, seqId: 3, text }),
        ...(kind === "claimed"
          ? { id: nextRun, runId: nextRun, revokesEventId: requestId }
          : {}),
        userMessage: grantReceiptDocument(kind, text, decision),
      },
    ],
  });
  await setupPage({ context, host: "app.okou.ai", path: RUN_PATH });
  const card = await screen.findByTestId("elicitation-action-card");
  return { card, decision, text };
}

const grantReceipts = [
  ["allow", "Permissions updated"],
  ["refuse", "Permission denied"],
  ["mismatch", "Request answered"],
] as const;

test.each(grantReceipts)(
  "a consumed grant uses the matching saved receipt on reopen (%s)",
  async (choice, label) => {
    const { card } = await reopenGrantReceipt(choice, "plain");
    await within(card).findByText(label);
    expect(queryButton("Allow and continue", card)).toBeNull();
    expect(within(card).queryByLabelText("Permission duration")).toBeNull();
  },
);

test.each(
  grantReceipts.flatMap(([choice, label]) => {
    return (["queued", "claimed"] as const).map((kind) => {
      return [kind, choice, label] as const;
    });
  }),
)(
  "a reopened grant reads the %s callback and shows only the visible reply (%s)",
  async (kind, choice, label) => {
    const { card, decision, text } = await reopenGrantReceipt(choice, kind);
    await within(card).findByText(label);
    expect(screen.getByText(decision)).toBeInTheDocument();
    expect(screen.queryByText(text)).toBeNull();
    expect(queryButton("Allow and continue", card)).toBeNull();
  },
);

test("a callback mixed with other user text does not establish a grant on reopen", async () => {
  const { card } = await reopenGrantReceipt("allow", "mixed");
  await within(card).findByText("Request answered");
  expect(screen.getByText(/This was an example/u)).toBeInTheDocument();
});

test.each([
  {
    tool: "get_thread",
    title: "Allow okou-cli to use get_thread for this email?",
    message:
      'This agent wants to read **"Re: The agents need feedback"** from an external user. Do you want to allow this?',
    summary: "Read an email conversation · Re: The agents need feedback",
    explanation:
      'Okou wants to read "Re: The agents need feedback" from an external user.',
  },
  {
    tool: "search_threads",
    title: "Allow okou-cli to use search_threads?",
    message:
      'To answer your request, this agent needs permission to read **3 external items**: **"Budget, Q1"**, **"Updates"**, **"Updates"**. Do you want to allow this?',
    summary: "Search your emails · External results (3)",
    explanation:
      'Okou needs permission to read 3 external items: "Budget, Q1", "Updates", "Updates".',
  },
  {
    tool: "get_message",
    title: "Allow Okou to use get_message for this email?",
    message:
      "The agents need permission under the external sharing policy. Do you want to allow this?",
    summary: "Okou needs permission under the external sharing policy.",
    explanation: "Okou needs permission under the external sharing policy.",
  },
])(
  "Gmail explains $tool without exposing the CLI prompt",
  async ({ tool, title, message, summary, explanation }) => {
    const requestId = crypto.randomUUID();
    const payload = workspaceApprovalPayload(true, "google-gmail-mcp");
    context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
      return respond(200, {
        token: crypto.randomUUID(),
        source: "provider",
        payload: {
          ...payload,
          toolContext: `google-gmail-mcp · ${tool} · primary · user@example.com`,
          message,
          requestedSchema: {
            ...payload.requestedSchema,
            properties: {
              approval_choice: {
                ...payload.requestedSchema.properties.approval_choice!,
                title,
              },
            },
          },
        },
      });
    });
    await openChatWithAssistantText(
      memberConfirmationUrl(requestId, RUN_THREAD_ID),
    );
    const card = await screen.findByTestId("elicitation-action-card");
    const details = await findEnabledButton("View permission details", card);
    expect(card).toHaveTextContent(summary);
    click(details);
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent(explanation);
    expect(dialog).not.toHaveTextContent(
      /okou-cli|get_thread|get_message|search_threads|\*\*/u,
    );
  },
);

test("Gmail scopes are selected in place and Deny still refuses a selected persistent grant", async () => {
  const requestId = crypto.randomUUID();
  const answers: unknown[] = [];
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "provider",
      payload: {
        v: 1,
        source: "google-gmail-mcp",
        toolContext:
          "google-gmail-mcp · get_message · primary · user@example.com",
        message:
          'This agent wants to read **"Re: Proposal"** from an external user. Do you want to allow this?',
        requestedSchema: {
          type: "object",
          properties: {
            approval_choice: {
              type: "string",
              title: "Allow okou-cli to use get_message for this email?",
              default: "ALLOW_TOOL_ALWAYS",
              enum: [
                "ALLOW_ONCE",
                "ALLOW_RESOURCE_ALWAYS",
                "ALLOW_TOOL_ALWAYS",
                "DENY_ONCE",
              ],
              enumNames: [
                "Allow once",
                "Always allow for this email",
                "Always allow this tool",
                "Don't allow",
              ],
            },
          },
          required: ["approval_choice"],
        },
      },
    });
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body.answer);
      return respond(200, { message: "Declined.", refused: true });
    },
  );
  await openChatWithAssistantText(
    memberConfirmationUrl(requestId, RUN_THREAD_ID),
  );
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  const scope = await view.findByLabelText("Permission scope");
  expect(scope).toHaveTextContent("Just once");
  expect(card).toHaveTextContent("Read an email · Re: Proposal");
  expect(view.getByText("user@example.com")).toBeInTheDocument();
  expect(queryButton("Review permissions", card)).toBeNull();
  const showDetails = await findEnabledButton("View permission details", card);
  showDetails.focus();
  await userEvent.keyboard("{Enter}");
  const details = await screen.findByRole("dialog");
  expect(details).toHaveTextContent(
    'Okou wants to read "Re: Proposal" from an external user.',
  );
  expect(details).not.toHaveTextContent("This agent");
  expect(details).not.toHaveTextContent("**");
  expect(details).not.toHaveTextContent("okou-cli");
  expect(details).not.toHaveTextContent("Do you want to allow this?");
  expect(details).not.toHaveTextContent("google-gmail-mcp");
  expect(details).not.toHaveTextContent("get_message");
  expect(details).not.toHaveTextContent("user@example.com");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(showDetails).toHaveFocus();
  });
  scope.focus();
  await userEvent.keyboard("{Enter}");
  const list = within(await screen.findByRole("listbox"));
  expect(list.getAllByRole("option")).toHaveLength(3);
  expect(
    list.getByText("Always allow Okou to read individual emails"),
  ).toBeInTheDocument();
  await userEvent.keyboard("{ArrowDown}{Escape}");
  await waitFor(() => {
    expect(scope).toHaveFocus();
  });
  expect(scope).toHaveTextContent("Just once");
  await userEvent.keyboard("{Enter}");
  await screen.findByRole("listbox");
  await userEvent.keyboard("{ArrowDown}{Enter}");
  await waitFor(() => {
    expect(scope).toHaveFocus();
  });
  expect(scope).toHaveTextContent("Always allow for this email");
  expect(scope).toHaveAccessibleDescription("Always allow for this email");
  await expect(
    findEnabledButton("Allow and continue", card),
  ).resolves.toBeEnabled();
  click(await findEnabledButton("Deny", card));
  await within(card).findByText("Permission denied");
  expect(
    screen.queryByRole("dialog", { name: "Review permissions" }),
  ).toBeNull();
  expect(answers).toStrictEqual([
    { action: "accept", content: { approval_choice: "DENY_ONCE" } },
  ]);
});

test("retrying an unconfirmed grant keeps its duration without locking the other chat", async () => {
  const requestId = crypto.randomUUID();
  const main = continuityThread(918, 1, "Main chat");
  const side = continuityThread(918, 2, "Side chat");
  const threads = [main, side];
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 918,
    threads,
    chatEventRows: threads.map(({ id }) => {
      const content = memberConfirmationUrl(requestId, id, grantTarget());
      return continuityEventRow(918, 1, id, "output.message", {
        payload: { content },
        runId: crypto.randomUUID(),
      });
    }),
  });
  const answers: ToolAnswer[] = [];
  mockPendingGrant();
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body);
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Response unavailable" },
      });
    },
  );
  await setupPage({
    context,
    ...pageOptions,
    host: "app.okou.ai",
    path: `/chats/${main.id}?pnl_type=chat&pnl_threadId=${side.id}`,
  });
  function cardForThread(threadId: string) {
    return waitFor(() => {
      const pane = requiredElement(
        `[data-chat-thread-container-id="${threadId}"]`,
      );
      return within(pane).getByTestId("elicitation-action-card");
    });
  }
  const mainCard = await cardForThread(main.id);
  const sideCard = await cardForThread(side.id);
  click(within(mainCard).getByLabelText("Permission duration"));
  click(await screen.findByRole("option", { name: "24 hours" }));
  click(await findEnabledButton("Deny", mainCard));
  await within(mainCard).findByRole("alert");
  await findEnabledButton("Allow and continue", sideCard);
  expect(
    within(sideCard).getByLabelText("Permission duration"),
  ).toHaveTextContent("1 hour");

  click(await findEnabledButton("Retry", mainCard));
  await findEnabledButton("Allow and continue", mainCard);
  expect(
    within(mainCard).getByLabelText("Permission duration"),
  ).toHaveTextContent("24 hours");
  expect(answers).toMatchObject([
    { requestId, threadId: main.id, answer: { action: "decline" } },
  ]);
});

test("retrying an unconfirmed tool decision refreshes its saved form without replaying the write", async () => {
  const requestId = crypto.randomUUID();
  const answers: unknown[] = [];
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return answers.length
      ? respond(200, {
          payload: grantPayload(),
          callback: { message: "Declined. Do not retry.", refused: true },
        })
      : respond(200, {
          token: crypto.randomUUID(),
          source: "okou",
          payload: grantPayload(),
        });
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body.answer);
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Response unavailable" },
      });
    },
  );
  mockElicitationReceipt(requestId);
  await openChatWithAssistantText(
    memberConfirmationUrl(requestId, RUN_THREAD_ID, grantTarget()),
  );
  const card = await screen.findByTestId("elicitation-action-card");
  click(await findEnabledButton("Deny", card));
  await within(card).findByRole("alert");
  expect(queryButton("Allow and continue", card)).toBeNull();
  click(await findEnabledButton("Retry", card));
  click(await findEnabledButton("Tell Okou I declined", card));
  await within(card).findByText("Permission denied");
  expect(answers).toStrictEqual([{ action: "decline" }]);
});

test("retrying a grant continuation does not grant permissions twice", async () => {
  const requestId = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  mockAuthorizationCallbackThread(context, threadId);
  mockElicitationReceipt(requestId);
  const sends: CallbackReceipt[] = [];
  const answers: unknown[] = [];
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: false, required: false });
  });
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "okou",
      payload: grantPayload(),
    });
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body.answer);
      return respond(200, {
        message: "Resume the saved operation",
        refused: false,
      });
    },
  );
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sends.push(body);
    return sends.length === 1
      ? respond(503, {
          error: { code: "SERVICE_UNAVAILABLE", message: "Chat unavailable" },
        })
      : respond(201, { threadId });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, threadId, grantTarget()),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  click(await findEnabledButton("Allow and continue", card));
  await within(card).findByText("Permissions allowed, but could not continue.");
  expect(queryButton("Deny", card)).toBeNull();
  click(await findEnabledButton("Retry", card));
  await within(card).findByText("Permissions updated");
  expect(answers).toStrictEqual([
    { action: "accept", content: { duration: "1h" } },
  ]);
  expect(sends).toMatchObject([
    { clientEventId: requestId, prompt: "Resume the saved operation" },
    { clientEventId: requestId, prompt: "Resume the saved operation" },
  ]);
});

test.each([
  [
    "get_thread",
    "Always allow this tool",
    "Always allow Okou to read email conversations",
  ],
  [
    "get_message",
    "Always allow this tool",
    "Always allow Okou to read individual emails",
  ],
  [
    "get_message",
    "Allow only under company policy",
    "Allow only under company policy",
  ],
] as const)(
  "Gmail %s shows the scope for %s without replacing policy text",
  async (tool, original, label) => {
    const requestId = crypto.randomUUID();
    mockElicitationReceipt(requestId);
    const payload = workspaceApprovalPayload(true, "google-gmail-mcp");
    const question = `Allow only the compliance team to use ${tool}?`;
    context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
      return respond(200, {
        token: crypto.randomUUID(),
        source: "provider",
        payload: {
          ...payload,
          toolContext: [
            "google-gmail-mcp",
            tool,
            "primary",
            "user@example.com",
          ].join(" · "),
          message: "Review the confidential mail policy.",
          requestedSchema: {
            ...payload.requestedSchema,
            properties: {
              approval_choice: {
                type: "string",
                title: question,
                enum: [
                  "ALLOW_ONCE",
                  "ALLOW_TOOL_ALWAYS",
                  "ALLOW_OWNER_ALWAYS",
                  "DENY_ONCE",
                ],
                enumNames: [
                  "Allow once",
                  original,
                  "Always allow for this owner",
                  "Don't allow",
                ],
              },
            },
          },
        },
      });
    });
    mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
    await setupPage({
      context,
      host: "app.okou.ai",
      path: memberConfirmationPath(requestId, RUN_THREAD_ID),
    });
    const card = await screen.findByTestId("elicitation-action-card");
    const view = within(card);
    click(await view.findByLabelText("Permission scope"));
    const list = within(await screen.findByRole("listbox"));
    expect(list.getByText(label)).toBeInTheDocument();
    expect(
      list.getByText("Always allow access to items owned by this person"),
    ).toBeInTheDocument();
    expect(view.getByText(question)).toBeInTheDocument();
    expect(
      view.getByText("Review the confidential mail policy."),
    ).toBeInTheDocument();
  },
);

test.each([
  ["trash_message", "Move an email to Trash"],
  ["trash_thread", "Move an email conversation to Trash"],
] as const)("Gmail %s keeps the one-time choices", async (tool, title) => {
  const requestId = crypto.randomUUID();
  mockElicitationReceipt(requestId);
  const payload = workspaceApprovalPayload(false, "google-gmail-mcp");
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "provider",
      payload: {
        ...payload,
        toolContext: [
          "google-gmail-mcp",
          tool,
          "primary",
          "user@example.com",
        ].join(" · "),
        message: "Review the move to Trash.",
        requestedSchema: {
          ...payload.requestedSchema,
          properties: {
            approval_choice: {
              type: "string",
              title: `Allow Okou to use ${tool}?`,
              enum: ["ALLOW_ONCE", "DENY_ONCE"],
              enumNames: ["Allow once", "Don't allow"],
            },
          },
        },
      },
    });
  });
  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, RUN_THREAD_ID),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  await findEnabledButton("Allow once", card);
  await findEnabledButton("Deny", card);
  expect(within(card).getByText(title)).toBeInTheDocument();
  expect(within(card).queryByLabelText("Permission scope")).toBeNull();
});

test("a new Gmail request starts at one-time access while another scope is pending", async () => {
  const firstId = crypto.randomUUID();
  const secondId = crypto.randomUUID();
  const secondForm = context.mocks.deferred<void>();
  const answers: ToolAnswer[] = [];
  context.mocks.api(
    mcpConnectorsContract.toolForm,
    async ({ query, respond }) => {
      if (query.requestId === secondId) {
        await secondForm.promise;
      }
      return respond(200, {
        token: crypto.randomUUID(),
        source: "provider",
        payload: workspaceApprovalPayload(
          true,
          "google-gmail-mcp",
          "ALLOW_TOOL_ALWAYS",
        ),
      });
    },
  );
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body);
      return respond(200, { message: "Resume search", refused: false });
    },
  );
  await openChatWithAssistantText(
    [
      memberConfirmationUrl(firstId, RUN_THREAD_ID),
      memberConfirmationUrl(secondId, RUN_THREAD_ID),
    ].join("\n\n"),
  );
  const cards = await screen.findAllByTestId("elicitation-action-card");
  expect(cards).toHaveLength(2);
  const first = within(cards[0]!);
  const second = within(cards[1]!);
  const scope = await first.findByLabelText("Permission scope");
  expect(scope).toHaveTextContent("Just once");
  click(scope);
  click(await screen.findByText("Always allow Okou to search email"));
  expect(scope).toHaveTextContent("Always allow Okou to search email");

  secondForm.resolve();
  await expect(
    second.findByLabelText("Permission scope"),
  ).resolves.toHaveTextContent("Just once");
  expect(answers).toStrictEqual([]);
  click(await findEnabledButton("Allow and continue", cards[1]!));
  await second.findByText("Permissions allowed");
  expect(answers).toMatchObject([
    {
      requestId: secondId,
      answer: { action: "accept", content: { approval_choice: "ALLOW_ONCE" } },
    },
  ]);
  expect(first.getByLabelText("Permission scope")).toHaveTextContent(
    "Always allow Okou to search email",
  );
});

test("a Gmail confirmation retries a failed read and waits for confirmation after selecting a scope", async () => {
  const requestId = crypto.randomUUID();
  const message = toolCallbackMessage(
    { slug: "google-gmail-mcp", toolName: "search_threads" },
    requestId,
    false,
  );
  const token = crypto.randomUUID();
  const firstRead = context.mocks.deferred<void>();
  const sent = context.mocks.deferred<CallbackReceipt>();
  const answers: unknown[] = [];
  let reads = 0;
  mockElicitationReceipt(requestId);
  context.mocks.api(mcpConnectorsContract.toolForm, async ({ respond }) => {
    reads++;
    if (reads === 1) {
      await firstRead.promise;
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Form unavailable" },
      });
    }
    const payload = workspaceApprovalPayload(true, "google-gmail-mcp");
    return respond(200, {
      token,
      source: "provider",
      payload: {
        ...payload,
        message:
          "This agent needs your permission to read content from outside its approved list based on your organization’s policy. Do you want to allow this?",
        requestedSchema: {
          ...payload.requestedSchema,
          properties: {
            approval_choice: {
              ...payload.requestedSchema.properties.approval_choice!,
              title: "Allow okou-cli to use search_threads?",
            },
          },
        },
      },
    });
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body);
      return respond(200, {
        message,
        refused: false,
      });
    },
  );
  await openChatWithAssistantText(
    memberConfirmationUrl(requestId, RUN_THREAD_ID),
    (body) => {
      sent.resolve(body);
    },
  );
  const card = await screen.findByTestId("elicitation-action-card");
  expect(within(card).getByRole("status")).toHaveAttribute("aria-busy", "true");
  firstRead.resolve();
  click(await findEnabledButton("Retry", card));
  await within(card).findByText("Search your emails");
  expect(within(card).getByText("user@example.com")).toBeInTheDocument();
  click(await findEnabledButton("View permission details", card));
  await screen.findByText(
    "Your organization requires approval before Okou can read these emails.",
  );
  await userEvent.keyboard("{Escape}");
  const scope = within(card).getByLabelText("Permission scope");
  click(scope);
  click(await screen.findByText("Always allow Okou to search email"));
  expect(scope).toHaveTextContent("Always allow Okou to search email");
  await expect(findEnabledButton("Deny", card)).resolves.toBeEnabled();
  click(await findEnabledButton("Allow and continue", card));
  await expect(sent.promise).resolves.toMatchObject({
    clientEventId: requestId,
    threadId: RUN_THREAD_ID,
    prompt: message,
    userMessage: {
      parts: [
        { type: "additional_info", text: message },
        { type: "text", text: "I approved this request." },
      ],
    },
  });
  expect(answers).toStrictEqual([
    {
      requestId,
      threadId: RUN_THREAD_ID,
      token,
      answer: {
        action: "accept",
        content: { approval_choice: "ALLOW_TOOL_ALWAYS" },
      },
    },
  ]);
  await within(card).findByText("Permissions allowed");
});

test.each(["provider", "okou"] as const)(
  "a %s tool approval fetches the authenticated form and returns only a continuation reference to Chat",
  async (source) => {
    let preflights = 0;
    context.mocks.api(orgContract.reverification, ({ respond }) => {
      preflights++;
      return respond(200, { enabled: false, required: false });
    });
    const requestId = crypto.randomUUID();
    const token = crypto.randomUUID();
    const threadId = RUN_THREAD_ID;
    const message = "Resume " + requestId;
    mockAuthorizationCallbackThread(context, threadId);
    mockElicitationReceipt(requestId);
    const sent = context.mocks.deferred<CallbackReceipt>();
    const received: unknown[] = [];
    context.mocks.api(mcpConnectorsContract.toolForm, ({ query, respond }) => {
      expect(query).toMatchObject({ threadId, requestId });
      return respond(200, {
        token,
        source,
        payload:
          source === "okou"
            ? grantPayload()
            : {
                ...googleApprovalPayload(),
                title: "Move this message to trash?",
                toolContext: "gmail · trash_message · user@example.com",
                message: "Gmail account confirmation",
              },
      });
    });
    context.mocks.api(
      mcpConnectorsContract.answerToolForm,
      ({ body, respond }) => {
        received.push(body);
        return respond(200, { message, refused: false });
      },
    );
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      sent.resolve(body);
      return respond(201, { threadId });
    });
    await setupPage({
      context,
      host: "app.okou.ai",
      path: memberConfirmationPath(
        requestId,
        threadId,
        source === "okou" ? grantTarget() : undefined,
      ),
    });
    const card = await screen.findByTestId("elicitation-action-card");
    const view = within(card);
    expect(preflights).toBe(0);
    if (source === "okou") {
      await view.findByText("Create a filter");
      click(await findEnabledButton("Allow and continue", card));
    } else {
      await view.findByText("Move this message to trash?");
      await view.findByText("gmail · trash_message · user@example.com");
      await view.findByText("Gmail account confirmation");
      click(view.getByText("Allow once"));
      click(await findEnabledButton("Submit", card));
    }
    expect((await sent.promise).prompt).toBe(message);
    expect(preflights).toBe(source === "okou" ? 1 : 0);
    expect(received).toStrictEqual([
      {
        requestId,
        threadId,
        token,
        ...(source === "okou" ? { grant: grantTarget() } : {}),
        answer: {
          action: "accept",
          content:
            source === "okou" ? { duration: "1h" } : { decision: "allow" },
        },
      },
    ]);
    if (source === "okou") {
      await view.findByText("Permissions updated");
    } else {
      await view.findByText("Permissions allowed");
    }
  },
);

test("dismissed verification leaves a member approval unanswered and ready to retry", async () => {
  const requestId = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  mockAuthorizationCallbackThread(context, threadId);
  mockElicitationReceipt(requestId);
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  verifySession.mockRejectedValueOnce(
    new ClerkRuntimeError("User cancelled attempted verification", {
      code: "reverification_cancelled",
    }),
  );
  const gate = context.mocks.deferred<void>();
  context.mocks.api(mcpConnectorsContract.toolForm, async ({ respond }) => {
    await gate.promise;
    return respond(200, {
      token: crypto.randomUUID(),
      source: "okou",
      payload: grantPayload(),
    });
  });
  const answers: unknown[] = [];
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body.answer);
      return respond(200, { message: "Resume " + requestId, refused: false });
    },
  );
  const messages: unknown[] = [];
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    messages.push(body.prompt);
    return respond(201, { threadId });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, threadId, grantTarget()),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  const duration = view.getByLabelText("Permission duration");
  click(duration);
  click(await screen.findByText("24 hours"));
  gate.resolve();
  const allow = await findEnabledButton("Allow and continue", card);
  expect(view.getByLabelText("Permission duration")).toBe(duration);
  expect(duration).toHaveTextContent("24 hours");
  click(allow);
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  const retry = await findEnabledButton("Allow and continue", card);
  expect(answers).toStrictEqual([]);
  expect(messages).toStrictEqual([]);

  click(retry);
  await view.findByText("Permissions updated");
  expect(verifySession).toHaveBeenCalledTimes(2);
  expect(answers).toStrictEqual([
    { action: "accept", content: { duration: "24h" } },
  ]);
  expect(messages).toStrictEqual(["Resume " + requestId]);
});

test("an interrupted Chat notification retries the saved approval without answering twice", async () => {
  const requestId = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  mockAuthorizationCallbackThread(context, threadId);
  mockElicitationReceipt(requestId);
  const message = "Resume " + requestId;
  const answers: unknown[] = [];
  const sends: CallbackReceipt[] = [];
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "provider",
      payload: googleApprovalPayload(),
    });
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body);
      return respond(200, { message, refused: false });
    },
  );
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sends.push(body);
    if (sends.length === 1) {
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Chat unavailable" },
      });
    }
    return respond(201, { threadId });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, threadId),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  click(await view.findByText("Allow once"));
  click(await findEnabledButton("Submit", card));
  await view.findByRole("alert");
  expect(queryButton("Decline to answer", card)).toBeNull();
  click(await findEnabledButton("Tell Okou I approved", card));
  await view.findByText("Permissions allowed");
  expect(answers).toHaveLength(1);
  expect(sends).toMatchObject([
    { prompt: message, clientEventId: requestId },
    { prompt: message, clientEventId: requestId },
  ]);
});

test("a lost approval response checks the saved decision before another submission", async () => {
  const requestId = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  mockAuthorizationCallbackThread(context, threadId);
  mockElicitationReceipt(requestId);
  const message = "Resume " + requestId;
  const sent = context.mocks.deferred<CallbackReceipt>();
  let writes = 0;
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    const payload = googleApprovalPayload();
    return writes
      ? respond(200, { payload, callback: { message, refused: false } })
      : respond(200, {
          payload,
          source: "provider",
          token: crypto.randomUUID(),
        });
  });
  context.mocks.api(mcpConnectorsContract.answerToolForm, ({ respond }) => {
    writes++;
    return respond(502, {
      error: { code: "BAD_GATEWAY", message: "Reply unavailable" },
    });
  });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.resolve(body);
    return respond(201, { threadId });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, threadId),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  click(await view.findByText("Allow once"));
  click(await findEnabledButton("Submit", card));
  await view.findByRole("alert");
  click(await findEnabledButton("Submit", card));
  const notify = await findEnabledButton("Tell Okou I approved", card);
  expect(writes).toBe(1);
  expect(sent.settled()).toBeFalsy();
  click(notify);
  await expect(sent.promise).resolves.toMatchObject({
    clientEventId: requestId,
    prompt: message,
  });
  await view.findByText("Permissions allowed");
});

test("reopening a saved refusal can notify Chat without showing an editable form", async () => {
  const requestId = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  const message = "Declined. Do not retry.";
  mockAuthorizationCallbackThread(context, threadId);
  mockElicitationReceipt(requestId);
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      payload: googleApprovalPayload(),
      callback: { message, refused: true },
    });
  });
  const sent = context.mocks.deferred<CallbackReceipt>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.resolve(body);
    return respond(201, { threadId });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, threadId),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const submit = await findEnabledButton("Tell Okou I declined", card);
  expect(sent.settled()).toBeFalsy();
  expect(queryButton("Submit", card)).toBeNull();
  click(submit);
  await expect(sent.promise).resolves.toMatchObject({
    clientEventId: requestId,
    prompt: message,
  });
  await within(card).findByText("Permission denied");
});

test("a concurrent answer with a queued notification needs no second decision or message", async () => {
  const requestId = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  mockAuthorizationCallbackThread(context, threadId);
  const receipt = context.mocks.deferred<boolean>();
  mockElicitationReceipt(requestId, receipt.promise);
  let writes = 0;
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    const payload = googleApprovalPayload();
    return writes
      ? respond(200, {
          payload,
          callback: { message: "Resume", refused: false },
        })
      : respond(200, {
          payload,
          source: "provider",
          token: crypto.randomUUID(),
        });
  });
  context.mocks.api(mcpConnectorsContract.answerToolForm, ({ respond }) => {
    writes++;
    return respond(409, {
      error: { code: "CONFLICT", message: "Confirmation was already answered" },
    });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, threadId),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  click(await within(card).findByText("Allow once"));
  click(await findEnabledButton("Submit", card));
  try {
    await expect(
      within(card).findByText("Tell Okou I approved"),
    ).resolves.toBeDisabled();
  } finally {
    receipt.resolve(true);
  }
  await within(card).findByText("Permissions allowed");
  expect(writes).toBe(1);
  expect(queryButton("Tell Okou I approved", card)).toBeNull();
});

test("reopening an already queued Chat notification keeps the tool decision submitted", async () => {
  const requestId = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  mockAuthorizationCallbackThread(context, threadId);
  mockElicitationReceipt(requestId, true);
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      payload: googleApprovalPayload(),
      callback: { message: "Resume " + requestId, refused: false },
    });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, threadId),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  await within(card).findByText("Permissions allowed");
  expect(queryButton("Tell Okou I approved", card)).toBeNull();
});

test("standalone multi-question forms keep all fields visible together", async () => {
  const requestId = crypto.randomUUID();
  const url = new URL(
    buildElicitationActionUrl({
      origin: ORIGIN,
      requestId,
      threadId: RUN_THREAD_ID,
      payload: {
        v: 1,
        message: "Choose an option and explain why.",
        requestedSchema: {
          type: "object",
          properties: {
            q1: { type: "string", title: "Layout", enum: ["Compact", "Full"] },
            q2: { type: "string", title: "Notes" },
          },
          required: ["q1", "q2"],
        },
      },
    }),
  );
  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  mockElicitationReceipt(requestId);
  await setupPage({
    context,
    host: "app.okou.ai",
    path: url.pathname + url.search,
    featureSwitches: { [FeatureSwitchKey.ChatForms]: true },
  });
  const card = await screen.findByTestId("elicitation-action-card");
  await findEnabledButton("Submit", card);
  expect(within(card).getByText("Compact")).toBeInTheDocument();
  expect(within(card).getByLabelText("Notes")).toBeInTheDocument();
  expect(queryButton("Next", card)).toBeNull();
});

test("standalone elicitation page renders interactive card with conversation link and submits", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = new URL(
    buildElicitationActionUrl({
      origin: ORIGIN,
      requestId,
      threadId: RUN_THREAD_ID,
      payload: googleApprovalPayload(),
    }),
  );

  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  mockElicitationReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.resolve(body);
    return respond(201, { threadId: RUN_THREAD_ID });
  });

  await setupPage({
    context,
    host: "app.okou.ai",
    path: `${actionUrl.pathname}${actionUrl.search}`,
  });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByText("Confirm Gmail draft send");
  expect(
    screen.queryByRole("region", { name: "Chat thread" }),
  ).not.toBeInTheDocument();
  const conversationLink = await findLink("Open conversation");
  expect(conversationLink).toHaveAttribute("href", `/chats/${RUN_THREAD_ID}`);

  click(view.getByText("Don't allow"));
  click(await findEnabledButton("Submit", card));

  const receipt = await sent.promise;
  expect(receipt.threadId).toBe(RUN_THREAD_ID);
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain('"decision":"deny"');
  await expectSubmitted(view);
  await expect(findLink("Open conversation")).resolves.toBe(conversationLink);
});

test("an inline form with a missing receipt cannot submit an answer", async () => {
  context.mocks.api(chatInputStatusContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Chat thread not found" },
    });
  });
  const url = new URL(
    buildElicitationActionUrl({
      origin: ORIGIN,
      requestId: crypto.randomUUID(),
      threadId: RUN_THREAD_ID,
      payload: googleApprovalPayload(),
    }),
  );
  await openChatWithAssistantText(url.href, () => {
    throw new Error("An unavailable card should not submit a response");
  });
  const card = await screen.findByTestId("elicitation-action-card");
  await within(card).findByText("Action unavailable");
  expect(queryAllByRoleFast("radio", card)).toHaveLength(0);
  expect(within(card).queryByRole("textbox")).toBeNull();
  expect(queryButton("Submit", card)).toBeNull();
  expect(queryButton("Decline to answer", card)).toBeNull();
  expect(queryButton("Cancel request", card)).toBeNull();
});

test("standalone elicitation page renders read-only answered state when request was already answered", async () => {
  const requestId = crypto.randomUUID();
  const payload = googleApprovalPayload();
  payload.requestedSchema.properties.decision = {
    type: "string",
    enum: ["allow", "deny"],
    default: "allow",
  };
  payload.requestedSchema.properties.notify = {
    type: "boolean",
    title: "Notify sender",
    default: true,
  };
  const actionUrl = new URL(
    buildElicitationActionUrl({
      origin: ORIGIN,
      requestId,
      threadId: RUN_THREAD_ID,
      payload,
    }),
  );

  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  mockElicitationReceipt(requestId, true);

  await setupPage({
    context,
    host: "app.okou.ai",
    path: `${actionUrl.pathname}${actionUrl.search}`,
  });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await expectSubmitted(view);
  const radios = queryAllByRoleFast("radio", card);
  expect(radios).toHaveLength(2);
  expect(
    radios.some((radio) => {
      return radio.getAttribute("aria-checked") === "true";
    }),
  ).toBeFalsy();
  expect(view.getByRole("checkbox", { name: "Notify sender" })).toHaveAttribute(
    "aria-checked",
    "false",
  );
  expect(queryButton("Submit", card)).toBeNull();
  expect(queryButton("Decline to answer", card)).toBeNull();
  expect(queryButton("Cancel request", card)).toBeNull();
});

test("standalone elicitation page renders not found when thread is unauthorized", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = new URL(
    buildElicitationActionUrl({
      origin: ORIGIN,
      requestId,
      threadId: RUN_THREAD_ID,
      payload: googleApprovalPayload(),
    }),
  );

  mockAuthorizationCallbackThread(context, RUN_THREAD_ID, () => {
    return false;
  });

  await setupPage({
    context,
    host: "app.okou.ai",
    path: `${actionUrl.pathname}${actionUrl.search}`,
  });

  await screen.findByText("That page isn't here.");
  expect(
    screen.queryByTestId("elicitation-action-card"),
  ).not.toBeInTheDocument();
});

test("standalone elicitation page renders not found for malformed payload", async () => {
  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);

  await setupPage({
    context,
    host: "app.okou.ai",
    path: `/elicitation/${crypto.randomUUID()}?payload=not-valid-base64&threadId=${RUN_THREAD_ID}`,
  });

  await screen.findByText("That page isn't here.");
  expect(
    screen.queryByTestId("elicitation-action-card"),
  ).not.toBeInTheDocument();
});

test("inline elicitation card keeps the same outer frame mounted across loading, ready, and submitted states", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: googleApprovalPayload(),
  });

  const receiptGate = context.mocks.deferred<void>();
  let initialReceiptRead = true;
  context.mocks.api(
    chatInputStatusContract.get,
    async ({ params, respond }) => {
      if (!initialReceiptRead) {
        return respond(500, { error: "Unexpected duplicate receipt read" });
      }
      initialReceiptRead = false;
      await receiptGate.promise;
      return respond(200, {
        threadId: params.threadId,
        eventId: params.eventId,
        status: "unavailable",
        input: null,
        replacement: null,
        runId: null,
        terminal: null,
      });
    },
  );

  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(actionUrl, (body) => {
    sent.resolve(body);
  });

  const frame = await screen.findByTestId("elicitation-action-card");
  const view = within(frame);
  expect(view.getByText("Confirm Gmail draft send")).toBeInTheDocument();
  expect(queryButton("Submit", frame)).toBeDisabled();

  receiptGate.resolve();
  const submitButton = await findEnabledButton("Submit", frame);
  expect(screen.getByTestId("elicitation-action-card")).toBe(frame);
  expect(view.queryByRole("status")).toBeNull();

  click(view.getByText("Allow once"));
  click(submitButton);
  await sent.promise;
  await expectSubmitted(view);
  expect(screen.getByTestId("elicitation-action-card")).toBe(frame);
});

test("duplicate inline confirmation-only elicitation cards share in-flight guard and synchronize submitted state", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      title: "Approve production deploy",
      source: "deploy-mcp",
      message: "Proceed with rolling out release 2026.12.07?",
      requestedSchema: {
        type: "object",
        properties: {},
      },
    },
  });

  mockElicitationReceipt(requestId, false);
  const sendGate = context.mocks.deferred<void>();
  const sentPayloads: CallbackReceipt[] = [];
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "elicitation-dup-msg",
        runId,
        seqId: 1,
        text: `${actionUrl}\n\nDuplicate reference:\n\n${actionUrl}`,
      }),
      completedEvent({ id: "elicitation-dup-done", runId, seqId: 2 }),
    ],
  });
  context.mocks.api(chatEventsContract.send, async ({ body, respond }) => {
    sentPayloads.push(body);
    await sendGate.promise;
    return respond(201, { threadId: RUN_THREAD_ID });
  });

  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });

  const cards = await screen.findAllByTestId("elicitation-action-card");
  expect(cards).toHaveLength(2);
  const firstCard = cards[0]!;
  const secondCard = cards[1]!;

  const secondSubmit = await findEnabledButton("Submit", secondCard);
  const firstDecline = await findEnabledButton("Decline", firstCard);

  click(secondSubmit);
  // Concurrent click on the sibling card while submit is in flight must be ignored.
  click(firstDecline);

  await expect
    .poll(() => {
      return sentPayloads.length;
    })
    .toBe(1);
  expect(queryButton("Decline", firstCard)).toBeDisabled();
  expect(queryButton("Cancel request", firstCard)).toBeDisabled();

  sendGate.resolve();

  await expectSubmitted(within(firstCard));
  await expectSubmitted(within(secondCard));
  expect(sentPayloads).toHaveLength(1);
  expect(sentPayloads[0]?.clientEventId).toBe(requestId);
  expect(sentPayloads[0]?.prompt).toContain('"action":"accept"');
  expect(sentPayloads[0]?.prompt).toContain('"content":{}');
});

test("inline elicitation card renders select dropdown for more than five options and avoids duplicate card label collisions", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      title: "Select target region",
      message: "Choose a deployment region and confirm.",
      requestedSchema: {
        type: "object",
        properties: {
          region: {
            type: "string",
            title: "Region",
            oneOf: [
              { const: "us-east-1", title: "US East (N. Virginia)" },
              { const: "us-west-2", title: "US West (Oregon)" },
              { const: "eu-west-1", title: "EU (Ireland)" },
              { const: "eu-central-1", title: "EU (Frankfurt)" },
              { const: "ap-northeast-1", title: "Asia Pacific (Tokyo)" },
              { const: "ap-southeast-1", title: "Asia Pacific (Singapore)" },
            ],
          },
          mode: {
            type: "string",
            title: "Rollout mode",
            enum: ["canary", "full"],
            enumNames: ["Canary 10%", "Full rollout"],
          },
        },
        required: ["region", "mode"],
      },
    },
  });

  mockElicitationReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(
    `${actionUrl}\n\nRepeated:\n\n${actionUrl}`,
    (body) => {
      sent.resolve(body);
    },
  );

  const card = await screen.findByTestId("elicitation-action-card");
  expect(card.closest("[data-chat-run-status-tail]")).toBeInTheDocument();
  expect(screen.getByText("Repeated:")).toBeInTheDocument();
  const view = within(card);
  expect(view.getByText("Select an option")).toBeInTheDocument();
  click(view.getByLabelText("Region"));
  click(await screen.findByText("Asia Pacific (Tokyo)"));
  await view.findByText("Canary 10%");
  click(await findEnabledButton("Back", card));
  expect(view.getByLabelText("Region")).toHaveTextContent(
    "Asia Pacific (Tokyo)",
  );
  click(await findEnabledButton("Next", card));
  click(view.getByText("Canary 10%"));
  expect(sent.settled()).toBeFalsy();
  click(await findEnabledButton("Submit", card));

  const receipt = await sent.promise;
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain('"region":"ap-northeast-1"');
  expect(receipt.prompt).toContain('"mode":"canary"');
  await screen.findByText("Asia Pacific (Tokyo)", { selector: "dd" });
  expect(
    screen.getByText("Canary 10%", { selector: "dd" }),
  ).toBeInTheDocument();
  expect(screen.queryByText(/ap-northeast-1/u)).toBeNull();
});

test("inline elicitation card recovers from initial receipt load failure, ignores IME Enter keyCode 229, and keeps fields mounted when answered", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: googleApprovalPayload(),
  });

  context.mocks.api(chatInputStatusContract.get, ({ respond }) => {
    return respond(500, { error: "Temporary failure" });
  });
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(actionUrl, (body) => {
    sent.resolve(body);
  });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByTestId("elicitation-action-card-error");

  click(view.getByText("Allow once"));
  const noteInput = view.getByLabelText("Optional note");
  await fill(noteInput, "恢复提交");
  // WebKit IME candidate confirmation fires Enter with keyCode 229 and isComposing=false.
  fireEvent.keyDown(noteInput, { key: "Enter", keyCode: 229 });
  expect(sent.settled()).toBeFalsy();

  click(await findEnabledButton("Submit", card));

  const receipt = await sent.promise;
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain('"decision":"allow"');
  expect(receipt.prompt).toContain('"note":"恢复提交"');

  await expectSubmitted(view);
  expect(view.getByLabelText("Optional note")).toBeDisabled();
  expect(queryButton("Submit", card)).toBeNull();
});

test("inline elicitation card skips receipt fetch when answered in loaded transcript and syncs live when answered in another tab", async () => {
  const alreadyAnsweredId = crypto.randomUUID();
  const alreadyAnsweredUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId: alreadyAnsweredId,
    threadId: RUN_THREAD_ID,
    payload: googleApprovalPayload(),
  });
  const pendingId = crypto.randomUUID();
  const pendingUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId: pendingId,
    threadId: RUN_THREAD_ID,
    payload: {
      v: 1,
      title: "Second approval",
      message: "Choose a deployment region and project.",
      requestedSchema: {
        type: "object",
        properties: {
          region: {
            type: "string",
            title: "Region",
            enum: ["Sydney", "Tokyo", "Paris", "London", "Seoul", "Dublin"],
            default: "Paris",
          },
          project: { type: "string", title: "Project" },
        },
        required: ["region", "project"],
      },
    },
  });

  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    if (params.eventId === alreadyAnsweredId) {
      return respond(500, {
        error: "Already-answered transcript card should not fetch receipt",
      });
    }
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "unavailable",
      input: null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  });

  const runId = crypto.randomUUID();
  const secondRunId = crypto.randomUUID();
  const events = [
    assistantEvent({
      id: "elicitation-sync-first",
      runId,
      seqId: 1,
      text: alreadyAnsweredUrl,
    }),
    completedEvent({ id: "elicitation-sync-done-1", runId, seqId: 2 }),
    promptEvent({
      id: alreadyAnsweredId,
      runId: secondRunId,
      seqId: 3,
      text: 'Submitted response for "Confirm Gmail draft send": Allow once.',
    }),
    assistantEvent({
      id: "elicitation-sync-second",
      runId: secondRunId,
      seqId: 4,
      text: pendingUrl,
    }),
    completedEvent({
      id: "elicitation-sync-done-2",
      runId: secondRunId,
      seqId: 5,
    }),
  ];
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: events,
  });

  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatForms]: true },
  });

  const cards = await screen.findAllByTestId("elicitation-action-card");
  expect(cards).toHaveLength(2);
  const firstCard = cards[0]!;
  const secondCard = cards[1]!;

  // First card is already answered in transcript -> rendered submitted with zero status fetch.
  await expectSubmitted(within(firstCard));
  expect(queryButton("Submit", firstCard)).toBeNull();
  const secondView = within(secondCard);
  click(await findEnabledButton("Next", secondCard));
  click(await findEnabledButton("Submit", secondCard));
  await expect(secondView.findByRole("alert")).resolves.toHaveTextContent(
    "This field is required",
  );
  click(await findEnabledButton("Back", secondCard));
  click(secondView.getByLabelText("Region"));
  await expect(screen.findByRole("listbox")).resolves.toBeInTheDocument();

  // Simulate submission from another tab (e.g. standalone /elicitation/:id) arriving over Ably.
  events.push(
    promptEvent({
      id: pendingId,
      seqId: 6,
      text: 'Submitted response for "Second approval": Region: Tokyo; Project: Portal.',
    }),
  );
  publishRunUpdate(RUN_THREAD_ID);

  await screen.findByText(/Region: Tokyo; Project: Portal/u);
  expect(screen.queryByRole("listbox")).toBeNull();
  const approval = within(screen.getByTestId("elicitation-action-card"));
  expect(approval.getByText("Confirm Gmail draft send")).toBeInTheDocument();
  await expectSubmitted(approval);
});

test.each([
  ["ALLOW_ONCE", "Allow once", false, true, "google-drive"],
  ["DENY_ONCE", "Don't allow", false, true, "google-drive"],
  ["DENY_ONCE", "Don't allow", false, false, "google-drive"],
  [
    "ALLOW_RESOURCE_ALWAYS",
    "Always allow this file",
    true,
    true,
    "google-drive",
  ],
  ["ALLOW_ONCE", "Allow once", false, false, "google-gmail-mcp"],
  ["DENY_ONCE", "Don't allow", false, false, "google-gmail-mcp"],
  [
    "ALLOW_TOOL_ALWAYS",
    "Always allow Okou to search email",
    true,
    false,
    "google-gmail-mcp",
  ],
] as const)(
  "Workspace approval submits only the provider choice %s (%s, persistent %s, enabled %s, source %s)",
  async (value, label, persistent, enabled, source) => {
    const requestId = crypto.randomUUID();
    const token = crypto.randomUUID();
    const threadId = RUN_THREAD_ID;
    mockAuthorizationCallbackThread(context, threadId);
    mockElicitationReceipt(requestId);
    const sent = context.mocks.deferred<CallbackReceipt>();
    const received: unknown[] = [];
    context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
      return respond(200, {
        token,
        source: "provider",
        payload: workspaceApprovalPayload(persistent, source),
      });
    });
    context.mocks.api(
      mcpConnectorsContract.answerToolForm,
      ({ body, respond }) => {
        received.push(body);
        return respond(200, {
          message: "Resume request",
          refused: value === "DENY_ONCE",
        });
      },
    );
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      sent.resolve(body);
      return respond(201, { threadId });
    });
    await setupPage({
      context,
      host: "app.okou.ai",
      path: memberConfirmationPath(requestId, threadId),
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: enabled },
    });
    const card = await screen.findByTestId("elicitation-action-card");
    const direct = enabled || source === "google-gmail-mcp";
    if (!direct) {
      await findEnabledButton("Decline to answer", card);
      click(within(card).getByText(label));
    } else if (persistent) {
      click(await within(card).findByLabelText("Permission scope"));
      click(await screen.findByText(label));
    }
    const action = !direct
      ? "Submit"
      : persistent
        ? "Allow and continue"
        : value === "DENY_ONCE"
          ? "Deny"
          : label;
    const button = await findEnabledButton(action, card);
    expect(within(card).queryAllByLabelText("Permission scope")).toHaveLength(
      direct && persistent ? 1 : 0,
    );
    click(button);
    await expect(sent.promise).resolves.toMatchObject({
      prompt: "Resume request",
      userMessage: {
        parts: [
          { type: "additional_info", text: "Resume request" },
          {
            type: "text",
            text:
              value === "DENY_ONCE"
                ? "I declined this request."
                : "I approved this request.",
          },
        ],
      },
    });
    expect(received).toStrictEqual([
      {
        requestId,
        threadId,
        token,
        answer: { action: "accept", content: { approval_choice: value } },
      },
    ]);
    await within(card).findByText(
      value === "DENY_ONCE" ? "Permission denied" : "Permissions allowed",
    );
  },
);

test.each([
  ["ALLOW_ONCE", "Allow once", false],
  ["DENY_ONCE", "Deny", true],
] as const)(
  "Workspace choice %s stays locked through save and notification, then retries only the notification",
  async (choice, label, refused) => {
    const requestId = crypto.randomUUID();
    const threadId = RUN_THREAD_ID;
    const token = crypto.randomUUID();
    const message = "Resume " + requestId;
    mockAuthorizationCallbackThread(context, threadId);
    mockElicitationReceipt(requestId);
    const answerGate = context.mocks.deferred<void>();
    const notificationGate = context.mocks.deferred<void>();
    const answerStarted = context.mocks.deferred<void>();
    const notificationStarted = context.mocks.deferred<void>();
    const answers: unknown[] = [];
    const notifications: CallbackReceipt[] = [];
    context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
      return respond(200, {
        token,
        source: "provider",
        payload: workspaceApprovalPayload(),
      });
    });
    context.mocks.api(
      mcpConnectorsContract.answerToolForm,
      async ({ body, respond }) => {
        answers.push(body);
        answerStarted.resolve();
        await answerGate.promise;
        return respond(200, { message, refused });
      },
    );
    context.mocks.api(chatEventsContract.send, async ({ body, respond }) => {
      notifications.push(body);
      if (notifications.length === 1) {
        notificationStarted.resolve();
        await notificationGate.promise;
        return respond(503, {
          error: { code: "SERVICE_UNAVAILABLE", message: "Chat unavailable" },
        });
      }
      return respond(201, { threadId });
    });
    await setupPage({
      context,
      host: "app.okou.ai",
      path: memberConfirmationPath(requestId, threadId),
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
    });
    const card = await screen.findByTestId("elicitation-action-card");
    const selected = await findEnabledButton(label, card);
    const other = await findEnabledButton(
      refused ? "Allow once" : "Deny",
      card,
    );
    click(selected);
    click(other);
    await answerStarted.promise;
    expect(selected).toHaveAttribute("aria-disabled", "true");
    expect(selected).toHaveAttribute("aria-busy", "true");
    expect(other).toBeDisabled();

    answerGate.resolve();
    await notificationStarted.promise;
    expect(selected).toHaveAttribute("aria-disabled", "true");
    expect(selected).toHaveAttribute("aria-busy", "true");
    expect(other).toBeDisabled();

    notificationGate.resolve();
    await expect(within(card).findByRole("alert")).resolves.toHaveTextContent(
      refused
        ? "Could not send the saved refusal to chat."
        : "Permissions allowed, but could not continue.",
    );
    click(await findEnabledButton("Retry", card));
    await within(card).findByText(
      refused ? "Permission denied" : "Permissions allowed",
    );
    expect(answers).toStrictEqual([
      {
        requestId,
        threadId,
        token,
        answer: { action: "accept", content: { approval_choice: choice } },
      },
    ]);
    const receipt = {
      clientEventId: requestId,
      prompt: message,
      userMessage: {
        parts: [
          { type: "additional_info", text: message },
          {
            type: "text",
            text: refused
              ? "I declined this request."
              : "I approved this request.",
          },
        ],
      },
    };
    expect(notifications).toMatchObject([receipt, receipt]);
  },
);

test.each([
  [
    "google-drive",
    "get_file",
    "ALLOW_RESOURCE_ALWAYS",
    "Always allow for these files",
    "Always allow access to these files",
  ],
  [
    "google-drive",
    "share",
    "ALLOW_RESOURCE_ALWAYS",
    "Always allow for these files",
    "Always allow for these files",
  ],
  [
    "google-calendar",
    "create_event",
    "ALLOW_AUDIENCE_ALWAYS",
    "Always allow for these recipients",
    "Always allow inviting these people only",
  ],
  [
    "google-calendar",
    "create_event",
    "ALLOW_AUDIENCE_ALWAYS",
    "Always allow for this team",
    "Always allow for this team",
  ],
] as const)(
  "Workspace approval for %s %s keeps the scope of %s %s",
  async (source, tool, value, original, label) => {
    const requestId = crypto.randomUUID();
    mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
    mockElicitationReceipt(requestId);
    context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
      return respond(200, {
        token: crypto.randomUUID(),
        source: "provider",
        payload: {
          v: 1,
          source,
          toolContext: [source, tool, "primary", "user@example.com"].join(
            " · ",
          ),
          message: "Review the requested permission.",
          requestedSchema: {
            type: "object",
            properties: {
              approval_choice: {
                type: "string",
                title: "Allow access?",
                enum: ["ALLOW_ONCE", value, "DENY_ONCE"],
                enumNames: ["Allow once", original, "Don't allow"],
              },
            },
            required: ["approval_choice"],
          },
        },
      });
    });
    await setupPage({
      context,
      host: "app.okou.ai",
      path: memberConfirmationPath(requestId, RUN_THREAD_ID),
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
    });
    const card = await screen.findByTestId("elicitation-action-card");
    click(await within(card).findByLabelText("Permission scope"));
    const list = within(await screen.findByRole("listbox"));
    expect(list.getByText(label)).toBeInTheDocument();
  },
);

const longRecipient =
  "international-accounts-payable-team@enterprise.example.com";
const attachments = [
  "Report To: 2026-12-24_international-reconciliation-with-supplementary-invoices.pdf",
  "会計報告_第4四半期_追加の明細と決済記録_final-version.xlsx",
] as const;
const snippet =
  'Merci 你好 مرحبا **To:** [review](https://example.org) <a href="https://example.org">open</a> **"plain text"**';
const trashMessage = [
  "**From:** Sender <sender@example.com>",
  `**To:** ${longRecipient}`,
  String.raw`**Subject:** \[Q4\] Budget \(改訂\) Message: update`,
  `**Snippet:** ${snippet}`,
].join("\n");
const forwardMessage = `To: ${longRecipient} Subject: [Invoice\\] Change To: München Attachments: ${attachments.join(", ")}`;

async function openGmailApproval(
  tool: "trash_message" | "forward",
  remediation: boolean,
) {
  const requestId = crypto.randomUUID();
  const answers: unknown[] = [];
  const payload = workspaceApprovalPayload(false, "google-gmail-mcp");
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "provider",
      payload: {
        ...payload,
        source: tool === "forward" ? "gmail" : "google-gmail-mcp",
        toolContext: `google-gmail-mcp · ${tool} · primary · user@example.com`,
        message: tool === "forward" ? forwardMessage : trashMessage,
        requestedSchema: {
          ...payload.requestedSchema,
          properties: {
            approval_choice: {
              type: "string",
              title: `Allow Okou to use ${tool}?`,
              enum: ["ALLOW_ONCE", "DENY_ONCE"],
              enumNames: ["Allow once", "Don't allow"],
            },
          },
        },
      },
    });
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      answers.push(body.answer);
      const refused =
        body.answer.action === "accept" &&
        body.answer.content?.approval_choice === "DENY_ONCE";
      const message = toolCallbackMessage(
        { slug: "google-gmail-mcp", toolName: tool },
        requestId,
        refused,
      );
      return respond(200, { message, refused });
    },
  );
  await openChatWithAssistantText(
    memberConfirmationUrl(requestId, RUN_THREAD_ID),
    undefined,
    true,
    remediation,
  );
  const card = await screen.findByTestId("elicitation-action-card");
  return { card, answers };
}

test("Gmail Trash separates provider labels and leaves the multilingual snippet inert", async () => {
  const { card, answers } = await openGmailApproval("trash_message", true);
  expect(card).toHaveTextContent(
    "Move to Trash · [Q4] Budget (改訂) Message: update",
  );
  click(await findEnabledButton("View permission details", card));
  const dialog = await screen.findByRole("dialog");
  const view = within(dialog);
  expect(view.getByText("From")).toBeInTheDocument();
  expect(view.getByText("Sender <sender@example.com>")).toBeInTheDocument();
  expect(view.getByText("To")).toBeInTheDocument();
  expect(view.getByText(longRecipient)).toBeInTheDocument();
  expect(view.getByText("Subject")).toBeInTheDocument();
  expect(
    view.getByText("[Q4] Budget (改訂) Message: update"),
  ).toBeInTheDocument();
  expect(view.getByText(snippet)).toBeInTheDocument();
  expect(queryAllByRoleFast("link", dialog)).toHaveLength(0);
  await userEvent.keyboard("{Escape}");
  click(await findEnabledButton("Deny", card));
  await within(card).findByText("Permission denied");
  expect(answers).toStrictEqual([
    { action: "accept", content: { approval_choice: "DENY_ONCE" } },
  ]);
});

test("Gmail retains the provider's original preview with remediation off", async () => {
  const { card } = await openGmailApproval("trash_message", false);
  expect(card).toHaveTextContent("Move an email to Trash");
  click(await findEnabledButton("View permission details", card));
  await expect(screen.findByRole("dialog")).resolves.toHaveTextContent(
    String.raw`**Subject:** \[Q4\] Budget`,
  );
});

test("a forward keeps the existing permission receipt with remediation off", async () => {
  const { card, answers } = await openGmailApproval("forward", false);
  click(await findEnabledButton("Review permissions", card));
  const dialog = await screen.findByRole("dialog");
  click(await within(dialog).findByText("Allow once"));
  expect(answers).toHaveLength(0);
  click(await findEnabledButton("Submit", dialog));
  await within(card).findByText("Permissions allowed");
});

test("a forward keeps both attachment names available before and after authorization", async () => {
  const { card, answers } = await openGmailApproval("forward", true);
  expect(card).toHaveTextContent(
    "Forward email · [Invoice] Change To: München",
  );
  click(await findEnabledButton("View permission details", card));
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByText(longRecipient)).toBeInTheDocument();
  expect(within(dialog).getByText("To")).toBeInTheDocument();
  expect(
    within(dialog).getByText("[Invoice] Change To: München"),
  ).toBeInTheDocument();
  expect(within(dialog).getByText("Attachments")).toBeInTheDocument();
  expect(within(dialog).getByText(attachments.join(", "))).toBeInTheDocument();
  await userEvent.keyboard("{Escape}");
  expect(answers).toHaveLength(0);
  click(await findEnabledButton("Allow once", card));
  await within(card).findByText("Forwarding authorized");
  expect(answers).toStrictEqual([
    { action: "accept", content: { approval_choice: "ALLOW_ONCE" } },
  ]);
  click(await findEnabledButton("View permission details", card));
  await expect(screen.findByRole("dialog")).resolves.toHaveTextContent(
    attachments.join(", "),
  );
});

test("submits Google's recipient-specific choice for a native Gmail forward", async () => {
  const requestId = crypto.randomUUID();
  const token = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  mockAuthorizationCallbackThread(context, threadId);
  mockElicitationReceipt(requestId);
  const sent = context.mocks.deferred<CallbackReceipt>();
  const received: unknown[] = [];
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token,
      source: "provider",
      payload: {
        v: 1,
        source: "gmail",
        toolContext: "google-gmail-mcp · forward · primary · user@example.com",
        message: "Forward the invoice to finance@example.com?",
        requestedSchema: {
          type: "object",
          properties: {
            approval_choice: {
              type: "string",
              title: "Allow forwarding?",
              enum: ["ALLOW_ONCE", "ALLOW_AUDIENCE_ALWAYS", "DENY_ONCE"],
              enumNames: [
                "Allow once",
                "Always allow for this recipient",
                "Don't allow",
              ],
            },
          },
          required: ["approval_choice"],
        },
      },
    });
  });
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ body, respond }) => {
      received.push(body);
      return respond(200, { message: "Resume forward", refused: false });
    },
  );
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.resolve(body);
    return respond(201, { threadId });
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, threadId),
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const scope = await within(card).findByLabelText("Permission scope");
  expect(card).toHaveTextContent("Forward the invoice to finance@example.com?");
  click(scope);
  click(
    await screen.findByText("Always allow forwarding to this recipient only"),
  );
  expect(scope).toHaveTextContent(
    "Always allow forwarding to this recipient only",
  );
  click(await findEnabledButton("Allow and continue", card));
  expect((await sent.promise).prompt).toBe("Resume forward");
  expect(received).toStrictEqual([
    {
      requestId,
      threadId,
      token,
      answer: {
        action: "accept",
        content: { approval_choice: "ALLOW_AUDIENCE_ALWAYS" },
      },
    },
  ]);
  await within(card).findByText("Forwarding authorized");
});
