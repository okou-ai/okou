import { workflowsDetailContract } from "@okouai/api-contracts/contracts/workflows";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { formatWorkflowRecap } from "@okouai/api-contracts/validators/workflow-recap";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage, click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  completedMarkdownReply,
  createMarkdownChatFixture,
} from "../../okou-page/__tests__/markdown-page-test-helpers.ts";
import {
  setupSharedThreadPage,
  sharedThread,
} from "../../shared-thread-page/__tests__/shared-thread-test-helpers.ts";
import { salesWorkflow, serveWorkflows } from "./workflow-boundary.ts";

const context = testContext();
const card = Object.freeze({
  version: 1 as const,
  name: "review-requests",
  displayName: "Review requests",
  workflowId: "22222222-2222-4222-8222-222222222222",
  recap: {
    icon: "mail",
    steps: [
      {
        title: "Scan inbox",
        description: "Read unread messages",
        connectors: ["gmail", "google-drive"],
      },
      { title: "Ask for approval" },
      { title: "Prepare replies", connectors: ["gmail"] },
    ],
    outputs: ["Draft replies"],
  },
});

test("workflow-recap-001 renders the saved message with independent links and read-only outputs", async () => {
  await setupPage({
    context,
    host: "pr-431-app.omby.ai",
    path:
      completedMarkdownReply(context, formatWorkflowRecap(card)) +
      "?x-vercel-protection-bypass=preview-fixture",
  });
  const title = (await screen.findByText("Review requests")).closest("a");
  expect(title).toHaveAttribute(
    "href",
    "/workflows/" + card.workflowId + "/instructions",
  );
  const gmail = screen.getAllByText("Gmail").flatMap((label) => {
    const link = label.closest("a");
    return link ? [link] : [];
  });
  expect(gmail).toHaveLength(3);
  expect(gmail[0]).toHaveAttribute("href", "/connectors?keywords=gmail");
  expect(gmail[0]?.querySelector("img")).toHaveAttribute(
    "src",
    "https://pr-431-api.vm6.ai/api/connector-catalog/gmail/icon?x-vercel-protection-bypass=preview-fixture",
  );
  expect(screen.getByText("Ask for approval")).toBeVisible();
  expect(screen.getByText("Draft replies").closest("button,a")).toBeNull();
});

test("workflow-recap-004 keeps the saved card visible and independently selectable after the final reply", async () => {
  const chat = createMarkdownChatFixture(context);
  chat.install({
    rows: () => {
      return [
        chat.inputPrompt("Save this workflow", { seqId: 1 }),
        chat.outputMessage("Preparing the definition", { seqId: 2 }),
        chat.outputMessage(formatWorkflowRecap(card), { seqId: 3 }),
        chat.outputMessage("Saved as a private workflow", { seqId: 4 }),
        chat.runCompleted({ seqId: 5 }),
      ];
    },
  });
  await setupPage({ context, path: chat.path });
  await expect(
    screen.findByText("Saved as a private workflow"),
  ).resolves.toBeVisible();
  expect(screen.getByText("Review requests")).toBeVisible();
  expect(screen.queryByText("Preparing the definition")).toBeNull();
  click(await findAction("button", "Expand work history"));
  await expect(
    screen.findByText("Preparing the definition"),
  ).resolves.toBeVisible();
  expect(screen.getAllByText("Review requests")).toHaveLength(1);
  click(await findAction("button", "Share messages"));
  await expect(
    screen.findByText("Anyone with the link"),
  ).resolves.toBeVisible();
  const row = screen
    .getByText("Review requests")
    .closest("[data-chat-share-selectable-group]");
  expect(row).toBeVisible();
  expect(row).not.toContainElement(
    screen.getByText("Saved as a private workflow"),
  );
});

test("workflow-recap-002 never links from a shared conversation even if the original ID is present", async () => {
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(
      200,
      sharedThread({
        messages: [
          {
            role: "assistant",
            messageIndex: 0,
            content: formatWorkflowRecap(card),
          },
        ],
      }),
    );
  });
  await setupSharedThreadPage(context);
  await expect(
    screen.findByText("Read unread messages"),
  ).resolves.toBeVisible();
  expect(screen.getByText("Review requests").closest("a")).toBeNull();
  expect(screen.getAllByText("Gmail")[0]?.closest("a")).toBeNull();
  expect(screen.getByText("Draft replies")).toBeVisible();
});

test("workflow-recap-003 generates on demand and waits for unsaved instructions", async () => {
  const work = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [work];
  });
  let requests = 0;
  context.mocks.api(
    workflowsDetailContract.regenerateRecap,
    ({ body, respond }) => {
      expect(body.expectedUpdatedAt).toBe(work.updatedAt);
      requests++;
      work.recap = card.recap;
      return respond(200, card.recap);
    },
  );
  await setupPage({
    context,
    path: "/workflows/" + work.id + "/instructions",
    featureSwitches: { [FeatureSwitchKey.WorkflowRecap]: true },
  });
  const button = await findAction("button", "Generate recap");
  expect(requests).toBe(0);
  click(button);
  await expect(screen.findByText("Draft replies")).resolves.toBeVisible();
  expect(requests).toBe(1);
  await fill(screen.getByLabelText("Workflow instruction"), "Change the steps");
  await expect(
    findAction("button", "Regenerate recap"),
  ).resolves.toBeDisabled();
  expect(screen.getByText("Save or discard your changes first.")).toBeVisible();
});
