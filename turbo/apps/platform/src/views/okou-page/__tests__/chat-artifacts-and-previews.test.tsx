import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { draftSyncFor } from "../../../mocks/handlers/api-chat-threads.ts";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import {
  chatEventsContract,
  type UserMessageDocument,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import {
  testContext,
  warmMermaidParser,
} from "../../../signals/__tests__/test-helpers.ts";
import { artifact } from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import {
  publicConversation,
  sharedBody,
} from "../../shared-thread-page/__tests__/shared-preview-boundaries.ts";
import {
  assistantRow,
  attachment,
  conversation,
  fileParts,
  serveUploaded,
  userRow,
} from "./attachment-preview-boundaries.ts";
import { openMessageFile } from "./chat-artifact-preview-test-helpers.ts";
import {
  artifactFile,
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  findNamedButton,
  findNamedLink,
  findNamedMenuItem,
  getNamedButton,
  mockAttachmentChat,
  mockMessageArtifactDetails,
  publicArtifactUrl,
  queryNamedButton,
} from "./chat-attachment-test-helpers.ts";
import {
  continuityDraft,
  continuitySidebarLink,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { fastButton } from "./chat-list-test-helpers.ts";
import { createMessageExperienceHelpers } from "./chat-message-experience-test-helpers.ts";
import { imageArtifactDetail } from "./chat-navigation-artifact-test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import {
  deck,
  presentationPart,
  serveDeck,
} from "./template-submission-fixtures.ts";

const context = testContext();
warmMermaidParser();

/** A chat whose assistant links the given Markdown document. */
async function openDocument(filename: string, markdown: string) {
  const url = publicArtifactUrl(filename);
  context.mocks.http.get(url, () => {
    return HttpResponse.text(markdown);
  });
  mockAttachmentChat(context, {
    chatEvents: [
      {
        id: `${filename}-message`,
        role: "assistant",
        content: `The [${filename}](${url}) is ready.`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: `${filename}-output`,
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
    artifacts: [artifactFile(filename, { contentType: "text/markdown" })],
  });
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
  });
  click(await findNamedLink(filename));
  const preview = await screen.findByTestId("artifact-sidebar");
  return {
    preview,
    stage: within(preview).getByTestId("artifact-sidebar-stage"),
  };
}

function pressEscape(): void {
  fireEvent.keyDown(document.activeElement ?? document.body, {
    key: "Escape",
  });
}

test("closing an expanded diagram preserves its document, source and reading position (fullscreen: false)", async () => {
  const browser = context.mocks.browser.blobDownload();
  const { preview, stage } = await openDocument(
    "release-flow.md",
    [
      "# Release flow",
      "Every release follows the same review path.",
      "```mermaid\nflowchart LR\n  Draft --> Review --> Publish\n```",
      "Publishing waits for the final review.",
    ].join("\n\n"),
  );
  const trigger = await findNamedButton("View diagram", preview);
  const inlineUrl = await waitFor(() => {
    const src = within(trigger)
      .getByRole("img", { name: "Diagram" })
      .getAttribute("src");
    expect(src).toMatch(/^blob:/u);
    return src as string;
  });
  const source = preview.querySelector<HTMLDetailsElement>(
    '[data-slot="mermaid-diagram-source"]',
  );
  if (!source) {
    throw new Error("Expected the diagram source disclosure");
  }
  click(within(source).getByText("Diagram source"));
  await waitFor(() => {
    expect(source.open).toBeTruthy();
  });
  stage.scrollTop = 120;

  click(trigger);
  const expanded = await screen.findByTestId("artifact-diagram-lightbox");
  const expandedUrl = await waitFor(() => {
    const src = within(expanded)
      .getByRole("img", { name: "diagram.svg" })
      .getAttribute("src");
    expect(src).toMatch(/^blob:/u);
    return src as string;
  });
  expect(expandedUrl).not.toBe(inlineUrl);
  click(await findNamedButton("Enter fullscreen", expanded));
  await findNamedButton("Exit fullscreen", expanded);
  click(await findNamedButton("Download", expanded));
  await waitFor(() => {
    expect(
      browser.downloads.map(({ filename }) => {
        return filename;
      }),
    ).toStrictEqual(["diagram.svg"]);
  });
  pressEscape();
  await findNamedButton("Enter fullscreen", expanded);
  pressEscape();

  await waitFor(() => {
    expect(expanded).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(browser.revokedUrls).toContain(expandedUrl);
  });
  expect(browser.revokedUrls).not.toContain(inlineUrl);
  expect(preview).toBeInTheDocument();
  expect(getNamedButton("Enter fullscreen", preview)).toBeEnabled();
  expect(stage.scrollTop).toBe(120);
  expect(source.open).toBeTruthy();
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });

  click(trigger);
  const reopened = await screen.findByTestId("artifact-diagram-lightbox");
  const reopenedUrl = await waitFor(() => {
    const src = within(reopened)
      .getByRole("img", { name: "diagram.svg" })
      .getAttribute("src");
    expect(src).toMatch(/^blob:/u);
    return src as string;
  });
  expect(reopenedUrl).not.toBe(expandedUrl);
  expect(browser.revokedUrls).not.toContain(reopenedUrl);
  click(await findNamedButton("Close", reopened));
  await waitFor(() => {
    expect(reopened).not.toBeInTheDocument();
  });
  expect(preview).toBeInTheDocument();

  click(await findNamedButton("Close artifact", preview));
  await waitFor(() => {
    expect(preview).not.toBeInTheDocument();
  });
});

