// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { expect, test } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { assistantRow } from "./attachment-preview-boundaries.ts";
import {
  ATTACHMENT_THREAD_ID,
  mockAttachmentChat,
} from "./chat-attachment-test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();
const href = "https://example.org/ride?day=sat&group=2#join";
const sameOriginHref = "https://app.okou.ai/settings";
const relativeProjectHref = "/projects/proj-1";
const resolvedProjectHref = "https://app.okou.ai/projects/proj-1";

async function conversation(enabled: boolean) {
  mockAttachmentChat(context, {
    chatEvents: [
      assistantRow(
        `[Sign up](${href}), [same origin](${sameOriginHref}), [open project](${relativeProjectHref}), [jump to details](#details), or [email us](mailto:team@okou.ai).`,
      ),
    ],
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    featureSwitches: { [FeatureSwitchKey.ChatExternalLinkCopy]: enabled },
  });
  return findAction("link", "Sign up");
}

test("chat-external-link-copy-001 copies the destination, closes after pointer leave, and preserves native link navigation", async () => {
  const user = userEvent.setup();
  const clipboard = context.mocks.browser.clipboardWriteText();
  const link = await conversation(true);
  expect(link).toHaveAttribute("href", href);
  expect(link).toHaveAttribute("target", "_blank");
  await user.hover(link);
  const button = await findAction("button", "Copy link");
  await user.click(button);
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([href]);
  });
  await expect(findAction("button", "Copied")).resolves.toBeInTheDocument();
  await user.unhover(button);
  await user.unhover(link);
  await waitFor(() => {
    expect(queryAction("button", "Copied")).toBeNull();
  });
});

test("chat-external-link-copy-002 clipboard denial leaves the complete link selected for manual copying", async () => {
  const user = userEvent.setup();
  context.mocks.browser.clipboardWriteText(
    new DOMException("Denied", "NotAllowedError"),
  );
  const link = await conversation(true);
  await user.hover(link);
  await user.click(await findAction("button", "Copy link"));
  const field = await screen.findByDisplayValue<HTMLInputElement>(href);
  expect(field).toHaveFocus();
  expect(field.selectionStart).toBe(0);
  expect(field.selectionEnd).toBe(href.length);
  await user.unhover(field);
  await user.unhover(link);
  expect(field).toBeInTheDocument();
  await user.keyboard("{Escape}");
  expect(link).toHaveFocus();
});

test("chat-external-link-copy-003 keyboard Tab reaches the copy action and returns to the link, copies same-origin links, and skips hash or non-HTTP links", async () => {
  const user = userEvent.setup();
  const clipboard = context.mocks.browser.clipboardWriteText();
  const link = await conversation(true);
  link.focus();
  const button = await findAction("button", "Copy link");
  await user.keyboard("{Tab}");
  expect(button).toHaveFocus();
  await user.keyboard("{Enter}");
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([href]);
  });
  await user.keyboard("{Shift>}{Tab}{/Shift}");
  expect(link).toHaveFocus();
  await user.keyboard("{Escape}");

  const sameOriginLink = await findAction("link", "same origin");
  await user.hover(sameOriginLink);
  await user.click(await findAction("button", "Copy link"));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([href, sameOriginHref]);
  });
  await user.unhover(sameOriginLink);
  await user.keyboard("{Escape}");

  const projectLink = await findAction("link", "open project");
  await user.hover(projectLink);
  await user.click(await findAction("button", "Copy link"));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([
      href,
      sameOriginHref,
      resolvedProjectHref,
    ]);
  });
  await user.unhover(projectLink);
  await user.keyboard("{Escape}");

  const hashLink = await findAction("link", "jump to details");
  hashLink.focus();
  await user.hover(hashLink);
  expect(queryAction("button", "Copy link")).toBeNull();

  const mailtoLink = await findAction("link", "email us");
  mailtoLink.focus();
  await user.hover(mailtoLink);
  expect(queryAction("button", "Copy link")).toBeNull();
});

test("chat-external-link-copy-004 with the switch off, hovering external or same-origin links keeps the original link without a copy card", async () => {
  const user = userEvent.setup();
  const link = await conversation(false);
  link.focus();
  await user.hover(link);
  expect(queryAction("button", "Copy link")).toBeNull();

  const projectLink = await findAction("link", "open project");
  projectLink.focus();
  await user.hover(projectLink);
  expect(queryAction("button", "Copy link")).toBeNull();
});
