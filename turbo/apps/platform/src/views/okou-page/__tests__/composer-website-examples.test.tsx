import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "../sidebar-breakpoint.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { getNamedButton } from "./chat-attachment-test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  createTemplateGalleryHelpers,
  expectInlineTemplate,
  openCreateTab,
} from "./chat-composer-template-gallery-test-helpers.ts";

const context = testContext();
const { mockTemplateChat } = createTemplateGalleryHelpers(context);

async function setupWebsitePage(templatePage = true) {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ComposerWebsiteCategories]: true,
      [FeatureSwitchKey.PresentationTemplatePage]: templatePage,
    },
  });
}

async function openWebsite() {
  const panel = await openCreateTab("Website");
  return await within(panel).findByRole("region", { name: "Website examples" });
}

test("Website offers plain templates when website categories are off", async () => {
  mockTemplateChat();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ComposerWebsiteCategories]: false },
  });
  const picker = await openCreateTab("Website");
  const template = await within(picker).findByLabelText(
    "Use template Blueprint Grid",
  );
  expect(
    within(picker).queryByRole("tablist", { name: "Website purpose" }),
  ).not.toBeInTheDocument();
  click(template);
  await expectInlineTemplate("Blueprint Grid");
});

test("a website example matches its displayed name, English example name and catalog style", async () => {
  const catalog = buildBuiltinTemplatesResponse();
  const court = catalog.websites.find((item) => {
    return item.slug === "blueprint-grid";
  })!;
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, { ...catalog, websites: [court] });
  });
  // Give the example a distinct label without depending on translated copy.
  context.mocks.http.get("*/locales/es-ES/common.json", () => {
    return HttpResponse.json({
      chat: {
        websiteExamples: {
          title: "Website examples",
          search: "Search examples",
          categories: { all: "All", booking: "Booking", holiday: "Holiday" },
          items: {
            "blueprint-grid": { title: "Padel club", prompt: "Reserve a spot" },
          },
        },
      },
    });
  });
  await setupPage({
    context,
    path: "/",
    locale: "es-ES",
    featureSwitches: {
      [FeatureSwitchKey.ComposerWebsiteCategories]: true,
      [FeatureSwitchKey.PresentationTemplatePage]: true,
    },
  });
  const gallery = await openWebsite();
  const search = screen.getByLabelText("Search examples");
  for (const query of [
    "Padel club",
    court.title,
    "Court and lesson booking",
    "calb",
  ]) {
    await fill(search, query);
    await expect(
      findAction("button", "Padel club", gallery),
    ).resolves.toBeEnabled();
  }
  click(getNamedButton("Use template Padel club", gallery));
  await expectInlineTemplate("Padel club");
});

test("the purpose filters use the catalog's covers, full previews and template IDs", async () => {
  const chat = mockTemplateChat();
  const { websites } = buildBuiltinTemplatesResponse();
  const court = websites.find((item) => {
    return item.slug === "blueprint-grid";
  })!;
  await setupWebsitePage();
  const editor = await findComposerEditor();
  await fill(editor, "Make it bilingual.");
  const gallery = await openWebsite();
  await within(gallery).findByText("Court and lesson booking");
  expect(
    within(gallery).getByRole("tablist", { name: "Website purpose" }),
  ).toBeInTheDocument();
  expect(within(gallery).queryByText(court.title)).not.toBeInTheDocument();
  const images = Array.from(gallery.querySelectorAll("img"), (image) => {
    return image.getAttribute("src");
  });
  expect(images.slice(0, websites.length)).toStrictEqual(
    websites.map((item) => {
      return r2ImageTransformUrl(item.previewImageUrl, {
        width: 832,
        height: 468,
      });
    }),
  );
  expect(images).toHaveLength(websites.length + 9);
  const search = screen.getByLabelText("Search examples");
  click(await findAction("tab", "Booking", gallery));
  expect(
    within(gallery).queryByText("Enterprise software demo"),
  ).not.toBeInTheDocument();
  await fill(search, "Coastal Hotel");
  await expect(
    within(gallery).findByText("No matching examples"),
  ).resolves.toBeInTheDocument();
  await fill(search, "");
  click(await findAction("tab", "All", gallery));
  expect(search).toHaveValue("");
  expect(
    within(gallery).getByText("Enterprise software demo"),
  ).toBeInTheDocument();
  await fill(search, "Blueprint Grid");
  click(await findAction("button", "Court and lesson booking", gallery));
  const modal = await screen.findByRole("dialog");
  const preview = within(modal).getByTitle(
    `${court.title} website full preview`,
  );
  expect(preview).toHaveAttribute("src", court.previewUrl);
  expect(preview).toHaveAttribute("sandbox", "allow-same-origin allow-scripts");
  expect(editor).toHaveTextContent(/^Make it bilingual\.$/);
  click(getNamedButton("Use this example", modal));
  await expectInlineTemplate(court.title);
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(editor).toHaveTextContent("book a court");
    expect(editor).toHaveTextContent("Make it bilingual.");
  });
  expect(chat.sentMessages).toHaveLength(0);
  click(getNamedButton("Send"));
  await waitFor(() => {
    expect(chat.selectedTemplates).toStrictEqual([
      { type: "website", selection: { websiteTemplateId: court.id } },
    ]);
  });
});

