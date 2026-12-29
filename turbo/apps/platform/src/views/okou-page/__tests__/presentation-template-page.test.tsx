import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { SOCIAL_IMAGE_BASE } from "@okouai/core/social-image-templates";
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
  serveDeck,
} from "./template-submission-fixtures.ts";

import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import {
  promptEvent,
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
const context = testContext();

async function openHome() {
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.PresentationTemplatePage]: true },
  });
  return screen.findByLabelText("Message");
}

async function openTemplatePage() {
  const editor = await openHome();
  click(await findAction("button", "Presentation"));
  const page = await screen.findByRole("region", { name: "Presentation" });
  return { editor, page };
}

function serveCustomPresentation(title = "Research atlas") {
  const pages = ["https://files.example.org/atlas-1.png"];
  const details: UserTemplateDetail = {
    id: crypto.randomUUID(),
    title,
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
  serveDeck(context, "<section data-slide>Revenue</section>");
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
  click(await findAction("button", "All capabilities", page));
  await findAction("button", "Presentation");
  expect(page).not.toBeInTheDocument();
});

test("presentation-template-page-004 a cover opens its preview from both keyboard keys and gets focus back on Escape and Close", async () => {
  serveDeck(context, "<section data-slide>Revenue</section>");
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
  const colors = await findAction("button", "Color Play · " + deck.title, page);
  expect(colors).toHaveFocus();
  await userEvent.keyboard("{Tab}");
  const use = await findAction("button", "Use template " + deck.title, page);
  expect(use).toHaveFocus();
  await userEvent.keyboard("{Enter}");
  await waitFor(() => {
    expect(editor).toHaveTextContent(deck.title);
  });
  expect(screen.queryByRole("dialog")).toBeNull();
});

