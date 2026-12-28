import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "../sidebar-breakpoint.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { draftPlainText } from "./chat-continuity-test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();

async function start(enabled: boolean, templatePages = false, newYear = false) {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.HolidayTemplates]: enabled,
      [FeatureSwitchKey.NewYear]: newYear,
      [FeatureSwitchKey.PresentationTemplatePage]: templatePages,
      [FeatureSwitchKey.ComposerWebsiteCategories]: templatePages,
    },
  });
  return screen.findByRole("region", { name: "Create" });
}

test("Create still opens the regular Website shelf with holiday templates off", async () => {
  const card = await start(false);
  expect(queryAction("button", "Christmas Studio")).toBeNull();
  expect(queryAction("button", "New Year Studio")).toBeNull();
  expect(queryAction("button", "Holiday Studio")).toBeNull();
  click(await findAction("button", "Website", card));
  await findAction("button", "Use template Blueprint Grid");
});

test("the studio shows its featured sites and opens a single card editor without catalog websites", async () => {
  const catalog = buildBuiltinTemplatesResponse();
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, { ...catalog, websites: [] });
  });
  const card = await start(true);
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Include the office hours.");
  expect(queryAction("button", "Christmas Studio", card)).toBeNull();
  const entry = await findAction("button", "Christmas Studio");
  expect(
    entry.compareDocumentPosition(card) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  click(entry);
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  expect(within(page).queryByRole("radiogroup")).toBeNull();
  expect(
    queryAction("button", "Make a card · A Team Bouquet", page),
  ).toBeNull();
  await findAction("button", "Christmas photo booth", page);
  await findAction("button", "Snow together", page);
  const mirrors = await findAction("button", "Tinsel mirrors", page);
  expect(mirrors.querySelector("img")).toHaveAttribute(
    "src",
    expect.stringContaining(
      "/christmas-tinsel-mirrors-cc79cc769dcb/tinsel.webp",
    ),
  );
  await findAction("button", "Starlit tree", page);
  await findAction("button", "Wish fireworks", page);
  const gallery = within(page).getByRole("region", { name: "Make a card" });
  const cards = queryAllByRoleFast("button", gallery);
  expect(cards).toHaveLength(23);
  expect(
    cards.slice(0, 3).map((button) => {
      return button.getAttribute("aria-label");
    }),
  ).toStrictEqual([
    "Make a card · Christmas express",
    "Make a card · Elf of the year",
    "Make a card · Reindeer cam",
  ]);
  expect(cards.at(-1)).toHaveAccessibleName("Make a card · Sleigh bells");
  const winter = await findAction(
    "button",
    "Make a card · Winter wishes",
    page,
  );
  expect(winter.querySelector("img")).toHaveAttribute(
    "src",
    expect.stringContaining("/card-21.webp"),
  );
  click(winter);
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByTitle("Winter wishes")).toHaveAttribute(
    "src",
    expect.stringContaining("/index.html?card=21"),
  );
  expect(queryAction("button", "Use this template", dialog)).toBeNull();
  click(await findAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  click(await findAction("button", "All capabilities", page));
  await screen.findByRole("region", { name: "Create" });
  expect(editor).toHaveTextContent("Include the office hours.");
});