test("switching examples updates the suggested template and brief while retaining personal text", async () => {
  const chat = mockTemplateChat();
  await setupWebsitePage();
  const editor = await findComposerEditor();
  await fill(editor, "My own brief.");
  click(
    await findAction(
      "button",
      "Use template Shop a collection",
      await openWebsite(),
    ),
  );
  await expectInlineTemplate("Gallery Wall");
  click(
    await findAction(
      "button",
      "Use template Brand studio consulting",
      await openWebsite(),
    ),
  );
  await expectInlineTemplate("Dot Matrix");
  expect(editor).toHaveTextContent("book a call");
  expect(editor).not.toHaveTextContent("Gallery Wall");
  expect(editor).not.toHaveTextContent("browse the collection");
  expect(editor).toHaveTextContent("My own brief.");
  expect(chat.sentMessages).toHaveLength(0);
  click(getNamedButton("Send"));
  await waitFor(() => {
    expect(chat.selectedTemplates).toStrictEqual([
      {
        type: "website",
        selection: { websiteTemplateId: "website-template:dot-matrix" },
      },
    ]);
  });
});

test("the examples wait for the catalog and list only its websites with example copy", async () => {
  mockTemplateChat();
  const payload = buildBuiltinTemplatesResponse();
  const court = payload.websites.find((item) => {
    return item.slug === "blueprint-grid";
  })!;
  const uncopied = {
    ...court,
    id: "website-template:future",
    slug: "future",
    title: "Future catalog entry",
  };
  const gate = context.mocks.deferred<void>();
  context.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    await gate.promise;
    return respond(200, { ...payload, websites: [uncopied, court] });
  });
  await setupWebsitePage();
  const gallery = await openWebsite();
  expect(gallery).toHaveAttribute("aria-busy", "true");
  gate.resolve();
  await within(gallery).findByText("Court and lesson booking");
  expect(
    within(gallery).queryByLabelText(`Preview template ${uncopied.title}`),
  ).not.toBeInTheDocument();
  expect(within(gallery).queryByText(uncopied.title)).not.toBeInTheDocument();
});

test("Create reopens on Website among its type tabs after Research", async () => {
  mockTemplateChat();
  await setupWebsitePage();
  await openWebsite();
  // Research is opened on its own: its cards, without tabs or a header line.
  await clickComposerAddMenuItem("Research");
  const research = await screen.findByRole("region", { name: "Research" });
  expect(screen.queryByRole("tablist", { name: "Create" })).toBeNull();
  expect(
    within(research).queryByText("Traffic, ads, products, topics"),
  ).not.toBeInTheDocument();
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("tablist", { name: "Create" });
  await expect(findAction("tab", "Website", types)).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  await expect(
    screen.findByRole("region", { name: "Website examples" }),
  ).resolves.toBeInTheDocument();
});

test("Website from the Create card shows only its examples under its own title and closes from that line", async () => {
  mockTemplateChat();
  await setupWebsitePage(false);
  const create = await screen.findByRole("region", { name: "Create" });
  click(getNamedButton("Website", create));
  await screen.findByRole("region", { name: "Website examples" });
  // The card has given way to the tray, which keeps Create's name and titles
  // its panel with the kind it opened on.
  const tray = screen.getByRole("region", { name: "Create" });
  expect(
    within(tray).getByRole("heading", { name: "Website" }),
  ).toBeInTheDocument();
  expect(screen.queryByRole("tablist", { name: "Create" })).toBeNull();
  click(getNamedButton("All capabilities", tray));
  await waitFor(() => {
    expect(
      screen.queryByRole("region", { name: "Website examples" }),
    ).toBeNull();
  });
  await expect(
    findAction(
      "button",
      "Website",
      screen.getByRole("region", { name: "Create" }),
    ),
  ).resolves.toBeInTheDocument();
});

