import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  userTemplatesContract,
  type UserTemplateDetail,
} from "@okouai/api-contracts/contracts/user-templates";
import {
  findAction,
  getAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import {
  captureTemplateSubmission,
  deck,
  presentationPart,
} from "./template-submission-fixtures.ts";

const context = testContext();

async function openHome(
  extraSwitches?: Partial<Record<FeatureSwitchKey, boolean>>,
) {
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
    featureSwitches: {
      [FeatureSwitchKey.PresentationTemplatePage]: true,
      ...extraSwitches,
    },
  });
  return screen.findByLabelText("Message");
}

async function openTemplatePage() {
  const editor = await openHome();
  click(await findAction("button", "Presentation"));
  const page = await screen.findByRole("region", { name: "Presentation" });
  return { editor, page };
}

function serveCustomPresentation() {
  const pages = ["https://files.example.org/atlas-1.png"];
  const details: UserTemplateDetail = {
    id: crypto.randomUUID(),
    title: "Research atlas",
    sourceFilename: "atlas.pptx",
    kind: "presentation",
    coverUrl: pages[0],
    coverHasMorePages: false,
    pageCount: 1,
    visibility: "private",
    ownerUserId: "test-user-123",
    ownerDisplayName: "Workspace member",
    canManage: true,
    createdAt: "2026-06-01T00:00:00Z",
    updatedAt: "2026-06-02T00:00:00Z",
    pageUrls: pages,
    sourceUrl: "https://files.example.org/atlas.pptx",
    previewAssets: [],
  };
  let deleted = false;
  context.mocks.api(userTemplatesContract.list, ({ respond }) => {
    return respond(200, deleted ? [] : [details]);
  });
  context.mocks.api(userTemplatesContract.get, ({ respond }) => {
    return respond(200, details);
  });
  context.mocks.api(userTemplatesContract.delete, ({ respond }) => {
    deleted = true;
    return respond(204);
  });
  return details;
}

test("presentation-template-page-001 a template opens its preview and is added only from the preview's Use", async () => {
  const { editor, page } = await openTemplatePage();
  click(await findAction("button", deck.title, page));
  const modal = await screen.findByRole("dialog");
  expect(editor).not.toHaveTextContent(deck.title);
  click(await findAction("button", "Use this template", modal));
  await waitFor(() => {
    expect(editor).toHaveTextContent(deck.title);
  });
});

test("presentation-template-page-002 the hover Use button sends the template without opening its preview", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const sent = captureTemplateSubmission(context);
  const { editor, page } = await openTemplatePage();
  const prompt = "Create a presentation with this template.";
  await fill(editor, prompt);
  click(await findAction("button", "Use template " + deck.title, page));
  await waitFor(() => {
    expect(editor).toHaveTextContent(deck.title);
  });
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(page).toBeInTheDocument();
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({ type: "text", text: prompt });
  expect(parts).toContainEqual(presentationPart());
});

test("presentation-template-page-003 closing the page returns to the capability cards", async () => {
  const { page } = await openTemplatePage();
  await findAction("button", deck.title, page);
  expect(queryAction("button", "Preview template " + deck.title)).toBeNull();
  click(await findAction("button", "All capabilities", page));
  await findAction("button", "Presentation");
  expect(page).not.toBeInTheDocument();
});

test("presentation-template-page-004 a cover opens its preview from both keyboard keys and gets focus back on Escape and Close", async () => {
  const { editor, page } = await openTemplatePage();
  const cover = await findAction("button", deck.title, page);
  expect(cover).toHaveAttribute("aria-haspopup", "dialog");
  for (const [key, dismiss] of [
    ["{Enter}", "Escape"],
    ["[Space]", "Close"],
  ] as const) {
    cover.focus();
    await userEvent.keyboard(key);
    const dialog = await screen.findByRole("dialog");
    await findAction("button", "Use this template", dialog);
    if (dismiss === "Escape") {
      await userEvent.keyboard("{Escape}");
    } else {
      await userEvent.click(await findAction("button", "Close", dialog));
    }
    await waitFor(() => {
      expect(cover).toHaveFocus();
    });
  }
  expect(editor).not.toHaveTextContent(deck.title);
  await userEvent.keyboard("{Tab}");
  const use = await findAction("button", "Use template " + deck.title, page);
  expect(use).toHaveFocus();
  await userEvent.keyboard("{Enter}");
  await waitFor(() => {
    expect(editor).toHaveTextContent(deck.title);
  });
  expect(screen.queryByRole("dialog")).toBeNull();
});

