import { imageModelContextPart } from "@okouai/api-contracts/contracts/image-model-context";
import { imageModelPreferenceFieldsFor } from "@okouai/api-contracts/contracts/image-models";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import {
  type UserModelPreferenceResponse,
  userModelPreferenceContract,
} from "@okouai/api-contracts/contracts/user-model-preference";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { nowDate } from "../../../lib/time.ts";
import { buildMockV2ModelsResponse } from "../../../mocks/handlers/api-models.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { accountModels } from "./chat-account-model-fixture.ts";
import { createTemplateGalleryHelpers } from "./chat-composer-template-gallery-test-helpers.ts";
import {
  composerModelTrigger,
  findComposerEditor,
} from "./chat-composer-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { closeModelPanel } from "./chat-model-panel-test-helpers.ts";

const context = testContext();
const chatModel = "GPT 5.6 Sol, Max";

function openHome() {
  return setupPage({
    context,
    path: "/",
  });
}

function imageModelPicker() {
  return screen.findByRole("combobox", { name: "Image generation" });
}

async function chooseQwen() {
  const picker = await imageModelPicker();
  await waitFor(() => {
    expect(picker).toBeEnabled();
  });
  click(picker);
  click(await screen.findByRole("option", { name: "Qwen Image 3 $$" }));
  return picker;
}

function configureChatModel() {
  accountModels(context, ["gpt-5.6-sol"], "gpt-5.6-sol", {
    "gpt-5.6-sol": { effort: "max" },
  });
}

test("The Image picker keeps the chat model available as an icon until Image is removed", async () => {
  configureChatModel();
  await openHome();
  const trigger = await composerModelTrigger(chatModel);
  expect(trigger).toHaveTextContent("5.6 Sol");
  expect(
    screen.queryByRole("combobox", { name: "Image generation" }),
  ).toBeNull();
  click(await findFastControl("button", "Image"));
  await expect(imageModelPicker()).resolves.toHaveTextContent("Nano Banana 3");
  expect(trigger).not.toHaveTextContent("5.6 Sol");
  click(trigger);
  await screen.findByRole("dialog", { name: "Chat models" });
  await closeModelPanel();
  click(await findFastControl("button", "Remove Image"));
  expect(
    screen.queryByRole("combobox", { name: "Image generation" }),
  ).toBeNull();
  await expect(composerModelTrigger(chatModel)).resolves.toHaveTextContent(
    "5.6 Sol",
  );
});

test("The composer lists available image models by vendor priority", async () => {
  const expectedOptions = [
    ["GPT Image 2.6 Sunburst Pro $$$", "OpenAI"],
    ["Nano Banana 3 $$", "Google"],
    ["Seedream 5.5 $$", "ByteDance"],
    ["Recraft V4.1 Vector Pro $$$", "Recraft"],
    ["Qwen Image 3 $$", "Alibaba"],
    ["FLUX 3.1 Image $$", "Black Forest Labs"],
  ];
  configureChatModel();
  context.mocks.data.userModelPreference({
    selectedModel: "gpt-5.6-sol",
    serviceTier: null,
    modelSettings: {},
    selectedImageModel: null,
    selectedExpandedImageModel: "bytedance-seed/seedream-5-5",
    updatedAt: "2026-12-04T07:00:00.000Z",
  });
  await openHome();
  click(await findFastControl("button", "Image"));
  const picker = await imageModelPicker();
  await waitFor(() => {
    expect(picker).toBeEnabled();
    expect(picker).toHaveTextContent("Seedream 5.5");
  });
  click(picker);
  const options = await screen.findAllByRole("option");
  expect(options).toHaveLength(expectedOptions.length + 1);
  expect(options.at(-1)).toHaveAccessibleName("Off");
  for (const [index, [name, vendor]] of expectedOptions.entries()) {
    expect(options[index]).toHaveAccessibleName(name);
    expect(
      options[index]?.querySelector('[data-slot="image-model-logo"]'),
    ).toHaveAttribute("data-vendor", vendor);
  }
});