test("narrowing a scrolled template page shows its catalog from the top", async () => {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.PresentationTemplatePage]: true,
      [FeatureSwitchKey.ComposerWebsiteCategories]: true,
    },
  });
  const panel = await openWebsite();
  const card = await within(panel).findByLabelText("Conference registration");
  const scroller = card.closest<HTMLElement>("[data-template-scroller]")!;
  scroller.scrollTop = 400;
  click(await findAction("tab", "Booking", panel));
  await waitFor(() => {
    expect(
      within(panel).queryByText("Enterprise software demo"),
    ).not.toBeInTheDocument();
  });
  expect(
    panel.querySelector<HTMLElement>("[data-template-scroller]")!.scrollTop,
  ).toBe(0);
});

test.each([false, true])(
  "plain website templates show static covers with page=%s",
  async (page) => {
    mockTemplateChat();
    await setupPage({
      context,
      path: "/",
      featureSwitches: {
        [FeatureSwitchKey.PresentationTemplatePage]: page,
        [FeatureSwitchKey.ComposerWebsiteCategories]: false,
      },
    });
    const panel = await openCreateTab("Website");
    const card = await within(panel).findByLabelText(
      page ? "Cobalt" : "Use template Cobalt",
    );
    expect(card.querySelector("img")).toBeInTheDocument();
    expect(card.querySelector("video")).toBeNull();
  },
);

test.each([false, true])(
  "website example previews follow visibility and reduced motion with page=%s",
  async (page) => {
    mockTemplateChat();
    const reduced = (query: string) => {
      return (
        query === SIDEBAR_DESKTOP_MEDIA_QUERY ||
        query === "(prefers-reduced-motion: reduce)"
      );
    };
    const media = context.mocks.browser.matchMedia(reduced);
    const playing = new Set<HTMLMediaElement>();
    vi.spyOn(HTMLMediaElement.prototype, "play").mockImplementation(function (
      this: HTMLMediaElement,
    ) {
      playing.add(this);
      this.dispatchEvent(new Event("playing"));
      return Promise.resolve();
    });
    vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(function (
      this: HTMLMediaElement,
    ) {
      playing.delete(this);
    });
    vi.spyOn(HTMLMediaElement.prototype, "paused", "get").mockImplementation(
      function (this: HTMLMediaElement) {
        return !playing.has(this);
      },
    );
    await setupPage({
      context,
      path: "/",
      featureSwitches: {
        [FeatureSwitchKey.PresentationTemplatePage]: page,
        [FeatureSwitchKey.ComposerWebsiteCategories]: true,
      },
    });
    const panel = await openWebsite();
    const poster = await within(panel).findByLabelText(
      "Court and lesson booking",
    );
    expect(poster.querySelector("img")).toBeInTheDocument();
    expect(poster.querySelector("video")).toBeNull();

    const card = await within(panel).findByLabelText("Conference registration");
    const video = card.querySelector("video")!;
    const scroller = card.closest<HTMLElement>(
      page ? "[data-template-scroller]" : '[data-slot="scroll-area-viewport"]',
    )!;
    const viewport = page
      ? scroller
      : card.closest<HTMLElement>('[data-slot="scroll-area-root"]')!;
    vi.spyOn(viewport, "getBoundingClientRect").mockReturnValue(
      new DOMRect(0, 100, 900, 250),
    );
    const position = vi
      .spyOn(video, "getBoundingClientRect")
      .mockReturnValue(new DOMRect(10, 120, 208, 117));
    expect(card.querySelector("img")).toBeInTheDocument();
    expect(video).not.toHaveAttribute("src");
    media.setMatches((query) => {
      return query === SIDEBAR_DESKTOP_MEDIA_QUERY;
    });
    expect(video.paused).toBeFalsy();
    expect(video.src).toContain("/website/motion/events-cobalt-");
    expect(video.muted).toBeTruthy();
    expect(video.loop).toBeTruthy();
    position.mockReturnValue(new DOMRect(10, 370, 208, 117));
    fireEvent.scroll(scroller);
    await waitFor(() => {
      expect(video.paused).toBeTruthy();
    });
    position.mockReturnValue(new DOMRect(10, 120, 208, 117));
    fireEvent.scroll(scroller);
    await waitFor(() => {
      expect(video.paused).toBeFalsy();
    });
    media.setMatches(reduced);
    expect(video.paused).toBeTruthy();
  },
);