test("changing document fullscreen preserves the paragraph currently being read", async () => {
  // Wider fullscreen lines wrap less, so each paragraph is shorter there.
  const paragraphHeight = { windowed: 90, fullscreen: 50 } as const;
  vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(
    function measured(this: HTMLElement) {
      const stage = this.closest<HTMLElement>(
        '[data-testid="artifact-sidebar-stage"]',
      );
      if (stage === this) {
        return new DOMRect(0, 0, 800, 100);
      }
      const mode = this.closest<HTMLElement>(
        '[data-testid="artifact-sidebar"]',
      )?.querySelector('[aria-label="Exit fullscreen"]')
        ? "fullscreen"
        : "windowed";
      if (!stage || this.tagName !== "P") {
        return new DOMRect(0, 0, 0, 0);
      }
      const height =
        mode === "fullscreen"
          ? paragraphHeight.fullscreen
          : paragraphHeight.windowed;
      const index = [...stage.querySelectorAll("p")].indexOf(
        this as HTMLParagraphElement,
      );
      return new DOMRect(0, index * height - stage.scrollTop, 800, height);
    },
  );
  const { preview, stage } = await openDocument(
    "reading-notes.md",
    Array.from({ length: 6 }, (_, index) => {
      return `Reading note ${index + 1} explains one step of the launch.`;
    }).join("\n\n"),
  );
  await expect(
    within(preview).findByText(
      "Reading note 6 explains one step of the launch.",
    ),
  ).resolves.toBeInTheDocument();
  expect(getNamedButton("Enter fullscreen", preview)).toBeEnabled();
  stage.scrollTop = 190;

  click(await findNamedButton("Enter fullscreen", preview));

  await waitFor(() => {
    expect(getNamedButton("Exit fullscreen", preview)).toBeEnabled();
  });
  expect(stage.scrollTop).toBe(110);
  stage.scrollTop = 295;

  click(await findNamedButton("Exit fullscreen", preview));

  await waitFor(() => {
    expect(getNamedButton("Enter fullscreen", preview)).toBeEnabled();
  });
  expect(stage.scrollTop).toBe(495);
});