test("Image model guidance lets users select a model by its description", async () => {
  configureChatModel();
  const writes: (string | null)[] = [];
  context.mocks.api(
    userModelPreferenceContract.updateImageModel,
    ({ body, respond }) => {
      writes.push(body.selectedImageModel);
      const saved = {
        selectedModel: "gpt-5.6-sol",
        serviceTier: null,
        modelSettings: {},
        ...imageModelPreferenceFieldsFor(body.selectedImageModel),
        updatedAt: nowDate().toISOString(),
      };
      context.mocks.data.userModelPreference(saved);
      return respond(200, saved);
    },
  );
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ImageModelGuidance]: true,
      [FeatureSwitchKey.QwenImage35]: true,
    },
  });
  click(await findFastControl("button", "Image"));
  const picker = await imageModelPicker();
  await waitFor(() => {
    expect(picker).toBeEnabled();
  });
  click(picker);
  const list = within(await screen.findByRole("listbox"));
  await expect(
    list.findByRole("option", {
      name: "Nano Banana 3 Reference photos and targeted edits $$",
    }),
  ).resolves.toBeInTheDocument();
  expect(list.getAllByRole("option", { name: /Qwen Image/u })).toHaveLength(1);
  click(list.getByText("Chinese text, posters and graphics"));
  await waitFor(() => {
    expect(writes).toStrictEqual(["alibaba/qwen-image-3/text-to-image"]);
    expect(picker).toHaveTextContent("Qwen Image 3.5");
  });
  click(picker);
  await expect(
    screen.findByRole("option", { name: /Qwen Image 3\.5/u, selected: true }),
  ).resolves.toBeInTheDocument();
});

async function selectImageModelDuringSave(outcome: "saved" | "rejected") {
  const held = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const chat = createTemplateGalleryHelpers(context).mockTemplateChat();
  context.mocks.api(
    userModelPreferenceContract.updateImageModel,
    async ({ body, respond }) => {
      held.resolve();
      await release.promise;
      if (outcome === "rejected") {
        return respond(500, {
          error: { code: "SAVE_FAILED", message: "Image model save failed" },
        });
      }
      const preference = {
        selectedModel: null,
        serviceTier: null,
        modelSettings: {},
        ...imageModelPreferenceFieldsFor(body.selectedImageModel),
        updatedAt: "2026-12-04T07:00:00.000Z",
      };
      context.mocks.data.userModelPreference(preference);
      return respond(200, preference);
    },
  );
  await openHome();
  click(await findFastControl("button", "Image"));
  const prompt = "Illustrate a lighthouse under a violet sky.";
  const editor = await findComposerEditor();
  await fill(editor, prompt);
  const picker = await chooseQwen();
  await held.promise;
  await waitFor(() => {
    expect(picker).toHaveTextContent("Qwen Image 3");
    expect(picker).toBeEnabled();
  });
  return { prompt, chat, picker, release };
}

async function openToolsModelPicker() {
  click(await findFastControl("button", "Test User"));
  const menu = await screen.findByRole("menu");
  click(within(menu).getByText("Settings"));
  const settings = await screen.findByRole("dialog");
  click(await findFastControl("button", "Tools", settings));
  return within(settings).findByRole("combobox", { name: "Model" });
}

test("Sending captures the selected image model before the default preference saves", async () => {
  const { chat, prompt, release } = await selectImageModelDuringSave("saved");
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(chat.runPrompts).toContainEqual(expect.stringContaining(prompt));
    expect(chat.sentMessages[0]?.parts).toContainEqual(
      imageModelContextPart("alibaba/qwen-image-3/text-to-image"),
    );
  });
  release.resolve();
  await expect(openToolsModelPicker()).resolves.toHaveTextContent(
    "Qwen Image 3",
  );
});

test("A rejected image model save reports the error and restores the saved model for the next run", async () => {
  const { chat, prompt, picker, release } =
    await selectImageModelDuringSave("rejected");
  release.resolve();
  await expect(
    screen.findByText("Image model save failed"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(picker).toHaveTextContent("Nano Banana 3");
    expect(picker).toBeEnabled();
  });
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(chat.runPrompts).toContainEqual(expect.stringContaining(prompt));
    expect(chat.sentMessages[0]?.parts).toContainEqual(
      imageModelContextPart("google/gemini-nano-banana-3"),
    );
  });
});

test("Rapid image model changes display immediately and save in selection order", async () => {
  const held = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const writes: (string | null)[] = [];
  context.mocks.api(
    userModelPreferenceContract.updateImageModel,
    async ({ body, respond }) => {
      const { selectedImageModel } = body;
      writes.push(selectedImageModel);
      if (selectedImageModel === "alibaba/qwen-image-3/text-to-image") {
        held.resolve();
        await release.promise;
      }
      const preference = {
        selectedModel: null,
        serviceTier: null,
        modelSettings: {},
        ...imageModelPreferenceFieldsFor(selectedImageModel),
        updatedAt: nowDate().toISOString(),
      };
      context.mocks.data.userModelPreference(preference);
      return respond(200, preference);
    },
  );
  await openHome();
  click(await findFastControl("button", "Image"));
  const picker = await chooseQwen();
  await held.promise;
  expect(picker).toHaveTextContent("Qwen Image 3");
  click(picker);
  click(await screen.findByRole("option", { name: /^Nano Banana 3 /u }));
  expect(picker).toHaveTextContent("Nano Banana 3");
  expect(writes).toStrictEqual(["alibaba/qwen-image-3/text-to-image"]);
  release.resolve();
  await waitFor(() => {
    expect(writes).toStrictEqual([
      "alibaba/qwen-image-3/text-to-image",
      "google/gemini-nano-banana-3",
    ]);
    expect(picker).toHaveTextContent("Nano Banana 3");
  });
});

