import {
  chatThreadDraftContract,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { userTemplatesContract } from "@okouai/api-contracts/contracts/user-templates";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "@okouai/core/presentation-template-items";
import { WEBSITE_TEMPLATE_ITEMS } from "@okouai/core/website-template-items";
import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  expectInlineTemplate,
  openCreateTab,
  createTemplateGalleryHelpers,
  sendComposerMessage,
  templatePart,
} from "./chat-composer-template-gallery-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  findAction,
  getAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import { RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";
import {
  captureTemplateSubmission,
  deck,
  presentationPart,
  serveDeck,
} from "./template-submission-fixtures.ts";

const context = testContext();
const { mockTemplateChat } = createTemplateGalleryHelpers(context);
const ocean = "color-system:ocean-deep";

async function openEditor(text = "") {
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const editor = await findComposerEditor();
  if (text) {
    await fill(editor, text);
  }
  return editor;
}

async function send(sent: ReturnType<typeof captureTemplateSubmission>) {
  click(await findAction("button", "Send"));
  return (await sent.promise).userMessage?.parts;
}

function restoreHomeDraft(
  parts: (
    ReturnType<typeof presentationPart> | { type: "text"; text: string }
  )[],
) {
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: { version: 1, parts },
      draftAttachments: [],
    });
  });
}

test("Using Deep dive updates the saved deck draft without starting a run", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const sent = captureTemplateSubmission(context);
  restoreHomeDraft([presentationPart()]);
  serveDeck(context, "<section data-slide>Quarterly results</section>");
  const saves: UserMessageDocument[] = [];
  context.mocks.api(composerDraftContract.patch, ({ body, respond }) => {
    if (body.draftUserMessage) {
      saves.push(body.draftUserMessage);
    }
    return respond(204);
  });
  const editor = await openEditor();
  await waitFor(() => {
    return expect(editor).toHaveTextContent(deck.title);
  });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Preview template " + deck.title));
  const preview = await screen.findByRole("dialog");
  click(await findAction("button", "Deep dive", preview));
  click(getAction("button", "Use this template", preview));
  await waitFor(() => {
    return expect(saves.at(-1)?.parts).toContainEqual(presentationPart(ocean));
  });
  expect(editor).toHaveTextContent(deck.title);
  expect(sent.settled()).toBeFalsy();
});

test("Sending a restored HTML presentation keeps the original theme and request", async () => {
  const sent = captureTemplateSubmission(context);
  context.mocks.data.userPreferences({ presentationFormat: "html" });
  const text = "Create the quarterly presentation.";
  const parts = [presentationPart(ocean), { type: "text" as const, text }];
  restoreHomeDraft(parts);
  const editor = await openEditor();
  await waitFor(() => {
    return expect(editor).toHaveTextContent(text);
  });
  expect(editor).toHaveTextContent(deck.title);
  await expect(send(sent)).resolves.toStrictEqual(
    expect.arrayContaining(parts),
  );
});

test("Filtering documents and choosing Sidebar report sends the original brief once", async () => {
  const chat = mockTemplateChat();
  const brief = "Explain this proposal to my client.";
  const editor = await openEditor(brief);
  const panel = await openCreateTab("Document");
  const shelf = within(panel);
  const categories = await shelf.findByRole("tablist", {
    name: "Filter by category",
  });
  const all = getAction("tab", "All", categories);
  expect(all).toHaveAttribute("aria-selected", "true");
  click(getAction("tab", "Invoice", categories));
  await shelf.findByLabelText("Use template Itemized invoice");
  expect(shelf.queryByLabelText("Use template Content brief")).toBeNull();
  expect(shelf.queryByLabelText("Import your own document")).toBeNull();
  click(all);
  await shelf.findByLabelText("Use template Content brief");
  click(getAction("tab", "Reports", categories));
  click(await shelf.findByLabelText("Use template Sidebar report"));
  await expectInlineTemplate("Sidebar report");
  expect(editor).toHaveTextContent(brief);
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(chat.sentMessages).toHaveLength(0);
  click(await findAction("button", "Send"));
  await expect(
    screen.findAllByText(brief, { selector: '[data-role="user"] *' }),
  ).resolves.toHaveLength(1);
  await waitFor(() => {
    return expect(chat.sentMessages.at(-1)?.parts).toContainEqual(
      expect.objectContaining({
        type: "text",
        text: expect.stringContaining(brief),
      }),
    );
  });
  expect(chat.selectedTemplates).toStrictEqual([
    {
      type: "document",
      selection: { documentTemplateId: "document-template:sidebar-report" },
    },
  ]);
});

