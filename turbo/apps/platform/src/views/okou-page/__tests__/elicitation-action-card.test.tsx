import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  buildElicitationActionUrl,
  type McpElicitationPayload,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { screen, within } from "@testing-library/react";
import { expect, test } from "vitest";

import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { mockAuthorizationCallbackThread } from "./authorization-callback-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findEnabledButton,
  findLink,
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

function mockElicitationReceipt(requestId: string, answered = false) {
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
  onSendRequest?: (body: CallbackReceipt) => void,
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
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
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
  expect(view.getByText("google-workspace")).toBeVisible();
  expect(view.getByText("Don't allow")).toBeVisible();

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

  await view.findByText("Response submitted");
  expect(queryButton("Submit", card)).toBeNull();
});

test("inline elicitation card submits decline intent without requiring form inputs", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = buildElicitationActionUrl({
    origin: ORIGIN,
    requestId,
    threadId: RUN_THREAD_ID,
    payload: googleApprovalPayload(),
  });

  mockElicitationReceipt(requestId, false);
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(actionUrl, (body) => {
    sent.resolve(body);
  });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByText("Confirm Gmail draft send");

  click(await findEnabledButton("Decline", card));

  const receipt = await sent.promise;
  expect(receipt.threadId).toBe(RUN_THREAD_ID);
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain(`"elicitationId":"${requestId}"`);
  expect(receipt.prompt).toContain('"action":"decline"');

  await view.findByText("Request declined");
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

  await fill(view.getByLabelText(/Max retries/), "9");
  click(await findEnabledButton("Submit", card));
  await view.findByText("Must be at most 5");
  await view.findByText("Select at least 1");
  expect(sent.settled()).toBeFalsy();

  await fill(view.getByLabelText(/Max retries/), "3");
  click(view.getByText("Web app"));
  click(view.getByText("Notify team"));
  click(await findEnabledButton("Submit", card));

  const receipt = await sent.promise;
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain('"targets":["web"]');
  expect(receipt.prompt).toContain('"retries":3');
  expect(receipt.prompt).toContain('"notify":true');
  await view.findByText("Response submitted");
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
  await expect(findLink("Open conversation")).resolves.toHaveAttribute(
    "href",
    `/chats/${RUN_THREAD_ID}`,
  );

  click(view.getByText("Don't allow"));
  click(await findEnabledButton("Submit", card));

  const receipt = await sent.promise;
  expect(receipt.threadId).toBe(RUN_THREAD_ID);
  expect(receipt.clientEventId).toBe(requestId);
  expect(receipt.prompt).toContain('"decision":"deny"');
  await view.findByText("Response submitted");
  await expect(findLink("Open conversation")).resolves.toHaveAttribute(
    "href",
    `/chats/${RUN_THREAD_ID}`,
  );
});

test("standalone elicitation page renders read-only answered state when request was already answered", async () => {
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
  mockElicitationReceipt(requestId, true);

  await setupPage({
    context,
    host: "app.okou.ai",
    path: `${actionUrl.pathname}${actionUrl.search}`,
  });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByText("Response submitted");
  expect(queryButton("Submit", card)).toBeNull();
  expect(queryButton("Decline", card)).toBeNull();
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
  let answered = false;
  context.mocks.api(
    chatInputStatusContract.get,
    async ({ params, respond }) => {
      await receiptGate.promise;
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

  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(actionUrl, (body) => {
    answered = true;
    sent.resolve(body);
  });

  const frame = await screen.findByTestId("elicitation-action-card");
  const view = within(frame);
  expect(view.getByText("Confirm Gmail draft send")).toBeVisible();
  expect(queryButton("Submit", frame)).toBeDisabled();

  receiptGate.resolve();
  const submitButton = await findEnabledButton("Submit", frame);
  expect(screen.getByTestId("elicitation-action-card")).toBe(frame);

  click(view.getByText("Allow once"));
  click(submitButton);
  await sent.promise;
  await view.findByText("Response submitted");
  expect(screen.getByTestId("elicitation-action-card")).toBe(frame);
});