test("Customize with Okou uses only the active card's cover and preserves the existing draft", async () => {
  await start(true);
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Use green paper.");
  click(await findAction("button", "Christmas Studio"));
  click(await findAction("button", "Make a card · Sweater weather"));
  const dialog = await screen.findByRole("dialog");
  const frame = within(dialog).getByTitle("Sweater weather");
  if (!(frame instanceof HTMLIFrameElement)) {
    throw new Error("Missing card editor");
  }
  // The test DOM does not create a browsing context for a remote iframe.
  Object.defineProperty(frame, "contentWindow", {
    configurable: true,
    value: {},
  });
  const origin = new URL(frame.src).origin;
  const customize = "holiday-card.customize";
  const post = (
    sender: string,
    data: unknown,
    source = frame.contentWindow,
  ) => {
    fireEvent(
      window,
      new MessageEvent("message", { origin: sender, source, data }),
    );
  };
  post("https://other.example", customize);
  post(origin, customize, window);
  post(origin, { type: customize, prompt: "private text" });
  expect(dialog).toBeInTheDocument();
  expect(editor).not.toHaveTextContent("customize");
  post(origin, customize);
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent("Use green paper.");
  expect(editor).toHaveTextContent("Help me customize this Christmas design");
  expect(editor).toHaveTextContent("/post/7.webp");
  expect(editor).not.toHaveTextContent("private text");
  await screen.findByRole("region", { name: "Create" });
});

test("Studio plays visible website rows as the page scrolls and pauses them behind dialogs", async () => {
  const reduced = (query: string) => {
    return (
      query === SIDEBAR_DESKTOP_MEDIA_QUERY ||
      query === "(prefers-reduced-motion: reduce)"
    );
  };
  const media = context.mocks.browser.matchMedia(reduced);
  await start(true);
  click(await findAction("button", "Christmas Studio"));
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  const tree = await findAction("button", "Starlit tree", page);
  const snow = await findAction("button", "Snow together", page);
  const first = tree.querySelector("video")!;
  const last = snow.querySelector("video")!;
  const scroller = tree.closest<HTMLElement>("[data-template-scroller]")!;
  vi.spyOn(scroller, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 900, 500),
  );
  const treePosition = vi
    .spyOn(first, "getBoundingClientRect")
    .mockReturnValue(new DOMRect(210, 90, 180, 100));
  const snowPosition = vi
    .spyOn(last, "getBoundingClientRect")
    .mockReturnValue(new DOMRect(610, 510, 180, 100));
  expect(tree.querySelector("img")?.src).toContain("/tree.webp");
  expect(first).not.toHaveAttribute("src");
  media.setMatches((query) => {
    return query === SIDEBAR_DESKTOP_MEDIA_QUERY;
  });
  expect(first.paused).toBeFalsy();
  expect(first.muted).toBeTruthy();
  expect(first.loop).toBeTruthy();
  expect(first).toHaveAttribute("playsinline");
  expect(last).not.toHaveAttribute("src");

  treePosition.mockReturnValue(new DOMRect(210, -110, 180, 100));
  snowPosition.mockReturnValue(new DOMRect(610, 310, 180, 100));
  fireEvent.scroll(scroller);
  await waitFor(() => {
    expect(last.paused).toBeFalsy();
  });
  expect(first.paused).toBeTruthy();
  expect(last.src).toContain("/snow.mp4");
  expect(snow.querySelector("img")?.src).toBe(
    last.src.replace(".mp4", ".webp"),
  );
  click(snow);
  const dialog = await screen.findByRole("dialog");
  expect(last.paused).toBeTruthy();
  click(await findAction("button", "Close", dialog));
  await waitFor(() => {
    expect(last.paused).toBeFalsy();
  });
  media.setMatches(reduced);
  expect(last.paused).toBeTruthy();
});

test("a gesture-enabled site keeps its own preview and request after filtering", async () => {
  await start(true);
  click(await findAction("button", "Christmas Studio"));
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  await fill(
    await within(page).findByLabelText("Search templates"),
    "fireworks",
  );
  expect(queryAction("button", "Starlit tree", page)).toBeNull();
  click(await findAction("button", "Wish fireworks", page));
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByTitle("Wish fireworks")).toHaveAttribute(
    "allow",
    expect.stringContaining("camera 'src'"),
  );
  click(await findAction("button", "Use example", dialog));
  click(await findAction("button", "Add to chat", dialog));
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    expect(editor).toHaveTextContent("fireworks/index.html");
  });
  expect(editor).toHaveTextContent("countdown");
});

