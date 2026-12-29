import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { connectorPermissionsResponse } from "../../../__tests__/connector-permissions.ts";
import { mockNow } from "../../../lib/time.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import {
  mcpConnectorsContract,
  type ToolAnswer,
  type ToolConfirmation,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import {
  chatEventsContract,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { toolCallbackMessage } from "@okouai/api-contracts/validators/mcp-elicitation";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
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
  promptEvent,
  queryButton,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import {
  type CallbackReceipt,
  createElicitationActionCardHelpers,
  grantPayload,
  grantTarget,
  memberConfirmationPath,
  memberConfirmationUrl,
} from "./elicitation-action-card-test-helpers.ts";

const context = testContext();
const { mockElicitationReceipt, openChatWithAssistantText } =
  createElicitationActionCardHelpers(context);

function workspaceApprovalPayload(
  persistent = false,
  source:
    | "google-drive"
    | "google-workspace-drive-mcp"
    | "google-workspace-slides-mcp"
    | "google-workspace-docs-mcp"
    | "google-workspace-sheets-mcp"
    | "google-gmail-mcp" = "google-drive",
  defaultChoice?: string,
): ToolConfirmation["payload"] {
  const gmail = source === "google-gmail-mcp";
  const actions = {
    "google-drive": [
      "share",
      "drive",
      "Share launch plan with team@example.com?",
      "Share file?",
    ],
    "google-workspace-drive-mcp": [
      "share_file",
      "drive",
      "Share launch plan with team@example.com?",
      "Share file?",
    ],
    "google-workspace-slides-mcp": [
      "update_presentation",
      "slides",
      "Update the launch plan presentation?",
      "Update presentation?",
    ],
    "google-workspace-docs-mcp": [
      "update_doc",
      "docs",
      "Edit the launch document?",
      "Update document?",
    ],
    "google-workspace-sheets-mcp": [
      "get_values",
      "sheets",
      "Read this range?",
      "Read cells?",
    ],
    "google-gmail-mcp": [
      "search_threads",
      "primary",
      "Allow searching your inbox for the launch plan?",
      "Search your inbox?",
    ],
  } as const;
  const [tool, server, message, title] = actions[source];
  return {
    v: 1,
    source,
    toolContext: `${source} · ${tool} · ${server} · user@example.com`,
    message,
    requestedSchema: {
      type: "object",
      properties: {
        approval_choice: {
          type: "string",
          title,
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

function mockPendingGrant() {
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "okou",
      payload: grantPayload(),
    });
  });
}

test("selecting a duration waits for Allow before answering copies of the same tool request", async () => {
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
  const copy = within(cards[2]!);
  await findEnabledButton("Allow for 1 hour", cards[0]!);
  await findEnabledButton("Allow for 1 hour", cards[1]!);
  const group = within(cards[0]!).getByRole("group", {
    name: "Review permissions",
  });
  expect(queryButton("Deny", group)).toBeEnabled();
  click(await findEnabledButton("More options", group));
  const week = await screen.findByText("7 days");
  expect(answers).toStrictEqual([]);
  expect(messages).toStrictEqual([]);

  click(week);
  expect(answers).toStrictEqual([]);
  click(await findEnabledButton("Allow for 7 days", group));
  await copy.findByText("Allowed");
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
  await expect(
    findEnabledButton("Allow for 1 hour", cards[1]!),
  ).resolves.toBeEnabled();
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
  await view.findByText("Allow this MCP tool in Gmail?");
  expect(view.getByText("Create email drafts")).toBeInTheDocument();
  expect(view.getByText("All your accounts and chats")).toBeInTheDocument();
  const details = await within(card).findByLabelText("View permission details");
  click(details);
  const popover = await screen.findByRole("dialog");
  expect(popover).toHaveTextContent("Create email drafts");
  expect(popover).toHaveTextContent(
    "This covers every action with this name across all your accounts and chats in this workspace.",
  );
  expect(popover).not.toHaveTextContent("google-gmail-mcp");
  expect(popover).not.toHaveTextContent("create_draft");
  await userEvent.keyboard("{Escape}");
  click(await findEnabledButton("More options", card));
  click(await screen.findByText("24 hours"));
  expect(answers).toStrictEqual([]);
  click(await findEnabledButton("Allow for 24 hours", card));
  await view.findByText("Allowed");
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
  ["allow", "Allowed"],
  ["refuse", "Denied"],
  ["mismatch", "Request answered"],
] as const;

test.each(grantReceipts)(
  "a consumed grant uses the matching saved receipt on reopen (%s)",
  async (choice, label) => {
    const { card } = await reopenGrantReceipt(choice, "plain");
    await within(card).findByText(label);
    expect(queryButton("Allow for 1 hour", card)).toBeNull();
    expect(queryButton("More options", card)).toBeNull();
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
    expect(queryButton("Allow for 1 hour", card)).toBeNull();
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
    summary:
      "Allow Okou to read this conversation?Re: The agents need feedback · user@example.com",
    explanation:
      'Okou wants to read "Re: The agents need feedback" from an external user.',
  },
  {
    tool: "search_threads",
    title: "Allow okou-cli to use search_threads?",
    message:
      'To answer your request, this agent needs permission to read **3 external items**: **"Budget, Q1"**, **"Updates"**, **"Updates"**. Do you want to allow this?',
    summary:
      "Allow Okou to search your emails?External results (3) · user@example.com",
    explanation:
      'Okou needs permission to read 3 external items: "Budget, Q1", "Updates", "Updates".',
  },
  {
    tool: "get_message",
    title: "Allow Okou to use get_message for this email?",
    message:
      "The agents need permission under the external sharing policy. Do you want to allow this?",
    summary: "Allow Okou to read this email?Gmail · user@example.com",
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
      undefined,
      true,
      true,
    );
    const card = await screen.findByTestId("elicitation-action-card");
    const details = await within(card).findByLabelText(
      "View permission details",
    );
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
    undefined,
    true,
    true,
  );
  const card = await screen.findByTestId("elicitation-action-card");
  const more = await findEnabledButton("More options", card);
  expect(card).toHaveTextContent(
    "Allow Okou to read this email?Re: Proposal · user@example.com",
  );
  expect(queryButton("Review permissions", card)).toBeNull();
  const showDetails = (
    await within(card).findByLabelText("View permission details")
  ).closest("button")!;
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
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(showDetails).toHaveFocus();
  });
  more.focus();
  await userEvent.keyboard("{Enter}");
  const menu = await screen.findByRole("menu");
  expect(
    queryAllByRoleFast("menuitem", menu).map((item) => {
      return item.textContent;
    }),
  ).toStrictEqual([
    "Always allow for this email",
    "Always allow Okou to read individual emails",
  ]);
  expect(within(menu).getByText(/Expires after 90 days/u)).toBeInTheDocument();
  // Looking at the broader permissions answers nothing.
  await userEvent.keyboard("{ArrowDown}{Escape}");
  await waitFor(() => {
    expect(more).toHaveFocus();
  });
  await expect(findEnabledButton("Allow once", card)).resolves.toBeEnabled();
  click(await findEnabledButton("Deny", card));
  await within(card).findByText("Denied");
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
  click(await findEnabledButton("Deny", mainCard));
  await within(mainCard).findByRole("alert");
  await findEnabledButton("Allow for 1 hour", sideCard);

  click(await findEnabledButton("Retry", mainCard));
  await findEnabledButton("Allow for 1 hour", mainCard);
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
  expect(queryButton("Allow for 1 hour", card)).toBeNull();
  click(await findEnabledButton("Retry", card));
  click(await findEnabledButton("Tell Okou I declined", card));
  await within(card).findByText("Denied");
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
  click(await findEnabledButton("Allow for 1 hour", card));
  await within(card).findByText("Permissions allowed, but could not continue.");
  expect(queryButton("Deny", card)).toBeNull();
  click(await findEnabledButton("Retry", card));
  await within(card).findByText("Allowed");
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
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
      context,
      host: "app.okou.ai",
      path: memberConfirmationPath(requestId, RUN_THREAD_ID),
    });
    const card = await screen.findByTestId("elicitation-action-card");
    const view = within(card);
    click(await findEnabledButton("More options", card));
    const list = within(await screen.findByRole("menu"));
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
  ["trash_message", "Move to Trash"],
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
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
    context,
    host: "app.okou.ai",
    path: memberConfirmationPath(requestId, RUN_THREAD_ID),
  });
  const card = await screen.findByTestId("elicitation-action-card");
  await findEnabledButton("Allow once", card);
  await findEnabledButton("Deny", card);
  expect(within(card).getByText(title)).toBeInTheDocument();
  expect(queryButton("More options", card)).toBeNull();
});