test("chat-artifact-deletion-001 returns focus after Cancel and removes the owner's delete action after confirmation", async () => {
  const summary = artifact({ kind: "image", title: "Cove survey" });
  const file = artifactFile("shore.png", {
    artifactId: summary.id,
    title: summary.title,
    contentType: "image/png",
  });
  const legend = artifactFile("legend.png", {
    contentType: "image/png",
    title: "Survey legend",
  });
  const inventory = context.mocks.deferred<void>();
  let owned = true;
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return owned
      ? respond(
          200,
          imageArtifactDetail(summary, {
            filename: file.filename,
            fileId: summary.id,
            url: file.url,
          }),
        )
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Artifact removed" },
        });
  });
  context.mocks.api(artifactCatalogContract.delete, ({ params, respond }) => {
    if (params.artifactId !== summary.id) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Unknown artifact" },
      });
    }
    owned = false;
    return respond(200, { deleted: true });
  });
  const viewer = await openMessageFile(context, file, {
    relatedFiles: [legend],
  });
  mockMessageArtifactDetails(context, async () => {
    if (!owned) {
      await inventory.promise;
    }
    return owned ? [file, legend] : [legend];
  });
  const more = await waitFor(() => {
    const button = getNamedButton("More artifact actions", viewer);
    expect(button).toBeEnabled();
    return button;
  });
  click(more);
  click(await findNamedMenuItem("Delete"));
  const prompt = { name: "Delete Cove survey?" };
  click(getNamedButton("Cancel", await screen.findByRole("dialog", prompt)));
  await waitFor(() => {
    return expect(more).toHaveFocus();
  });
  expect(within(viewer).getByAltText(file.filename)).toHaveAttribute(
    "src",
    file.url,
  );
  click(more);
  click(await findNamedMenuItem("Delete"));
  click(getNamedButton("Delete", await screen.findByRole("dialog", prompt)));
  await expect(
    screen.findByText("Artifact deleted"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  // The legend's catalog title is supplied by the same refreshed inventory.
  click(await findNamedLink(legend.filename));
  const legendPreview = await screen.findByTestId("artifact-sidebar");
  await within(legendPreview).findByText("legend.png");
  inventory.resolve();
  await within(legendPreview).findByText("Survey legend");
  click(getNamedButton("Close artifact", legendPreview));
  click(await findNamedLink("Inspect attachment"));
  const reopened = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(reopened).findByAltText(file.filename),
  ).resolves.toHaveAttribute("src", file.url);
  await waitFor(() => {
    return expect(within(reopened).getByAltText(file.filename)).toBeVisible();
  });
  await within(reopened).findByText("shore.png");
  await expect(
    findNamedButton("Download artifact", reopened),
  ).resolves.toBeVisible();
  expect(queryNamedButton("More artifact actions", reopened)).toBeNull();
});

test("chat-artifact-deletion-004 shares a read-only attachment and offers its download", async () => {
  const file = artifactFile("visitor-map.png", {
    artifactId: "20000000-0000-4000-8000-000000000026",
    title: "Visitor map",
    contentType: "image/png",
  });
  const decision = context.mocks.deferred<void>();
  context.mocks.api(artifactCatalogContract.get, async ({ respond }) => {
    await decision.promise;
    return respond(403, {
      error: { code: "FORBIDDEN", message: "Read-only attachment" },
    });
  });
  const clipboard = context.mocks.browser.clipboardWriteText();
  const viewer = await openMessageFile(context, file);
  const share = within(viewer).getByLabelText("Share artifact");
  expect(share).toBeVisible();
  expect(share).toBeEnabled();
  decision.resolve();
  await waitFor(() => {
    expect(queryNamedButton("More artifact actions", viewer)).toBeNull();
  });
  click(share);
  await waitFor(() => {
    return expect(clipboard.writes).toContain(file.url);
  });
  click(getNamedButton("Download artifact", viewer));
  await expect(findNamedMenuItem("Download")).resolves.toBeEnabled();
  expect(queryNamedButton("More artifact actions", viewer)).toBeNull();
  expect(queryNamedButton("Delete", viewer)).toBeNull();
});

const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);

const FIRST_SOURCE = {
  type: "artifact",
  fileId: "quoted-original-file",
  filenameSnapshot: "launch.md",
  artifactId: "quoted-artifact",
} as const;
const SECOND_SOURCE = {
  type: "artifact",
  fileId: "quoted-second-file",
  filenameSnapshot: "launch.md",
} as const;

function feedbackGroup(quote: string): HTMLElement {
  const group = screen
    .getByText(quote)
    .closest<HTMLElement>("[data-structured-feedback-group]");
  if (!group) {
    throw new Error("Expected a feedback history group");
  }
  return group;
}

