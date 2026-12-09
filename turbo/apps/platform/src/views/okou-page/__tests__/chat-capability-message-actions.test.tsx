import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import {
  createChatRunFixtures,
  readyChat,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";

import { parseChatClipboardPayload } from "./chat-clipboard-test-helpers.ts";

const context = testContext();
const { installRunChat } = createChatRunFixtures(context);
const LAUNCH_RUN_ID = "d0000000-0000-4000-a000-000000000c01";
const DIGEST_RUN_ID = "d0000000-0000-4000-a000-000000000c02";
const LEGACY_RUN_ID = "d0000000-0000-4000-a000-000000000c03";

async function openDebugChat(
  chatEvents: MockChatEventInput[],
  {
    activeRunIds = [],
    debug = true,
    host,
  }: {
    activeRunIds?: string[];
    debug?: boolean;
    host?: string;
  } = {},
): Promise<void> {
  installRunChat({ chatEvents, activeRunIds });
  await setupPage({
    context,
    path: RUN_PATH,
    host,
    featureSwitches: { [FeatureSwitchKey.OkouDebug]: debug },
  });
  await readyChat();
}

/** The action row under the user message that shows `text`. */
async function messageActions(text: string): Promise<HTMLElement> {
  return await waitFor(() => {
    const rows = document.querySelectorAll<HTMLElement>(
      "[data-chat-user-message-actions]",
    );
    const row = [...rows].find((candidate) => {
      return candidate.parentElement?.textContent?.includes(text);
    });
    if (!row) {
      throw new Error(`Expected actions for "${text}"`);
    }
    return row;
  });
}

function control(
  role: "button" | "link",
  name: string,
  container: HTMLElement,
): HTMLElement | undefined {
  return queryAllByRoleFast(role, container).find((candidate) => {
    return candidate.getAttribute("aria-label") === name;
  });
}

/** The text the latest Copy put on the clipboard, plain or rich. */
async function copiedText(clipboard: {
  readonly plain: { readonly writes: readonly string[] };
  readonly rich: { readonly writes: readonly ClipboardItem[][] };
}): Promise<string | undefined> {
  const item = clipboard.rich.writes.at(-1)?.[0];
  if (item) {
    return await (await item.getType("text/plain")).text();
  }
  return clipboard.plain.writes.at(-1);
}

test("Copy workflow trigger bubbles", async () => {
  const clipboard = {
    plain: context.mocks.browser.clipboardWriteText(),
    rich: context.mocks.browser.clipboardWrite(),
  };
  await openDebugChat([
    {
      id: "digest-trigger",
      role: "user",
      eventType: "input.automation",
      content: null,
      runId: DIGEST_RUN_ID,
      seqId: 1,
      createdAt: "2026-11-20T07:00:00.000Z",
      userMessage: {
        version: 1,
        parts: [
          { type: "automation", workflowName: "Weekly digest" },
          { type: "text", text: "Summarize this week's launches" },
        ],
      },
    },
    {
      id: "legacy-trigger",
      role: "user",
      eventType: "input.automation",
      content: null,
      runId: LEGACY_RUN_ID,
      seqId: 2,
      createdAt: "2026-11-20T07:05:00.000Z",
      userMessage: {
        version: 1,
        parts: [
          {
            type: "automation",
            workflowName: "CRM sync",
            automationBrief: "Sync the CRM notes",
          },
        ],
      },
    },
  ]);
  const digest = await messageActions("Summarize this week's launches");
  const legacy = await messageActions("Sync the CRM notes");
  expect(control("link", "View run logs", digest)).toHaveAttribute(
    "href",
    `https://debug.okou.ai/runs/${DIGEST_RUN_ID}?env=dev`,
  );

  click(control("button", "Copy message", digest) as HTMLElement);
  await waitFor(async () => {
    await expect(copiedText(clipboard)).resolves.toBe(
      "Summarize this week's launches",
    );
  });
  click(control("button", "Copy message", legacy) as HTMLElement);
  await waitFor(async () => {
    await expect(copiedText(clipboard)).resolves.toBe("Sync the CRM notes");
  });
});

test.each([
  ["app.okou.ai", ""],
  ["app.vm7.ai", "?env=dev"],
  ["localhost", "?env=dev"],
])("opens the Run on the debug site from %s", async (host, query) => {
  await openDebugChat(
    [
      {
        role: "user",
        content: "A dispatched message",
        runId: LAUNCH_RUN_ID,
        seqId: 1,
        createdAt: "2026-11-20T07:00:00.000Z",
      },
      {
        role: "user",
        content: "A message without a Run",
        runId: undefined,
        seqId: 2,
        createdAt: "2026-11-20T07:01:00.000Z",
      },
    ],
    { host },
  );

  const actions = await messageActions("A dispatched message");
  const link = control("link", "View run logs", actions);
  expect(link).toHaveAttribute(
    "href",
    `https://debug.okou.ai/runs/${LAUNCH_RUN_ID}${query}`,
  );
  expect(link).toHaveAttribute("target", "_blank");
  expect(link).toHaveAttribute("rel", "noopener noreferrer");
  const withoutRun = await messageActions("A message without a Run");
  expect(control("link", "View run logs", withoutRun)).toBeUndefined();
});

test("Copy and paste a structured chat message from the keyboard without flattening it", async () => {
  // user-event installs its own clipboard, so the boundary mock follows it.
  const user = userEvent.setup({ delay: null });
  const clipboard = context.mocks.browser.clipboardWrite();
  await openDebugChat(
    [
      {
        id: "structured-prompt",
        role: "user",
        // Older clients stored a flattened copy beside the structured message.
        content: "Legacy flattened launch notes",
        runId: LAUNCH_RUN_ID,
        seqId: 1,
        createdAt: "2026-11-20T07:00:00.000Z",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Tighten the launch plan" },
            {
              type: "file",
              fileId: "file-launch-plan",
              filenameSnapshot: "launch-plan.pdf",
              contentType: "application/pdf",
            },
            {
              type: "feedback",
              quote: "Q3 revenue target",
              note: [{ type: "text", text: "Use the revised forecast" }],
            },
            {
              type: "template",
              titleSnapshot: "Launch deck",
              template: {
                type: "presentation",
                selection: { templateId: "launch-deck" },
              },
            },
          ],
        },
      },
    ],
    { debug: false },
  );
  const actions = await messageActions("Tighten the launch plan");
  expect(control("link", "View run logs", actions)).toBeUndefined();

  control("button", "Copy message", actions)?.focus();
  await user.keyboard("{Enter}");

  const item = await waitFor(() => {
    const written = clipboard.writes.at(-1)?.[0];
    if (!written) {
      throw new Error("Expected a rich clipboard write");
    }
    return written;
  });
  const plain = await (await item.getType("text/plain")).text();
  const html = await (await item.getType("text/html")).text();
  expect(plain).toMatch(/^Tighten the launch plan\n/u);
  // One attachment, named and linked by its private file URL.
  expect(plain).toMatch(
    /\n\nAttachments:\n- launch-plan\.pdf: http:\/\/localhost\/api\/web\/file-url\?file_id=file-launch-plan$/u,
  );
  expect(plain).not.toContain("Legacy flattened launch notes");
  expect(html).not.toContain("Legacy flattened launch notes");
  const exported = parseChatClipboardPayload(html);
  expect(exported.text).toContain("Tighten the launch plan");
  expect(exported.attachments).toMatchObject([
    {
      id: "file-launch-plan",
      filename: "launch-plan.pdf",
      url: new URL(
        "/api/web/file-url?file_id=file-launch-plan",
        location.origin,
      ).href,
    },
  ]);

  const composer = screen.getByRole("textbox", { name: "Message" });
  await user.click(composer);
  const pasted = new DataTransfer();
  pasted.setData("text/plain", plain);
  pasted.setData("text/html", html);
  await user.paste(pasted);

  const card = composer.closest<HTMLElement>(
    '[data-slot="chat-composer-card"]',
  );
  if (!card) {
    throw new Error("Expected the composer card");
  }
  await waitFor(() => {
    expect(control("button", "Remove launch-plan.pdf", card)).toBeDefined();
  });
  expect(composer).toHaveTextContent("Tighten the launch plan");
  expect(card).toHaveTextContent("Use the revised forecast");
  expect(card).not.toHaveTextContent("Legacy flattened launch notes");
  expect(card).toHaveTextContent("Launch deck");
});
