import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { draftSyncFor } from "../../../mocks/handlers/api-chat-threads.ts";
import {
  chatThreadDraftContract,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { attachment, serveReference } from "./attachment-preview-boundaries.ts";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  feedbackItems,
  selectPassage,
} from "./chat-capability-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  createChatRunFixtures,
  findButton,
  findEnabledButton,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";
import {
  findAction,
  getAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();
const imagePrefix = "https://cdn.okou.io/artifacts/coastal-studio/run/";
const siteUrl = "https://seaside-inn.okou.app/";
const siteCover = `${imagePrefix}site-cover.png`;

function quotedMediaTray(): HTMLElement | null {
  return document.querySelector<HTMLElement>("[data-composer-quoted-media]");
}

function installMediaConversation({
  markdown,
  quote = true,
  onSendRequest,
}: {
  readonly markdown: string;
  readonly quote?: boolean;
  readonly onSendRequest?: (body: {
    readonly userMessage?: UserMessageDocument;
  }) => void;
}) {
  context.mocks.api(hostContract.sitePreview, ({ respond }) => {
    return respond(200, {
      url: siteUrl,
      expiresAt: null,
      previewImageUrl: siteCover,
    });
  });
  createChatRunFixtures(context).installRunChat({
    chatEvents: completedConversation(markdown),
    onSendRequest,
  });
  return setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: {
      [FeatureSwitchKey.ChatMediaQuote]: quote,
    },
  });
}

async function copyAndPaste(title: string, url: string) {
  const user = userEvent.setup({ delay: null });
  const editor = await findComposerEditor();
  const action =
    queryAction("button", "Copied " + title) ??
    (await findAction("button", "Copy link " + title));
  await user.click(action);
  await expect(navigator.clipboard.readText()).resolves.toBe(url);
  await user.click(editor);
  await user.paste();
}

test("chat-media-quote-001 switch off leaves media links as ordinary text", async () => {
  await installMediaConversation({
    quote: false,
    markdown: [
      `![Sunny Cove](${imagePrefix}cove.png "image_grid 1080x576")`,
      `![Sunset Lighthouse](${imagePrefix}lighthouse.png "image_grid 1080x576")`,
      `![Seaside Inn](${siteUrl})`,
    ].join("\n\n"),
  });

  await screen.findByRole("img", { name: "Sunset Lighthouse" });
  await screen.findByTestId("attachment-preview-html");
  expect(queryAction("button", "Copy link Sunset Lighthouse")).toBeNull();
  expect(queryAction("button", "Copy link Seaside Inn")).toBeNull();
  const editor = await findComposerEditor();
  const user = userEvent.setup({ delay: null });
  await user.click(editor);
  await user.paste(siteUrl);
  expect(editor).toHaveTextContent(siteUrl);
  const dataTransfer = new DataTransfer();
  dataTransfer.setData("application/x-okou-media-link", siteUrl);
  const composer = editor.closest('[data-slot="chat-composer-card"]')!;
  expect(fireEvent.dragOver(composer, { dataTransfer })).toBeTruthy();
  fireEvent.drop(composer, { dataTransfer });
  expect(quotedMediaTray()).toBeNull();
});