test("A stale preference refresh cannot replace a confirmed image selection", async () => {
  const stale = {
    selectedModel: null,
    serviceTier: null,
    modelSettings: {},
    selectedImageModel: null,
    updatedAt: null,
  } as const;
  const saved = {
    ...stale,
    selectedImageModel: "alibaba/qwen-image-3/text-to-image",
    updatedAt: "2026-12-04T07:00:00.000Z",
  } as const;
  let preference: UserModelPreferenceResponse = stale;
  let reads = 0;
  context.mocks.api(modelsV2Contract.list, ({ respond }) => {
    reads += 1;
    return respond(200, {
      ...buildMockV2ModelsResponse(),
      preference,
    });
  });
  context.mocks.api(
    userModelPreferenceContract.updateImageModel,
    ({ respond }) => {
      return respond(200, saved);
    },
  );
  await openHome();
  click(await findFastControl("button", "Image"));
  await expect(imageModelPicker()).resolves.toHaveTextContent("Nano Banana 3");
  const initialReads = reads;
  const picker = await chooseQwen();
  await waitFor(() => {
    expect(reads).toBeGreaterThan(initialReads);
    expect(picker).toHaveTextContent("Qwen Image 3");
  });
  preference = {
    ...saved,
    selectedImageModel: null,
    selectedExpandedImageModel: "bytedance-seed/seedream-5-5",
    updatedAt: "2026-12-04T07:00:01.000Z",
  };
  context.mocks.ably.trigger("userPreferenceChanged", {
    kinds: ["defaultImageModel"],
  });
  await waitFor(() => {
    expect(picker).toHaveTextContent("Seedream 5.5");
  });
  preference = stale;
  context.mocks.ably.trigger("userPreferenceChanged", {
    kinds: ["defaultImageModel"],
  });
  await waitFor(() => {
    expect(picker).toHaveTextContent("Nano Banana 3");
  });
});

async function openFreeImageComposer(role: "admin" | "member") {
  context.mocks.data.org({
    id: "org_default",
    name: "Default Org",
    role,
  });
  createTemplateGalleryHelpers(context).mockTemplateChat({
    tier: "limited-free-1",
  });
  await openHome();
  click(await findFastControl("button", "Image"));
  return imageModelPicker();
}

async function clickRestrictedImageModel(picker: HTMLElement) {
  await waitFor(() => {
    expect(picker).toBeEnabled();
  });
  await userEvent.click(picker);
  const restricted = await screen.findByRole("option", {
    name: /GPT Image 2\.6 Sunburst/u,
  });
  await userEvent.click(within(restricted).getByText("Pro"));
}

test("A free admin can open Billing Plans directly from the composer", async () => {
  const picker = await openFreeImageComposer("admin");
  await clickRestrictedImageModel(picker);
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeVisible();
});

test("A free member can open the existing upgrade dialog from an image model without selecting it", async () => {
  const picker = await openFreeImageComposer("member");
  await clickRestrictedImageModel(picker);
  const upgrade = await screen.findByRole("dialog", { name: "Upgrade to Pro" });
  click(await findFastControl("button", "Close", upgrade));
  await waitFor(() => {
    expect(picker).toHaveFocus();
  });
  expect(picker).toHaveTextContent("Nano Banana 3");
  await userEvent.keyboard("{Enter}");
  await expect(
    screen.findByRole("option", { name: /GPT Image 2\.6 Sunburst/u }),
  ).resolves.toBeVisible();
});

test("A member can reopen the image upgrade dialog in Tools without also opening it in the composer", async () => {
  const composer = await openFreeImageComposer("member");
  const tools = await openToolsModelPicker();
  expect(composer).toBeInTheDocument();

  await clickRestrictedImageModel(tools);
  const upgrade = await screen.findByRole("dialog", { name: "Upgrade to Pro" });
  expect(screen.getAllByText("Upgrade to Pro")).toHaveLength(1);

  click(await findFastControl("button", "Close", upgrade));
  await waitFor(() => {
    expect(tools).toHaveFocus();
  });
  expect(tools).toHaveTextContent("Nano Banana 3");
  expect(composer).toHaveTextContent("Nano Banana 3");

  await clickRestrictedImageModel(tools);
  await expect(
    screen.findByRole("dialog", { name: "Upgrade to Pro" }),
  ).resolves.toBeInTheDocument();
});
