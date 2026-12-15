import { workflowsDetailContract } from "@okouai/api-contracts/contracts/workflows";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { sharedThreadVisibilityContract } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import { formatWorkflowRecap } from "@okouai/api-contracts/validators/workflow-recap";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage, click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  queryAction,
} from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  completedMarkdownReply,
  createMarkdownChatFixture,
} from "../../okou-page/__tests__/markdown-page-test-helpers.ts";
import {
  SHARED_THREAD_ID,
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
    mermaid:
      "flowchart TD\n  A[Scan inbox] --> B[Ask for approval] --> C[Prepare replies]",
  },
});

test("workflow-recap-001 links the workflow title and keeps connectors and outputs read-only", async () => {
  await setupPage({
    context,
    host: "pr-431-app.omby.ai",
    featureSwitches: { [FeatureSwitchKey.WorkflowRecap]: true },
    path:
      completedMarkdownReply(context, formatWorkflowRecap(card)) +
      "?x-vercel-protection-bypass=preview-fixture",
  });
  const title = (await screen.findByText("Review requests")).closest("a");
  expect(title).toHaveAttribute(
    "href",
    "/workflows/" + card.workflowId + "/visualization",
  );
  const gmail = screen.getAllByTitle("Gmail").filter((mark) => {
    return mark.querySelector("img");
  });
  expect(gmail).toHaveLength(3);
  for (const mark of gmail) {
    expect(mark.closest("button,a")).toBeNull();
  }
  expect(gmail[0]?.querySelector("img")).toHaveAttribute(
    "src",
    "https://pr-431-api.vm6.ai/api/connector-catalog/gmail/icon?x-vercel-protection-bypass=preview-fixture",
  );
  expect(screen.getByText("Ask for approval")).toBeVisible();
  expect(screen.getByText("Draft replies").closest("button,a")).toBeNull();
  expect(screen.queryByLabelText("Expand diagram")).toBeNull();
});

async function savedWorkflowConversation(enabled = true) {
  const chat = createMarkdownChatFixture(context);
  const promptId = crypto.randomUUID();
  const cardId = crypto.randomUUID();
  const confirmationId = crypto.randomUUID();
  context.mocks.browser.clipboardWriteText();
  const shared = context.mocks.deferred<string[]>();
  context.mocks.api(
    sharedThreadVisibilityContract.create,
    ({ body, respond }) => {
      shared.resolve(body.eventIds);
      return respond(201, { id: body.id ?? crypto.randomUUID() });
    },
  );
  chat.install({
    rows: () => {
      return [
        chat.inputPrompt("Save this workflow", { seqId: 1, id: promptId }),
        chat.outputMessage("Preparing the definition", { seqId: 2 }),
        chat.outputMessage(formatWorkflowRecap(card), { seqId: 3 }),
        chat.outputMessage(formatWorkflowRecap(card), { seqId: 4, id: cardId }),
        chat.outputMessage("Saved as a private workflow", {
          seqId: 5,
          id: confirmationId,
        }),
        chat.runCompleted({ seqId: 6 }),
      ];
    },
  });
  await setupPage({
    context,
    path: chat.path,
    featureSwitches: { [FeatureSwitchKey.WorkflowRecap]: enabled },
  });
  const confirmation = await screen.findByText("Saved as a private workflow");
  return { promptId, cardId, confirmationId, confirmation, shared };
}

test("workflow-recap-004 keeps only the latest save with the confirmation and shares it after expanding history", async () => {
  const { promptId, cardId, confirmationId, confirmation, shared } =
    await savedWorkflowConversation();
  const title = screen.getByText("Review requests");
  const history = await findAction("button", "Expand work history");
  expect(title).toBeVisible();
  expect(title.closest("[data-chat-run-work-main]")).toContainElement(
    confirmation,
  );
  expect(history).toAppearBefore(title);
  expect(title).toAppearBefore(confirmation);
  expect(screen.queryByText("Preparing the definition")).toBeNull();
  click(history);
  const step = await screen.findByText("Preparing the definition");
  expect(step).toAppearBefore(screen.getByText("Review requests"));
  expect(screen.getAllByText("Review requests")).toHaveLength(1);
  click(await findAction("button", "Share message"));
  click(within(await screen.findByRole("menu")).getByText("Organization"));
  await expect(shared.promise).resolves.toStrictEqual([
    promptId,
    cardId,
    confirmationId,
  ]);
});

test("workflow-recap-010 keeps the latest card per workflow across steering and preserves earlier runs", async () => {
  const chat = createMarkdownChatFixture(context);
  const original = formatWorkflowRecap(card);
  const other = formatWorkflowRecap({
    ...card,
    workflowId: crypto.randomUUID(),
    name: "triage-requests",
    displayName: "Triage requests",
  });
  const updated = formatWorkflowRecap({ ...card, displayName: "Daily review" });
  chat.install({
    rows: () => {
      return [
        chat.inputPrompt("Create a workflow", { seqId: 1, runId: "first" }),
        chat.outputMessage(original, { seqId: 2, runId: "first" }),
        chat.runCompleted({ seqId: 3, runId: "first" }),
        chat.inputPrompt("Update and add triage", { seqId: 4 }),
        chat.outputMessage(original, { seqId: 5 }),
        chat.outputMessage(other, { seqId: 6 }),
        chat.inputPrompt("Also rename the review", { seqId: 7 }),
        chat.outputMessage(updated, { seqId: 8 }),
        chat.runCompleted({ seqId: 9 }),
      ];
    },
  });
  await setupPage({
    context,
    path: chat.path,
    featureSwitches: { [FeatureSwitchKey.WorkflowRecap]: true },
  });
  const latest = await screen.findByText("Daily review");
  const triage = screen.getByText("Triage requests");
  expect(screen.getByText("Review requests")).toAppearBefore(triage);
  expect(triage).toAppearBefore(latest);
});

