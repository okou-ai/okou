import { waitFor, screen, within } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import userEvent from "@testing-library/user-event";
import { chatThreadDraftContract } from "@okouai/api-contracts/contracts/chat-threads";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();

test.each([
  { id: "001", cookie: "v1.fr-FR", languages: ["ja-JP"], lang: "fr-FR" },
  {
    id: "002",
    cookie: "v1.unknown",
    languages: ["sv-SE", "de-AT", "ja-JP"],
    lang: "de-DE",
  },
])(
  "initial-locale-$id opens sign-in in $lang",
  async ({ cookie, languages, lang }) => {
    context.mocks.browser.languages(languages);
    context.mocks.browser.cookie(`__Secure-okou-locale=${cookie}`);
    await setupPage({ context, path: "/sign-in", auth: null });
    await waitFor(() => {
      expect(document.documentElement).toHaveAttribute("lang", lang);
    });
  },
);

const RUN_ID = "d0000000-0000-4000-a000-000000000d81";

/** The value shown beside the activity's Duration label. */
function durationValue(): string | undefined {
  const label = screen.getByText("Duration");
  return label.nextElementSibling?.textContent?.trim();
}

test("French uses local number formatting", async () => {
  const user = userEvent.setup({ delay: null });
  await setupPage({
    context,
    path: "/activities/inspect",
  });
  await expect(
    screen.findByRole("heading", { name: "No log loaded" }),
  ).resolves.toBeInTheDocument();
  const input = document.querySelector<HTMLInputElement>('input[type="file"]');
  if (!input) {
    throw new Error("Expected the log upload input");
  }
  const file = new File(
    [
      JSON.stringify({
        meta: {
          id: RUN_ID,
          displayName: "Quarterly summary",
          framework: "claude-code",
          status: "completed",
          triggerSource: "web",
          createdAt: "2026-11-21T09:00:00.000Z",
          startedAt: "2026-11-21T09:00:01.000Z",
          completedAt: "2026-11-21T09:00:02.200Z",
          prompt: "Summarize the quarter",
        },
        events: [],
      }),
    ],
    "summary.json",
    { type: "application/json" },
  );
  await user.upload(input, file);
  await waitFor(() => {
    expect(durationValue()).toBe("1.2s");
  });

  const accountButton = await waitFor(() => {
    const found = queryAllByRoleFast("button").find((button) => {
      const label =
        button.getAttribute("aria-label") ?? button.textContent ?? "";
      return /Test User|Account/iu.test(label);
    });
    if (!found) {
      throw new Error("Expected account menu button");
    }
    return found;
  });
  await user.click(accountButton);
  const menu = await screen.findByRole("menu");
  await user.click(within(menu).getByText("Settings"));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  const preferenceTab = queryAllByRoleFast("button", settings).find(
    (button) => {
      return button.textContent?.trim() === "Preference";
    },
  );
  if (preferenceTab) {
    await user.click(preferenceTab);
  }
  expect(durationValue()).toBe("1.2s");

  await user.click(
    within(settings).getByRole("combobox", { name: "Language" }),
  );
  await user.click(await screen.findByRole("option", { name: "Français" }));
  await waitFor(() => {
    expect(document.documentElement).toHaveAttribute("lang", "fr-FR");
  });
  await user.keyboard("{Escape}");

  await waitFor(() => {
    expect(settings).not.toBeInTheDocument();
  });
  expect(durationValue()).toBe("1,2s");
});

const THREAD_ID = "b0000000-0000-4000-a000-000000000d91";
const TITLE = "Planejamento semanal";
const DRAFT = "Rascunho ainda não enviado.";

test("Closing translated Settings preserves the conversation and unsent draft", async () => {
  mockChatLifecycle(context, {
    threadId: THREAD_ID,
    threadTitle: TITLE,
    chatEvents: [],
  });
  // The draft was written earlier and has not been sent.
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: { version: 1, parts: [{ type: "text", text: DRAFT }] },
      draftAttachments: [],
    });
  });
  await setupPage({
    context,
    path: `/chats/${THREAD_ID}?settings=preference`,
    locale: "pt-BR",
  });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  expect(document.documentElement).toHaveAttribute("lang", "pt-BR");
  await expect(findComposerEditor()).resolves.toHaveTextContent(DRAFT);
  const user = userEvent.setup({ delay: null });

  await user.click(
    within(settings).getByRole("combobox", { name: "Language" }),
  );
  await user.click(await screen.findByRole("option", { name: "English" }));
  await waitFor(() => {
    expect(document.documentElement).toHaveAttribute("lang", "en-US");
  });
  await user.keyboard("{Escape}");

  await waitFor(() => {
    expect(settings).not.toBeInTheDocument();
  });
  expect(window.location.pathname).toBe(`/chats/${THREAD_ID}`);
  // The conversation header still names the same conversation.
  expect(
    screen.getAllByText(TITLE).some((title) => {
      return title.closest("header") !== null;
    }),
  ).toBeTruthy();
  await expect(findComposerEditor()).resolves.toHaveTextContent(DRAFT);
});