test("Artifact history groups by file identity and keeps filename snapshots", async () => {
  const userMessage = {
    version: 1,
    parts: [
      {
        type: "feedback",
        quote: "The original launch date is Thursday.",
        note: [],
        source: FIRST_SOURCE,
      },
      {
        type: "feedback",
        quote: "The original review is Wednesday.",
        note: [],
        source: FIRST_SOURCE,
      },
      {
        type: "feedback",
        quote: "A different file has a Friday launch.",
        note: [],
        source: SECOND_SOURCE,
      },
      {
        type: "feedback",
        quote: "The renamed file keeps its own snapshot.",
        note: [],
        source: { ...FIRST_SOURCE, filenameSnapshot: "renamed-launch.md" },
      },
    ],
  } satisfies UserMessageDocument;
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "artifact-feedback-history",
        role: "user",
        content: "Legacy fallback text",
        userMessage,
        runId: "d0000000-0000-4000-a000-000000000991",
        createdAt: "2026-08-20T12:00:00.000Z",
      },
    ],
  });

  await setupPage({ context, path: `/chats/${context.resourceId}` });

  await expect(
    screen.findByText("The original launch date is Thursday."),
  ).resolves.toBeInTheDocument();
  expect(
    feedbackGroup("The original launch date is Thursday."),
  ).toHaveTextContent("Quoted 2 parts from launch.md");
  expect(feedbackGroup("The original review is Wednesday.")).toHaveTextContent(
    "Quoted 2 parts from launch.md",
  );
  expect(
    feedbackGroup("A different file has a Friday launch."),
  ).toHaveTextContent("Quoted from launch.md");
  expect(
    feedbackGroup("The renamed file keeps its own snapshot."),
  ).toHaveTextContent("Quoted from renamed-launch.md");
});

async function openConversation(threadId: string): Promise<void> {
  click(continuitySidebarLink(threadId));
  await waitFor(() => {
    expect(continuitySidebarLink(threadId)).toHaveAttribute(
      "aria-current",
      "page",
    );
  });
}

test("Saved artifact feedback survives edit, navigation, save and send alongside mail and source-less feedback", async () => {
  const target = continuityThread(61, 1, "Artifact feedback draft");
  const neighbor = continuityThread(61, 2, "Other conversation");
  const parts = [
    {
      type: "feedback",
      quote: "Keep the original Markdown passage.",
      note: [],
      source: FIRST_SOURCE,
    },
    {
      type: "feedback",
      quote: "Keep the second file separate.",
      note: [],
      source: SECOND_SOURCE,
    },
    {
      type: "feedback",
      quote: "Keep the email context.",
      note: [],
      source: { type: "mail", id: "saved-mail", status: "draft" },
    },
    { type: "feedback", quote: "Keep ordinary reply feedback.", note: [] },
  ] satisfies UserMessageInputDocument["parts"];
  const workspace = installContinuityWorkspace(context, {
    caseId: 61,
    threads: [target, neighbor],
    drafts: new Map([[target.id, continuityDraft(parts)]]),
  });
  let sentParts: UserMessageDocument["parts"] | undefined;
  let sentPrompt: string | undefined;
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sentParts = body.userMessage?.parts;
    sentPrompt = body.prompt;
    return respond(201, {
      threadId: target.id,
      createdAt: "2026-08-20T12:01:00.000Z",
    });
  });

  await setupPage({
    context,
    path: `/chats/${target.id}`,
    ...workspace.pageOptions,
  });

  await expect(
    screen.findByText(
      "Quoted from launch.md: Keep the original Markdown passage.",
    ),
  ).resolves.toBeInTheDocument();
  const notes = screen.getAllByRole("textbox", {
    name: "Ask or comment on this quote",
  });
  const firstNote = notes[0];
  if (!firstNote) {
    throw new Error("Expected an editable artifact feedback note");
  }
  const comment = "Clarify this passage without losing its file context.";
  await userEvent.setup({ delay: null }).type(firstNote, comment);
  expect(firstNote).toHaveTextContent(comment);
  const expectedParts = [
    {
      ...parts[0],
      note: [{ type: "text", text: expect.stringContaining(comment) }],
    },
    ...parts.slice(1),
  ];
  await waitFor(() => {
    const savedDocuments = workspace.draftPatches.map((patch) => {
      return patch.draftUserMessage;
    });
    expect(savedDocuments).toContainEqual({
      version: 1,
      parts: expectedParts,
    });
  });

  await openConversation(neighbor.id);
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.toBeInTheDocument();
  await openConversation(target.id);
  await expect(screen.findByText(comment)).resolves.toBeInTheDocument();
  expect(
    screen.getByText("Quoted from launch.md: Keep the second file separate."),
  ).toBeInTheDocument();
  await waitFor(() => {
    expect(fastButton("Send")).toBeEnabled();
  });
  click(fastButton("Send"));

  await waitFor(() => {
    expect(
      sentParts?.filter((part) => {
        return part.type !== "model";
      }),
    ).toStrictEqual(expectedParts);
  });
  expect(sentPrompt).toContain(
    'Source: a file "launch.md" (file ID: quoted-original-file)',
  );
  expect(sentPrompt).toContain(
    'Source: a file "launch.md" (file ID: quoted-second-file)',
  );
  expect(sentPrompt).toContain(
    "Source: an email draft (mail draft ID: saved-mail)",
  );
  await expect(
    screen.findByText("Quoted from an email draft"),
  ).resolves.toBeInTheDocument();
  expect(
    feedbackGroup("Keep the original Markdown passage."),
  ).toHaveTextContent("Quoted from launch.md");
  expect(feedbackGroup("Keep ordinary reply feedback.")).toHaveTextContent(
    "Quoted from your reply",
  );
});

