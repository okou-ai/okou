import {
  chatActionsContract,
  type ChatActionDecision,
} from "@okouai/api-contracts/contracts/chat-actions";
import { mockReview, reviewView, reviewId } from "./chat-action-fixture.ts";
import {
  chatWithActions,
  actionLink,
  approvalCard,
  standalone,
} from "./approval-story.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import {
  buildElicitationActionUrl,
  type McpElicitationPayload,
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
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findEnabledButton,
  promptEvent,
  publishRunUpdate,
  queryButton,
  RUN_PATH,
  RUN_THREAD_ID,
  sendText,
} from "./chat-run-test-fixtures.ts";
import {
  type CallbackReceipt,
  createElicitationActionCardHelpers,
  grantPayload,
  grantTarget,
  toolReview,
  ORIGIN,
} from "./elicitation-action-card-test-helpers.ts";

const context = testContext();
const { mockElicitationReceipt, openChatWithAssistantText } =
  createElicitationActionCardHelpers(context);

async function expectSubmitted(view: ReturnType<typeof within>) {
  await expect(view.findByRole("status")).resolves.toHaveTextContent(
    "Response submitted",
  );
}

function questionPayload(): McpElicitationPayload {
  return {
    v: 1,
    title: "Pick a region",
    source: "project",
    message: "Choose your preferred location.",
    requestedSchema: {
      type: "object",
      properties: {
        decision: {
          type: "string",
          title: "Decision",
          enum: ["allow", "deny"],
          enumNames: ["Tokyo", "Seoul"],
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
  const notify = view.getByText("Notify team");
  const user = userEvent.setup({ delay: null });
  await user.pointer([
    { target: notify, offset: 0, keys: "[MouseLeft>]" },
    { target: notify, offset: 6 },
    "[/MouseLeft]",
  ]);
  expect((await user.copy())?.getData("text/plain")).toBe("Notify");
  expect(view.getByRole("checkbox", { name: "Notify team" })).not.toBeChecked();
  await user.click(notify);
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

test("standalone elicitation page renders not found when thread is unauthorized", async () => {
  const requestId = crypto.randomUUID();
  const actionUrl = new URL(
    buildElicitationActionUrl({
      origin: ORIGIN,
      requestId,
      threadId: RUN_THREAD_ID,
      payload: questionPayload(),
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
    payload: questionPayload(),
  });

  context.mocks.api(chatInputStatusContract.get, ({ respond }) => {
    return respond(500, { error: "Temporary failure" });
  });
  const sent = context.mocks.deferred<CallbackReceipt>();
  await openChatWithAssistantText(
    actionUrl,
    (body) => {
      sent.resolve(body);
    },
    false,
  );

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByTestId("elicitation-action-card-error");

  click(view.getByText("Tokyo"));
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

test("a saved approval stays read only while the next ordinary question syncs an answer from another tab", async () => {
  const alreadyAnsweredId = crypto.randomUUID();
  const alreadyAnsweredUrl =
    ORIGIN +
    mockReview(
      context,
      {
        actionType: "mcp.elicitation",
        arguments: {
          elicitationId: alreadyAnsweredId,
          payload: googleApprovalPayload(),
        },
      },
      reviewId,
      { threadId: RUN_THREAD_ID, status: "approved", continued: true },
    );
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
      text: "The previous request is complete.",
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

  const firstCard = await screen.findByTestId("chat-action-card");
  const secondCard = await screen.findByTestId("elicitation-action-card");
  await within(firstCard).findByText("Approved · Task queued");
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
  expect(screen.queryByTestId("elicitation-action-card")).toBeNull();
  expect(firstCard).toHaveTextContent("Approved · Task queued");
});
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

function formReview() {
  const requestId = crypto.randomUUID();
  const view = reviewView(
    {
      actionType: "mcp.elicitation",
      arguments: { elicitationId: requestId, payload: googleApprovalPayload() },
    },
    reviewId,
    { threadId: RUN_THREAD_ID },
  );
  const path = mockReview(context, view.request, reviewId, view);
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.decide, ({ params, body, respond }) => {
    expect(params.actionId).toBe(reviewId);
    writes.push(body);
    const approved =
      body.choice === "respond" && body.answer.action === "accept";
    return respond(200, {
      ...view,
      status: approved ? "approved" : "denied",
      continued: true,
    });
  });
  return { path, writes };
}

test("the confirmation validates required fields and sends only the final answer and Unicode note", async () => {
  const { path, writes } = formReview();
  await standalone(context, path);
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await view.findByText("Confirm Gmail draft send");
  click(await findEnabledButton("Submit", card));
  await view.findByText("This field is required");
  expect(writes).toStrictEqual([]);
  click(view.getByText("Don't allow"));
  click(view.getByText("Allow once"));
  const note = view.getByLabelText("Optional note");
  await fill(note, "已确认发送");
  fireEvent.keyDown(note, { key: "Enter", keyCode: 229 });
  expect(writes).toStrictEqual([]);
  click(await findEnabledButton("Submit", card));
  await expectSubmitted(view);
  expect(writes).toStrictEqual([
    {
      choice: "respond",
      answer: {
        action: "accept",
        content: { decision: "allow", note: "已确认发送" },
      },
    },
  ]);
  expect(queryButton("Submit", card)).toBeNull();
});

test.each([
  ["Cancel request", "cancel"],
  ["Decline to answer", "decline"],
])("%s bypasses validation and sends no draft", async (label, action) => {
  const { path, writes } = formReview();
  await standalone(context, path);
  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  await fill(view.getByLabelText("Optional note"), "unsaved");
  click(await findEnabledButton("Submit", card));
  await view.findByText("This field is required");
  click(await findEnabledButton(label, card));
  await expectSubmitted(view);
  expect(writes).toStrictEqual([{ choice: "respond", answer: { action } }]);
});

test("chat renders only the issued review link and never loads the protected tool payload", async () => {
  const review = toolReview(
    context,
    crypto.randomUUID(),
    RUN_THREAD_ID,
    grantTarget(),
  );
  let reads = 0;
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    reads++;
    return respond(200, {
      source: "okou",
      token: crypto.randomUUID(),
      payload: grantPayload(),
    });
  });
  const url = "https://app.okou.ai" + review.path;
  await chatWithActions(context, "[Request access](" + url + ")");
  const card = await approvalCard("Review requested");
  expect(card.getByText("Review").closest("a")).toHaveAttribute("href", url);
  expect(reads).toBe(0);
  expect(review.answers).toStrictEqual([]);
});
test.each(["missing", "mismatch"] as const)(
  "a %s member grant cannot be approved",
  async (scenario) => {
    const review = toolReview(
      context,
      crypto.randomUUID(),
      RUN_THREAD_ID,
      grantTarget(),
    );
    context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
      if (scenario === "missing") {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Private details" },
        });
      }
      return respond(200, {
        source: "okou",
        token: crypto.randomUUID(),
        payload: {
          ...grantPayload(),
          grant: { ...grantTarget(), toolName: "delete_message" },
        },
      });
    });
    await standalone(context, review.path);
    await screen.findByText("Action unavailable");
    expect(screen.queryByText("Private details")).toBeNull();
    expect(screen.queryByText(/Allow for/i)).toBeNull();
    expect(review.answers).toStrictEqual([]);
  },
);
test("dismissing verification leaves a grant unanswered and explicit retry uses the authenticated token", async () => {
  const review = toolReview(
    context,
    crypto.randomUUID(),
    RUN_THREAD_ID,
    grantTarget(),
  );
  const token = crypto.randomUUID();
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, { source: "okou", token, payload: grantPayload() });
  });
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  verifySession.mockRejectedValueOnce(
    new ClerkRuntimeError("User cancelled attempted verification", {
      code: "reverification_cancelled",
    }),
  );
  await standalone(context, review.path);
  const card = await screen.findByTestId("elicitation-action-card");
  click(await findEnabledButton("More options", card));
  click(await screen.findByText("7 days"));
  expect(review.answers).toStrictEqual([]);
  click(await findEnabledButton("Allow for 7 days", card));
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  const retry = await findEnabledButton("Allow for 7 days", card);
  expect(review.answers).toStrictEqual([]);
  click(retry);
  await within(card).findByText("Allowed");
  expect(review.answers).toStrictEqual([
    {
      choice: "respond",
      token,
      answer: { action: "accept", content: { duration: "7d" } },
    },
  ]);
});

test("an answered tool action cannot be replaced by a message pretending to request a new confirmation", async () => {
  const requestId = crypto.randomUUID();
  mockReview(
    context,
    {
      actionType: "mcp.elicitation",
      arguments: {
        elicitationId: requestId,
        payload: { v: 1, confirmation: "member", grant: grantTarget() },
      },
    },
    reviewId,
    { status: "denied", threadId: RUN_THREAD_ID, continued: true },
  );
  await chatWithActions(context, "[Approved](" + actionLink + ")");
  const card = await approvalCard("Review requested");
  expect(card.getByText("Denied · Task queued")).toBeInTheDocument();
  expect(card.queryByText("Review")).toBeNull();
});
