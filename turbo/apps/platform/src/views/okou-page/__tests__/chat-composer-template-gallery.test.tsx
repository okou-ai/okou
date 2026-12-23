import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { test, expect, vi } from "vitest";
import {
  findAction,
  getAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import userEvent from "@testing-library/user-event";
import {
  captureTemplateSubmission,
  deck,
  serveDeck,
  presentationPart,
} from "./template-submission-fixtures.ts";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { getNamedButton } from "./chat-attachment-test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  openCreateTab,
  createTemplateGalleryHelpers,
  expectInlineTemplate,
  sendComposerMessage,
  templatePart,
} from "./chat-composer-template-gallery-test-helpers.ts";
import { userTemplatesContract } from "@okouai/api-contracts/contracts/user-templates";
import { WEBSITE_TEMPLATE_ITEMS } from "@okouai/core/website-template-items";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "@okouai/core/presentation-template-items";
import { HttpResponse } from "msw";
import {
  chatThreadDraftContract,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";

const context = testContext();

test("chat-composer-presentation-gallery-001 Deep dive is persisted with the selected template without sending", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const sent = captureTemplateSubmission(context);
  serveDeck(context, "<section data-slide>Revenue</section>");
  const saved = context.mocks.deferred<UserMessageDocument>();
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: { version: 1, parts: [presentationPart()] },
      draftAttachments: [],
    });
  });
  context.mocks.api(composerDraftContract.patch, ({ body, respond }) => {
    if (
      body.draftUserMessage?.parts.some((p) => {
        return (
          p.type === "template" &&
          p.template.type === "presentation" &&
          p.template.selection.templateId === deck.templateId &&
          p.template.selection.colorSystemId === "color-system:ocean-deep"
        );
      })
    ) {
      saved.resolve(body.draftUserMessage);
    }
    return respond(204);
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    return expect(editor).toHaveTextContent(deck.title);
  });
  click(await findAction("button", "Preview template " + deck.title));
  const modal = await screen.findByRole("dialog");
  click(await findAction("button", "Deep dive", modal));
  click(await findAction("button", "Use this template", modal));
  expect((await saved.promise).parts).toContainEqual(
    presentationPart("color-system:ocean-deep"),
  );
  expect(editor).toHaveTextContent(deck.title);
  expect(sent.settled()).toBeFalsy();
});
test("chat-composer-presentation-gallery-002 the restored ocean theme reaches the quarterly presentation request", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "html" });
  const sent = captureTemplateSubmission(context);
  const part = presentationPart("color-system:ocean-deep");
  const prompt = "Create the quarterly presentation.";
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: {
        version: 1,
        parts: [part, { type: "text", text: prompt }],
      },
      draftAttachments: [],
    });
  });
  await setupPage({ context, path: "/" });
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    return expect(editor).toHaveTextContent(prompt);
  });
  expect(editor).toHaveTextContent(deck.title);
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({ type: "text", text: prompt });
  expect(parts).toContainEqual(part);
});
test("chat-composer-presentation-gallery-003 selecting an unthemed recommendation sends its default palette", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const sent = captureTemplateSubmission(context);
  await setupPage({ context, path: "/" });
  const editor = await screen.findByLabelText("Message");
  const prompt = "Create a presentation with this template.";
  await fill(editor, prompt);
  click(await findAction("button", "Presentation"));
  click(await findAction("button", deck.title));
  await waitFor(() => {
    return expect(editor).toHaveTextContent(deck.title);
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({ type: "text", text: prompt });
  expect(parts).toContainEqual(presentationPart());
});
test("chat-composer-presentation-gallery-004 a four-slide preview respects both ends while navigating by mouse and keyboard", async () => {
  serveDeck(
    context,
    ["Plan", "Schedule", "Owners", "Budget"]
      .map((s) => {
        return "<section data-slide>" + s + "</section>";
      })
      .join(""),
  );
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Preview template " + deck.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 4");
  await expect(
    findAction("button", "Preview previous slide", modal),
  ).resolves.toBeDisabled();
  click(await findAction("button", "Preview next slide", modal));
  await within(modal).findByText("2 / 4");
  const stage = await within(modal).findByRole("group", {
    name: deck.title + " slide preview",
  });
  stage.focus();
  await userEvent.keyboard("{ArrowRight}");
  await within(modal).findByText("3 / 4");
  click(await findAction("button", "Preview slide 4", modal));
  await within(modal).findByText("4 / 4");
  stage.focus();
  await userEvent.keyboard("{ArrowRight}");
  expect(within(modal).getByText("4 / 4")).toBeVisible();
  click(await findAction("button", "Preview previous slide", modal));
  await expect(within(modal).findByText("3 / 4")).resolves.toBeVisible();
  expect(
    within(modal)
      .getByTitle(deck.title + " HTML preview")
      .getAttribute("srcdoc"),
  ).toContain("Owners");
});