test("presentation-template-page-005 the Create card keeps type tabs above preview-first templates", async () => {
  serveDeck(context, "<section data-slide>Revenue</section>");
  await openHome();
  const create = await screen.findByRole("region", { name: "Create" });
  click(within(create).getByTestId("capability-card-cover"));
  const kinds = await screen.findByRole("tablist", { name: "Create" });
  expect(getAction("tab", "Presentation", kinds)).toHaveAttribute(
    "aria-selected",
    "true",
  );
  await findAction("button", "Use template " + deck.title);
  click(await findAction("button", deck.title));
  await screen.findByRole("dialog");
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
  click(await findAction("button", "All capabilities"));
  await findAction("button", "Presentation");
  expect(transitions.startedTypes.slice(prior)).toStrictEqual([]);
  click(await findAction("button", "Scheduled tasks"));
  await screen.findByRole("region", { name: "Schedule a task" });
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

  await openHome();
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

test("presentation-template-page-009 ambient motion clips mount on hover and unmount on leave", async () => {
  await openHome();
  click(await findAction("button", "Presentation"));
  const page = await screen.findByRole("region", { name: "Presentation" });
  const cover = await findAction("button", "Fluted Glass", page);
  expect(page.querySelectorAll("video[data-ambient]")).toHaveLength(0);
  expect(cover.querySelector("video")).toBeNull();

  await userEvent.hover(cover);
  await waitFor(() => {
    const clip = cover.querySelector("video");
    expect(clip).toHaveAttribute(
      "src",
      expect.stringContaining("/cmf-v1/cmf-fluted-glass-hover-v2.mp4"),
    );
    expect(clip).toHaveAttribute("data-active", "");
  });

  await userEvent.unhover(cover);
  await waitFor(() => {
    expect(cover.querySelector("video")).toBeNull();
  });
});

test("presentation-template-page-010 the page search finds templates by words or initials and starts empty on every type", async () => {
  await openHome();
  const create = await screen.findByRole("region", { name: "Create" });
  click(within(create).getByTestId("capability-card-cover"));
  const search = await screen.findByLabelText("Search templates");
  await findAction("button", "Liquid Metal");
  await fill(search, "lm");
  await waitFor(() => {
    expect(queryAction("button", deck.title)).toBeNull();
  });
  getAction("button", "Liquid Metal");
  await fill(search, "CANDY charts");
  await findAction("button", deck.title);
  expect(queryAction("button", "Liquid Metal")).toBeNull();
  await fill(search, "no such template");
  await expect(
    screen.findByText("No matching templates"),
  ).resolves.toBeInTheDocument();
  click(await findAction("button", "Clear search"));
  await findAction("button", "Liquid Metal");
  expect(search).toHaveValue("");
  await fill(search, "lm");
  click(await findAction("tab", "Chart"));
  await expect(screen.findByLabelText("Search charts")).resolves.toHaveValue(
    "",
  );
  await findAction("button", "Word cloud");
});

test("presentation-template-page-011 a search ignores accents, sets the import card aside and is empty again after reopening", async () => {
  const item = serveCustomPresentation("Café atlas");
  const { page } = await openTemplatePage();
  const search = await within(page).findByLabelText("Search templates");
  await findAction("button", item.title, page);
  expect(within(page).getByLabelText("Import your own deck")).toBeVisible();
  await fill(search, "CAFE atl");
  await waitFor(() => {
    expect(queryAction("button", deck.title, page)).toBeNull();
  });
  getAction("button", item.title, page);
  expect(within(page).queryByLabelText("Import your own deck")).toBeNull();
  click(await findAction("button", "All capabilities", page));
  click(await findAction("button", "Presentation"));
  const reopened = await screen.findByRole("region", { name: "Presentation" });
  await expect(
    within(reopened).findByLabelText("Search templates"),
  ).resolves.toHaveValue("");
  await findAction("button", deck.title, reopened);
});

test("a document can be found by its catalog name and used under its localized name", async () => {
  const catalog = buildBuiltinTemplatesResponse();
  const notes = catalog.documents.find((item) => {
    return item.slug === "document-meeting-notes";
  })!;
  // Page tests use the English resource in every locale. Vary the API copy
  // to exercise both names without depending on any particular translation.
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, {
      ...catalog,
      documents: [
        { ...notes, title: "Board minutes", description: "Board agenda" },
      ],
    });
  });
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
    locale: "es-ES",
    featureSwitches: { [FeatureSwitchKey.PresentationTemplatePage]: true },
  });
  const editor = await screen.findByLabelText("Message");
  click(await findAction("button", "Document"));
  const search = await screen.findByLabelText("Search templates");
  await fill(search, "Board minutes");
  await findAction("button", notes.title);
  await fill(search, "bm");
  await findAction("button", notes.title);
  await fill(search, notes.title);
  click(await findAction("button", notes.title));
  const preview = await screen.findByRole("dialog");
  expect(preview).toHaveTextContent(notes.description);
  click(await findAction("button", "Use this template", preview));
  await waitFor(() => {
    expect(editor).toHaveTextContent(notes.title);
  });
});