async function imageCard(name: string) {
  const img = (await screen.findByAltText(name)) as HTMLImageElement;
  await waitFor(() => {
    return expect(img.src).toContain("/cdn-cgi/image/");
  });
  fireEvent.load(img);
  return img;
}

async function previewImage(url: string) {
  const panel = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    return expect(panel.querySelector("img")).toHaveAttribute("src", url);
  });
  return panel;
}

test("chat-private-artifact-previews-004 reopening an image preserves its original and the loaded thread thumbnail", async () => {
  const file = attachment("summit.png", "image/png");
  serveUploaded(context, [file]);
  await conversation(context, { chatEvents: [userRow(fileParts([file]))] });
  const card = await imageCard(file.filename);
  const thumb = card.src;
  click(await findAction("link", "Preview " + file.filename));
  const panel = await previewImage(file.url);
  click(await findAction("button", "Close artifact", panel));
  await waitFor(() => {
    return expect(panel).not.toBeInTheDocument();
  });
  click(await findAction("link", "Preview " + file.filename));
  await previewImage(file.url);
  expect(
    within(
      document.querySelector<HTMLElement>('[data-role="user"]')!,
    ).getByAltText(file.filename),
  ).toHaveAttribute("src", thumb);
  expect(screen.queryByTestId("chat-image-preview-loading")).toBeNull();
});

test("chat-private-artifact-previews-006 a private upload keeps its original link separate from its message thumbnail", async () => {
  const file = attachment("private-marker.png", "image/png");
  serveUploaded(context, [file]);
  await conversation(context, { chatEvents: [userRow(fileParts([file]))] });
  const card = await imageCard(file.filename);
  expect(card.closest("a")).toHaveAttribute("href", file.url);
  const thumb = card.src;
  click(await findAction("link", "Preview " + file.filename));
  await previewImage(file.url);
  expect(
    within(
      document.querySelector<HTMLElement>('[data-role="user"]')!,
    ).getByAltText(file.filename),
  ).toHaveAttribute("src", thumb);
});

test("chat-private-artifact-previews-009 the assistant's two private pictures keep distinct originals while navigating", async () => {
  const first = attachment("map.png", "image/png"),
    second = attachment("survey.png", "image/png");
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      const item = [first, second].find((f) => {
        return f.path === "/artifacts/" + params.reference;
      });
      if (!item) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "No drawing" },
        });
      }
      return respond(200, {
        url: item.url,
        downloadUrl: item.url,
        expiresAt: "2099-01-01T00:00:00.000Z",
        filename: item.filename,
        contentType: item.contentType,
        target: { kind: "file", id: item.id },
      });
    },
  );
  await conversation(context, {
    chatEvents: [
      assistantRow(
        "![West map](" +
          first.path +
          ")\n\n![Site survey](" +
          second.path +
          ")",
      ),
    ],
  });
  const west = await imageCard("West map");
  const east = await imageCard("Site survey");
  const thumbs = [west.src, east.src];
  click(west);
  const dialog = await previewImage(first.url);
  click(
    await findAction(
      "button",
      "2 / 2 · " + second.path.slice("/artifacts/".length),
      dialog,
    ),
  );
  await previewImage(second.url);
  click(
    await findAction(
      "button",
      "1 / 2 · " + first.path.slice("/artifacts/".length),
      dialog,
    ),
  );
  await previewImage(first.url);
  expect(screen.getByAltText("West map")).toHaveAttribute("src", thumbs[0]);
  expect(screen.getByAltText("Site survey")).toHaveAttribute("src", thumbs[1]);
});