function serveHolidayWebsite() {
  const catalog = buildBuiltinTemplatesResponse();
  const [site] = catalog.websites;
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, {
      ...catalog,
      websites: [
        site,
        {
          ...site,
          id: "website-template:holiday-dinner",
          templateId: "template:holiday-dinner",
          slug: "holiday-dinner",
          title: "Dinner invitation",
        },
      ],
    });
  });
  return site;
}

test("holiday websites can be searched, previewed and applied without changing the ordinary shelf", async () => {
  const site = serveHolidayWebsite();
  await start(true);
  const editor = await screen.findByLabelText("Message");
  click(await findAction("button", "Christmas Studio"));
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  const search = await within(page).findByLabelText("Search templates");
  expect(queryAction("button", site.title, page)).toBeNull();
  await fill(search, "missing");
  await within(page).findByText("No matching templates");
  await fill(search, "dinner");
  click(await findAction("button", "Dinner invitation", page));
  const preview = await screen.findByRole("dialog");
  expect(editor).not.toHaveTextContent("Dinner invitation");
  expect(queryAction("button", "Use this template", preview)).toBeNull();
  await fill(
    await within(preview).findByLabelText("Your request"),
    "Include the location.",
  );
  click(await findAction("button", "Add to chat", preview));
  await waitFor(() => {
    expect(editor).toHaveTextContent("Dinner invitation");
  });
  click(await findAction("button", "All capabilities", page));
  click(await findAction("button", "Website"));
  await findAction("button", "Use template " + site.title);
});

test("the holiday page stays separate from the full Website examples page", async () => {
  serveHolidayWebsite();
  await start(true, true);
  click(await findAction("button", "Christmas Studio"));
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  await fill(await within(page).findByLabelText("Search templates"), "dinner");
  click(await findAction("button", "Use template Dinner invitation", page));
  const dialog = await screen.findByRole("dialog");
  click(await findAction("button", "Use example", dialog));
  click(await findAction("button", "Add to chat", dialog));
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    expect(editor).toHaveTextContent("Dinner invitation");
  });
  click(await findAction("button", "All capabilities", page));
  click(await findAction("button", "Website"));
  await expect(screen.findByLabelText("Search examples")).resolves.toHaveValue(
    "",
  );
  expect(page).not.toBeInTheDocument();
});

