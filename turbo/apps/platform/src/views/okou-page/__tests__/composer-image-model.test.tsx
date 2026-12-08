import { imageModelContextPart } from "@okouai/api-contracts/contracts/image-model-context";
import { imageModelPreferenceFieldsFor } from "@okouai/api-contracts/contracts/image-models";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import {
  type UserModelPreferenceResponse,
  userModelPreferenceContract,
} from "@okouai/api-contracts/contracts/user-model-preference";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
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

function openHome(enabled = true, expandedModelsEnabled = false) {
  return setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ComposerImageModelPicker]: enabled,
      [FeatureSwitchKey.ExpandedImageModels]: expandedModelsEnabled,
    },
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
  expect(trigger).toHaveTextContent("GPT 5.6 Sol");
  expect(
    screen.queryByRole("combobox", { name: "Image generation" }),
  ).toBeNull();
  click(await findFastControl("button", "Image"));
  await expect(imageModelPicker()).resolves.toHaveTextContent("GPT Image 2");
  expect(trigger).not.toHaveTextContent("GPT 5.6 Sol");
  click(trigger);
  await screen.findByRole("dialog", { name: "Chat models" });
  await closeModelPanel();
  click(await findFastControl("button", "Remove Image"));
  expect(
    screen.queryByRole("combobox", { name: "Image generation" }),
  ).toBeNull();
  await expect(composerModelTrigger(chatModel)).resolves.toHaveTextContent(
    "GPT 5.6 Sol",
  );
});

test("The composer retains its chat model label in Image mode when the switch is off", async () => {
  configureChatModel();
  await openHome(false);
  click(await findFastControl("button", "Image"));
  await findFastControl("button", "Remove Image");
  expect(
    screen.queryByRole("combobox", { name: "Image generation" }),
  ).toBeNull();
  await expect(composerModelTrigger(chatModel)).resolves.toHaveTextContent(
    "GPT 5.6 Sol",
  );
});

test.each([
  {
    enabled: false,
    selectedLabel: "GPT Image 2",
    expectedOptions: [
      ["GPT Image 2 $$$", "Text and image layouts"],
      ["GPT Image 2.5 Flare $$$ Pro", "Quick everyday images"],
      ["GPT Image 2.5 Sunburst $$$ Pro", "Precise edits to part of an image"],
      ["Nano Banana 2 $$$ Pro", "Quick image revisions"],
      ["Nano Banana 2 Lite $$", "Drafts for fewer credits"],
      ["Qwen Image 3 $$", "Chinese and multilingual text"],
      ["FLUX.2 Pro $$", "Combine multiple reference images"],
    ],
  },
  {
    enabled: true,
    selectedLabel: "Seedream 5.5",
    expectedOptions: [
      ["GPT Image 2 $$$", "Text and image layouts"],
      ["GPT Image 2.5 Flare $$$ Pro", "Quick everyday images"],
      ["GPT Image 2.5 Sunburst $$$ Pro", "Precise edits to part of an image"],
      ["GPT Image 2.6 Sunburst $$$ Pro", "Detailed, complex compositions"],
      ["Nano Banana 2 Lite $$", "Drafts for fewer credits"],
      ["Nano Banana 2.1 $$", "Keep subjects consistent across scenes"],
      ["Seedream 5.5 $$", "Images with transparent backgrounds"],
      ["Recraft V4.1 Vector $$$ Pro", "Editable vector graphics"],
      ["Qwen Image 3 $$", "Chinese and multilingual text"],
      ["FLUX 3.1 Image $$", "Realistic 4K product shots"],
    ],
  },
])(
  "The composer lists available image models by vendor priority (expanded models: $enabled)",
  async ({ enabled, selectedLabel, expectedOptions }) => {
    configureChatModel();
    context.mocks.data.userModelPreference({
      selectedModel: "gpt-5.6-sol",
      serviceTier: null,
      modelSettings: {},
      selectedImageModel: null,
      selectedExpandedImageModel: "bytedance-seed/seedream-5-5",
      updatedAt: "2026-12-04T07:00:00.000Z",
    });
    await openHome(true, enabled);
    click(await findFastControl("button", "Image"));
    const picker = await imageModelPicker();
    await waitFor(() => {
      expect(picker).toBeEnabled();
      expect(picker).toHaveTextContent(selectedLabel);
    });
    click(picker);
    const options = await screen.findAllByRole("option");
    expect(options).toHaveLength(expectedOptions.length);
    for (const [index, [name, description]] of expectedOptions.entries()) {
      expect(options[index]).toHaveAccessibleName(name);
      expect(options[index]).toHaveAccessibleDescription(description);
      expect(options[index]).toHaveTextContent(description);
    }
  },
);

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
  return { prompt, chat, release };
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
  click(await findFastControl("button", "Test User"));
  const menu = await screen.findByRole("menu");
  click(within(menu).getByText("Settings"));
  const settings = await screen.findByRole("dialog");
  click(await findFastControl("button", "Tools", settings));
  await expect(
    within(settings).findByRole("combobox", { name: "Model" }),
  ).resolves.toHaveTextContent("Qwen Image 3");
});

