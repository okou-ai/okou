import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { WEBSITE_TEMPLATE_ITEMS } from "@okouai/core/website-template-items";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import {
  queryAllByRoleFast,
  setupPage,
  click,
  fill,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findComposerEditor,
  expectInlineTemplateInComposer,
} from "./chat-composer-test-helpers.ts";
import { createTemplateGalleryHelpers } from "./chat-composer-template-gallery-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";

const context = testContext(),
  draft = "Outline the harbor launch.";
const options = Object.freeze([
  "Start your day with a clear plan",
  "Walk into meetings prepared",
  "Keep important emails moving",
  "Wrap up your week clearly",
  "Turn meetings into next steps",
  "Keep your invoices organized",
  "Know when competitors change",
  "See how your business is doing",
  "Catch the reply you’re waiting for",
]);
async function home() {
  const sent = createTemplateGalleryHelpers(context).mockTemplateChat();
  await setupPage({ context, path: "/" });
  return { sent, editor: await findComposerEditor() };
}
async function press(name: string) {
  click(await findFastControl("button", name));
}
async function countSlides() {
  click(await screen.findByRole("combobox", { name: "Slide count" }));
  click(await screen.findByRole("option", { name: /16.20 slides/ }));
}
async function workflows() {
  await clickComposerAddMenuItem("Workflow");
  click(await findFastControl("tab", "Advanced"));
  await screen.findByText(options[0]!);
}
async function exerciseTaskMenus(task: "Image" | "Presentation") {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.SubscriptionLinkingEntry]: true,
      [FeatureSwitchKey.ComposerImageCategories]: true,
    },
  });
  const editor = await findComposerEditor();
  const user = userEvent.setup({ delay: null });
  await press(task);
  await fill(editor, draft);
  await press("Project");
  await screen.findByRole("dialog", { name: "Select project" });
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("dialog", { name: "Select project" })).toBeNull();
  });
  await press("Use more models");
  const menu = await screen.findByRole("menu", { name: "Use more models" });
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(menu).not.toBeInTheDocument();
  });
  await findFastControl("button", `Remove ${task}`);
  expect(editor).toHaveTextContent(draft);
  await expect(findFastControl("button", "Send")).resolves.toBeEnabled();
}
test("Project and model menus keep presentation controls and Send available with a draft", async () => {
  await exerciseTaskMenus("Presentation");
  expect(
    screen.getByRole("combobox", { name: "Slide count" }),
  ).toHaveTextContent("8 slides");
});
test("Project and model menus keep image controls and Send available with a draft", async () => {
  await exerciseTaskMenus("Image");
  await expect(
    screen.findByRole("combobox", { name: "Image generation" }),
  ).resolves.toHaveAccessibleDescription("Nano Banana 3");
  expect(screen.getByLabelText("Image size · Auto size")).toBeEnabled();
});
test("mobile Presentation settings keep the count on reopen and the draft when switching tasks", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query === "(width < 640px)";
  });
  await setupPage({ context, path: "/?compose=1" });
  const editor = await findComposerEditor();
  const user = userEvent.setup({ delay: null });
  await press("Presentation");
  await fill(editor, draft);
  expect(screen.queryByLabelText("Slide count")).toBeNull();
  await press("Presentation settings");
  await countSlides();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: "Presentation settings" }),
    ).toBeNull();
  });
  await press("Presentation settings");
  await expect(
    screen.findByRole("combobox", { name: "Slide count" }),
  ).resolves.toHaveTextContent(/16.20 slides/);
  click(await screen.findByRole("combobox", { name: "Switch task" }));
  click(await screen.findByRole("option", { name: "Image" }));
  await findFastControl("button", "Image settings");
  expect(editor).toHaveTextContent(draft);
});
test("a compact desktop task menu lets the user exit Image without clearing the draft", async () => {
  const { editor } = await home();
  await press("Image");
  await fill(editor, draft);
  await press("Image settings");
  const menu = await screen.findByRole("dialog", { name: "Image settings" });
  await within(menu).findByRole("combobox", { name: "Image model" });
  click(await findFastControl("button", "Remove Image", menu));
  await waitFor(() => {
    expect(queryFastControl("button", "Image settings")).toBeNull();
  });
  expect(editor).toHaveTextContent(draft);
});
test("composer-task-chips-001 removing Presentation preserves the user's original draft", async () => {
  const { editor } = await home();
  await press("Presentation");
  await fill(editor, draft);
  await press("Remove Presentation");
  expect(editor.textContent).toBe(draft);
  expect(queryFastControl("button", "Remove Presentation")).toBeNull();
});
test("composer-task-chips-002 a launch deck sends its 16–20 slide setting and opens a clean composer", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "html" });
  const { editor, sent } = await home();
  await press("Presentation");
  await countSlides();
  await fill(editor, draft);
  await press("Send");
  await waitFor(() => {
    expect(sent.sentMessages[0]?.parts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          type: "additional_info",
          text: expect.stringContaining("Slide count: 16-20"),
        }),
      ]),
    );
    expect(sent.runPrompts[0]).toContain(draft);
    expect(location.pathname).toMatch(/^.chats./);
  });
  await findComposerEditor();
  expect(queryFastControl("button", "Remove Presentation")).toBeNull();
  expect(screen.queryByRole("combobox", { name: "Slide count" })).toBeNull();
});
test("composer-task-chips-007 choosing an image recommendation replaces Presentation and sends the image template", async () => {
  const { editor, sent } = await home();
  await clickComposerAddMenuItem("Create");
  await fill(editor, draft);
  const types = await screen.findByRole("tablist", { name: "Create" });
  click(await within(types).findByText("Image"));
  const shelf = await screen.findByRole("group", { name: "Image styles" });
  const pick = await findFastControl("button", /^Use template /i, shelf);
  const title = pick.getAttribute("aria-label")!.replace(/^Use template /i, "");
  click(pick);
  await expectInlineTemplateInComposer(title);
  expect(editor).toHaveTextContent(draft);
  await findFastControl("button", "Remove Image");
  expect(screen.queryByRole("combobox", { name: "Slide count" })).toBeNull();
  await press("Send");
  await waitFor(() => {
    expect(sent.selectedTemplates[0]).toMatchObject({ type: "illustration" });
    expect(sent.sentMessages[0]?.parts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          type: "additional_info",
          text: expect.stringMatching(/Create an image/i),
        }),
      ]),
    );
  });
});
test("composer-task-chips-012 Website presents the full recommendation shelf and attaches the chosen template", async () => {
  const { editor } = await home();
  await press("Website");
  await fill(editor, draft);
  const shelf = await screen.findByRole("region", { name: "Website examples" });
  const choices = queryAllByRoleFast("button", shelf).filter((button) => {
    return /^Use template /i.test(button.getAttribute("aria-label") ?? "");
  });
  expect(choices.length).toBeGreaterThan(5);
  const choiceIndex = 4;
  click(choices[choiceIndex]!);
  await expectInlineTemplateInComposer(
    WEBSITE_TEMPLATE_ITEMS[choiceIndex]!.title,
  );
  expect(editor).toHaveTextContent(draft);
});
test("composer-task-chips-015 Advanced workflows keeps nine ordered recommendations beside the unsent draft", async () => {
  const { editor, sent } = await home();
  await workflows();
  const shelf = Array.from(
    document.querySelectorAll('[data-slot="workflow-recommendation-tile"]'),
  );
  expect(
    shelf.map((s) => {
      return s.getAttribute("aria-label") ?? s.textContent?.trim();
    }),
  ).toStrictEqual(options);
  await fill(editor, draft);
  expect(editor.textContent).toBe(draft);
  expect(location.pathname).toBe("/");
  expect(sent.runPrompts).toStrictEqual([]);
});
test("composer-task-chips-018 editing the prepared morning brief keeps focus, the draft and the workflow identity", async () => {
  const { editor, sent } = await home();
  await workflows();
  await fill(editor, draft);
  click(await screen.findByText(options[0]!));
  await expectInlineTemplateInComposer("Morning brief");
  expect(editor).toHaveFocus();
  expect(editor).toHaveTextContent(draft);
  await userEvent.setup().paste(" Include the tides.");
  expect(editor).toHaveTextContent("Include the tides.");
  await press("Send");
  await waitFor(() => {
    expect(sent.selectedTemplates[0]).toMatchObject({
      type: "workflow",
      selection: { workflowTemplateId: "workflow-template:morning-brief" },
    });
    expect(sent.runPrompts[0]).toContain("Include the tides.");
  });
});
test("composer-task-chips-019 the reply recommendation prepares one Gmail watch with no attached template", async () => {
  const { editor, sent } = await home();
  await workflows();
  click(await screen.findByText(options.at(-1)!));
  await waitFor(() => {
    expect(editor).toHaveTextContent("watch one Gmail conversation");
  });
  expect(sent.runPrompts).toStrictEqual([]);
  await press("Send");
  await waitFor(() => {
    expect(sent.runPrompts[0]).toContain("watch one Gmail conversation");
  });
  expect(
    sent.sentMessages[0]?.parts.some((p) => {
      return p.type === "template";
    }),
  ).toBeFalsy();
});