test("chat-media-quote-002 quoting an image and website card renders composer chips, preserves draft, removes cleanly, and sends structured media quotes", async () => {
  const sent = context.mocks.deferred<UserMessageDocument | undefined>();
  await installMediaConversation({
    markdown: [
      `![Sunny Cove](${imagePrefix}cove.png "image_grid 1080x576")`,
      `![Sunset Lighthouse](${imagePrefix}lighthouse.png "image_grid 1080x576")`,
      `![Seaside Inn](${siteUrl})`,
    ].join("\n\n"),
    onSendRequest(body) {
      sent.resolve(body.userMessage);
    },
  });

  await screen.findByRole("img", { name: "Sunset Lighthouse" });
  await screen.findByTestId("attachment-preview-html");

  const editor = await findComposerEditor();
  await fill(editor, "Where should the hero title sit?");

  await copyAndPaste("Sunset Lighthouse", imagePrefix + "lighthouse.png");
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  await waitFor(() => {
    expect(quotedMediaTray()).toHaveTextContent("Sunset Lighthouse");
  });
  expect(editor).toHaveTextContent("Where should the hero title sit?");

  await copyAndPaste("Seaside Inn", siteUrl);
  await waitFor(() => {
    expect(quotedMediaTray()).toHaveTextContent("Seaside Inn");
  });
  // Pasting the same image again does not duplicate the chip.
  await copyAndPaste("Sunset Lighthouse", imagePrefix + "lighthouse.png");
  const removeButtons = queryAllByRoleFast("button", quotedMediaTray()!).filter(
    (button) => {
      return button.getAttribute("aria-label")?.startsWith("Remove ");
    },
  );
  expect(removeButtons).toHaveLength(2);

  // Removing one chip keeps the remaining chip and draft.
  click(await findAction("button", "Remove Sunset Lighthouse"));
  await waitFor(() => {
    expect(quotedMediaTray()).not.toHaveTextContent("Sunset Lighthouse");
  });
  expect(quotedMediaTray()).toHaveTextContent("Seaside Inn");
  expect(editor).toHaveTextContent("Where should the hero title sit?");

  // Removing the last chip clears the tray while keeping the draft.
  click(await findAction("button", "Remove Seaside Inn"));
  await waitFor(() => {
    expect(quotedMediaTray()).toBeNull();
  });
  expect(editor).toHaveTextContent("Where should the hero title sit?");

  // Re-quote both and send.
  await copyAndPaste("Sunset Lighthouse", imagePrefix + "lighthouse.png");
  await copyAndPaste("Seaside Inn", siteUrl);
  await waitFor(() => {
    expect(quotedMediaTray()).toHaveTextContent("Seaside Inn");
  });
  click(await findEnabledButton("Send"));

  const submitted = await sent.promise;
  expect(submitted?.parts).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({
        type: "feedback",
        quote: [
          `![Sunset Lighthouse](<${imagePrefix}lighthouse.png>)`,
          `[Seaside Inn](<${siteUrl}>)`,
        ].join("\n"),
        note: [],
      }),
      { type: "text", text: "Where should the hero title sit?" },
    ]),
  );

  const mediaBlock = await waitFor(() => {
    const element = document.querySelector<HTMLElement>(
      "[data-structured-feedback-media]",
    );
    if (!element) {
      throw new Error("Waiting for sent media quote block");
    }
    return element;
  });
  const imageLink = getAction("link", "Sunset Lighthouse", mediaBlock);
  const siteLink = getAction("link", "Seaside Inn", mediaBlock);
  expect(imageLink).toHaveAttribute("href", `${imagePrefix}lighthouse.png`);
  expect(siteLink).toHaveAttribute("href", siteUrl);
  expect(mediaBlock).not.toHaveTextContent("![");
  expect(quotedMediaTray()).toBeNull();
});

test.each([
  {
    title: "Sunset Lighthouse",
    url: imagePrefix + "lighthouse.png",
    image: true,
  },
  { title: "Seaside Inn", url: siteUrl, image: false },
])(
  "sends a media-only quote of $title once without requiring a note",
  async ({ title, url, image }) => {
    const sent = context.mocks.deferred<UserMessageDocument | undefined>();
    await installMediaConversation({
      markdown: `![${title}](${url})`,
      onSendRequest({ userMessage }) {
        sent.resolve(userMessage);
      },
    });
    await findComposerEditor();
    await expect(findButton("Send")).resolves.toBeDisabled();
    await copyAndPaste(title, url);
    click(await findEnabledButton("Send"));

    const submitted = await sent.promise;
    expect(submitted?.parts).toContainEqual({
      type: "feedback",
      quote: `${image ? "!" : ""}[${title}](<${url}>)`,
      note: [],
    });
    await waitFor(() => {
      const quotes = document.querySelectorAll<HTMLElement>(
        "[data-structured-feedback-media]",
      );
      expect(quotes).toHaveLength(1);
      expect(getAction("link", title, quotes[0])).toHaveAttribute("href", url);
      expect(quotedMediaTray()).toBeNull();
    });
  },
);