test("the active slide changes theme during a thumbnail reload and the thumbnail catches up on load", async () => {
  serveDeck(
    context,
    '<section data-slide style="background-color:var(--bg)">Plan</section>' +
      '<section data-slide style="background-color:var(--bg)">Budget</section>',
  );
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Preview template " + deck.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 2");
  const firstThumbnail = () => {
    return getAction("button", "Preview slide 1", modal).querySelector(
      "iframe",
    )!;
  };
  const activeSlide = () => {
    return within(modal).getByTitle<HTMLIFrameElement>(
      deck.title + " HTML preview",
    );
  };
  const background = (frame: HTMLIFrameElement) => {
    const doc = frame.contentDocument!;
    return doc.defaultView!.getComputedStyle(doc.querySelector("section")!)
      .backgroundColor;
  };
  await waitFor(() => {
    expect(background(firstThumbnail())).toBe("#FFFFFF");
  });

  // Model the gap before the browser has parsed the replacement document's head.
  const thumbnail = firstThumbnail();
  const doc = thumbnail.contentDocument!;
  const head = doc.head;
  head.remove();
  click(getAction("button", "Preview next slide", modal));
  expect(within(modal).getByText("2 / 2")).toBeInTheDocument();
  await waitFor(() => {
    expect(activeSlide().contentDocument!.body).toHaveTextContent("Budget");
    expect(background(activeSlide())).toBe("#FFFFFF");
  });
  click(getAction("button", "Deep dive", modal));
  expect(background(activeSlide())).toBe("#0E2A33");

  doc.documentElement.prepend(head);
  fireEvent.load(thumbnail);
  expect(background(firstThumbnail())).toBe("#0E2A33");
});

const { mockTemplateChat } = createTemplateGalleryHelpers(context);

async function draft(text: string) {
  const chat = mockTemplateChat();
  await setupPage({
    context,
    path: "/",
  });
  const editor = await findComposerEditor();
  await fill(editor, text);
  return { chat, editor };
}

test("chat-composer-document-templates-002 sends Sidebar report with the existing brief only after submission", async () => {
  const brief = "Explain this proposal to my client.";
  const { chat, editor } = await draft(brief);
  const picker = within(await openCreateTab("Document"));
  const categories = within(
    await picker.findByRole("tablist", { name: "Filter by category" }),
  );
  expect(categories.getByText("All", { exact: true })).toHaveAttribute(
    "aria-selected",
    "true",
  );
  click(categories.getByText("Invoice", { exact: true }));
  await expect(
    picker.findByLabelText("Use template Itemized invoice"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(
      picker.queryByLabelText("Use template Content brief"),
    ).not.toBeInTheDocument();
    expect(
      picker.queryByLabelText("Import your own document"),
    ).not.toBeInTheDocument();
  });
  click(categories.getByText("All", { exact: true }));
  await expect(
    picker.findByLabelText("Use template Content brief"),
  ).resolves.toBeInTheDocument();
  click(categories.getByText("Reports", { exact: true }));
  click(await picker.findByLabelText("Use template Sidebar report"));
  await expectInlineTemplate("Sidebar report");
  expect(within(editor).getByText(brief, { exact: true })).toBeInTheDocument();
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  expect(document.querySelector("[data-role='user']")).not.toBeInTheDocument();

  click(getNamedButton("Send"));
  const delivered = await screen.findAllByText(brief, {
    selector: "[data-role='user'] *",
  });
  expect(delivered).toHaveLength(1);
  await waitFor(() => {
    expect(chat.sentMessages.at(-1)?.parts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          type: "text",
          text: expect.stringContaining(brief),
        }),
        expect.objectContaining({
          type: "template",
          template: {
            type: "document",
            selection: {
              documentTemplateId: "document-template:sidebar-report",
            },
          },
        }),
      ]),
    );
  });
});