test("workflow-recap-005 selecting only the card omits both the prompt and the confirmation", async () => {
  const { cardId, shared } = await savedWorkflowConversation();
  click(await findAction("button", "Share messages"));
  await expect(
    screen.findByText("Anyone with the link"),
  ).resolves.toBeVisible();
  const row = screen
    .getByText("Review requests")
    .closest<HTMLElement>("[data-chat-share-selectable-group]")!;
  expect(row).toBeVisible();
  expect(row).not.toContainElement(
    screen.getByText("Saved as a private workflow"),
  );
  click(within(row).getByText("Select message group"));
  await screen.findAllByText("1 of 3 selected");
  expect(within(row).getByRole("checkbox")).toBeChecked();
  click(await findAction("button", "Create link"));
  await expect(shared.promise).resolves.toStrictEqual([cardId]);
});

test("workflow-recap-008 shows only the expandable diagram next to the confirmation with cards disabled", async () => {
  const { confirmation } = await savedWorkflowConversation(false);
  const diagram = await screen.findByLabelText("Expand diagram");
  expect(diagram.closest("[data-chat-run-work-main]")).toContainElement(
    confirmation,
  );
  expect(diagram).toAppearBefore(confirmation);
  expect(screen.queryByText("Review requests")).toBeNull();
  expect(screen.queryByText(/workflow-recap/)).toBeNull();
});

function serveSharedRecap() {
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
}

test("workflow-recap-009 shows the saved diagram to signed-out visitors", async () => {
  serveSharedRecap();
  await setupSharedThreadPage(context);
  await expect(screen.findByLabelText("Expand diagram")).resolves.toBeVisible();
  expect(screen.queryByText("Review requests")).toBeNull();
  expect(screen.queryByText(/workflow-recap/)).toBeNull();
});

test("workflow-recap-002 never links from a shared conversation even if the original ID is present", async () => {
  serveSharedRecap();
  await setupPage({
    context,
    path: "/share/threads/" + SHARED_THREAD_ID,
    featureSwitches: { [FeatureSwitchKey.WorkflowRecap]: true },
  });
  await expect(
    screen.findByText("Read unread messages"),
  ).resolves.toBeVisible();
  expect(screen.getByText("Review requests").closest("a")).toBeNull();
  expect(screen.getAllByText("Gmail")[0]?.closest("a")).toBeNull();
  expect(screen.getByText("Draft replies")).toBeVisible();
  expect(screen.queryByLabelText("Expand diagram")).toBeNull();
});

test("workflow-recap-003 only offers visualization once a saved recap exists and preserves drafts across tabs", async () => {
  const work = salesWorkflow(context, { recap: null });
  serveWorkflows(context, () => {
    return [work];
  });
  context.mocks.api(workflowsDetailContract.update, ({ body, respond }) => {
    work.instruction = body.instruction ?? null;
    work.recap = card.recap;
    return respond(200, work);
  });
  await setupPage({
    context,
    path: "/workflows/" + work.id + "/visualization",
    featureSwitches: { [FeatureSwitchKey.WorkflowRecap]: true },
  });
  const editor = await screen.findByLabelText("Workflow instruction");
  expect(queryAction("tab", "Visualization")).toBeNull();
  await fill(editor, "Prepare drafts");
  click(await findAction("button", "Save"));
  click(await findAction("tab", "Visualization"));
  await expect(screen.findByText("Draft replies")).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/workflows/" + work.id + "/visualization");
  expect(screen.queryByLabelText("Workflow instruction")).toBeNull();
  expect(queryAction("button", "Regenerate recap")).toBeNull();

  click(await findAction("tab", "Instructions"));
  await fill(
    await screen.findByLabelText("Workflow instruction"),
    "Change the steps",
  );
  click(await findAction("tab", "Visualization"));
  await screen.findByText("Draft replies");
  click(await findAction("tab", "Instructions"));
  await expect(
    screen.findByLabelText("Workflow instruction"),
  ).resolves.toHaveTextContent("Change the steps");
});

test("workflow-recap-006 opens a saved visualization directly for a viewer without editing controls", async () => {
  const work = salesWorkflow(context, { canManage: false, recap: card.recap });
  serveWorkflows(context, () => {
    return [work];
  });
  await setupPage({
    context,
    path: "/workflows/" + work.id + "/visualization",
    featureSwitches: { [FeatureSwitchKey.WorkflowRecap]: true },
  });
  await screen.findByText("Draft replies");
  expect(screen.getAllByText("Gmail")[0]?.closest("button,a")).toBeNull();
  await expect(findAction("tab", "Visualization")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  expect(queryAction("button", "Regenerate recap")).toBeNull();
  expect(screen.queryByLabelText("Workflow instruction")).toBeNull();
});

test("workflow-recap-007 a visualization link still opens instructions when the switch is off", async () => {
  const work = salesWorkflow(context, { recap: card.recap });
  serveWorkflows(context, () => {
    return [work];
  });
  await setupPage({
    context,
    path: "/workflows/" + work.id + "/visualization",
    featureSwitches: { [FeatureSwitchKey.WorkflowRecap]: false },
  });
  await screen.findByLabelText("Workflow instruction");
  await expect(findAction("tab", "Instructions")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  expect(queryAction("tab", "Visualization")).toBeNull();
  expect(screen.queryByText("Draft replies")).toBeNull();
});