test("allowing one Gmail request once leaves the other request unanswered", async () => {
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
    undefined,
    true,
    true,
  );
  const cards = await screen.findAllByTestId("elicitation-action-card");
  expect(cards).toHaveLength(2);
  const first = within(cards[0]!);
  const second = within(cards[1]!);
  await findEnabledButton("Allow once", cards[0]!);
  const group = first.getByRole("group", { name: "Review permissions" });
  expect(queryButton("Deny", group)).toBeEnabled();
  expect(queryButton("Allow once", group)).toBeEnabled();
  expect(queryButton("Allow once", cards[1]!)).toBeNull();

  secondForm.resolve();
  click(await findEnabledButton("Allow once", cards[1]!));
  await second.findByText("Allowed");
  expect(answers).toMatchObject([
    {
      requestId: secondId,
      answer: { action: "accept", content: { approval_choice: "ALLOW_ONCE" } },
    },
  ]);
  expect(first.queryByText("Allowed")).toBeNull();
  await expect(
    findEnabledButton("Allow once", cards[0]!),
  ).resolves.toBeEnabled();
});

test("a Gmail confirmation retries a failed read and submits a broader permission as soon as it is picked", async () => {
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
    true,
    true,
  );
  const card = await screen.findByTestId("elicitation-action-card");
  expect(within(card).getByRole("status")).toHaveAttribute("aria-busy", "true");
  firstRead.resolve();
  click(await findEnabledButton("Retry", card));
  await within(card).findByText("Allow Okou to search your emails?");
  expect(card).toHaveTextContent("user@example.com");
  click(await within(card).findByLabelText("View permission details"));
  await screen.findByText(
    "Your organization requires approval before Okou can read these emails.",
  );
  await userEvent.keyboard("{Escape}");
  click(await findEnabledButton("More options", card));
  const choice = await screen.findByText("Always allow Okou to search email");
  expect(answers).toStrictEqual([]);
  click(choice);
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
  await within(card).findByText("Allowed");
});