async function draftWithBrief() {
  const asset = {
    id: crypto.randomUUID(),
    filename: "brief.txt",
    contentType: "text/plain",
    size: 5,
    url: "https://files.example.org/brief.txt",
  };
  context.mocks.upload.success(asset);
  const { editor, sent } = await home();
  await fill(editor, draft);
  await userEvent
    .setup({ delay: null })
    .upload(
      await screen.findByLabelText("Attach", { selector: "input" }),
      new File(["brief"], asset.filename, { type: asset.contentType }),
    );
  await findFastControl("button", "Remove brief.txt");
  return { editor, sent };
}

test("composer-task-chips-006 Dismissing Image and the configured deck sends only the draft and its file", async () => {
  const { sent } = await draftWithBrief();
  await press("Image");
  await press("Remove Image");
  await press("Presentation");
  await countSlides();
  await expect(
    screen.findByRole("combobox", { name: "Slide count" }),
  ).resolves.toHaveTextContent(/16.20/);
  await press("Remove Presentation");
  await press("Send");
  await waitFor(() => {
    const message = sent.sentMessages[0];
    expect(message?.parts).toHaveLength(2);
    expect(message?.parts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          type: "file",
          filenameSnapshot: "brief.txt",
        }),
        expect.objectContaining({ type: "text", text: draft }),
      ]),
    );
    expect(sent.runPrompts[0]).toBe(draft);
  });
});