test("chat-composer-document-templates-006 Create opened as a whole offers its types as tabs, and Document from the Create card has the tray to itself", async () => {
  await draft("Keep this draft");
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("tablist", { name: "Create" });
  expect(
    screen.queryByRole("tablist", { name: "Explore Okou capabilities" }),
  ).not.toBeInTheDocument();
  click(await findAction("tab", "Document", types));
  const picker = await screen.findByRole("group", {
    name: "Document templates",
  });
  await within(picker).findByRole("tablist", { name: "Filter by category" });
  expect(getAction("tab", "Document", types)).toHaveAttribute(
    "aria-selected",
    "true",
  );

  // The close control ends the tabs' row; the home's cards come back.
  click(getNamedButton("All capabilities"));
  const create = await screen.findByRole("region", { name: "Create" });
  expect(screen.queryByLabelText("Remove Document")).toBeNull();
  click(getNamedButton("Document", create));
  await screen.findByRole("tablist", { name: "Filter by category" });
  // The card has given way to the tray, which keeps Create's name and
  // titles its panel with the kind it opened on.
  const tray = screen.getByRole("region", { name: "Create" });
  expect(getNamedButton("All capabilities", tray)).toBeInTheDocument();
  expect(
    screen.queryByRole("tablist", { name: "Create" }),
  ).not.toBeInTheDocument();
  expect(
    within(tray).getByRole("heading", { name: "Document" }),
  ).toBeInTheDocument();
});

async function openDocumentTray() {
  const { editor } = await draft("Keep this draft");
  const create = await screen.findByRole("region", { name: "Create" });
  click(getNamedButton("Document", create));
  return editor;
}

test("chat-composer-document-templates-004 opens the document recommendation preview by keyboard and returns to its draft", async () => {
  const editor = await openDocumentTray();
  const eye = await screen.findByLabelText("Preview template Itemized invoice");
  eye.focus();
  await userEvent.keyboard("{Enter}");
  await screen.findByRole("dialog");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  expect(screen.getByLabelText("Remove Document")).toBeInTheDocument();
  expect(
    within(editor).getByText("Keep this draft", { exact: true }),
  ).toBeInTheDocument();
  expect(document.querySelector("[data-role='user']")).not.toBeInTheDocument();
});

test("chat-composer-document-templates-005 attaches Itemized invoice directly from the tray", async () => {
  const editor = await openDocumentTray();
  click(await screen.findByLabelText("Use template Itemized invoice"));
  const attachment = await expectInlineTemplate("Itemized invoice");
  expect(editor).toContainElement(attachment);
  expect(
    within(editor).getByText("Keep this draft", { exact: true }),
  ).toBeInTheDocument();
  expect(screen.getByLabelText("Remove Document")).toBeInTheDocument();
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  expect(document.querySelector("[data-role='user']")).not.toBeInTheDocument();
});

test("Select and send a website template", async () => {
  const chat = mockTemplateChat();
  context.mocks.api(userTemplatesContract.list, ({ respond }) => {
    return respond(200, []);
  });
  const website = WEBSITE_TEMPLATE_ITEMS[1];
  if (!website) {
    throw new Error("Expected a built-in website template");
  }
  await setupPage({
    context,
    path: "/",
  });
  const picker = await openCreateTab("Website");
  const user = userEvent.setup({ delay: null });

  click(within(picker).getByLabelText(`Use template ${website.title}`));

  await expectInlineTemplate(website.title);
  await sendComposerMessage(user, "Build this launch site");
  const sent = await waitFor(() => {
    const message = chat.sentMessages.at(-1);
    expect(message).toBeDefined();
    return message;
  });
  expect(sent && templatePart(sent).template).toStrictEqual({
    type: "website",
    selection: { websiteTemplateId: website.id },
  });
  expect(
    sent?.parts.some((part) => {
      return (
        part.type === "text" && part.text.includes("Build this launch site")
      );
    }),
  ).toBeTruthy();
});

test("chat-composer-template-tabs-001 picks a built-in deck while the custom catalog is pending", async () => {
  mockTemplateChat();
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(userTemplatesContract.list, async ({ respond }) => {
    started.resolve();
    await release.promise;
    return respond(200, []);
  });
  await setupPage({ context, path: "/" });
  const shelf = await openCreateTab("Presentation");
  await started.promise;
  const deck = await within(shelf).findByText("Paper magazine");
  expect(deck).toBeEnabled();
  click(deck);
  await expectInlineTemplate("Paper magazine");
});

function uploadedDeck(filename: string) {
  const fileType =
    "application/vnd.openxmlformats-officedocument.presentationml.presentation";
  const file = new File(["deck"], filename, { type: fileType });
  const fileId = crypto.randomUUID();
  context.mocks.upload.success({
    id: fileId,
    filename,
    contentType: file.type,
    size: file.size,
    url: "https://cdn.okou.io/artifacts/owner/import/" + filename,
  });
  return { file, fileId };
}