test.each([
  ["ALLOW_ONCE", "Allow once", false, true, "google-drive"],
  ["ALLOW_ONCE", "Allow once", false, true, "google-workspace-drive-mcp"],
  ["ALLOW_ONCE", "Allow once", false, true, "google-workspace-slides-mcp"],
  ["ALLOW_ONCE", "Allow once", false, true, "google-workspace-docs-mcp"],
  ["DENY_ONCE", "Don't allow", false, false, "google-workspace-docs-mcp"],
  [
    "ALLOW_RESOURCE_ALWAYS",
    "Always allow this file",
    true,
    true,
    "google-workspace-sheets-mcp",
  ],
  ["DENY_ONCE", "Don't allow", false, false, "google-workspace-sheets-mcp"],
  ["DENY_ONCE", "Don't allow", false, false, "google-workspace-slides-mcp"],
  ["DENY_ONCE", "Don't allow", false, false, "google-workspace-drive-mcp"],
  ["DENY_ONCE", "Don't allow", false, true, "google-workspace-drive-mcp"],
  ["DENY_ONCE", "Don't allow", false, true, "google-drive"],
  ["DENY_ONCE", "Don't allow", false, false, "google-drive"],
  [
    "ALLOW_RESOURCE_ALWAYS",
    "Always allow this file",
    true,
    true,
    "google-drive",
  ],
  ["ALLOW_ONCE", "Allow once", false, true, "google-gmail-mcp"],
  ["DENY_ONCE", "Don't allow", false, true, "google-gmail-mcp"],
  [
    "ALLOW_TOOL_ALWAYS",
    "Always allow Okou to search email",
    true,
    true,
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
      featureSwitches: {
        [FeatureSwitchKey.GoogleOAuthRemediation]:
          source === "google-gmail-mcp" ? enabled : !enabled,
        [FeatureSwitchKey.GoogleDriveOAuthRemediation]:
          source === "google-drive" || source === "google-workspace-drive-mcp"
            ? enabled
            : !enabled,
        [FeatureSwitchKey.GoogleSlidesOAuthRemediation]:
          source === "google-workspace-slides-mcp" ? enabled : !enabled,
        [FeatureSwitchKey.GoogleDocsOAuthRemediation]:
          source === "google-workspace-docs-mcp" ? enabled : !enabled,
        [FeatureSwitchKey.GoogleSheetsOAuthRemediation]:
          source === "google-workspace-sheets-mcp" ? enabled : !enabled,
      },
    });
    const card = await screen.findByTestId("elicitation-action-card");
    const productNames = {
      "google-workspace-slides-mcp": "Google Slides",
      "google-workspace-drive-mcp": "Google Drive",
      "google-workspace-docs-mcp": "Google Docs",
      "google-workspace-sheets-mcp": "Google Sheets",
    };
    if (enabled && source !== "google-drive" && source !== "google-gmail-mcp") {
      await within(card).findByText(productNames[source]);
    }
    if (!enabled) {
      await findEnabledButton("Decline to answer", card);
      click(within(card).getByText(label));
    } else if (persistent) {
      click(await findEnabledButton("More options", card));
      click(await screen.findByText(label));
    }
    if (!enabled || !persistent) {
      const action = !enabled
        ? "Submit"
        : value === "DENY_ONCE"
          ? "Deny"
          : label;
      click(await findEnabledButton(action, card));
    }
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
    await within(card).findByText(value === "DENY_ONCE" ? "Denied" : "Allowed");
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
      featureSwitches: { [FeatureSwitchKey.GoogleDriveOAuthRemediation]: true },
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
    await within(card).findByText(refused ? "Denied" : "Allowed");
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
      featureSwitches: {
        [source === "google-drive"
          ? FeatureSwitchKey.GoogleDriveOAuthRemediation
          : FeatureSwitchKey.GoogleOAuthRemediation]: true,
      },
    });
    const card = await screen.findByTestId("elicitation-action-card");
    click(await findEnabledButton("More options", card));
    const list = within(await screen.findByRole("menu"));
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
    "Allow Okou to move this email to Trash?[Q4] Budget (改訂) Message: update",
  );
  click(await within(card).findByLabelText("View permission details"));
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
  await within(card).findByText("Denied");
  expect(answers).toStrictEqual([
    { action: "accept", content: { approval_choice: "DENY_ONCE" } },
  ]);
});