test.each(["keep", "remove"] as const)(
  "A brief sent after dismissing both tasks can %s its separate inline style",
  async (style) => {
    const { editor, sent } = await draftWithBrief();
    await press("Image");
    const shelf = await screen.findByRole("group", { name: "Image styles" });
    const template = await findFastControl("button", /^Use template /i, shelf);
    click(template);
    const title = template
      .getAttribute("aria-label")!
      .replace(/^Use template /i, "");
    await expectInlineTemplateInComposer(title);
    await press("Remove Image");
    await press("Presentation");
    await countSlides();
    await press("Remove Presentation");
    if (style === "remove") {
      await fill(editor, draft);
    }
    await press("Send");
    await waitFor(() => {
      return expect(sent.sentMessages[0]).toBeDefined();
    });
    const parts = sent.sentMessages[0]!.parts;
    expect(parts).toContainEqual(
      expect.objectContaining({ type: "text", text: draft }),
    );

    expect(parts).toContainEqual(
      expect.objectContaining({ type: "file", filenameSnapshot: "brief.txt" }),
    );
    expect(
      parts.map((part) => {
        return part.type;
      }),
    ).not.toContain("additional_info");
    expect(
      parts
        .filter((part) => {
          return part.type === "template";
        })
        .map((part) => {
          return part.titleSnapshot;
        }),
    ).toStrictEqual(style === "keep" ? [title] : []);
  },
);