test("presentation-template-page-005 the Create card keeps its kinds as tabs instead of opening the page", async () => {
  await openHome();
  const create = await screen.findByRole("region", { name: "Create" });
  click(within(create).getByTestId("capability-card-cover"));
  const kinds = await screen.findByRole("tablist", { name: "Create" });
  expect(getAction("tab", "Presentation", kinds)).toHaveAttribute(
    "aria-selected",
    "true",
  );
  await findAction("button", "Preview template " + deck.title);
  expect(screen.queryByRole("region", { name: "Presentation" })).toBeNull();
});

test("presentation-template-page-006 deleting a custom template from the page returns focus to the import control", async () => {
  const item = serveCustomPresentation();
  const { page } = await openTemplatePage();
  await userEvent.click(await findAction("button", item.title, page));
  const detail = await screen.findByRole("dialog");
  await userEvent.click(await findAction("button", "Delete", detail));
  const confirmation = await screen.findByRole("dialog", {
    name: "Delete template?",
  });
  await userEvent.click(
    await findAction("button", "Delete template", confirmation),
  );
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).toBeNull();
  });
  await waitFor(() => {
    expect(document.activeElement).toHaveAccessibleName("Import your own deck");
  });
  expect(queryAction("button", item.title, page)).toBeNull();
});

test("presentation-template-page-007 opening and closing the page skips the home view transition while tray swaps keep it", async () => {
  const transitions = context.mocks.browser.viewTransition();
  await openHome();
  const prior = transitions.startedTypes.length;

  click(await findAction("button", "Presentation"));
  const page = await screen.findByRole("region", { name: "Presentation" });
  expect(transitions.startedTypes.slice(prior)).toStrictEqual([]);

  click(await findAction("button", "All capabilities", page));
  await findAction("button", "Presentation");
  expect(transitions.startedTypes.slice(prior)).toStrictEqual([]);

  const create = await screen.findByRole("region", { name: "Create" });
  click(within(create).getByTestId("capability-card-cover"));
  await screen.findByRole("tablist", { name: "Create" });
  expect(transitions.startedTypes.slice(prior)).toStrictEqual([
    ["capability-home"],
  ]);

  click(await findAction("button", "All capabilities"));
  await findAction("button", "Presentation");
  expect(transitions.startedTypes.slice(prior)).toStrictEqual([
    ["capability-home"],
    ["capability-home"],
  ]);
});

test("presentation-template-page-008 loading categorized templates keeps the grid mounted and preserves focus", async () => {
  const payload = buildBuiltinTemplatesResponse();
  const gate = context.mocks.deferred<void>();
  context.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    await gate.promise;
    return respond(200, payload);
  });

  await openHome({ [FeatureSwitchKey.NewTemplate]: true });
  click(await findAction("button", "Presentation"));
  const page = await screen.findByRole("region", { name: "Presentation" });
  const group = await within(page).findByRole("group", {
    name: "Presentation templates",
  });
  expect(group).toHaveAttribute("aria-busy", "true");

  const importInput = within(page).getByLabelText("Import your own deck");
  importInput.focus();
  expect(importInput).toHaveFocus();

  gate.resolve();
  await within(page).findByRole("tablist");
  await findAction("button", deck.title, page);

  expect(group).toBeInTheDocument();
  expect(group).not.toHaveAttribute("aria-busy");
  expect(importInput).toHaveFocus();
});

test("presentation-template-page-009 ambient motion clips stay inactive until hover and deactivate on leave", async () => {
  await openHome({ [FeatureSwitchKey.NewTemplate]: true });
  click(await findAction("button", "Presentation"));
  const page = await screen.findByRole("region", { name: "Presentation" });
  const cover = await findAction("button", "Fluted Glass", page);
  const clip = cover.querySelector("video");
  expect(clip).not.toBeNull();
  expect(clip).not.toHaveAttribute("src");
  expect(clip).not.toHaveAttribute("data-active");

  await userEvent.hover(cover);
  await waitFor(() => {
    expect(clip).toHaveAttribute(
      "src",
      expect.stringContaining("/cmf-v1/cmf-fluted-glass-hover-v2.mp4"),
    );
    expect(clip).toHaveAttribute("data-active", "");
  });

  await userEvent.unhover(cover);
  await waitFor(() => {
    expect(clip).not.toHaveAttribute("data-active");
  });
});