test("chat-media-quote-003 a standalone image quote coexists with a text quote", async () => {
  const passage = "Compare the warm light on the horizon.";
  await installMediaConversation({
    markdown: [passage, `![Night Sail](${imagePrefix}sail.png)`].join("\n\n"),
  });

  await screen.findByText(passage);
  await screen.findByRole("img", { name: "Night Sail" });

  await selectPassage(passage);
  const toolbar = await waitFor(() => {
    const element = document.querySelector<HTMLElement>(
      "[data-chat-selection-interaction]",
    );
    if (!element) {
      throw new Error("Waiting for the selection toolbar");
    }
    return element;
  });
  click(await findEnabledButton("Quote", toolbar));
  await waitFor(() => {
    expect(feedbackItems()).toHaveLength(1);
  });

  await copyAndPaste("Night Sail", imagePrefix + "sail.png");
  await waitFor(() => {
    expect(quotedMediaTray()).toHaveTextContent("Night Sail");
  });
  expect(feedbackItems()).toHaveLength(1);
  expect(feedbackItems()[0]).toHaveTextContent(passage);
});

test("switch off keeps the video preview independent of inline playback", async () => {
  const file = attachment("harbor.mp4", "video/mp4");
  serveReference(context, file);
  await installMediaConversation({
    quote: false,
    markdown: `![Harbor](${file.path})`,
  });
  const player = await screen.findByLabelText<HTMLVideoElement>("Harbor");
  player.currentTime = 3;
  expect(queryAction("button", "Copy link Harbor")).toBeNull();
  const preview = await findAction("link", "Preview Harbor");
  expect(preview).toHaveAttribute("href", file.path);
  click(preview);
  const sidebar = await screen.findByTestId<HTMLVideoElement>(
    "artifact-sidebar-body-video",
  );
  expect(sidebar).toHaveAttribute("src", file.url);
  expect(sidebar.currentTime).toBe(0);
  expect(player.currentTime).toBe(3);
});

test("chat-media-quote-004 a video copies its stable link and opens separately in the side panel", async () => {
  const file = attachment("harbor.mp4", "video/mp4");
  serveReference(context, file);
  const user = userEvent.setup({ delay: null });
  await installMediaConversation({ markdown: `![Harbor](${file.path})` });
  const player = await screen.findByLabelText<HTMLVideoElement>("Harbor");
  expect(player).toHaveAttribute("controls");
  expect(player).toHaveAttribute("src", file.url);
  const copy = await findAction("button", "Copy link Harbor");
  expect(copy).toHaveTextContent("");
  await user.click(copy);
  await expect(navigator.clipboard.readText()).resolves.toBe(
    new URL(file.path, location.origin).href,
  );
  expect(quotedMediaTray()).toBeNull();
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  const editor = await findComposerEditor();
  await user.click(editor);
  await user.paste();
  await findAction("button", "Remove Harbor");
  expect(editor).not.toHaveTextContent(file.path);
  player.currentTime = 3;
  const open = await findAction("link", "Open in side panel");
  expect(open).toHaveAttribute("href", file.path);
  click(open);
  const sidebar = await screen.findByTestId<HTMLVideoElement>(
    "artifact-sidebar-body-video",
  );
  expect(sidebar).toHaveAttribute("src", file.url);
  expect(sidebar.currentTime).toBe(3);
  player.currentTime = 5;
  click(open);
  await waitFor(() => {
    expect(sidebar.currentTime).toBe(5);
  });
});

test("the video only starts a card drag from a mouse press on its surface", async () => {
  const url = imagePrefix + "scene.mp4";
  await installMediaConversation({ markdown: `![Scene](${url})` });
  const player = await screen.findByLabelText<HTMLVideoElement>("Scene");
  expect(player).toHaveAttribute("draggable", "false");
  fireEvent.pointerDown(player, { pointerType: "touch", button: 0 });
  expect(player.draggable).toBeFalsy();
  fireEvent.pointerUp(player);
  fireEvent.pointerDown(player, { pointerType: "mouse", button: 0 });
  expect(player.draggable).toBeTruthy();
  const dataTransfer = new DataTransfer();
  fireEvent.dragStart(player, { dataTransfer });
  fireEvent.pointerCancel(player);
  expect(player.draggable).toBeFalsy();
  const editor = await findComposerEditor();
  fireEvent.drop(editor, { dataTransfer });
  fireEvent.dragEnd(player, { dataTransfer });
  await findAction("button", "Remove Scene");
  expect(editor).not.toHaveTextContent(url);
});