async function importDeck(file: File) {
  click(await findAction("button", "Presentation"));
  const input = await screen.findByLabelText("Import your own deck", {
    selector: "input",
  });
  expect(input).toHaveAttribute("accept", ".pptx,.ppt,.pdf");
  await userEvent.upload(input, file);
}

test("chat-composer-presentation-import-001 importing a deck replaces the existing chat's template with a reusable-template request", async () => {
  const sent = captureTemplateSubmission(context);
  const { file, fileId } = uploadedDeck("modern-deck.pptx");
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: { version: 1, parts: [presentationPart()] },
      draftAttachments: [],
    });
  });
  await setupPage({ context, path: "/chats/" + RUN_THREAD_ID });
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    return expect(editor).toHaveTextContent(deck.title);
  });
  await importDeck(file);
  const body = await sent.promise;
  expect(body.threadId).toBe(RUN_THREAD_ID);
  expect(body.clientThreadId).toBeUndefined();
  const parts = body.userMessage?.parts;
  expect(parts).toContainEqual({
    type: "file",
    fileId,
    filenameSnapshot: file.name,
    contentType: file.type,
  });
  expect(parts).toContainEqual({
    type: "text",
    text: "Analyse this file and save it as a reusable template.",
  });
  expect(
    parts?.find((p) => {
      return p.type === "additional_info";
    })?.text,
  ).toContain("okou user-template publish");
  expect(
    parts?.find((p) => {
      return p.type === "template";
    }),
  ).toBeUndefined();
  await waitFor(() => {
    return expect(document.querySelectorAll('[data-role="user"]')).toHaveLength(
      1,
    );
  });
});

test("chat-composer-presentation-import-002 importing from home opens the new conversation containing the deck", async () => {
  const created = context.mocks.deferred<string>();
  const sent = captureTemplateSubmission(context, ({ clientThreadId }) => {
    created.resolve(clientThreadId ?? RUN_THREAD_ID);
  });
  const { file, fileId } = uploadedDeck("new-chat-deck.pptx");
  await setupPage({ context, path: "/" });
  await importDeck(file);
  const body = await sent.promise;
  const newId = await created.promise;
  expect(body.threadId).toBe(newId);
  await waitFor(() => {
    return expect(location.pathname).toBe("/chats/" + newId);
  });
  const parts = body.userMessage?.parts;
  expect(parts).toContainEqual({
    type: "file",
    fileId,
    filenameSnapshot: file.name,
    contentType: file.type,
  });
  expect(parts).toContainEqual({
    type: "text",
    text: "Analyse this file and save it as a reusable template.",
  });
  await waitFor(() => {
    return expect(document.querySelectorAll('[data-role="user"]')).toHaveLength(
      1,
    );
  });
});

test("chat-composer-presentation-import-003 a deck import keeps its own instructions when Document opens during upload", async () => {
  const sent = captureTemplateSubmission(context);
  const { file, fileId } = uploadedDeck("pending.pptx");
  const started = context.mocks.deferred<void>();
  const upload = context.mocks.deferred<void>();
  context.mocks.http.put("https://mock-upload.r2.test/" + fileId, async () => {
    started.resolve();
    await upload.promise;
    return new HttpResponse(null, { status: 200 });
  });

  await setupPage({ context, path: "/" });
  await importDeck(file);
  await started.promise;
  const documentTask = await findAction("button", "Document");
  expect(documentTask).toBeEnabled();
  click(documentTask);
  await expect(
    screen.findByLabelText("Remove Document"),
  ).resolves.toBeVisible();
  upload.resolve();

  const { userMessage } = await sent.promise;
  const guidance = userMessage?.parts.find((part) => {
    return part.type === "additional_info";
  })?.text;
  expect(guidance).toContain("okou user-template publish");
  expect(guidance).not.toContain("Create a document.");
});

async function presentationDraft() {
  context.mocks.data.userPreferences({ presentationFormat: "html" });
  const sent = captureTemplateSubmission(context);
  await setupPage({ context, path: "/" });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Our launch");
  click(await findAction("button", "Presentation"));
  return { sent, editor };
}

test("chat-composer-presentation-options-001 the launch brief survives opening the presentation shelf", async () => {
  const { editor } = await presentationDraft();
  await screen.findByRole("group", { name: "Presentation templates" });
  expect(editor).toHaveTextContent(/^Our launch$/);
});