test("A relative map reference resolves to its signed image and opens the original in the sidebar", async () => {
  const relative = "/artifacts/f000000000004000a000000000000941.png";
  const map = attachment(
    "districts.png",
    "image/png",
    "f0000000-0000-4000-a000-000000000941",
  );
  const reference = context.mocks.deferred<string>();
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      if (!reference.settled()) {
        reference.resolve(params.reference);
      }
      return respond(200, {
        url: map.url,
        downloadUrl: map.url,
        filename: map.filename,
        contentType: map.contentType,
        target: { kind: "file", id: map.id },
        expiresAt: "2099-02-02T00:00:00.000Z",
      });
    },
  );
  await conversation(context, {
    chatEvents: [assistantRow("![District boundary](" + relative + ")")],
  });
  expect("/artifacts/" + (await reference.promise)).toBe(relative);
  const image = await imageCard("District boundary");
  const thumbnail = decodeURIComponent(image.src);
  expect(thumbnail).toContain(new URL(map.url).pathname);
  expect(thumbnail).not.toContain(relative);
  click(image);
  await previewImage(map.url);
});

function expectDocumentHeadings(preview: HTMLElement) {
  const document = within(preview).getByRole("document");
  for (let level = 1; level <= 6; level++) {
    expect(
      within(document).getByRole("heading", {
        level,
        name: `Document heading ${level}`,
      }),
    ).toBeInTheDocument();
  }
  expect(within(document).getByText("Document body copy.")).toBeInTheDocument();
}

test("Markdown documents preserve heading levels in every preview mode", async () => {
  const url = publicArtifactUrl("heading-hierarchy.md");
  context.mocks.http.get(url, () => {
    return HttpResponse.text(
      [
        ...Array.from({ length: 6 }, (_, index) => {
          const level = index + 1;
          return `${"#".repeat(level)} Document heading ${level}`;
        }),
        "Document body copy.",
      ].join("\n\n"),
    );
  });
  mockAttachmentChat(context, {
    chatEvents: [
      {
        id: "heading-hierarchy-message",
        role: "assistant",
        content: `# Chat heading\n\nChat body copy.\n\n[Heading hierarchy](${url})`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: "heading-hierarchy-output",
        sequenceNumber: 1,
        createdAt: "2026-11-20T00:00:00Z",
      },
    ],
    artifacts: [
      artifactFile("heading-hierarchy.md", { contentType: "text/markdown" }),
    ],
  });

  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
  });
  const chatHeading = await screen.findByRole("heading", {
    level: 1,
    name: "Chat heading",
  });
  click(await findNamedLink("Heading hierarchy"));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await within(sidebar).findByRole("heading", {
    level: 1,
    name: "Document heading 1",
  });
  expectDocumentHeadings(sidebar);
  click(getNamedButton("Enter fullscreen", sidebar));
  await waitFor(() => {
    expect(getNamedButton("Exit fullscreen", sidebar)).toBeInTheDocument();
  });
  expectDocumentHeadings(sidebar);
  click(getNamedButton("Exit fullscreen", sidebar));
  await waitFor(() => {
    expect(getNamedButton("Enter fullscreen", sidebar)).toBeInTheDocument();
  });
  expect(chatHeading).toBeInTheDocument();
  expect(screen.getByText("Chat body copy.")).toBeInTheDocument();
});

async function secondSlide(html: string) {
  serveDeck(context, html);
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    const draft = {
      draftUserMessage: { version: 1 as const, parts: [presentationPart()] },
      draftAttachments: [],
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    return expect(editor).toHaveTextContent(deck.title);
  });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", deck.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 2");
  const choice = await findAction("button", "Preview slide 2", modal);
  click(choice);
  await within(modal).findByText("2 / 2");
  const frame = within(modal).getByTitle(
    deck.title + " HTML preview",
  ) as HTMLIFrameElement;
  return {
    choice,
    document: new DOMParser().parseFromString(frame.srcdoc, "text/html"),
  };
}

test("presentation-preview-001 selecting the hidden second slide preserves its authored layouts", async () => {
  const { choice, document: doc } = await secondSlide(
    '<section data-okou-slide>Before</section><div class="slide" id="layout" style="display:grid" hidden inert aria-hidden="true"><section data-okou-slide id="later" style="display:flex" hidden inert aria-hidden="true">Forecast</section></div>',
  );
  expect(choice).toHaveAttribute("aria-pressed", "true");
  expect(doc.body).toHaveTextContent("Forecast");
  expect(doc.body).not.toHaveTextContent("Before");
  for (const [id, display] of [
    ["layout", "grid"],
    ["later", "flex"],
  ]) {
    const node = doc.getElementById(id);
    expect(node?.style.display).toBe(display);
    expect(node).not.toHaveAttribute("hidden");
    expect(node).not.toHaveAttribute("inert");
    expect(node).toHaveAttribute("aria-hidden", "false");
  }
});