test("presentation-template-page-012 searching charts hides a chosen chart without unchoosing it", async () => {
  await openHome();
  const create = await screen.findByRole("region", { name: "Create" });
  click(within(create).getByTestId("capability-card-cover"));
  click(await findAction("tab", "Chart"));
  const bar = await findAction("button", "Bar chart");
  click(bar);
  await waitFor(() => {
    expect(bar).toHaveAttribute("aria-pressed", "true");
  });
  const search = await screen.findByLabelText("Search charts");
  await fill(search, "word");
  await findAction("button", "Word cloud");
  expect(queryAction("button", "Bar chart")).toBeNull();
  await fill(search, "no such chart");
  await expect(
    screen.findByText("No matching charts"),
  ).resolves.toBeInTheDocument();
  click(await findAction("button", "Clear search"));
  await expect(findAction("button", "Bar chart")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

test("Add > Create lets a member preview a document, switch to Chart and keep the draft", async () => {
  const editor = await openHome();
  await fill(editor, "Keep this brief.");
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("tablist", { name: "Create" });
  click(await findAction("tab", "Document", types));
  click(await findAction("button", "Content brief"));
  await screen.findByRole("dialog");
  expect(editor).toHaveTextContent(/^Keep this brief\.$/);
  await userEvent.keyboard("{Escape}");
  click(await findAction("button", "Use template Content brief"));
  await waitFor(() => {
    expect(editor).toHaveTextContent("Content brief");
  });
  click(await findAction("tab", "Chart", types));
  await screen.findByRole("region", { name: "Chart options" });
  const bar = await findAction("button", "Bar chart");
  click(bar);
  click(await findAction("button", "Line chart"));
  expect(bar).toHaveAttribute("aria-pressed", "true");
  expect(editor).toHaveTextContent("Keep this brief.");
  // Chart keeps its logic in the page's anatomy: the output format takes the
  // second line and still clears when pressed again; the charts are not
  // filtered and the footer gains no output control.
  const outputs = await screen.findByRole("group", { name: "Output format" });
  const report = await findAction("button", "Report", outputs);
  click(report);
  expect(report).toHaveAttribute("aria-pressed", "true");
  click(report);
  expect(report).toHaveAttribute("aria-pressed", "false");
  await findAction("button", "Word cloud");
  expect(
    screen.queryByRole("combobox", { name: "Output format" }),
  ).not.toBeInTheDocument();
});

async function openImageWithPendingCatalog() {
  const gate = context.mocks.deferred<void>();
  context.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    await gate.promise;
    return respond(200, buildBuiltinTemplatesResponse());
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.PresentationTemplatePage]: true,
      [FeatureSwitchKey.ComposerImageCategories]: true,
    },
  });
  const editor = await screen.findByLabelText("Message");
  click(await findAction("button", "Image"));
  const page = await screen.findByRole("region", { name: "Image" });
  return { editor, page, gate };
}

test("Image shows social covers in All and keeps focus as custom and built-in templates arrive", async () => {
  const custom = context.mocks.deferred<void>();
  context.mocks.api(userTemplatesContract.list, async ({ respond }) => {
    await custom.promise;
    return respond(200, [
      {
        id: crypto.randomUUID(),
        title: "My illustration",
        sourceFilename: "illustration.png",
        kind: "illustration",
        coverUrl: null,
        coverHasMorePages: false,
        pageCount: null,
        visibility: "private",
        ownerUserId: "test-user-123",
        ownerDisplayName: "Workspace member",
        canManage: true,
        createdAt: "2026-06-01T00:00:00Z",
        updatedAt: "2026-06-02T00:00:00Z",
        previewAssets: [],
      },
    ]);
  });
  const { page, gate } = await openImageWithPendingCatalog();
  const all = await within(page).findByRole("tabpanel", { name: "All" });
  const card = getAction("button", "In Motion", all);
  expect(card.querySelector("img")).toHaveAttribute(
    "src",
    expect.stringContaining("/in-motion/feed.webp"),
  );
  expect(within(all).queryByText("Bauhaus")).not.toBeInTheDocument();
  card.focus();
  expect(card).toHaveFocus();

  custom.resolve();
  await findAction("button", "My illustration", all);
  expect(getAction("button", "In Motion", all)).toHaveFocus();

  gate.resolve();
  await findAction("button", "Bauhaus", all);
  expect(getAction("button", "In Motion", all)).toHaveFocus();
});

test("an image opens at full size and can be used before the catalog arrives", async () => {
  const { editor, page, gate } = await openImageWithPendingCatalog();
  click(await findAction("button", "Solar Veil", page));
  const modal = await screen.findByRole("dialog");
  const image = await within(modal).findByRole("img", { name: "Solar Veil" });
  expect(image).toHaveAttribute(
    "src",
    r2ImageTransformUrl(`${SOCIAL_IMAGE_BASE}/solar-veil/feed.webp`, {
      width: 1600,
    }),
  );
  expect(editor).not.toHaveTextContent("Solar Veil");
  click(await findAction("button", "Use this template", modal));
  await waitFor(() => {
    expect(editor).toHaveTextContent("Solar Veil");
  });
  gate.resolve();
});