test("each website keeps its own request and adds the selected reference to the existing draft", async () => {
  await start(true);
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "For the team.");
  click(await findAction("button", "Christmas Studio"));
  click(await findAction("button", "Christmas photo booth"));
  const dialog = await screen.findByRole("dialog");
  const preview = within(dialog).getByTitle("Christmas photo booth");
  await expect(
    findAction("link", "Open website", dialog),
  ).resolves.toHaveAttribute("href", preview.getAttribute("src"));
  click(await findAction("button", "Use example", dialog));
  const request = await within(dialog).findByLabelText("Your request");
  expect(request).toHaveDisplayValue(/wedding/u);
  await fill(request, "Let guests leave a note.");
  click(await findAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  click(await findAction("button", "The last train of 2026"));
  const other = await screen.findByRole("dialog");
  await expect(
    within(other).findByLabelText("Your request"),
  ).resolves.toHaveValue("");
  click(await findAction("button", "Close", other));
  await waitFor(() => {
    expect(other).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent("For the team.");
  click(await findAction("button", "Use template Christmas photo booth"));
  const reopened = await screen.findByRole("dialog");
  await expect(
    within(reopened).findByLabelText("Your request"),
  ).resolves.toHaveValue("Let guests leave a note.");
  click(await findAction("button", "Add to chat", reopened));
  await waitFor(() => {
    expect(editor).toHaveTextContent("Let guests leave a note.");
  });
  expect(editor).toHaveTextContent("For the team.");
  expect(editor).toHaveTextContent("Christmas photo booth");
  expect(editor).toHaveTextContent("booth/index.html");
});

test("New Year alone opens its sites and cards with no season selector or Christmas catalog", async () => {
  serveHolidayWebsite();
  await start(false, false, true);
  expect(queryAction("button", "Christmas Studio")).toBeNull();
  click(await findAction("button", "New Year Studio"));
  const page = await screen.findByRole("region", { name: "New Year Studio" });
  expect(within(page).queryByRole("radiogroup")).toBeNull();
  const siteButtons = [
    await findAction("button", "Golden Fortune 2027", page),
    await findAction("button", "Wish fireworks", page),
    await findAction("button", "The last train of 2026", page),
    await findAction("button", "Midnight Pinball 2027", page),
    await findAction("button", "Maison Verre 2027", page),
    await findAction("button", "Snow together", page),
  ];
  for (let i = 1; i < siteButtons.length; i++) {
    expect(
      siteButtons[i - 1].compareDocumentPosition(siteButtons[i]) &
        Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
  }
  expect(
    siteButtons[0].querySelector("video[data-preview-url]"),
  ).toHaveAttribute(
    "data-preview-url",
    expect.stringContaining("/fortune.mp4"),
  );
  expect(queryAction("button", "Starlit tree", page)).toBeNull();
  expect(queryAction("button", "Christmas photo booth", page)).toBeNull();
  expect(queryAction("button", "Dinner invitation", page)).toBeNull();
  const gallery = within(page).getByRole("region", { name: "Make a card" });
  expect(queryAllByRoleFast("button", gallery)).toHaveLength(42);
  click(await findAction("button", "Make a card · A Team Bouquet", page));
  const dialog = await screen.findByRole("dialog");
  const frame = within(dialog).getByTitle("A Team Bouquet");
  expect(frame).toHaveAttribute(
    "src",
    expect.stringContaining("/index.html#C26"),
  );
  expect(frame).toHaveAttribute(
    "data-card-prompt",
    expect.stringContaining("New Year"),
  );
  expect(frame).toHaveAttribute(
    "data-card-prompt",
    expect.stringContaining("/C26.webp"),
  );
});

test("one Holiday Studio defaults to New Year and switches sites, cards and search together", async () => {
  await start(true, false, true);
  expect(queryAction("button", "Christmas Studio")).toBeNull();
  expect(queryAction("button", "New Year Studio")).toBeNull();
  click(await findAction("button", "Holiday Studio"));
  const page = await screen.findByRole("region", { name: "Holiday Studio" });
  const group = within(page).getByRole("radiogroup", {
    name: "Holiday Studio",
  });
  const ny = within(group).getByRole("radio", { name: "New Year" });
  const xmas = within(group).getByRole("radio", { name: "Christmas" });
  expect(ny).toBeChecked();
  await findAction("button", "Golden Fortune 2027", page);
  const search = await within(page).findByLabelText("Search templates");
  await fill(search, "bouquet");
  await findAction("button", "Make a card · A Team Bouquet", page);
  expect(queryAction("button", "Golden Fortune 2027", page)).toBeNull();
  expect(queryAction("button", "Make a card · The Sequel", page)).toBeNull();
  click(xmas);
  await findAction("button", "Christmas photo booth", page);
  expect(search).toHaveValue("");
  expect(xmas).toBeChecked();
  await findAction("button", "Make a card · Elf of the year", page);
  expect(
    queryAction("button", "Make a card · A Team Bouquet", page),
  ).toBeNull();
  click(ny);
  await findAction("button", "Make a card · Midnight Club", page);
  expect(queryAction("button", "Christmas photo booth", page)).toBeNull();
  click(await findAction("button", "Golden Fortune 2027", page));
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByTitle("Golden Fortune 2027")).toHaveAttribute(
    "src",
    expect.stringContaining("/fortune/index.html"),
  );
});

test("shared fireworks keep separate requests per season until Holiday Studio reopens", async () => {
  await start(true, false, true);
  async function openStudio() {
    click(await findAction("button", "Holiday Studio"));
    return screen.findByRole("region", { name: "Holiday Studio" });
  }
  async function fireworksRequest(
    studio: HTMLElement,
    expected: string,
    edit?: string,
  ) {
    click(await findAction("button", "Wish fireworks", studio));
    const dialog = await screen.findByRole("dialog");
    const request = within(dialog).getByLabelText("Your request");
    expect(request).toHaveValue(expected);
    if (edit) {
      await fill(request, edit);
    }
    click(await findAction("button", "Close", dialog));
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
  }
  const studio = await openStudio();
  await fireworksRequest(studio, "", "Count down to midnight.");
  click(await findAction("radio", "Christmas", studio));
  await findAction("button", "Starlit tree", studio);
  await fireworksRequest(studio, "", "Light up the tree.");
  click(await findAction("radio", "New Year", studio));
  await findAction("button", "Golden Fortune 2027", studio);
  await fireworksRequest(studio, "Count down to midnight.");
  click(await findAction("radio", "Christmas", studio));
  await fill(within(studio).getByLabelText("Search templates"), "fireworks");
  await fireworksRequest(studio, "Light up the tree.");
  click(await findAction("button", "All capabilities", studio));
  const reopened = await openStudio();
  await findAction("button", "Golden Fortune 2027", reopened);
  expect(within(reopened).getByLabelText("Search templates")).toHaveValue("");
  await fireworksRequest(reopened, "");
});

test("the New Year gallery lists each design once and opens its matching editor", async () => {
  await start(false, false, true);
  click(await findAction("button", "New Year Studio"));
  const page = await screen.findByRole("region", { name: "New Year Studio" });
  const gallery = within(page).getByRole("region", { name: "Make a card" });
  const cards = queryAllByRoleFast("button", gallery);
  expect(cards[0]).toHaveAccessibleName("Make a card · Fortune cookie");
  await findAction("button", "Make a card · Midnight Club", page);
  await findAction("button", "Make a card · Midnight Club · Cat DJ", page);
  await findAction("button", "Make a card · Player Two", page);
  await findAction("button", "Make a card · Player Two · Pixel Cats", page);
  await findAction("button", "Make a card · Las doce uvas", page);
  await findAction("button", "Make a card · Doce deseos", page);
  await findAction("button", "Make a card · La vuelta con la maleta", page);
  await fill(
    await within(page).findByLabelText("Search templates"),
    "group chat awards",
  );
  expect(queryAllByRoleFast("button", gallery)).toHaveLength(1);
  const mvp = await findAction(
    "button",
    "Make a card · Group chat awards",
    page,
  );
  expect(mvp.querySelector("img")).toHaveAttribute(
    "src",
    expect.stringContaining("/C30.webp"),
  );
  click(mvp);
  const dialog = await screen.findByRole("dialog");
  const frame = within(dialog).getByTitle("Group chat awards");
  expect(frame).toHaveAttribute(
    "src",
    expect.stringContaining("/celebrate/index.html#C30"),
  );
  expect(frame).toHaveAttribute(
    "data-card-prompt",
    expect.stringContaining("/C30.webp"),
  );
});

async function openCard(title: string) {
  const trigger = await findAction("button", "Make a card · " + title);
  const cover = trigger.querySelector("img")!.src;
  click(trigger);
  const dialog = await screen.findByRole("dialog");
  const frame = within(dialog).getByTitle<HTMLIFrameElement>(title);
  // Remote frames in the test DOM have no browsing context.
  Object.defineProperty(frame, "contentWindow", {
    configurable: true,
    value: {},
  });
  const source = frame.contentWindow;
  const origin = new URL(frame.src).origin;
  return {
    dialog,
    cover,
    customize() {
      fireEvent(
        window,
        new MessageEvent("message", {
          origin,
          source,
          data: "holiday-card.customize",
        }),
      );
    },
  };
}

test("A retired holiday card cannot change the replacement card or its saved prompt", async () => {
  const saves: string[] = [];
  context.mocks.api(composerDraftContract.patch, ({ body, respond }) => {
    saves.push(draftPlainText(body.draftUserMessage));
    return respond(204);
  });
  await start(true);
  const editor = await screen.findByLabelText("Message");
  click(await findAction("button", "Christmas Studio"));

  const original = await openCard("Sweater weather");
  click(await findAction("button", "Close", original.dialog));
  await waitFor(() => {
    expect(original.dialog).not.toBeInTheDocument();
  });
  const next = await openCard("Winter wishes");
  original.customize();
  expect(next.dialog).toBeInTheDocument();
  expect(editor).not.toHaveTextContent(original.cover);
  next.customize();
  await waitFor(() => {
    expect(next.dialog).not.toBeInTheDocument();
    expect(saves.at(-1)).toContain(next.cover);
  });
  expect(editor).toHaveTextContent(next.cover);
  expect(saves.join(" ")).not.toContain(original.cover);
});

test("A retained holiday gallery can customize a card after returning to the same chat through history", async () => {
  const threadId = "a5790000-0000-4000-8000-000000000012";
  mockChatLifecycle(context, { threadId, chatEvents: [] });
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [], nextCursor: null });
  });
  await setupPage({
    context,
    path: "/chats/" + threadId,
    featureSwitches: {
      [FeatureSwitchKey.HolidayTemplates]: true,
      [FeatureSwitchKey.NewYear]: false,
    },
  });
  click(await findAction("button", "Christmas Studio"));
  const card = await openCard("Winter wishes");
  // Changing the fragment reloads the route while retaining its chat.
  window.history.pushState(
    null,
    "",
    `/chats/${threadId}?pnl_type=artifacts&pnl_threadId=${threadId}#composer`,
  );
  window.dispatchEvent(new PopStateEvent("popstate"));
  await screen.findByTestId("thread-sidebar-artifacts");
  expect(card.dialog).toBeInTheDocument();
  card.customize();
  await waitFor(() => {
    expect(card.dialog).not.toBeInTheDocument();
  });
  await expect(screen.findByLabelText("Message")).resolves.toHaveTextContent(
    card.cover,
  );
});