async function invoiceTray() {
  const chat = mockTemplateChat();
  const editor = await openEditor("Keep this draft");
  const tray = await screen.findByRole("region", { name: "Create" });
  click(getAction("button", "Document", tray));
  return () => {
    expect(editor).toHaveTextContent("Keep this draft");
    expect(screen.getByLabelText("Remove Document")).toBeInTheDocument();
    expect(screen.queryByRole("dialog")).toBeNull();
    expect(chat.sentMessages).toHaveLength(0);
  };
}

test("Keyboard preview and Escape return to the unsent document brief", async () => {
  const checkDraft = await invoiceTray();
  (await screen.findByLabelText("Preview template Itemized invoice")).focus();
  await userEvent.keyboard("{Enter}");
  const preview = await screen.findByRole("dialog");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(preview).not.toBeInTheDocument();
  });
  checkDraft();
});

test("Using an invoice directly attaches it without previewing or sending", async () => {
  const checkDraft = await invoiceTray();
  click(await screen.findByLabelText("Use template Itemized invoice"));
  await expect(
    expectInlineTemplate("Itemized invoice"),
  ).resolves.toBeInTheDocument();
  checkDraft();
});

test("A website request carries the chosen design and the text typed after it", async () => {
  const chat = mockTemplateChat();
  context.mocks.api(userTemplatesContract.list, ({ respond }) => {
    return respond(200, []);
  });
  const website = WEBSITE_TEMPLATE_ITEMS[1];
  if (!website) {
    throw new Error("Expected a second website recommendation");
  }
  await openEditor();
  const picker = await openCreateTab("Website");
  click(await within(picker).findByLabelText("Use template " + website.title));
  await expectInlineTemplate(website.title);
  const text = "Build this launch site";
  await sendComposerMessage(userEvent.setup(), text);
  const message = await waitFor(() => {
    const submitted = chat.sentMessages[0];
    if (!submitted) {
      throw new Error("Waiting for the website request");
    }
    return submitted;
  });
  expect(chat.selectedTemplates).toHaveLength(1);
  expect(templatePart(message).template).toStrictEqual({
    type: "website",
    selection: { websiteTemplateId: website.id },
  });
  expect(message.parts).toContainEqual(
    expect.objectContaining({
      type: "text",
      text: expect.stringContaining(text),
    }),
  );
});

test("A slow personal catalog does not block choosing a built-in presentation", async () => {
  mockTemplateChat();
  const pending = context.mocks.deferred<void>();
  const requested = context.mocks.deferred<void>();
  context.mocks.api(userTemplatesContract.list, async ({ respond }) => {
    requested.resolve();
    await pending.promise;
    return respond(200, []);
  });
  await openEditor();
  const tray = await openCreateTab("Presentation");
  await requested.promise;
  const card = await within(tray).findByText("Paper magazine");
  expect(card).toBeEnabled();
  click(card);
  await expectInlineTemplate("Paper magazine");
  pending.resolve();
});

test.each([
  {
    entry: "existing conversation",
    filename: "modern-deck.pptx",
    existing: true,
  },
  { entry: "home", filename: "new-chat-deck.pptx", existing: false },
])(
  "Import from $entry sends the uploaded deck to the right conversation",
  async ({ filename, existing }) => {
    const created = context.mocks.deferred<string>();
    const sent = captureTemplateSubmission(context, ({ clientThreadId }) => {
      return created.resolve(clientThreadId ?? RUN_THREAD_ID);
    });
    const file = new File(["quarterly slides"], filename, {
      type: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    });
    const fileId = crypto.randomUUID();
    context.mocks.upload.success({
      id: fileId,
      filename,
      contentType: file.type,
      size: file.size,
      url: "https://cdn.okou.io/artifacts/owner/import/" + filename,
    });
    if (existing) {
      context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
        return respond(200, {
          draftUserMessage: { version: 1, parts: [presentationPart()] },
          draftAttachments: [],
        });
      });
    }
    await setupPage({
      context,
      path: existing ? "/chats/" + RUN_THREAD_ID : "/",
    });
    if (existing) {
      await expectInlineTemplate(deck.title);
    }
    click(await findAction("button", "Presentation"));
    const input = await screen.findByLabelText("Import your own deck", {
      selector: "input",
    });
    await userEvent.upload(input, file);
    const { threadId, userMessage } = await sent.promise;
    const target = existing ? RUN_THREAD_ID : await created.promise;
    expect(threadId).toBe(target);
    expect(created.settled()).toBe(!existing);
    await waitFor(() => {
      return expect(location.pathname).toBe("/chats/" + target);
    });
    const parts = userMessage?.parts;
    expect(parts).toContainEqual({
      type: "file",
      fileId,
      filenameSnapshot: filename,
      contentType: file.type,
    });
    expect(parts).toContainEqual({
      type: "text",
      text: "Analyse this file and save it as a reusable template.",
    });

    expect(
      parts?.some((p) => {
        return p.type === "template";
      }),
    ).toBeFalsy();
    expect(
      parts?.find((p) => {
        return p.type === "additional_info";
      })?.text,
    ).toContain("okou user-template publish");

    await waitFor(() => {
      return expect(
        document.querySelectorAll('[data-role="user"]'),
      ).toHaveLength(1);
    });
  },
);