test("the Holiday category lists all New Year and Christmas websites once with preview, search and switching", async () => {
  const chat = mockTemplateChat();
  await setupWebsitePage();
  const editor = await findComposerEditor();
  await fill(editor, "Keep our brand colors.");
  const gallery = await openWebsite();

  click(await findAction("tab", "Holiday", gallery));
  expect(
    within(gallery).queryByText("Enterprise software demo"),
  ).not.toBeInTheDocument();

  const expectedTitles = [
    "Golden Fortune 2027",
    "Wish fireworks",
    "The last train of 2026",
    "Midnight Pinball 2027",
    "Maison Verre 2027",
    "Snow together",
    "Starlit tree",
    "Christmas photo booth",
    "Tinsel mirrors",
  ];
  const holidayCards = await Promise.all(
    expectedTitles.map((title) => {
      return findAction("button", title, gallery);
    }),
  );
  expect(gallery.querySelectorAll("img")).toHaveLength(expectedTitles.length);
  for (let index = 1; index < holidayCards.length; index++) {
    expect(
      holidayCards[index - 1]!.compareDocumentPosition(holidayCards[index]!) &
        Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
  }
  expect(
    holidayCards[0]!.querySelector("video[data-preview-url]"),
  ).toHaveAttribute(
    "data-preview-url",
    expect.stringContaining("/fortune.mp4"),
  );
  expect(
    holidayCards.at(-1)!.querySelector("video[data-preview-url]"),
  ).toHaveAttribute("data-preview-url", expect.stringContaining("/tinsel.mp4"));

  const search = screen.getByLabelText("Search examples");
  await fill(search, "Christmas");
  expect(within(gallery).getByText("Starlit tree")).toBeInTheDocument();
  expect(within(gallery).getByText("Wish fireworks")).toBeInTheDocument();
  expect(
    within(gallery).queryByText("Golden Fortune 2027"),
  ).not.toBeInTheDocument();

  await fill(search, "New Year");
  expect(within(gallery).getByText("Golden Fortune 2027")).toBeInTheDocument();
  expect(within(gallery).getByText("Wish fireworks")).toBeInTheDocument();
  expect(within(gallery).queryByText("Starlit tree")).not.toBeInTheDocument();

  await fill(search, "");
  click(await findAction("button", "Wish fireworks", gallery));
  const modal = await screen.findByRole("dialog");
  const preview = within(modal).getByTitle(
    "Wish fireworks website full preview",
  );
  expect(preview).toHaveAttribute(
    "src",
    expect.stringContaining("/fireworks/index.html"),
  );
  expect(preview).toHaveAttribute(
    "sandbox",
    "allow-same-origin allow-scripts allow-downloads",
  );
  expect(preview).toHaveAttribute(
    "allow",
    expect.stringContaining("camera 'src'"),
  );
  expect(preview).toHaveAttribute("referrerpolicy", "no-referrer");
  click(getNamedButton("Use this example", modal));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(editor).toHaveTextContent("fireworks/index.html");
  });
  expect(editor).toHaveTextContent("Keep our brand colors.");

  // Switching to a catalog example replaces the holiday prompt with a template chip.
  click(await findAction("tab", "Shopping", gallery));
  click(await findAction("button", "Use template Shop a collection", gallery));
  await expectInlineTemplate("Gallery Wall");
  expect(editor).not.toHaveTextContent("fireworks/index.html");
  expect(editor).toHaveTextContent("Keep our brand colors.");

  // Switching back to a holiday example clears the previous example chip.
  click(await findAction("tab", "Holiday", gallery));
  click(
    await findAction("button", "Use template Golden Fortune 2027", gallery),
  );
  await waitFor(() => {
    expect(editor).toHaveTextContent("fortune/index.html");
  });
  expect(editor).not.toHaveTextContent("Gallery Wall");
  expect(editor).not.toHaveTextContent("browse the collection");
  expect(editor).toHaveTextContent("Keep our brand colors.");

  click(getNamedButton("Send"));
  await waitFor(() => {
    expect(chat.sentMessages).toHaveLength(1);
  });
  expect(chat.selectedTemplates).toStrictEqual([]);
});

test("the Holiday category renders immediately without waiting for the remote template catalog", async () => {
  mockTemplateChat();
  const gate = context.mocks.deferred<void>();
  context.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    await gate.promise;
    return respond(200, buildBuiltinTemplatesResponse());
  });
  await setupWebsitePage(false);
  const gallery = await openWebsite();
  expect(gallery).toHaveAttribute("aria-busy", "true");
  click(await findAction("tab", "Holiday", gallery));
  expect(gallery).not.toHaveAttribute("aria-busy");
  await findAction("button", "Golden Fortune 2027", gallery);
  await findAction("button", "Christmas photo booth", gallery);
  gate.resolve();
});