test("presentation-preview-002 generic slides isolate the selected page and expose editable content", async () => {
  const { document: doc } = await secondSlide(
    '<section class="slide"><h1>Scope</h1></section><section class="slide"><h1>Next steps</h1></section>',
  );
  expect(doc.querySelectorAll(".slide")).toHaveLength(1);
  const heading = doc.querySelector("h1");
  expect(heading).toHaveTextContent("Next steps");
  expect(doc.body).not.toHaveTextContent("Scope");
  expect(heading).toHaveAttribute("data-okou-editor-slide-id", "slide-2");
  expect(heading).toHaveAttribute("data-okou-editor-edit-id");
});

const clip = "https://cdn.okou.io/artifacts/demo/lake.mp4";
const otherClip = "https://cdn.okou.io/artifacts/demo/night.mp4";
const publicPoster = "https://cdn.okou.io/artifacts/demo/dawn.webp";
const privatePoster =
  "https://studio.r2.cloudflarestorage.com/preview/sunrise.webp?X-Amz-Signature=local-signed-response";

function markup(src: string, poster?: string) {
  return (
    '<video controls preload="none" src="' +
    src +
    '"' +
    (poster ? ' poster="' + poster + '"' : "") +
    "></video>"
  );
}

function player(src: string) {
  return waitFor(() => {
    const element = Array.from(document.querySelectorAll("video")).find(
      (video) => {
        return video.src === src;
      },
    );
    expect(element).toBeDefined();
    return element!;
  });
}

function playback(video: HTMLVideoElement, src: string) {
  expect(video.src).toBe(src);
  expect(video.controls).toBeTruthy();
  expect(video.preload).toBe("none");
}

test("raw-video-thumbnail-001 A private poster appears only after authorization while the playable source is preserved", async () => {
  const ref = "p8s7g3n9tx.webp",
    reply = context.mocks.deferred<void>(),
    pending = context.mocks.deferred<void>();
  context.mocks.api(
    artifactReferencesContract.resolve,
    async ({ params, respond }) => {
      if (params.reference !== ref) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown cover" },
        });
      }
      if (!pending.settled()) {
        pending.resolve();
      }
      await reply.promise;
      return respond(200, {
        url: privatePoster,
        downloadUrl: privatePoster,
        downloadAllowed: true,
        expiresAt: "2099-01-01T00:00:00Z",
        filename: "sunrise.webp",
        contentType: "image/webp",
        target: { kind: "file", id: context.resourceId },
      });
    },
  );
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "assistant",
        content: markup(clip, "https://app.okou.ai/artifacts/" + ref),
        createdAt: "2026-10-10T09:00:00Z",
        runId: ATTACHMENT_RUN_ID,
        runEventId: "training-clip",
        sequenceNumber: 1,
      },
    ],
  });
  try {
    await setupPage({
      context,
      host: "app.okou.ai",
      path: "/chats/" + ATTACHMENT_THREAD_ID,
    });
    const video = await player(clip);
    await pending.promise;
    playback(video, clip);
    expect(video).not.toHaveAttribute("poster");
    reply.resolve();
    await waitFor(() => {
      return expect(video.getAttribute("poster")).toContain(
        "/cdn-cgi/image/width=800,height=500,",
      );
    });
    expect(video.getAttribute("poster")).toContain("/" + privatePoster);
    playback(video, clip);
  } finally {
    if (!reply.settled()) {
      reply.resolve();
    }
  }
});

test("raw-video-thumbnail-003 A signed-out visitor sees the public poster and can play either shared video", async () => {
  const content = [
    "Clips from the lake",
    markup(clip, publicPoster),
    markup(otherClip),
  ].join("\n\n");
  await publicConversation(context, [], [sharedBody(content)]);
  await screen.findByText("Clips from the lake");
  const dawn = await player(clip),
    night = await player(otherClip);
  playback(dawn, clip);
  playback(night, otherClip);
  expect(night).not.toHaveAttribute("poster");
  const transformed = new URL(dawn.getAttribute("poster")!);
  expect(transformed.origin).toBe("https://cdn.okou.io");
  expect(transformed.pathname).toMatch(
    /^\/cdn-cgi\/image\/[^/]+\/artifacts\/demo\/dawn\.webp$/,
  );
});
