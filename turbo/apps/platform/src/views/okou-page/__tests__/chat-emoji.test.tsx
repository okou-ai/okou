import { chatThreadRenameContract } from "@okouai/api-contracts/contracts/chat-threads";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { RUN_PATH, RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();

async function visitEmoji(desktop: boolean, threadTitle = "😀 Emoji planning") {
  const media = context.mocks.browser.matchMedia((q) => {
    return desktop && q.includes("min-width");
  });
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID, threadTitle });
  await setupPage({ context, path: RUN_PATH });
  const trigger = await findFastControl("button", "Change icon");
  return { media, trigger };
}

const england =
  "\u{1f3f4}\u{e0067}\u{e0062}\u{e0065}\u{e006e}\u{e0067}\u{e007f}";
const scotland =
  "\u{1f3f4}\u{e0067}\u{e0062}\u{e0073}\u{e0063}\u{e0074}\u{e007f}";
const wales = "\u{1f3f4}\u{e0067}\u{e0062}\u{e0077}\u{e006c}\u{e0073}\u{e007f}";

test.each([
  ["England", england],
  ["Scotland", scotland],
  ["Wales", wales],
  ["black", "🏴"],
  ["UK", "🇬🇧"],
] as const)(
  "Replacing the %s flag keeps the surrounding text and later emoji",
  async (_name, flag) => {
    const renamed = context.mocks.deferred<string>();
    context.mocks.api(chatThreadRenameContract.rename, ({ body, respond }) => {
      renamed.resolve(body.title);
      return respond(204);
    });
    const { trigger } = await visitEmoji(true, `Team ${flag} Plan 🚀`);
    expect(trigger.textContent).toBe(flag);
    await userEvent.keyboard("{Control>}{Shift>}1{/Shift}{/Control}");
    await expect(renamed.promise).resolves.toBe("✅ Team Plan 🚀");
  },
);

test.each([
  {
    name: "saves only the remaining text",
    title: `${scotland} Plan`,
    submitted: "Plan",
    icon: "",
  },
  {
    name: "keeps a flag-only title intact",
    title: wales,
    submitted: undefined,
    icon: wales,
  },
])("Removing a subdivision flag $name", async ({ title, submitted, icon }) => {
  let savedTitle: string | undefined;
  context.mocks.api(chatThreadRenameContract.rename, ({ body, respond }) => {
    savedTitle = body.title;
    return respond(204);
  });
  const { trigger } = await visitEmoji(true, title);
  click(trigger);
  const remove = await findFastControl("button", "Remove");
  click(remove);
  await waitFor(() => {
    expect(remove).not.toBeInTheDocument();
  });
  expect(savedTitle).toBe(submitted);
  expect(trigger.textContent).toBe(icon);
});

