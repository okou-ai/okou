import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { screen, waitFor } from "@testing-library/react";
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

test("chat-media-quote-002 quoting an image and website card preserves draft text, removes cleanly, and sends structured media quotes", async () => {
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
    expect(feedbackItems()).toHaveLength(1);
  });
  expect(feedbackItems()[0]).toHaveTextContent("Sunset Lighthouse");
  expect(feedbackItems()[0]).toHaveTextContent(
    "Where should the hero title sit?",
  );

  click(await findAction("button", "Quote Seaside Inn"));
  await waitFor(() => {
    expect(feedbackItems()[0]).toHaveTextContent("Seaside Inn");
  });
  // Clicking the same image again does not duplicate the quote chip.
  click(await findAction("button", "Quote Sunset Lighthouse"));
  const removeButtons = queryAllByRoleFast(
    "button",
    feedbackItems()[0]!,
  ).filter((button) => {
    return button.getAttribute("aria-label")?.startsWith("Remove feedback");
  });
  expect(removeButtons).toHaveLength(2);

  // Removing one chip keeps the remaining quote and draft.
  click(await findAction("button", "Remove feedback Sunset Lighthouse"));
  await waitFor(() => {
    expect(feedbackItems()[0]).not.toHaveTextContent("Sunset Lighthouse");
  });
  expect(feedbackItems()[0]).toHaveTextContent("Seaside Inn");
  expect(feedbackItems()[0]).toHaveTextContent(
    "Where should the hero title sit?",
  );

  // Removing the last chip unwraps the feedback item without losing draft text.
  click(await findAction("button", "Remove feedback Seaside Inn"));
  await waitFor(() => {
    expect(feedbackItems()).toHaveLength(0);
  });
  expect(editor).toHaveTextContent("Where should the hero title sit?");

  // Re-quote both and send.
  click(await findAction("button", "Quote Sunset Lighthouse"));
  click(await findAction("button", "Quote Seaside Inn"));
  await waitFor(() => {
    expect(feedbackItems()[0]).toHaveTextContent("Seaside Inn");
  });
  click(await findEnabledButton("Send"));

  const submitted = await sent.promise;
  expect(submitted?.parts).toContainEqual(
    expect.objectContaining({
      type: "feedback",
      quote: [
        `![Sunset Lighthouse](<${imagePrefix}lighthouse.png>)`,
        `[Seaside Inn](<${siteUrl}>)`,
      ].join("\n"),
      note: [{ type: "text", text: "Where should the hero title sit?" }],
    }),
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
});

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
    expect(feedbackItems()).toHaveLength(2);
  });
  expect(feedbackItems()[0]).toHaveTextContent(passage);
  expect(feedbackItems()[1]).toHaveTextContent("Night Sail");
});
