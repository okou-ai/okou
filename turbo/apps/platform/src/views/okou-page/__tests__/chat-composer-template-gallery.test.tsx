import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import {
  draftSyncFor,
  nextDraftReceipt,
} from "../../../mocks/handlers/api-chat-threads.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { test, expect } from "vitest";
import {
  findAction,
  getAction,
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
import { findWebsiteTemplateItem } from "@okouai/core/website-template-items";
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
    const draft = {
      draftUserMessage: { version: 1 as const, parts: [presentationPart()] },
      draftAttachments: [],
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
  });
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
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
    return respond(200, nextDraftReceipt(body.sync, body.sent));
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    return expect(editor).toHaveTextContent(deck.title);
  });
  click(await findAction("button", deck.title));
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
    const draft = {
      draftUserMessage: {
        version: 1 as const,
        parts: [part, { type: "text" as const, text: prompt }],
      },
      draftAttachments: [],
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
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
  click(await findAction("button", "Use template " + deck.title));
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
  click(await findAction("button", deck.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 4");
  const stageSlideIndices = () => {
    return Array.from(
      modal.querySelectorAll<HTMLIFrameElement>("iframe[data-slide-index]"),
    ).map((frame) => {
      return Number(frame.dataset.slideIndex);
    });
  };
  await waitFor(() => {
    expect(stageSlideIndices()).toStrictEqual([0, 1]);
  });
  expect(modal.querySelectorAll("iframe:not([data-slide-index])")).toHaveLength(
    0,
  );
  await expect(
    findAction("button", "Preview previous slide", modal),
  ).resolves.toBeDisabled();
  click(await findAction("button", "Preview next slide", modal));
  await within(modal).findByText("2 / 4");
  expect(stageSlideIndices()).toStrictEqual([0, 1, 2]);
  const stage = await within(modal).findByRole("group", {
    name: deck.title + " slide preview",
  });
  stage.focus();
  await userEvent.keyboard("{ArrowRight}");
  await within(modal).findByText("3 / 4");
  expect(stageSlideIndices()).toStrictEqual([1, 2, 3]);
  click(await findAction("button", "Preview slide 4", modal));
  await within(modal).findByText("4 / 4");
  expect(stageSlideIndices()).toStrictEqual([2, 3]);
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
  click(await findAction("button", deck.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 2");
  const firstThumbnail = () => {
    return getAction("button", "Preview slide 1", modal).querySelector(
      "iframe",
    );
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
  // Default theme relies on static thumbnail images without mounting iframes.
  expect(firstThumbnail()).toBeNull();

  // Selecting a non-default theme mounts filmstrip iframes so thumbnails reflect it.
  click(getAction("button", "Deep dive", modal));
  await waitFor(() => {
    expect(firstThumbnail()).not.toBeNull();
    expect(background(firstThumbnail()!)).toBe("#0E2A33");
  });

  // Model the gap before the browser has parsed the replacement document's head.
  const thumbnail = firstThumbnail()!;
  const doc = thumbnail.contentDocument!;
  const head = doc.head;
  head.remove();
  click(getAction("button", "Preview next slide", modal));
  expect(within(modal).getByText("2 / 2")).toBeInTheDocument();
  await waitFor(() => {
    expect(activeSlide().contentDocument!.body).toHaveTextContent("Budget");
    expect(background(activeSlide())).toBe("#0E2A33");
  });
  click(getAction("button", "Mint lab", modal));
  const mintBg = background(activeSlide());
  expect(mintBg).not.toBe("#0E2A33");

  doc.documentElement.prepend(head);
  fireEvent.load(thumbnail);
  expect(background(firstThumbnail()!)).toBe(mintBg);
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

test("chat-composer-document-templates-006 Create opened as a whole offers its types as tabs, and Document from the Create card opens its own titled page", async () => {
  await draft("Keep this draft");
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("tablist", { name: "Create" });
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
  const page = screen.getByRole("region", { name: "Document" });
  expect(getNamedButton("All capabilities", page)).toBeInTheDocument();
  expect(
    screen.queryByRole("tablist", { name: "Create" }),
  ).not.toBeInTheDocument();
  expect(
    within(page).getByRole("heading", { name: "Document" }),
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
  const eye = await screen.findByLabelText("Itemized invoice");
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
  const website = findWebsiteTemplateItem("consumer-limelight");
  if (!website) {
    throw new Error("Expected a built-in website template");
  }
  await setupPage({
    context,
    path: "/",
  });
  const picker = await openCreateTab("Website");
  const user = userEvent.setup({ delay: null });

  click(within(picker).getByLabelText("Use template Sparkling drinks"));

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
  const deck = await within(shelf).findByLabelText(
    "Use template Paper magazine",
  );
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
    const draft = {
      draftUserMessage: { version: 1 as const, parts: [presentationPart()] },
      draftAttachments: [],
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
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

test("editing during a deck upload retains the new message and leaves sending to the member", async () => {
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
  const editor = await findComposerEditor();
  await fill(editor, "Keep this follow-up");
  upload.resolve();
  await waitFor(() => {
    expect(getNamedButton("Send")).toBeEnabled();
  });
  expect(editor).toHaveTextContent("Keep this follow-up");
  expect(sent.settled()).toBeFalsy();
});
