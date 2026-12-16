import { paidToolsContract } from "@okouai/api-contracts/contracts/paid-tools";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  createTemplateGalleryHelpers,
  sendComposerMessage,
} from "./chat-composer-template-gallery-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";

const context = testContext();
function preferences(beforeSave?: () => Promise<void>) {
  let disabled = true;
  context.mocks.api(paidToolsContract.get, ({ respond }) => {
    return respond(200, {
      disabledTools: disabled ? ["image-generation"] : [],
    });
  });
  context.mocks.api(
    paidToolsContract.update,
    async ({ params, body, respond }) => {
      expect(params.toolId).toBe("image-generation");
      await beforeSave?.();
      disabled = body.disabled;
      return respond(200, { toolId: params.toolId, disabled });
    },
  );
}

async function findImagePicker(label: string) {
  const picker = await screen.findByRole("combobox", {
    name: "Image generation",
  });
  await waitFor(() => {
    expect(picker).toHaveTextContent(label);
    expect(picker).toBeEnabled();
  });
  return picker;
}

test("With the composer toggle disabled, the image notice opens the tool in Settings", async () => {
  preferences();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ComposerImageToggle]: false },
  });
  click(await findFastControl("button", "Image"));
  await screen.findByText("Image generation is off for you");
  click(await findFastControl("button", "Open settings"));
  const settings = await screen.findByRole("dialog");
  const image = await within(settings).findByRole("switch", {
    name: "Image generation",
  });
  click(image);
  await waitFor(() => {
    expect(image).toBeChecked();
    expect(image).toBeEnabled();
  });
  click(await findFastControl("button", "Close", settings));
  click(await findImagePicker("GPT Image 2"));
  await screen.findByRole("option", { name: "Qwen Image 3 $$" });
  expect(screen.queryByRole("option", { name: "Off" })).toBeNull();
});

test("The composer can turn off image generation and restore the same model", async () => {
  preferences();
  await setupPage({ context, path: "/" });
  click(await findFastControl("button", "Image"));
  click(await findImagePicker("Off"));
  click(await screen.findByRole("option", { name: "Qwen Image 3 $$" }));
  click(await findImagePicker("Qwen Image 3"));
  click(await screen.findByRole("option", { name: "Off" }));
  click(await findImagePicker("Off"));
  click(await screen.findByRole("option", { name: "Qwen Image 3 $$" }));
  await expect(findImagePicker("Qwen Image 3")).resolves.toBeEnabled();
});

test("paid-media-creation-004 the disabled image category leaves Website templates available", async () => {
  preferences();
  await setupPage({
    context,
    path: "/",
  });
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("tablist", { name: "Create" });
  click(within(types).getByText("Image", { selector: '[role="tab"]' }));
  await expect(findImagePicker("Off")).resolves.toBeEnabled();
  expect(screen.queryByText("Image generation is off for you")).toBeNull();
  click(within(types).getByText("Website", { selector: '[role="tab"]' }));
  const shelf = await screen.findByRole("group", { name: "Website templates" });
  await expect(
    findFastControl("button", /^Use template /, shelf),
  ).resolves.toBeEnabled();
});

test("An image prompt reaches the new conversation after the disabled tool is enabled in the composer", async () => {
  const saving = context.mocks.deferred<void>();
  const confirm = context.mocks.deferred<void>();
  preferences(async () => {
    saving.resolve();
    await confirm.promise;
  });
  const user = userEvent.setup();
  const submissions = new Set<string>();
  const chat = createTemplateGalleryHelpers(context).mockTemplateChat({
    onSendRequest({ clientThreadId, threadId, clientEventId }) {
      if (!clientEventId) {
        throw new Error("Missing image prompt identity");
      }
      submissions.add(
        JSON.stringify([clientThreadId ?? threadId, clientEventId]),
      );
    },
  });
  await setupPage({
    context,
    path: "/",
  });
  click(await findFastControl("button", "Image"));
  const picker = await findImagePicker("Off");
  click(picker);
  click(await screen.findByRole("option", { name: "GPT Image 2 $$$" }));
  await saving.promise;
  await waitFor(() => {
    expect(picker).toBeDisabled();
  });
  confirm.resolve();
  await findImagePicker("GPT Image 2");
  await expect(
    findFastControl("button", "Remove Image"),
  ).resolves.toBeEnabled();
  const shelf = await screen.findByRole("group", { name: "Image styles" });
  await expect(
    findFastControl("button", /^Use template /, shelf),
  ).resolves.toBeEnabled();
  const prompt = "Illustrate an observatory under a violet sky.";
  await sendComposerMessage(user, prompt);
  await waitFor(() => {
    expect(chat.runPrompts).toContainEqual(expect.stringContaining(prompt));
  });
  await expect(
    screen.findByText(prompt, { selector: "[data-role=user] *" }),
  ).resolves.toBeVisible();
  chat.lifecycle.completeRun("Observatory illustration ready");
  await screen.findByText("Observatory illustration ready");
  expect(submissions.size).toBe(1);
});
