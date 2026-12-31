import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { workflowsDetailContract } from "@okouai/api-contracts/contracts/workflows";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { sharedThreadVisibilityContract } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import { formatWorkflowRecap } from "@okouai/api-contracts/validators/workflow-recap";
import { fireEvent, screen, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage, click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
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
    "https://pr-431-api.omby.ai/api/connector-catalog/gmail/icon?x-vercel-protection-bypass=preview-fixture",
  );
  expect(screen.getByText("Ask for approval")).toBeVisible();
  expect(screen.getByText("Draft replies").closest("button,a")).toBeNull();
  expect(screen.queryByLabelText("View diagram")).toBeNull();
});

test("A recap in chat opens the saved skill alongside the same messages", async () => {
  const work = salesWorkflow(context, {
    id: card.workflowId,
    displayName: card.displayName,
    name: card.name,
  });
  serveWorkflows(context, () => {
    return [work];
  });
  const path = completedMarkdownReply(context, formatWorkflowRecap(card));
  await setupPage({
    context,
    path,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: true,
      [FeatureSwitchKey.WorkflowAsSkills]: true,
    },
  });
  click(await screen.findByText(card.displayName));
  const panel = screen.getByTestId("chat-thread-sidebar-pane");
  await within(panel).findByRole("heading", { name: card.displayName });
  expect(location.pathname).toBe(path);
  expect(screen.getByText("Ask for approval")).toBeInTheDocument();
});

async function savedWorkflowConversation() {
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

test("workflow-recap-009 shows the read-only recap card to signed-out visitors", async () => {
  serveSharedRecap();
  await setupSharedThreadPage(context);
  await expect(
    screen.findByText("Read unread messages"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByText("Review requests").closest("a")).toBeNull();
  expect(screen.getAllByText("Gmail")[0]?.closest("a")).toBeNull();
  expect(screen.getByText("Draft replies")).toBeInTheDocument();
});

test("workflow-recap-002 never links from a shared conversation even if the original ID is present", async () => {
  serveSharedRecap();
  await setupPage({
    context,
    path: "/share/threads/" + SHARED_THREAD_ID,
  });
  await expect(
    screen.findByText("Read unread messages"),
  ).resolves.toBeVisible();
  expect(screen.getByText("Review requests").closest("a")).toBeNull();
  expect(screen.getAllByText("Gmail")[0]?.closest("a")).toBeNull();
  expect(screen.getByText("Draft replies")).toBeVisible();
  expect(screen.queryByLabelText("View diagram")).toBeNull();
});

test("workflow-recap-003 opens visualization links on the overview and adds the flow once a recap is saved", async () => {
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
  });
  await expect(findAction("tab", "Overview")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  const triggers = screen.getByRole("region", { name: "Triggers" });
  await expect(
    findAction("button", "Add automation", triggers),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "Flow" })).toBeNull();

  click(await findAction("tab", "Instructions"));
  await fill(
    await screen.findByLabelText("Workflow instruction"),
    "Prepare drafts",
  );
  click(await findAction("button", "Save"));
  click(await findAction("tab", "Overview"));
  await expect(screen.findByText("Draft replies")).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/workflows/" + work.id + "/automations");
  expect(screen.queryByLabelText("Workflow instruction")).toBeNull();

  click(await findAction("tab", "Instructions"));
  await fill(
    await screen.findByLabelText("Workflow instruction"),
    "Change the steps",
  );
  click(await findAction("tab", "Overview"));
  await screen.findByText("Draft replies");
  click(await findAction("tab", "Instructions"));
  await expect(
    screen.findByLabelText("Workflow instruction"),
  ).resolves.toHaveTextContent("Change the steps");
});

test("workflow-recap-006 shows a viewer the flow without repeating the title or connector summary", async () => {
  const work = salesWorkflow(context, { canManage: false, recap: card.recap });
  serveWorkflows(context, () => {
    return [work];
  });
  await setupPage({
    context,
    path: "/workflows/" + work.id + "/visualization",
  });
  await screen.findByText("Draft replies");
  await expect(findAction("tab", "Overview")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  const flow = screen.getByRole("region", { name: "Flow" });
  expect(within(flow).getByText("Scan inbox")).toBeInTheDocument();
  expect(within(flow).queryByText("Sales Research")).toBeNull();
  const gmail = within(flow)
    .getAllByTitle("Gmail")
    .filter((mark) => {
      return mark.querySelector("img");
    });
  expect(gmail).toHaveLength(2);
  for (const mark of gmail) {
    expect(mark.closest("button,a")).toBeNull();
  }
  expect(screen.queryByLabelText("Workflow instruction")).toBeNull();
});

test("workflow-recap-011 folds a long flow after five steps until expanded", async () => {
  const steps = Array.from({ length: 8 }, (_, index) => {
    return { title: "Step " + String(index + 1) };
  });
  const work = salesWorkflow(context, { recap: { ...card.recap, steps } });
  serveWorkflows(context, () => {
    return [work];
  });
  await setupPage({
    context,
    path: "/workflows/" + work.id,
  });
  await screen.findByText("Step 5");
  expect(screen.queryByText("Step 6")).toBeNull();
  expect(screen.getByText("Draft replies")).toBeInTheDocument();
  const more = await findAction("button", "Show 3 more");
  expect(more).toHaveAttribute("aria-expanded", "false");
  click(more);
  await screen.findByText("Step 8");
  const less = await findAction("button", "Show less");
  expect(less).toHaveAttribute("aria-expanded", "true");
  click(less);
  await screen.findByText("Show 3 more");
  expect(screen.queryByText("Step 6")).toBeNull();
});

test("workflow-recap-012 the merged settings card saves changes and opens the delete dialog", async () => {
  const work = salesWorkflow(context, { recap: card.recap });
  serveWorkflows(context, () => {
    return [work];
  });
  context.mocks.api(workflowsDetailContract.update, ({ body, respond }) => {
    Object.assign(work, body);
    return respond(200, work);
  });
  await setupPage({
    context,
    path: "/workflows/" + work.id + "/info",
  });
  const name = await screen.findByLabelText("Name");
  fireEvent.change(name, { target: { value: "Account Brief" } });
  click(await findAction("button", "Save"));
  await screen.findByText("Workflow saved");
  click(await findAction("button", "Delete workflow"));
  await expect(screen.findByRole("dialog")).resolves.toBeInTheDocument();
});
