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

async function chooseIdeogram() {
  const picker = await imageModelPicker();
  await waitFor(() => {
    expect(picker).toBeEnabled();
  });
  click(picker);
  click(await screen.findByRole("option", { name: /^Ideogram 4 \$$/u }));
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
  { enabled: false, selectedLabel: "GPT Image 2", optionCount: 8, labels: [] },
  {
    enabled: true,
    selectedLabel: "Seedream 5.5",
    optionCount: 12,
    labels: [
      /^Recraft V4\.1 Vector.*\$\$\$/u,
      /^Seedream 5\.5.*\$\$/u,
      /^Krea 2 Large.*\$\$\$/u,
      /^Nano Banana 2\.1.*\$\$/u,
      /^FLUX 3\.1 Image.*\$\$/u,
      /^GPT Image 2\.6 Sunburst.*\$\$\$/u,
    ],
  },
])(
  "The expanded image model switch controls catalog visibility ($enabled)",
  async ({ enabled, selectedLabel, optionCount, labels }) => {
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
    await screen.findByRole("option", { name: /^Ideogram 4/u });
    expect(screen.getAllByRole("option")).toHaveLength(optionCount);
    expect(
      screen.queryAllByRole("option", {
        name: /^(?:Nano Banana 2|FLUX\.2 Pro) \$/u,
      }),
    ).toHaveLength(enabled ? 0 : 2);
    const options = screen.queryAllByRole("option", {
      name: /^(?:Recraft V4\.1 Vector|Seedream 5\.5|Krea 2 Large|Nano Banana 2\.1|FLUX 3\.1 Image|GPT Image 2\.6 Sunburst)/u,
    });
    expect(
      options.map((option) => {
        return option.textContent;
      }),
    ).toStrictEqual(
      labels.map((label) => {
        return expect.stringMatching(label);
      }),
    );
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
  const picker = await chooseIdeogram();
  await held.promise;
  await waitFor(() => {
    expect(picker).toHaveTextContent("Ideogram 4");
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
      imageModelContextPart("ideogram/v4"),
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
  ).resolves.toHaveTextContent("Ideogram 4");
});

test("A rejected preference save keeps the selected image model for the run", async () => {
  const { chat, prompt, release } =
    await selectImageModelDuringSave("rejected");
  release.resolve();
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(chat.runPrompts).toContainEqual(expect.stringContaining(prompt));
    expect(chat.sentMessages[0]?.parts).toContainEqual(
      imageModelContextPart("ideogram/v4"),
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
      if (selectedImageModel === "ideogram/v4") {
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
  const picker = await chooseIdeogram();
  await held.promise;
  expect(picker).toHaveTextContent("Ideogram 4");
  click(picker);
  click(await screen.findByRole("option", { name: /^Nano Banana 2 Lite /u }));
  expect(picker).toHaveTextContent("Nano Banana 2 Lite");
  expect(writes).toStrictEqual(["ideogram/v4"]);
  release.resolve();
  await waitFor(() => {
    expect(writes).toStrictEqual(["ideogram/v4", "google/nano-banana-2-lite"]);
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
    selectedImageModel: "ideogram/v4",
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
  const picker = await chooseIdeogram();
  await waitFor(() => {
    expect(reads).toBeGreaterThan(initialReads);
    expect(picker).toHaveTextContent("Ideogram 4");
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
