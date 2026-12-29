import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  chatThreadDraftContract,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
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
  gallery = true,
  quote = true,
  onSendRequest,
}: {
  readonly markdown: string;
  readonly gallery?: boolean;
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
      [FeatureSwitchKey.ChatMediaGallery]: gallery,
      [FeatureSwitchKey.ChatMediaQuote]: quote,
    },
  });
}

test("chat-media-quote-001 switch off keeps images and website cards without quote actions", async () => {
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
  expect(queryAction("button", "Quote Sunset Lighthouse")).toBeNull();
  expect(queryAction("button", "Quote Seaside Inn")).toBeNull();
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

  click(await findAction("button", "Quote Sunset Lighthouse"));
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  await waitFor(() => {
    expect(quotedMediaTray()).toHaveTextContent("Sunset Lighthouse");
  });
  expect(editor).toHaveTextContent("Where should the hero title sit?");

  click(await findAction("button", "Quote Seaside Inn"));
  await waitFor(() => {
    expect(quotedMediaTray()).toHaveTextContent("Seaside Inn");
  });
  // Clicking the same image again does not duplicate the chip.
  click(await findAction("button", "Quote Sunset Lighthouse"));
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
  click(await findAction("button", "Quote Sunset Lighthouse"));
  click(await findAction("button", "Quote Seaside Inn"));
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
    click(await findAction("button", "Quote " + title));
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

test("chat-media-quote-003 standalone markdown image exposes quote when gallery is off and coexists with text quote", async () => {
  const passage = "Compare the warm light on the horizon.";
  await installMediaConversation({
    gallery: false,
    markdown: [passage, `![Night Sail](${imagePrefix}sail.png)`].join("\n\n"),
  });

  await screen.findByText(passage);
  await screen.findByRole("img", { name: "Night Sail" });

  await selectPassage(passage);
  click(await findButton("Quote"));
  await waitFor(() => {
    expect(feedbackItems()).toHaveLength(1);
  });

  click(await findAction("button", "Quote Night Sail"));
  await waitFor(() => {
    expect(quotedMediaTray()).toHaveTextContent("Night Sail");
  });
  expect(feedbackItems()).toHaveLength(1);
  expect(feedbackItems()[0]).toHaveTextContent(passage);
});

test("chat-media-quote-004 hovering media quote buttons shows the Quote tooltip and dismisses cleanly", async () => {
  const user = userEvent.setup({ delay: null });
  await installMediaConversation({
    markdown: [
      `![Sunset Lighthouse](${imagePrefix}lighthouse.png "1080x576")`,
      `![Seaside Inn](${siteUrl})`,
    ].join("\n\n"),
  });

  await screen.findByRole("img", { name: "Sunset Lighthouse" });
  await screen.findByTestId("attachment-preview-html");

  const imageQuote = await findAction("button", "Quote Sunset Lighthouse");
  await user.hover(imageQuote);
  await expect(screen.findByText("Quote")).resolves.toBeInTheDocument();
  await user.unhover(imageQuote);
  await waitFor(() => {
    expect(screen.queryByText("Quote")).not.toBeInTheDocument();
  });

  const siteQuote = await findAction("button", "Quote Seaside Inn");
  await user.hover(siteQuote);
  await expect(screen.findByText("Quote")).resolves.toBeInTheDocument();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByText("Quote")).not.toBeInTheDocument();
  });
});

test("a restored image-only draft can remove the chip without leaving a copy in the message", async () => {
  createChatRunFixtures(context).installRunChat({
    chatEvents: completedConversation("Choose a photo"),
  });
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: {
        version: 1,
        parts: [
          {
            type: "feedback",
            quote: `![Cove](<${imagePrefix}cove.png>)`,
            note: [],
          },
        ],
      },
      draftAttachments: [],
    });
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