test("request details open on hovering the info mark", async () => {
  const { card } = await openGmailApproval("trash_message", true);
  await userEvent.hover(
    await within(card).findByLabelText("View permission details"),
  );
  await expect(screen.findByRole("dialog")).resolves.toHaveTextContent(
    "Sender <sender@example.com>",
  );
});

test("a saved Gmail form has no Workspace shortcuts with remediation off", async () => {
  const { card, answers } = await openGmailApproval("trash_message", false);
  await findEnabledButton("Review permissions", card);
  expect(queryButton("Allow once", card)).toBeNull();
  expect(answers).toHaveLength(0);
});

test("a forward keeps the existing permission receipt with remediation off", async () => {
  const { card, answers } = await openGmailApproval("forward", false);
  click(await findEnabledButton("Review permissions", card));
  const dialog = await screen.findByRole("dialog");
  click(await within(dialog).findByText("Allow once"));
  expect(answers).toHaveLength(0);
  click(await findEnabledButton("Submit", dialog));
  await within(card).findByText("Allowed");
});

test("a forward keeps both attachment names available before and after authorization", async () => {
  const { card, answers } = await openGmailApproval("forward", true);
  expect(card).toHaveTextContent(
    "Allow Okou to forward this email?[Invoice] Change To: München",
  );
  click(await within(card).findByLabelText("View permission details"));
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
  click(await within(card).findByLabelText("View permission details"));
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
  const more = await findEnabledButton("More options", card);
  expect(card).toHaveTextContent("Forward the invoice to finance@example.com?");
  click(more);
  click(
    await screen.findByText("Always allow forwarding to this recipient only"),
  );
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
