import { isImageModelContext } from "@okouai/api-contracts/contracts/image-model-context";
import { paidToolsContract } from "@okouai/api-contracts/contracts/paid-tools";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { accountModels } from "./chat-account-model-fixture.ts";
import { buildProvider, buildRunModel } from "./chat-model-builders.ts";
import {
  createTemplateGalleryHelpers,
  sendComposerMessage,
} from "./chat-composer-template-gallery-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  closeModelPanel,
  findModelOption,
  openModelPanel,
} from "./chat-model-panel-test-helpers.ts";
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
  click(within(types).getByText("Website", { selector: '[role="tab"]' }));
  const shelf = await screen.findByRole("region", { name: "Website examples" });
  await expect(
    findFastControl("button", /^Use template /, shelf),
  ).resolves.toBeEnabled();
});

test("Image mode sends on the first attempt and leaves image generation off", async () => {
  preferences();
  const chat = createTemplateGalleryHelpers(context).mockTemplateChat();
  await setupPage({ context, path: "/" });
  click(await findFastControl("button", "Image"));
  await findImagePicker("Off");

  const prompt = "Illustrate a lighthouse in the fog.";
  await fill(await findComposerEditor(), prompt);
  click(await findFastControl("button", "Send"));

  await waitFor(() => {
    expect(chat.runPrompts).toContainEqual(expect.stringContaining(prompt));
  });
  const parts = chat.sentMessages[0]?.parts;
  expect(parts).toContainEqual({
    type: "additional_info",
    text: "Create an image.",
  });
  expect(parts?.find(isImageModelContext)).toBeUndefined();
  await expect(
    screen.findByText(prompt, { selector: "[data-role=user] *" }),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Image generation is off for you")).toBeNull();

  click(await findFastControl("button", "Test User"));
  const menu = await screen.findByRole("menu");
  click(within(menu).getByText("Settings"));
  const settings = await screen.findByRole("dialog");
  click(await findFastControl("button", "Tools", settings));
  await expect(
    within(settings).findByRole("switch", { name: "Image generation" }),
  ).resolves.not.toBeChecked();
});

test("Image mode keeps the size picker when image generation is off", async () => {
  preferences();
  const chat = createTemplateGalleryHelpers(context).mockTemplateChat();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ComposerImageCategories]: true },
  });
  click(await findFastControl("button", "Image"));
  await findImagePicker("Off");

  click(await findFastControl("button", "Image size · Auto size"));
  const picker = within(
    await screen.findByRole("dialog", { name: "Image size" }),
  );
  click(picker.getByLabelText("X"));
  click(picker.getByLabelText("Header 1500 × 500"));
  await findFastControl("button", "Image size · X · 1500 × 500");

  const prompt = "Design a launch header.";
  await fill(await findComposerEditor(), prompt);
  click(await findFastControl("button", "Send"));

  await waitFor(() => {
    expect(chat.runPrompts).toContainEqual(expect.stringContaining(prompt));
  });
  const parts = chat.sentMessages[0]?.parts;
  expect(parts).toContainEqual({
    type: "additional_info",
    text: expect.stringContaining("1500x500 px (X header)"),
  });
  expect(parts?.find(isImageModelContext)).toBeUndefined();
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
  click(await screen.findByRole("option", { name: "Nano Banana 3 $$" }));
  await saving.promise;
  await waitFor(() => {
    expect(picker).toBeDisabled();
  });
  confirm.resolve();
  await findImagePicker("Nano Banana 3");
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

test("Native fallback copy adapts to the active subscription model and updates Settings Tools", async () => {
  preferences();
  accountModels(context, ["gpt-5.6-sol", "claude-sonnet-5-5"], "gpt-5.6-sol");
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ImageGenerationNativeCopy]: true },
  });

  click(await findFastControl("button", "Image"));
  const picker = await findImagePicker("Model native");
  click(picker);
  await expect(
    screen.findByRole("option", {
      name: "Model native Use your subscription's image tool",
    }),
  ).resolves.toBeInTheDocument();
  // Select a managed model, then switch chat model to Claude (no native image tool).
  click(await screen.findByRole("option", { name: "Nano Banana 3 $$" }));
  await findImagePicker("Nano Banana 3");

  const modelDialog = await openModelPanel("GPT 5.6 Sol");
  click(await findModelOption(/Claude Sonnet 5\.5/u, modelDialog));
  await closeModelPanel();

  const pickerOnClaude = await findImagePicker("Nano Banana 3");
  click(pickerOnClaude);
  const offOption = await screen.findByRole("option", {
    name: "Off Disable Okou image generation",
  });
  click(offOption);
  await findImagePicker("Off");

  click(await findFastControl("button", "Test User"));
  const menu = await screen.findByRole("menu");
  click(within(menu).getByText("Settings"));
  const settings = await screen.findByRole("dialog");
  click(await findFastControl("button", "Tools", settings));
  await expect(
    within(settings).findByText(
      "These tools use built-in credits automatically when needed. Turn one off to stop using Okou's tool; supported subscriptions may still use their own.",
    ),
  ).resolves.toBeInTheDocument();
  await expect(
    within(settings).findByText(
      "Generate images with Okou credits. When off, supported subscriptions use their own image tool.",
    ),
  ).resolves.toBeInTheDocument();
});

test("Native fallback copy shows Model native for Google AI subscriptions", async () => {
  preferences();
  const antigravity = buildProvider({
    id: "98d9d2f2-6d56-48ec-8c28-5c7333fd4070",
    type: "antigravity",
  });
  context.mocks.data.personalModelProviders([antigravity]);
  context.mocks.data.availableRunModels([
    buildRunModel({
      model: "gemini-3.5-neon",
      modelProviderId: antigravity.id,
    }),
  ]);
  context.mocks.data.userModelPreference({
    selectedModel: "gemini-3.5-neon",
    modelSettings: {},
    serviceTier: null,
    updatedAt: null,
    selectedImageModel: null,
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ImageGenerationNativeCopy]: true },
  });

  click(await findFastControl("button", "Image"));
  await expect(findImagePicker("Model native")).resolves.toBeEnabled();
});