test("chat-emoji-003 moving to desktop keeps the chat emoji and a single page title", async () => {
  const { media, trigger } = await visitEmoji(false);
  expect(trigger).toHaveTextContent("😀");
  media.setMatches((q) => {
    return q.includes("min-width");
  });
  await findFastControl("button", "More actions");
  await expect(
    findFastControl("button", "Change icon"),
  ).resolves.toHaveTextContent("😀");
  expect(screen.getAllByTestId("chat-thread-header-title")).toHaveLength(1);
  expect(screen.getByTestId("chat-thread-header-title")).toHaveTextContent(
    "Emoji planning",
  );
});
test.each([
  ["006", false],
  ["007", true],
] as const)(
  "chat-emoji-%s changing the viewport preserves the active eye search",
  async (_id, desktop) => {
    const { trigger, media } = await visitEmoji(desktop);
    click(trigger);
    const search = await screen.findByPlaceholderText("Search emoji");
    await userEvent.type(search, "eye");
    media.setMatches((q) => {
      return !desktop && q.includes("min-width");
    });
    await waitFor(() => {
      const input = screen.getByPlaceholderText("Search emoji");
      expect(input).toHaveValue("eye");
      expect(input).toHaveFocus();
    });
    expect(screen.getAllByPlaceholderText("Search emoji")).toHaveLength(1);
    expect(screen.getAllByTestId("chat-thread-header-title")).toHaveLength(1);
    expect(screen.getByTestId("chat-thread-header-title")).toHaveTextContent(
      "Emoji planning",
    );
    await expect(
      findFastControl("button", "eyes"),
    ).resolves.toBeInTheDocument();
    await expect(
      findFastControl("button", "face with rolling eyes"),
    ).resolves.toBeInTheDocument();
  },
);
test("chat-emoji-005 the change-icon button keeps focus after closing the picker", async () => {
  const { trigger } = await visitEmoji(false);
  await userEvent.click(trigger);
  await screen.findByPlaceholderText("Search emoji");
  await userEvent.click(trigger);
  await waitFor(() => {
    expect(screen.queryByPlaceholderText("Search emoji")).toBeNull();
    expect(trigger).toHaveFocus();
  });
});
test("chat-emoji-010 moving between emoji categories retains search until the new category is selected", async () => {
  const { trigger } = await visitEmoji(true);
  click(trigger);
  const search = await screen.findByPlaceholderText("Search emoji");
  await userEvent.type(search, "watermelon");
  expect(screen.queryByText("Smileys & Emotion")).toBeNull();
  const old = await findFastControl("button", "Frequently used"),
    next = await findFastControl("button", "Smileys & Emotion");
  old.focus();
  await userEvent.keyboard("{ArrowRight}");
  expect(next).toHaveFocus();
  expect(old).toHaveAttribute("aria-current", "location");
  expect(search).toHaveValue("watermelon");
  await userEvent.keyboard("{Enter}");
  expect(search).toHaveValue("");
  expect(next).toHaveFocus();
  expect(next).toHaveAttribute("aria-current", "location");
  await expect(
    screen.findByText("Smileys & Emotion"),
  ).resolves.toBeInTheDocument();
});

test("chat-emoji-004 the selected icon appears before the held rename closes the picker", async () => {
  const gate = context.mocks.deferred<void>();
  context.mocks.api(chatThreadRenameContract.rename, async ({ respond }) => {
    await gate.promise;
    return respond(204);
  });
  const { trigger } = await visitEmoji(false, "Emoji planning");
  click(trigger);
  const search = await screen.findByPlaceholderText("Search emoji");
  click(await findFastControl("button", "grinning face"));
  await waitFor(() => {
    return expect(trigger).toHaveTextContent("😀");
  });
  expect(search).toBeInTheDocument();
  gate.resolve();
  await waitFor(() => {
    return expect(search).not.toBeInTheDocument();
  });
});

test("Reopening the emoji picker via trigger or Shift+F2 clears prior search and active category", async () => {
  const { trigger } = await visitEmoji(true);
  click(trigger);
  const firstSearch = await screen.findByPlaceholderText("Search emoji");
  await userEvent.type(firstSearch, "watermelon");
  const smileys = await findFastControl("button", "Smileys & Emotion");
  click(smileys);
  expect(smileys).toHaveAttribute("aria-current", "location");
  await userEvent.type(firstSearch, "eye");
  expect(firstSearch).toHaveValue("eye");

  click(trigger);
  await waitFor(() => {
    expect(screen.queryByPlaceholderText("Search emoji")).toBeNull();
  });

  click(trigger);
  const reopenedSearch = await screen.findByPlaceholderText("Search emoji");
  expect(reopenedSearch).toHaveValue("");
  await expect(
    findFastControl("button", "Frequently used"),
  ).resolves.toHaveAttribute("aria-current", "location");

  const reopenedSmileys = await findFastControl("button", "Smileys & Emotion");
  click(reopenedSmileys);
  expect(reopenedSmileys).toHaveAttribute("aria-current", "location");
  await userEvent.type(reopenedSearch, "eye");

  // Pressing Shift+F2 while already open keeps the active search query.
  await userEvent.keyboard("{Shift>}{F2}{/Shift}");
  expect(reopenedSearch).toHaveValue("eye");

  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByPlaceholderText("Search emoji")).toBeNull();
  });

  await userEvent.keyboard("{Shift>}{F2}{/Shift}");
  const shortcutSearch = await screen.findByPlaceholderText("Search emoji");
  expect(shortcutSearch).toHaveValue("");
  await expect(
    findFastControl("button", "Frequently used"),
  ).resolves.toHaveAttribute("aria-current", "location");
});