test("closing the presentation tray removes its controls and sends the draft as ordinary text", async () => {
  const { sent, editor } = await presentationDraft();
  await screen.findByLabelText("Slide count");
  click(await findAction("button", "All capabilities"));
  await screen.findByRole("region", { name: "Find people" });
  expect(screen.queryByLabelText("Slide count")).toBeNull();
  expect(screen.queryByLabelText("Remove Presentation")).toBeNull();
  expect(editor).toHaveTextContent(/^Our launch$/);
  click(await findAction("button", "Send"));
  expect((await sent.promise).userMessage?.parts).toStrictEqual([
    { type: "text", text: "Our launch" },
  ]);
});

test("chat-composer-presentation-options-004 a slide range is sent alongside the unchanged launch brief", async () => {
  const { sent } = await presentationDraft();
  click(await screen.findByLabelText("Slide count"));
  click(await screen.findByText("20–24 slides"));
  click(await findAction("button", "Send"));
  const { userMessage } = await sent.promise;
  expect(userMessage?.parts).toContainEqual({
    type: "text",
    text: "Our launch",
  });
  expect(
    userMessage?.parts.find((p) => {
      return p.type === "additional_info";
    })?.text,
  ).toMatch(/^Presentation mode: .+\nSlide count: 20-24$/);
});

test("chat-composer-presentation-options-005 removing presentation discards the Auto preference before sending", async () => {
  const { sent } = await presentationDraft();
  await screen.findByRole("group", { name: "Presentation templates" });
  click(await screen.findByLabelText("Slide count"));
  click(await screen.findByText("Auto"));
  click(await findAction("button", "Remove Presentation"));
  await waitFor(() => {
    return expect(
      screen.queryByRole("group", { name: "Presentation templates" }),
    ).toBeNull();
  });
  click(await findAction("button", "Send"));
  expect((await sent.promise).userMessage?.parts).toStrictEqual([
    { type: "text", text: "Our launch" },
  ]);
});

test("Keyboard preview still starts when the pointer passes over another presentation", async () => {
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  const focused = await findAction("button", "Tide");
  const skipped = await findAction("button", "Prism");
  // Leave in the same turn, before either preview delay can finish.
  fireEvent.pointerEnter(skipped, { pointerType: "mouse" });
  focused.focus();
  fireEvent.pointerLeave(skipped, { pointerType: "mouse" });
  await waitFor(() => {
    expect(focused.querySelector("video")).toHaveAttribute("src");
  });
  expect(skipped.querySelector("video")).not.toHaveAttribute("src");
});