test("a second video copies and sends the selected file, leaving other links and prose alone", async () => {
  const sent = context.mocks.deferred<UserMessageDocument | undefined>();
  const first = imagePrefix + "one.mp4";
  const second = imagePrefix + "two.mp4";
  await installMediaConversation({
    markdown: `![North](${first})\n\n![South](${second})`,
    onSendRequest({ userMessage }) {
      sent.resolve(userMessage);
    },
  });
  const user = userEvent.setup({ delay: null });
  await user.click(await findAction("button", "Copy link North"));
  await user.click(await findAction("button", "2 / 2 · South"));
  await copyAndPaste("South", second);
  await findAction("button", "Remove South");
  expect(quotedMediaTray()).not.toHaveTextContent("North");
  const editor = await findComposerEditor();
  await user.paste("https://example.org/watch.mp4");
  await user.paste(" Compare with " + first);
  expect(editor).toHaveTextContent("https://example.org/watch.mp4");
  expect(editor).toHaveTextContent("Compare with " + first);
  click(await findEnabledButton("Send"));
  expect((await sent.promise)?.parts).toContainEqual({
    type: "feedback",
    quote: `[South](<${second}>)`,
    note: [],
  });
});

test("pasting a standalone media link from another tab excludes preview access parameters", async () => {
  const sent = context.mocks.deferred<UserMessageDocument | undefined>();
  await installMediaConversation({
    markdown: "Review the cut.",
    onSendRequest({ userMessage }) {
      sent.resolve(userMessage);
    },
  });
  const editor = await findComposerEditor();
  const user = userEvent.setup({ delay: null });
  const sentUrl = imagePrefix + "scene.mp4";
  await user.click(editor);
  await user.paste(
    sentUrl +
      "?x-vercel-protection-bypass=test-only&x-vercel-set-bypass-cookie=true",
  );
  await findAction("button", "Remove scene.mp4");
  expect(editor).not.toHaveTextContent(sentUrl);
  click(await findEnabledButton("Send"));
  expect((await sent.promise)?.parts).toStrictEqual([
    {
      type: "feedback",
      quote: `[scene.mp4](<${sentUrl}>)`,
      note: [],
    },
  ]);
});

test("a failed clipboard write leaves the copy action available for retry", async () => {
  await installMediaConversation({ markdown: `![Seaside Inn](${siteUrl})` });
  const button = await findAction("button", "Copy link Seaside Inn");
  context.mocks.browser.clipboardWriteText(new Error("Clipboard denied"));
  click(button);
  await screen.findByText("Failed to copy link");
  expect(button).toHaveAccessibleName("Copy link Seaside Inn");
  const clipboard = context.mocks.browser.clipboardWriteText();
  click(button);
  await findAction("button", "Copied Seaside Inn");
  expect(clipboard.writes).toStrictEqual([siteUrl]);
  expect(quotedMediaTray()).toBeNull();
});

test("dragging a site into the editor adds its card once without pasting its URL", async () => {
  await installMediaConversation({ markdown: `![Seaside Inn](${siteUrl})` });
  const source = await screen.findByTestId("attachment-preview-html");
  const editor = await findComposerEditor();
  await fill(editor, "Change the heading");
  const dataTransfer = new DataTransfer();
  fireEvent.dragStart(source, { dataTransfer });
  expect(dataTransfer.getData("text/plain")).toBe(siteUrl);
  fireEvent.dragOver(editor, { dataTransfer });
  fireEvent.drop(editor, { dataTransfer });
  fireEvent.dragEnd(source, { dataTransfer });
  await findAction("button", "Remove Seaside Inn");
  expect(editor.textContent).toBe("Change the heading");
});

test("a restored image-only draft can remove the chip without leaving a copy in the message", async () => {
  createChatRunFixtures(context).installRunChat({
    chatEvents: completedConversation("Choose a photo"),
  });
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    const draft = {
      draftUserMessage: {
        version: 1 as const,
        parts: [
          {
            type: "feedback" as const,
            quote: `![Cove](<${imagePrefix}cove.png>)`,
            note: [],
          },
        ],
      },
      draftAttachments: [],
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
  });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.ChatMediaQuote]: true },
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(quotedMediaTray()).toHaveTextContent("Cove");
  });
  expect(editor).not.toHaveTextContent("Cove");
  click(queryAllByRoleFast("button", quotedMediaTray()!)[0]!);
  await waitFor(() => {
    expect(quotedMediaTray()).toBeNull();
  });
  expect(editor).not.toHaveTextContent("Cove");
});
