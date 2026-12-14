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
    "/workflows/" + card.workflowId + "/visualization",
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
        chat.outputMessage(formatWorkflowRecap(card), { seqId: 3, id: cardId }),
        chat.outputMessage("Saved as a private workflow", {
          seqId: 4,
          id: confirmationId,
        }),
        chat.runCompleted({ seqId: 5 }),
      ];
    },
  });
  await setupPage({ context, path: chat.path });
  const confirmation = await screen.findByText("Saved as a private workflow");
  return { promptId, cardId, confirmationId, confirmation, shared };
}

test("workflow-recap-004 keeps the card and confirmation together after work history", async () => {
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
  await screen.findByLabelText("Workflow instruction");
  expect(queryAction("button", "Generate recap")).toBeNull();
  click(await findAction("tab", "Visualization"));
  const button = await findAction("button", "Generate recap");
  expect(location.pathname).toBe("/workflows/" + work.id + "/visualization");
  expect(screen.queryByLabelText("Workflow instruction")).toBeNull();
  expect(requests).toBe(0);
  click(button);
  await expect(screen.findByText("Draft replies")).resolves.toBeVisible();
  expect(requests).toBe(1);
  click(await findAction("tab", "Instructions"));
  const editor = await screen.findByLabelText("Workflow instruction");
  expect(screen.queryByText("Draft replies")).toBeNull();
  expect(queryAction("button", "Regenerate recap")).toBeNull();
  await fill(editor, "Change the steps");
  click(await findAction("tab", "Visualization"));
  await expect(
    findAction("button", "Regenerate recap"),
  ).resolves.toBeDisabled();
  expect(screen.getByText("Save or discard your changes first.")).toBeVisible();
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