test("presentation tabs filter the available designs and keep import in All", async () => {
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  click(await findAction("button", "Presentation"));
  await findAction("button", "Tide");
  const tray = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  expect(getAction("tab", "All", tray)).toHaveAttribute(
    "aria-selected",
    "true",
  );
  expect(within(tray).getByText("Import your own deck")).toBeVisible();
  const allPreviewButtons = queryAllByRoleFast("button", tray).filter(
    (button) => {
      return button.getAttribute("aria-label")?.startsWith("Preview template ");
    },
  );
  expect(allPreviewButtons[0]).toHaveAccessibleName(
    "Preview template Chalkboard",
  );
  const cover = getAction("button", "Tide", tray);
  expect(cover).toHaveTextContent("Motion");
  const clip = cover.querySelector("video");
  expect(clip).not.toHaveAttribute("src");
  await userEvent.hover(cover);
  await waitFor(() => {
    expect(clip).toHaveAttribute(
      "src",
      expect.stringContaining("/in-motion-v1/ambient-tide-hover-v2.mp4"),
    );
  });
  click(getAction("tab", "In Motion", tray));
  await waitFor(() => {
    expect(getAction("tab", "In Motion", tray)).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  for (const title of [
    "Tide",
    "Soundings",
    "Air",
    "Voile",
    "Canopy",
    "Borealis",
    "Prism",
    "Groove",
  ]) {
    expect(getAction("button", title, tray)).toHaveTextContent(title);
  }
  expect(within(tray).queryByText(/^Ambient /u)).toBeNull();
  expect(within(tray).queryByText("The Internet Beneath the Sea")).toBeNull();
  expect(within(tray).queryByText("Import your own deck")).toBeNull();
  expect(queryAction("button", deck.title, tray)).toBeNull();
  click(getAction("tab", "Color Play", tray));
  await findAction("button", deck.title, tray);
  expect(queryAction("button", "Tide", tray)).toBeNull();
  expect(queryAction("button", "Chalkboard", tray)).toBeNull();
  expect(queryAction("button", "Mediterranean", tray)).toBeNull();
  click(getAction("tab", "Signature Styles", tray));
  await findAction("button", "Chalkboard", tray);
  const signaturePreviewButtons = queryAllByRoleFast("button", tray).filter(
    (button) => {
      return button.getAttribute("aria-label")?.startsWith("Preview template ");
    },
  );
  expect(signaturePreviewButtons[0]).toHaveAccessibleName(
    "Preview template Chalkboard",
  );
  expect(getAction("button", "Mediterranean", tray)).toBeVisible();
  expect(getAction("button", "Bold Signal", tray)).toBeVisible();
  expect(getAction("button", "Fluted Glass", tray)).toBeVisible();
  expect(queryAction("button", deck.title, tray)).toBeNull();
  click(getAction("tab", "All", tray));
  await within(tray).findByText("Import your own deck");
});

test("an Ambient preview has one isolated player and accepts status only from that player", async () => {
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  click(await findAction("button", "Presentation"));
  const preview = await findAction("button", "Preview template Prism");
  preview.focus();
  await userEvent.keyboard("{Enter}");
  const modal = await screen.findByRole("dialog");
  const frame = await within(modal).findByTitle<HTMLIFrameElement>(
    "Why Neon Won’t Print",
  );
  expect(modal.querySelectorAll("iframe")).toHaveLength(1);
  expect(frame).toHaveAttribute("sandbox", "allow-same-origin allow-scripts");
  expect(frame.src).toContain(
    "/in-motion-v1/ambient-prism-preview.html#preview",
  );
  // The page test environment disables remote iframe loading. Give the frame
  // a browsing context before simulating messages from the external deck.
  frame.srcdoc = "<!doctype html><title>In Motion</title>";
  // srcdoc has a null origin in the test browser. Capture the outbound
  // delivery at the external frame boundary and check its actual target.
  const delivery = vi
    .spyOn(frame.contentWindow!, "postMessage")
    .mockImplementation(() => {});
  const data = {
    type: "ambient-state",
    page: 0,
    paused: false,
    background: false,
  };
  const player = {
    origin: "https://static.vm0.io",
    source: frame.contentWindow,
  };
  context.mocks.browser.message(data, { ...player, source: window });
  expect(getAction("button", "Background only", modal)).toBeDisabled();
  context.mocks.browser.message(data, { ...player, origin: "null" });
  expect(getAction("button", "Background only", modal)).toBeDisabled();
  act(() => {
    context.mocks.browser.message(data, player);
  });
  await userEvent.click(getAction("button", "Background only", modal));
  expect(delivery).toHaveBeenCalledWith(
    { type: "ambient-control", action: "background" },
    player.origin,
  );
  act(() => {
    context.mocks.browser.message({ ...data, background: true }, player);
  });
  const content = await findAction("button", "Show content", modal);
  expect(content).toBeEnabled();
  const stage = within(modal).getByRole("group", {
    name: "Prism slide preview",
  });
  content.focus();
  await userEvent.keyboard("{Shift>}{Tab}{/Shift}");
  expect(stage).toHaveFocus();
  await userEvent.click(getAction("button", "Preview next slide", modal));
  expect(stage).toHaveFocus();
  expect(delivery).toHaveBeenCalledWith(
    { type: "ambient-control", action: "next" },
    player.origin,
  );
  act(() => {
    context.mocks.browser.message("ambient-close", player);
  });
  await waitFor(() => {
    expect(preview).toHaveFocus();
  });
  await userEvent.keyboard("[Space]");
  const reopened = await screen.findByRole("dialog");
  expect(getAction("button", "Background only", reopened)).toBeDisabled();
  click(getAction("button", "Use this template", reopened));
  await waitFor(() => {
    expect(screen.getByLabelText("Message")).toHaveTextContent("Prism");
  });
});

test("the selected Ambient scene reaches the request as its own template", async () => {
  const sent = captureTemplateSubmission(context);
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Present the coastal survey.");
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Soundings"));
  await waitFor(() => {
    return expect(editor).toHaveTextContent("Soundings");
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual(
    expect.objectContaining({
      type: "template",
      template: {
        type: "presentation",
        selection: {
          templateId: "template:html-ppt-ambient-soundings",
          previewUrl: expect.stringContaining("/ambient-soundings.html"),
        },
      },
    }),
  );
});

test("selecting Chalkboard submits its fixed-theme HTML template without a colorSystemId", async () => {
  const sent = captureTemplateSubmission(context);
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Explain gravitational time dilation.");
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Chalkboard"));
  await waitFor(() => {
    return expect(editor).toHaveTextContent("Chalkboard");
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({
    type: "template",
    titleSnapshot: "Chalkboard",
    template: {
      type: "presentation",
      selection: {
        templateId: "template:html-ppt-chalkboard",
        previewUrl: expect.stringContaining("/chalkboard.html"),
      },
    },
  });
});

test("CMF templates appear in Signature Styles with hover motion, live preview player, and fixed-theme submission", async () => {
  const sent = captureTemplateSubmission(context);
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Present the architectural glass monograph.");
  click(await findAction("button", "Presentation"));
  await findAction("button", "Fluted Glass");
  const tray = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  const cover = getAction("button", "Fluted Glass", tray);
  expect(cover).toHaveTextContent("Motion");
  const clip = cover.querySelector("video");
  expect(clip).not.toHaveAttribute("src");
  await userEvent.hover(cover);
  await waitFor(() => {
    expect(clip).toHaveAttribute(
      "src",
      expect.stringContaining("/cmf-v1/cmf-fluted-glass-hover-v2.mp4"),
    );
  });
  click(getAction("tab", "In Motion", tray));
  await waitFor(() => {
    expect(getAction("tab", "In Motion", tray)).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  expect(queryAction("button", "Fluted Glass", tray)).toBeNull();
  click(getAction("tab", "Color Play", tray));
  await waitFor(() => {
    expect(getAction("tab", "Color Play", tray)).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  expect(queryAction("button", "Fluted Glass", tray)).toBeNull();
  click(getAction("tab", "Signature Styles", tray));
  await findAction("button", "Fluted Glass", tray);
  click(getAction("button", "Preview template Fluted Glass", tray));
  const modal = await screen.findByRole("dialog");
  const frame =
    await within(modal).findByTitle<HTMLIFrameElement>("Light & Structure");
  expect(frame).toHaveAttribute("sandbox", "allow-same-origin allow-scripts");
  expect(frame.src).toContain("/cmf-v1/cmf-fluted-glass-preview.html#preview");
  click(getAction("button", "Use this template", modal));
  await waitFor(() => {
    return expect(editor).toHaveTextContent("Fluted Glass");
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({
    type: "template",
    titleSnapshot: "Fluted Glass",
    template: {
      type: "presentation",
      selection: {
        templateId: "template:html-ppt-cmf-fluted-glass",
        previewUrl: expect.stringContaining("/cmf-v1/cmf-fluted-glass.html"),
      },
    },
  });
});

test("chat-composer-presentation-gallery-mediterranean fixed-theme template preserves root theme attributes and inline raster images without a theme picker", async () => {
  const mediterranean = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
    return item.slug === "mediterranean";
  });
  if (!mediterranean) {
    throw new Error("Missing mediterranean presentation template");
  }
  const rasterDataUrl =
    "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q==";
  const sent = captureTemplateSubmission(context);
  context.mocks.http.get(mediterranean.embedUrl, () => {
    return HttpResponse.html(
      `<!doctype html><html lang="en" data-color-system="riviera"><head><style>:root[data-color-system="riviera"]{--paper:#fcf8ed;}</style></head><body><section class="slide"><img src="${rasterDataUrl}" alt="Riviera cliff" /><img src="data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=" alt="Blocked svg" /><a href="data:text/html,blocked">Link</a>Casa Maris</section><section class="slide">Contents</section></body></html>`,
    );
  });
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  const editor = await screen.findByLabelText("Message");
  const prompt = "Create a Mediterranean coastal brand deck.";
  await fill(editor, prompt);
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Preview template " + mediterranean.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 2");
  expect(within(modal).queryByText("Theme")).toBeNull();
  const stageFrame = within(modal).getByTitle(
    `${mediterranean.title} HTML preview`,
  );
  const srcDoc = stageFrame.getAttribute("srcdoc") ?? "";
  expect(srcDoc).toContain('data-color-system="riviera"');
  expect(srcDoc).toContain(rasterDataUrl);
  expect(srcDoc).not.toContain("data:image/svg+xml");
  expect(srcDoc).not.toContain("data:text/html");
  click(await findAction("button", "Use this template", modal));
  await waitFor(() => {
    return expect(editor).toHaveTextContent(mediterranean.title);
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({ type: "text", text: prompt });
  expect(parts).toContainEqual({
    type: "template",
    titleSnapshot: mediterranean.title,
    template: {
      type: "presentation",
      selection: {
        templateId: mediterranean.templateId,
        previewUrl: mediterranean.embedUrl,
      },
    },
  });
});

test("Chalkboard template preview steps through data-beat elements on stage click while keeping filmstrip thumbnails in final state", async () => {
  const chalkboard = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
    return item.slug === "chalkboard";
  });
  if (!chalkboard) {
    throw new Error("Missing chalkboard presentation template");
  }
  context.mocks.http.get(chalkboard.embedUrl, () => {
    return HttpResponse.html(
      `<!doctype html><html lang="en"><body>
        <div class="slide"><section class="mural">
          <p>Opening question</p>
          <p data-beat="1">First reveal</p>
          <p data-beat="2">Second reveal</p>
          <p data-beat="0">Zero beat ignored</p>
          <p data-beat="invalid">Invalid beat ignored</p>
        </section></div>
        <div class="slide"><section class="mural">
          <p>Slide two opening</p>
          <p data-beat="1">Slide two reveal</p>
        </section></div>
      </body></html>`,
    );
  });
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Preview template " + chalkboard.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 2");

  const stage = await within(modal).findByRole("group", {
    name: `${chalkboard.title} slide preview`,
  });
  const stageFrames = Array.from(
    stage.querySelectorAll<HTMLIFrameElement>("iframe[data-slide-index]"),
  );
  expect(stageFrames).toHaveLength(2);
  const [slideOneFrame, slideTwoFrame] = stageFrames;
  expect(slideOneFrame).toHaveAttribute("sandbox", "allow-same-origin");

  // Wait for both stage iframes and filmstrip thumbnails to finish loading.
  await waitFor(() => {
    expect(
      slideOneFrame?.contentDocument?.querySelector('[data-beat="1"]'),
    ).toHaveClass("waiting");
    expect(
      slideTwoFrame?.contentDocument?.querySelector('[data-beat="1"]'),
    ).toHaveClass("waiting");
  });

  const slideOneDoc = slideOneFrame!.contentDocument!;
  const slideTwoDoc = slideTwoFrame!.contentDocument!;
  const beatOne = slideOneDoc.querySelector('[data-beat="1"]')!;
  const beatTwo = slideOneDoc.querySelector('[data-beat="2"]')!;
  const zeroBeat = slideOneDoc.querySelector('[data-beat="0"]')!;
  const invalidBeat = slideOneDoc.querySelector('[data-beat="invalid"]')!;

  expect(beatOne).toHaveClass("waiting");
  expect(beatOne).toHaveAttribute("aria-hidden", "true");
  expect(beatTwo).toHaveClass("waiting");
  expect(zeroBeat).not.toHaveClass("waiting");
  expect(invalidBeat).not.toHaveClass("waiting");

  // Filmstrip thumbnails stay in final state (no waiting class).
  const thumbnailFrames = Array.from(
    modal.querySelectorAll<HTMLIFrameElement>("iframe:not([data-slide-index])"),
  );
  expect(thumbnailFrames.length).toBeGreaterThan(0);
  await waitFor(() => {
    expect(
      thumbnailFrames[0]?.contentDocument?.querySelector('[data-beat="1"]'),
    ).not.toBeNull();
  });
  expect(
    thumbnailFrames[0]?.contentDocument?.querySelector('[data-beat="1"]'),
  ).not.toHaveClass("waiting");

  // First click reveals beat 1 with animation class.
  const user = userEvent.setup();
  await user.click(stage);
  expect(beatOne).not.toHaveClass("waiting");
  expect(beatOne).toHaveClass("arrived");
  expect(beatOne).not.toHaveAttribute("aria-hidden");
  expect(beatTwo).toHaveClass("waiting");

  // Second click reveals beat 2.
  await user.click(stage);
  expect(beatOne).not.toHaveClass("waiting");
  expect(beatOne).not.toHaveClass("arrived");
  expect(beatTwo).not.toHaveClass("waiting");
  expect(beatTwo).toHaveClass("arrived");

  // Third click advances to slide 2 at beat 0.
  await user.click(stage);
  await within(modal).findByText("2 / 2");
  expect(slideTwoDoc.querySelector('[data-beat="1"]')).toHaveClass("waiting");

  // Shift+Click at slide 2 beat 0 returns to slide 1 final beat without arrived animation.
  await user.keyboard("{Shift>}");
  await user.click(stage);
  await user.keyboard("{/Shift}");
  await within(modal).findByText("1 / 2");
  expect(beatOne).not.toHaveClass("waiting");
  expect(beatTwo).not.toHaveClass("waiting");
  expect(beatTwo).not.toHaveClass("arrived");

  // Clicking the next-slide arrow jumps directly to slide 2 at beat 0.
  await user.click(await findAction("button", "Preview next slide", modal));
  await within(modal).findByText("2 / 2");
  expect(slideTwoDoc.querySelector('[data-beat="1"]')).toHaveClass("waiting");
});
