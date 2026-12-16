import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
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
  openTemplateRecommendations,
} from "./chat-composer-template-gallery-test-helpers.ts";

const context = testContext();
const { mockTemplateChat } = createTemplateGalleryHelpers(context);

async function setupWebsitePage() {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ComposerTrayCategories]: true,
      [FeatureSwitchKey.ComposerWebsiteCategories]: true,
    },
  });
}

async function openWebsite() {
  const panel = await openCreateTab("Website");
  return await within(panel).findByRole("region", { name: "Website examples" });
}

test.each([
  { tray: true, website: false },
  { tray: false, website: true },
])(
  "Website offers plain templates with tray=$tray and website categories=$website",
  async ({ tray, website }) => {
    mockTemplateChat();
    await setupPage({
      context,
      path: "/",
      featureSwitches: {
        [FeatureSwitchKey.ComposerTrayCategories]: tray,
        [FeatureSwitchKey.ComposerWebsiteCategories]: website,
      },
    });
    const picker = tray
      ? await openCreateTab("Website")
      : await openTemplateRecommendations("Website");
    const template = await within(picker).findByLabelText(
      "Use template Blueprint Grid",
    );
    expect(
      within(picker).queryByRole("tablist", { name: "Website purpose" }),
    ).not.toBeInTheDocument();
    click(template);
    await expectInlineTemplate("Blueprint Grid");
  },
);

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
  // The purposes and the search narrow the examples from the panel's first
  // line, under Create's type tabs rather than the capability tabs.
  expect(
    within(gallery).getByRole("tablist", { name: "Website purpose" }),
  ).toBeInTheDocument();
  expect(
    screen.queryByRole("tablist", { name: "Explore Okou capabilities" }),
  ).not.toBeInTheDocument();
  expect(within(gallery).queryByText(court.title)).not.toBeInTheDocument();
  expect(
    Array.from(gallery.querySelectorAll("img"), (image) => {
      return image.getAttribute("src");
    }),
  ).toStrictEqual(
    websites.map((item) => {
      return r2ImageTransformUrl(item.previewImageUrl, {
        width: 416,
        height: 234,
      });
    }),
  );
  const search = within(gallery).getByLabelText("Search examples");
  click(await findAction("tab", "Booking", gallery));
  expect(
    within(gallery).queryByText("Enterprise software demo"),
  ).not.toBeInTheDocument();
  await fill(search, "Coastal Hotel");
  await expect(
    within(gallery).findByText("No matching examples"),
  ).resolves.toBeInTheDocument();
  click(getNamedButton("Show all examples", gallery));
  await fill(search, "Blueprint Grid");
  click(
    await within(gallery).findByLabelText(`Preview template ${court.title}`),
  );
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
  click(await findAction("button", "Shop a collection", await openWebsite()));
  await expectInlineTemplate("Gallery Wall");
  click(
    await findAction("button", "Brand studio consulting", await openWebsite()),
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
    screen.queryByRole("tablist", { name: "Explore Okou capabilities" }),
  ).toBeNull();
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
  await setupWebsitePage();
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

test.each([
  { categories: true, motion: true },
  { categories: true, motion: false },
  { categories: false, motion: true },
  { categories: false, motion: false },
])(
  "website covers follow visibility and reduced motion with categories=$categories and motion=$motion",
  async ({ categories, motion }) => {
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
        [FeatureSwitchKey.ComposerTrayCategories]: true,
        [FeatureSwitchKey.ComposerWebsiteCategories]: categories,
        [FeatureSwitchKey.WebsiteMotionPreviews]: motion,
      },
    });
    const panel = await openCreateTab("Website");
    const posterName = categories
      ? "Court and lesson booking"
      : "Use template Blueprint Grid";
    const poster = await within(panel).findByLabelText(posterName);
    expect(poster.querySelector("img")).toBeInTheDocument();
    expect(poster.querySelector("video")).toBeNull();

    const name = categories ? "Conference registration" : "Use template Cobalt";
    const card = await within(panel).findByLabelText(name);
    const video = card.querySelector("video")!;
    const scroller = card.closest<HTMLElement>(
      '[data-slot="scroll-area-viewport"]',
    )!;
    const viewport = card.closest<HTMLElement>(
      '[data-slot="scroll-area-root"]',
    )!;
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
    expect(video.hasAttribute("src")).toBe(motion);
    expect(video.paused).toBe(!motion);
    if (!motion) {
      return;
    }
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