const launch = { type: "text", text: "Our launch" } as const;

async function presentation(text: string) {
  context.mocks.data.userPreferences({ presentationFormat: "html" });
  const sent = captureTemplateSubmission(context);
  await openEditor(text);
  click(await findAction("button", "Presentation"));
  return sent;
}

test("Returning to all capabilities clears presentation mode before sending", async () => {
  const sent = await presentation(launch.text);
  await screen.findByLabelText("Slide count");
  click(await findAction("button", "All capabilities"));
  await screen.findByRole("region", { name: "Find people" });
  expect(screen.queryByLabelText("Slide count")).toBeNull();
  expect(screen.queryByLabelText("Remove Presentation")).toBeNull();
  await expect(send(sent)).resolves.toStrictEqual([launch]);
});

test("An explicit slide range accompanies the unmodified launch brief", async () => {
  const sent = await presentation(launch.text);
  click(await screen.findByLabelText("Slide count"));
  click(await screen.findByText("20–24 slides"));
  const parts = await send(sent);
  expect(parts).toContainEqual(launch);
  expect(
    parts?.find((p) => {
      return p.type === "additional_info";
    })?.text,
  ).toMatch(/^Presentation mode: .+\nSlide count: 20-24$/u);
});

test("Removing Presentation also removes the automatic slide count instruction", async () => {
  const sent = await presentation(launch.text);
  click(await screen.findByLabelText("Slide count"));
  click(await screen.findByText("Auto"));
  click(await findAction("button", "Remove Presentation"));
  await waitFor(() => {
    return expect(
      screen.queryByRole("group", { name: "Presentation templates" }),
    ).toBeNull();
  });
  await expect(send(sent)).resolves.toStrictEqual([launch]);
});

test("Prism accepts controls only from its own player and resets on reopen", async () => {
  await openEditor();
  click(await findAction("button", "Presentation"));
  const trigger = await findAction("button", "Preview template Prism");
  trigger.focus();
  const user = userEvent.setup();
  await user.keyboard("{Enter}");
  const modal = await screen.findByRole("dialog");
  const view = within(modal);
  const frame = await view.findByTitle<HTMLIFrameElement>(
    "Why Neon Won’t Print",
  );
  expect(modal.querySelectorAll("iframe")).toHaveLength(1);
  expect(frame.src).toContain(
    "/in-motion-v1/ambient-prism-preview.html#preview",
  );
  expect(frame).toHaveAttribute("sandbox", "allow-same-origin allow-scripts");
  // The page harness disables remote frame loading. Supply the external player window.
  frame.srcdoc = "<title>Prism</title>";
  const source = frame.contentWindow;
  if (!source) {
    throw new Error("Missing presentation player");
  }
  const post = vi.spyOn(source, "postMessage").mockImplementation(() => {});
  const origin = "https://static.vm0.io";
  const state = {
    type: "ambient-state",
    page: 0,
    paused: false,
    background: false,
  };
  const control = getAction("button", "Background only", modal);
  for (const sender of [
    { origin, source: window },
    { origin: "null", source },
  ]) {
    context.mocks.browser.message(state, sender);
    expect(control).toBeDisabled();
  }
  function receive(data: unknown) {
    act(() => {
      context.mocks.browser.message(data, { origin, source });
    });
  }
  receive(state);
  expect(control).toBeEnabled();
  click(control);
  expect(post).toHaveBeenCalledWith(
    { type: "ambient-control", action: "background" },
    origin,
  );
  receive({ ...state, background: true });
  await expect(
    findAction("button", "Show content", modal),
  ).resolves.toBeEnabled();
  await user.click(getAction("button", "Preview next slide", modal));
  expect(
    view.getByRole("group", { name: "Prism slide preview" }),
  ).toHaveFocus();
  expect(post).toHaveBeenCalledWith(
    { type: "ambient-control", action: "next" },
    origin,
  );
  receive("ambient-close");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  await user.keyboard("[Space]");
  const reopened = await screen.findByRole("dialog");
  expect(getAction("button", "Background only", reopened)).toBeDisabled();
  click(getAction("button", "Use this template", reopened));
  await expectInlineTemplate("Prism");
});