test("A rejected preference save keeps the selected image model for the run", async () => {
  const { chat, prompt, release } =
    await selectImageModelDuringSave("rejected");
  release.resolve();
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(chat.runPrompts).toContainEqual(expect.stringContaining(prompt));
    expect(chat.sentMessages[0]?.parts).toContainEqual(
      imageModelContextPart("alibaba/qwen-image-3/text-to-image"),
    );
  });
  expect(screen.queryByText("Image model save failed")).toBeNull();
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
  click(await screen.findByRole("option", { name: /^Nano Banana 2 Lite /u }));
  expect(picker).toHaveTextContent("Nano Banana 2 Lite");
  expect(writes).toStrictEqual(["alibaba/qwen-image-3/text-to-image"]);
  release.resolve();
  await waitFor(() => {
    expect(writes).toStrictEqual([
      "alibaba/qwen-image-3/text-to-image",
      "google/nano-banana-2-lite",
    ]);
    expect(picker).toHaveTextContent("Nano Banana 2 Lite");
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
  await expect(imageModelPicker()).resolves.toHaveTextContent("GPT Image 2");
  const initialReads = reads;
  const picker = await chooseQwen();
  await waitFor(() => {
    expect(reads).toBeGreaterThan(initialReads);
    expect(picker).toHaveTextContent("Qwen Image 3");
  });
  preference = {
    ...saved,
    selectedImageModel: "google/nano-banana-2-lite",
    updatedAt: "2026-12-04T07:00:01.000Z",
  };
  context.mocks.ably.trigger("userPreferenceChanged", {
    kinds: ["defaultImageModel"],
  });
  await waitFor(() => {
    expect(picker).toHaveTextContent("Nano Banana 2 Lite");
  });
  preference = stale;
  context.mocks.ably.trigger("userPreferenceChanged", {
    kinds: ["defaultImageModel"],
  });
  await waitFor(() => {
    expect(picker).toHaveTextContent("GPT Image 2");
  });
});

async function clickRestrictedImageModel(role: "admin" | "member") {
  context.mocks.data.org({
    id: "org_default",
    name: "Default Org",
    role,
  });
  createTemplateGalleryHelpers(context).mockTemplateChat({
    tier: "limited-free-1",
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ComposerImageModelPicker]: true,
    },
  });
  click(await findFastControl("button", "Image"));
  const picker = await imageModelPicker();
  await waitFor(() => {
    expect(picker).toBeEnabled();
  });
  click(picker);
  const restricted = await screen.findByRole("option", {
    name: /GPT Image 2\.5 Sunburst/u,
  });
  click(within(restricted).getByText("Pro"));
  return picker;
}

test("A free admin can open Billing Plans directly from the composer", async () => {
  await clickRestrictedImageModel("admin");
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeVisible();
});

test("A free member can open the existing upgrade dialog from an image model without selecting it", async () => {
  const picker = await clickRestrictedImageModel("member");
  const upgrade = await screen.findByRole("dialog", { name: "Upgrade to Pro" });
  click(await findFastControl("button", "Close", upgrade));
  await waitFor(() => {
    expect(picker).toHaveFocus();
  });
  expect(picker).toHaveTextContent("GPT Image 2");
});
