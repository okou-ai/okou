// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  sharedThread,
  SHARED_THREAD_ID,
} from "./shared-thread-test-helpers.ts";

const context = testContext();

async function openConversation(enabled: boolean) {
  context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
    return respond(
      200,
      sharedThread({
        messages: [
          {
            role: "user",
            messageIndex: 0,
            content: "```html-preview\n<p>Question</p>\n```",
          },
          {
            role: "assistant",
            messageIndex: 1,
            content: "Summary\n\n```html-preview\n<p>Answer</p>\n```",
          },
        ],
      }),
    );
  });
  await setupPage({
    context,
    path: "/share/threads/" + SHARED_THREAD_ID,
    featureSwitches: { [FeatureSwitchKey.MarkdownHtmlPreview]: enabled },
  });
  await screen.findByText("Summary");
}

test("Shared conversations preview only assistant visuals for enabled viewers", async () => {
  await openConversation(true);
  const frame = await screen.findByTitle<HTMLIFrameElement>("HTML content");
  await waitFor(() => {
    expect(frame.srcdoc).toContain("Answer");
  });
  expect(screen.getAllByTitle("HTML content")).toHaveLength(1);
});

test("Shared conversations keep source for viewers with the report switch off", async () => {
  await openConversation(false);
  expect(document.body).toHaveTextContent("<p>Answer</p>");
  expect(screen.queryByTitle("HTML content")).toBeNull();
});
