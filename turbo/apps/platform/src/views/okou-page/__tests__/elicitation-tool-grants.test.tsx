import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ToolConfirmation } from "@okouai/api-contracts/contracts/mcp-connectors";
import { screen, within } from "@testing-library/react";

import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findEnabledButton,
  queryButton,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { toolReview } from "./elicitation-action-card-test-helpers.ts";
const context = testContext();
function workspaceApprovalPayload(
  persistent = false,
  source:
    | "google-drive"
    | "google-workspace-drive-mcp"
    | "google-workspace-slides-mcp"
    | "google-workspace-docs-mcp"
    | "google-workspace-sheets-mcp"
    | "google-workspace-calendar-mcp"
    | "google-workspace-people-mcp"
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
    "google-workspace-calendar-mcp": [
      "create_event",
      "calendar",
      "Invite the project team?",
      "Create event?",
    ],
    "google-workspace-people-mcp": [
      "search_contacts",
      "people",
      "Find a contact?",
      "Search contacts?",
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
test.each([
  ["ALLOW_ONCE", "Allow once", false, true, "google-drive"],
  ["ALLOW_ONCE", "Allow once", false, true, "google-workspace-drive-mcp"],
  ["ALLOW_ONCE", "Allow once", false, true, "google-workspace-slides-mcp"],
  ["ALLOW_ONCE", "Allow once", false, true, "google-workspace-docs-mcp"],
  ["DENY_ONCE", "Don't allow", false, true, "google-workspace-docs-mcp"],
  ["DENY_ONCE", "Don't allow", false, false, "google-workspace-docs-mcp"],
  [
    "ALLOW_RESOURCE_ALWAYS",
    "Always allow this file",
    true,
    true,
    "google-workspace-sheets-mcp",
  ],
  ["DENY_ONCE", "Don't allow", false, true, "google-workspace-sheets-mcp"],
  ["DENY_ONCE", "Don't allow", false, false, "google-workspace-sheets-mcp"],
  ["ALLOW_ONCE", "Allow once", false, true, "google-workspace-calendar-mcp"],
  ["DENY_ONCE", "Don't allow", false, false, "google-workspace-calendar-mcp"],
  ["ALLOW_ONCE", "Allow once", false, true, "google-workspace-people-mcp"],
  ["DENY_ONCE", "Don't allow", false, false, "google-workspace-people-mcp"],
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
    context.mocks.api(chatActionsContract.toolConfirmation, ({ respond }) => {
      return respond(200, {
        token,
        source: "provider",
        payload: workspaceApprovalPayload(persistent, source),
      });
    });
    const { path, answers: received } = toolReview(
      context,
      requestId,
      threadId,
    );
    await setupPage({
      context,
      host: "app.okou.ai",
      path,
      featureSwitches: {
        [FeatureSwitchKey.GoogleOAuthRemediation]:
          source === "google-workspace-calendar-mcp" ||
          source === "google-workspace-people-mcp"
            ? !enabled
            : enabled,
        [FeatureSwitchKey.GoogleCalendarOAuthRemediation]:
          source === "google-workspace-calendar-mcp" && enabled,
        [FeatureSwitchKey.GoogleContactsOAuthRemediation]:
          source === "google-workspace-people-mcp" && enabled,
      },
    });
    const card = await screen.findByTestId("elicitation-action-card");
    const productNames = {
      "google-workspace-slides-mcp": "Google Slides",
      "google-workspace-drive-mcp": "Google Drive",
      "google-workspace-docs-mcp": "Google Docs",
      "google-workspace-sheets-mcp": "Google Sheets",
      "google-workspace-calendar-mcp": "Google Calendar",
      "google-workspace-people-mcp": "Google Contacts",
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
    await within(card).findByText(value === "DENY_ONCE" ? "Denied" : "Allowed");
    expect(received).toStrictEqual([
      {
        choice: "respond",
        token,
        answer: { action: "accept", content: { approval_choice: value } },
      },
    ]);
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
    "google-workspace-calendar-mcp",
    "create_event",
    "ALLOW_AUDIENCE_ALWAYS",
    "Always allow for these recipients",
    "Always allow inviting these people only",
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
    context.mocks.api(chatActionsContract.toolConfirmation, ({ respond }) => {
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
      path: toolReview(context, requestId, RUN_THREAD_ID).path,
      featureSwitches: {
        [FeatureSwitchKey.GoogleOAuthRemediation]: true,
        [FeatureSwitchKey.GoogleCalendarOAuthRemediation]: true,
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
  const payload = workspaceApprovalPayload(false, "google-gmail-mcp");
  context.mocks.api(chatActionsContract.toolConfirmation, ({ respond }) => {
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
  const { path, answers } = toolReview(context, requestId, RUN_THREAD_ID);
  await setupPage({
    context,
    host: "app.okou.ai",
    path,
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: remediation },
  });
  const card = await screen.findByTestId("elicitation-action-card");
  return { card, answers };
}

test("Gmail Trash separates provider labels and leaves the multilingual snippet inert", async () => {
  const { card, answers } = await openGmailApproval("trash_message", true);
  expect(card).toHaveTextContent("Move to Trash");
  const dialog = card;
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
  const links = queryAllByRoleFast("link", dialog);
  expect(links).toHaveLength(1);
  expect(links[0]).toHaveTextContent("Open conversation");
  expect(links[0]).toHaveAttribute("target", "_blank");
  expect(links[0]).toHaveAttribute("rel", "noopener noreferrer");
  expect(links[0]).toHaveAttribute("href", "/chats/" + RUN_THREAD_ID);

  click(await findEnabledButton("Deny", card));
  await within(card).findByText("Denied");
  expect(
    answers.map((entry) => {
      return entry.answer;
    }),
  ).toStrictEqual([
    { action: "accept", content: { approval_choice: "DENY_ONCE" } },
  ]);
});

test("a saved Gmail form has no Workspace shortcuts with remediation off", async () => {
  const { card, answers } = await openGmailApproval("trash_message", false);
  await findEnabledButton("Decline to answer", card);
  expect(queryButton("Allow once", card)).toBeNull();
  expect(answers).toHaveLength(0);
});

test("a forward keeps the existing permission receipt with remediation off", async () => {
  const { card, answers } = await openGmailApproval("forward", false);
  const dialog = card;
  click(await within(dialog).findByText("Allow once"));
  expect(answers).toHaveLength(0);
  click(await findEnabledButton("Submit", dialog));
  await within(card).findByText("Allowed");
});

test("a forward keeps both attachment names available before and after authorization", async () => {
  const { card, answers } = await openGmailApproval("forward", true);
  expect(card).toHaveTextContent("Forward email");
  const dialog = card;
  expect(within(dialog).getByText(longRecipient)).toBeInTheDocument();
  expect(within(dialog).getByText("To")).toBeInTheDocument();
  expect(
    within(dialog).getByText("[Invoice] Change To: München"),
  ).toBeInTheDocument();
  expect(within(dialog).getByText("Attachments")).toBeInTheDocument();
  expect(within(dialog).getByText(attachments.join(", "))).toBeInTheDocument();

  expect(answers).toHaveLength(0);
  click(await findEnabledButton("Allow once", card));
  await within(card).findByText("Forwarding authorized");
  expect(
    answers.map((entry) => {
      return entry.answer;
    }),
  ).toStrictEqual([
    { action: "accept", content: { approval_choice: "ALLOW_ONCE" } },
  ]);
  expect(card).toHaveTextContent(attachments.join(", "));
});

test("submits Google's recipient-specific choice for a native Gmail forward", async () => {
  const requestId = crypto.randomUUID();
  const token = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  context.mocks.api(chatActionsContract.toolConfirmation, ({ respond }) => {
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
  const { path, answers: received } = toolReview(context, requestId, threadId);
  await setupPage({
    context,
    host: "app.okou.ai",
    path,
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  const card = await screen.findByTestId("elicitation-action-card");
  const more = await findEnabledButton("More options", card);
  expect(card).toHaveTextContent("Forward the invoice to finance@example.com?");
  click(more);
  click(
    await screen.findByText("Always allow forwarding to this recipient only"),
  );
  await within(card).findByText("Forwarding authorized");
  expect(received).toStrictEqual([
    {
      choice: "respond",
      token,
      answer: {
        action: "accept",
        content: { approval_choice: "ALLOW_AUDIENCE_ALWAYS" },
      },
    },
  ]);
});