function recordAnimations() {
  const animations = new Map<Animation, HTMLElement>();
  const animate = HTMLElement.prototype.animate;
  vi.spyOn(HTMLElement.prototype, "animate").mockImplementation(function (
    this: HTMLElement,
    ...args
  ) {
    const animation = animate.apply(this, args);
    animations.set(animation, this);
    return animation;
  });
  return (entry: HTMLElement) => {
    return [...animations]
      .filter(([, target]) => {
        return entry.contains(target);
      })
      .map(([animation]) => {
        return animation.playState;
      });
  };
}

test("the Holiday Studio goose walks for a visitor and the entry still opens at once", async () => {
  const playStates = recordAnimations();
  await start(true, false, true);
  const entry = await findAction("button", "Holiday Studio");
  fireEvent.pointerEnter(entry, { pointerType: "mouse" });
  expect(playStates(entry)).toContain("running");
  click(entry);
  await screen.findByRole("region", { name: "Holiday Studio" });
});

test("the Holiday Studio entry stays still with reduced motion and still opens", async () => {
  context.mocks.browser.matchMedia((query) => {
    return (
      query === "(prefers-reduced-motion: reduce)" ||
      query === SIDEBAR_DESKTOP_MEDIA_QUERY
    );
  });
  const playStates = recordAnimations();
  await start(true, false, true);
  const entry = await findAction("button", "Holiday Studio");
  fireEvent.pointerEnter(entry, { pointerType: "mouse" });
  expect(playStates(entry)).toHaveLength(0);
  click(entry);
  await screen.findByRole("region", { name: "Holiday Studio" });
});