test("slash Create in a thread previews a website and returns to the same draft", async () => {
  captureTemplateSubmission(context);
  await setupPage({
    context,
    path: "/chats/" + RUN_THREAD_ID,
    featureSwitches: {
      [FeatureSwitchKey.PresentationTemplatePage]: true,
      [FeatureSwitchKey.SlashActions]: true,
      [FeatureSwitchKey.ComposerWebsiteCategories]: false,
    },
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Keep this brief. /create");
  const menu = await screen.findByTestId("slash-workflow-menu");
  click(await within(menu).findByText("Create", { exact: true }));
  const types = await screen.findByRole("tablist", { name: "Create" });
  click(await findAction("tab", "Website", types));
  click(await findAction("button", "Blueprint Grid"));
  const modal = await screen.findByRole("dialog");
  expect(editor).not.toHaveTextContent("Blueprint Grid");
  click(await findAction("button", "Use this template", modal));
  await waitFor(() => {
    expect(editor).toHaveTextContent("Blueprint Grid");
  });
  click(await findAction("button", "All capabilities"));
  expect(editor).toHaveTextContent("Keep this brief.");
  expect(location.pathname).toBe("/chats/" + RUN_THREAD_ID);
  expect(types).not.toBeInTheDocument();
});

test("website purpose and search narrow the gallery before using an example", async () => {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.PresentationTemplatePage]: true,
      [FeatureSwitchKey.ComposerWebsiteCategories]: true,
    },
  });
  const editor = await screen.findByLabelText("Message");
  click(await findAction("button", "Website"));
  click(await findAction("tab", "Booking"));
  await fill(await screen.findByLabelText("Search examples"), "Blueprint Grid");
  click(await findAction("button", "Court and lesson booking"));
  const modal = await screen.findByRole("dialog");
  expect(editor).not.toHaveTextContent("book a court");
  click(await findAction("button", "Use this example", modal));
  await waitFor(() => {
    expect(editor).toHaveTextContent("book a court");
  });
  await expect(findAction("tab", "Booking")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  await expect(screen.findByLabelText("Search examples")).resolves.toHaveValue(
    "Blueprint Grid",
  );
  await expect(
    findAction("button", "Use template Court and lesson booking"),
  ).resolves.toBeInTheDocument();
});

async function openOngoingConversation() {
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 1,
        text: "Prepare a launch brief.",
      }),
      assistantEvent({
        id: "reply",
        runId,
        seqId: 2,
        text: "Your brief is ready.",
      }),
      completedEvent({ id: "done", runId, seqId: 3 }),
    ],
  });
  await setupPage({
    context,
    path: "/chats/" + RUN_THREAD_ID,
    featureSwitches: {
      [FeatureSwitchKey.PresentationTemplatePage]: true,
      [FeatureSwitchKey.SlashActions]: true,
      [FeatureSwitchKey.ComposerWebsiteCategories]: true,
    },
  });
  const reply = await screen.findByText("Your brief is ready.");
  const editor = await screen.findByLabelText("Message");
  return { reply, editor };
}

test("switching from /presentation to /website keeps the same draft and only restores the thread on close", async () => {
  const { reply, editor } = await openOngoingConversation();
  await fill(editor, "Keep this brief. ");
  for (const name of ["Presentation", "Website"]) {
    await userEvent.keyboard("/" + name.toLowerCase());
    const menu = await screen.findByTestId("slash-workflow-menu");
    click(await within(menu).findByText(name, { exact: true }));
    await screen.findByRole("heading", { name });
    expect(reply.closest("[inert]")).not.toBeNull();
    expect(editor).toHaveTextContent("Keep this brief.");
  }
  click(await findAction("button", "All capabilities"));
  expect(reply).toBeInTheDocument();
  expect(reply.closest("[inert]")).toBeNull();
});

test("Add > Create in an ongoing conversation keeps the transcript and composer mounted", async () => {
  const { reply, editor } = await openOngoingConversation();
  await fill(editor, "Use the brief.");
  await clickComposerAddMenuItem("Create");
  await findAction("button", deck.title);
  expect(reply.closest("[inert]")).not.toBeNull();
  click(await findAction("button", "Use template " + deck.title));
  await waitFor(() => {
    expect(editor).toHaveTextContent(deck.title);
  });
  click(await findAction("button", "All capabilities"));
  expect(reply).toBeInTheDocument();
  expect(reply.closest("[inert]")).toBeNull();
  expect(editor).toHaveTextContent("Use the brief.");
});
