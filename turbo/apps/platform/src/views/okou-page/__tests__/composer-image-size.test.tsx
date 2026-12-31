import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
} from "./chat-capability-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  continuityThread,
  installContinuityWorkspace,
  textContinuityDraft,
} from "./chat-continuity-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { findEnabledButton, RUN_PATH } from "./chat-run-test-fixtures.ts";
import { mockSmallTemplateCatalog } from "./template-catalog-fixtures.ts";

const context = testContext();
const autoSize = "Image size · Auto size";
const headerSize = "Image size · X · 1500 × 500";
const portraitSize = "Image size · Instagram · 1080 × 1350";

async function selectHeader(root?: HTMLElement) {
  click(await findEnabledButton(autoSize, root));
  const picker = within(
    await screen.findByRole("dialog", { name: "Image size" }),
  );
  click(picker.getByLabelText("X"));
  click(picker.getByLabelText("Header 1500 × 500"));
  await findEnabledButton(headerSize, root);
}

async function selectPortrait(root: HTMLElement) {
  click(await findEnabledButton(autoSize, root));
  const picker = within(
    await screen.findByRole("dialog", { name: "Image size" }),
  );
  click(picker.getByLabelText("Portrait post 1080 × 1350"));
  await findEnabledButton(portraitSize, root);
}

async function chatWithDraft(brief: string) {
  const draft = await screen.findByText(brief);
  const pane = draft.closest("[data-chat-thread-container-id]");
  if (!(pane instanceof HTMLElement)) {
    throw new Error("Missing chat for " + brief);
  }
  return pane;
}

test("Changing the image model keeps the selected image size", async () => {
  const thread = continuityThread(788, 1, "Profile");
  const workspace = installContinuityWorkspace(context, {
    caseId: 788,
    threads: [thread],
    drafts: new Map([[thread.id, textContinuityDraft("Profile photo")]]),
  });
  mockSmallTemplateCatalog(context);
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: `/chats/${thread.id}`,
  });
  const pane = await chatWithDraft("Profile photo");
  click(await findEnabledButton("Image", pane));
  await selectPortrait(pane);
  const model = await within(pane).findByRole("combobox", {
    name: "Image generation",
  });
  await waitFor(() => {
    expect(model).toBeEnabled();
  });
  click(model);
  click(await screen.findByRole("option", { name: "Qwen Image 3.5 $" }));
  await waitFor(() => {
    expect(model).toHaveTextContent("Qwen Image 3.5");
  });
  expect(within(pane).getByLabelText(portraitSize)).toBeEnabled();
  expect(within(pane).getByLabelText("Message")).toHaveTextContent(
    "Profile photo",
  );
});

test("Clearing a side chat's image size keeps the main draft's header", async () => {
  const main = continuityThread(787, 1, "Launch");
  const side = continuityThread(787, 2, "Profile");
  const workspace = installContinuityWorkspace(context, {
    caseId: 787,
    threads: [main, side],
    drafts: new Map([
      [main.id, textContinuityDraft("Launch banner")],
      [side.id, textContinuityDraft("Profile photo")],
    ]),
  });
  mockSmallTemplateCatalog(context);
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: `/chats/${main.id}?pnl_type=chat&pnl_threadId=${side.id}`,
  });
  const left = await chatWithDraft("Launch banner");
  const right = await chatWithDraft("Profile photo");
  click(await findEnabledButton("Image", left));
  await selectHeader(left);
  click(await findEnabledButton("Image", right));
  await selectPortrait(right);
  click(await findEnabledButton("Remove Image", right));
  click(await findEnabledButton("Image", right));
  await findEnabledButton(autoSize, right);
  expect(within(left).getByLabelText(headerSize)).toBeEnabled();
  expect(within(left).getByLabelText("Message")).toHaveTextContent(
    "Launch banner",
  );
  expect(within(right).getByLabelText("Message")).toHaveTextContent(
    "Profile photo",
  );
});

async function startImage(editor: HTMLElement, brief: string) {
  await fill(editor, brief + " /image");
  const menu = await screen.findByTestId("slash-workflow-menu");
  click(await findFastControl("button", /^Image\b/u, menu));
}

async function openImageFork() {
  click(await findFastControl("button", "Fork from here"));
  const dialog = await screen.findByRole("dialog");
  const editor = await within(dialog).findByRole("textbox", {
    name: "Message",
  });
  await startImage(editor, "Draw a portrait");
  return dialog;
}

test("Cancelling an image fork keeps the original draft and the next fork starts on Auto", async () => {
  mockSmallTemplateCatalog(context);
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Prepare the launch artwork"),
  });
  await setupPage({
    context,
    path: RUN_PATH,
  });
  const original = await findComposerEditor();
  await fill(original, "Design a banner");
  const fork = await openImageFork();
  await selectPortrait(fork);
  click(await findEnabledButton("Close", fork));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(original).toHaveTextContent("Design a banner");
  const reopened = await openImageFork();
  await expect(
    within(reopened).findByLabelText(autoSize),
  ).resolves.toBeEnabled();
});