async function expectFixedDesign(
  sent: ReturnType<typeof captureTemplateSubmission>,
  title: string,
  brief: string,
  templateId: string,
  previewUrl: string,
) {
  await expectInlineTemplate(title);
  const parts = await send(sent);
  expect(parts).toContainEqual({ type: "text", text: brief });
  expect(parts).toContainEqual({
    type: "template",
    titleSnapshot: title,
    template: {
      type: "presentation",
      selection: {
        templateId,
        previewUrl: expect.stringContaining(previewUrl),
      },
    },
  });
}

test("Chalkboard uses its own palette for a science presentation", async () => {
  const brief = "Explain gravitational time dilation.";
  const sent = await presentation(brief);
  click(await findAction("button", "Chalkboard"));
  expect(screen.queryByRole("dialog")).toBeNull();
  await expectFixedDesign(
    sent,
    "Chalkboard",
    brief,
    "template:html-ppt-chalkboard",
    "/chalkboard.html",
  );
});

test("Fluted Glass previews in Signature Styles and sends the fixed glass design", async () => {
  const brief = "Explain how architects use glass.";
  const sent = await presentation(brief);
  const tray = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  const cover = await findAction("button", "Fluted Glass", tray);
  const video = cover.querySelector("video");
  expect(video).not.toHaveAttribute("src");
  await userEvent.hover(cover);
  await waitFor(() => {
    return expect(video?.src).toContain(
      "/cmf-v1/cmf-fluted-glass-hover-v2.mp4",
    );
  });
  for (const name of ["In Motion", "Color Play"]) {
    const tab = getAction("tab", name, tray);
    click(tab);
    await waitFor(() => {
      return expect(tab).toHaveAttribute("aria-selected", "true");
    });
    expect(queryAction("button", "Fluted Glass", tray)).toBeNull();
  }
  click(getAction("tab", "Signature Styles", tray));
  click(await findAction("button", "Preview template Fluted Glass", tray));
  const modal = await screen.findByRole("dialog");
  const stage =
    await within(modal).findByTitle<HTMLIFrameElement>("Light & Structure");
  expect(stage.src).toContain("/cmf-v1/cmf-fluted-glass-preview.html#preview");
  expect(stage).toHaveAttribute("sandbox", "allow-same-origin allow-scripts");
  click(getAction("button", "Use this template", modal));
  await expectFixedDesign(
    sent,
    "Fluted Glass",
    brief,
    "template:html-ppt-cmf-fluted-glass",
    "/cmf-v1/cmf-fluted-glass.html",
  );
});

test("Mediterranean keeps the fixed theme and JPEG while filtering unsafe embedded links", async () => {
  const design = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
    return item.slug === "mediterranean";
  });
  if (!design) {
    throw new Error("Missing Mediterranean deck");
  }
  const photo = "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQABAAD/2Q==";
  context.mocks.http.get(design.embedUrl, () => {
    return HttpResponse.html(`<!doctype html><html data-color-system="riviera"><body>
 <section class="slide">Coast<img alt="Beach" src="${photo}"><img alt="Vector" src="data:image/svg+xml;base64,PHN2Zz48L3N2Zz4="><a href="data:text/html,blocked">Details</a></section>
 <section class="slide">Hills</section></body></html>`);
  });
  const brief = "Plan a trip to the Mediterranean.";
  const sent = await presentation(brief);
  click(await findAction("button", "Preview template " + design.title));
  const modal = await screen.findByRole("dialog");
  const preview = within(modal);
  await preview.findByText("1 / 2");
  expect(preview.queryByText("Theme")).toBeNull();
  const html = preview
    .getByTitle(design.title + " HTML preview")
    .getAttribute("srcdoc");
  expect(html).toContain('data-color-system="riviera"');
  expect(html).toContain(photo);
  expect(html).not.toMatch(/data:(image\/svg\+xml|text\/html)/u);
  click(getAction("button", "Use this template", modal));
  await expectFixedDesign(
    sent,
    design.title,
    brief,
    design.templateId,
    design.embedUrl,
  );
});
