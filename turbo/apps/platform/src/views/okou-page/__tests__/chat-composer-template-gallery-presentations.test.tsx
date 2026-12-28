import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  act,
  cleanup,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { test, expect, vi } from "vitest";
import {
  findAction,
  getAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import userEvent from "@testing-library/user-event";
import {
  captureTemplateSubmission,
  deck,
  presentationPart,
  serveDeck,
} from "./template-submission-fixtures.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "@okouai/core/presentation-template-items";
import { HttpResponse } from "msw";

const context = testContext();

async function presentationDraft() {
  context.mocks.data.userPreferences({ presentationFormat: "html" });
  const sent = captureTemplateSubmission(context);
  await setupPage({ context, path: "/" });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Our launch");
  click(await findAction("button", "Presentation"));
  return { sent, editor };
}

test("chat-composer-presentation-options-001 the launch brief survives opening the presentation shelf", async () => {
  const { editor } = await presentationDraft();
  await screen.findByRole("group", { name: "Presentation templates" });
  expect(editor).toHaveTextContent(/^Our launch$/);
});

test("closing the presentation tray removes its controls and sends the draft as ordinary text", async () => {
  const { sent, editor } = await presentationDraft();
  await screen.findByLabelText("Slide count");
  click(await findAction("button", "All capabilities"));
  await screen.findByRole("region", { name: "Find people" });
  expect(screen.queryByLabelText("Slide count")).toBeNull();
  expect(screen.queryByLabelText("Remove Presentation")).toBeNull();
  expect(editor).toHaveTextContent(/^Our launch$/);
  click(await findAction("button", "Send"));
  expect((await sent.promise).userMessage?.parts).toStrictEqual([
    { type: "text", text: "Our launch" },
  ]);
});

test("chat-composer-presentation-options-004 a slide range is sent alongside the unchanged launch brief", async () => {
  const { sent } = await presentationDraft();
  click(await screen.findByLabelText("Slide count"));
  click(await screen.findByText("20–24 slides"));
  click(await findAction("button", "Send"));
  const { userMessage } = await sent.promise;
  expect(userMessage?.parts).toContainEqual({
    type: "text",
    text: "Our launch",
  });
  expect(
    userMessage?.parts.find((p) => {
      return p.type === "additional_info";
    })?.text,
  ).toMatch(/^Presentation mode: .+\nSlide count: 20-24$/);
});

test("chat-composer-presentation-options-005 removing presentation discards the Auto preference before sending", async () => {
  const { sent } = await presentationDraft();
  await screen.findByRole("group", { name: "Presentation templates" });
  click(await screen.findByLabelText("Slide count"));
  click(await screen.findByText("Auto"));
  click(await findAction("button", "Remove Presentation"));
  await waitFor(() => {
    return expect(
      screen.queryByRole("group", { name: "Presentation templates" }),
    ).toBeNull();
  });
  click(await findAction("button", "Send"));
  expect((await sent.promise).userMessage?.parts).toStrictEqual([
    { type: "text", text: "Our launch" },
  ]);
});

test("Keyboard preview still starts when the pointer passes over another presentation", async () => {
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  const focused = await findAction("button", "Tide");
  const skipped = await findAction("button", "Prism");
  // Leave in the same turn, before either preview delay can finish.
  fireEvent.pointerEnter(skipped, { pointerType: "mouse" });
  focused.focus();
  fireEvent.pointerLeave(skipped, { pointerType: "mouse" });
  await waitFor(() => {
    expect(focused.querySelector("video")).toHaveAttribute("src");
  });
  expect(skipped.querySelector("video")).toBeNull();
});

test("opening a template preview stops active hover clips and reopens with the saved theme", async () => {
  serveDeck(context, "<section data-slide>Revenue</section>");
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  const tideCover = await findAction("button", "Tide");
  await userEvent.hover(tideCover);
  const clip = tideCover.querySelector("video")!;
  await waitFor(() => {
    expect(clip).toHaveAttribute("data-active");
  });

  click(await findAction("button", deck.title));
  const modal = await screen.findByRole("dialog");
  expect(clip).not.toHaveAttribute("data-active");

  click(await findAction("button", "Deep dive", modal));
  click(await findAction("button", "Use this template", modal));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  click(await findAction("button", deck.title));
  const reopened = await screen.findByRole("dialog");
  await expect(
    findAction("button", "Deep dive", reopened),
  ).resolves.toHaveAttribute("aria-pressed", "true");
});

function swatchColors(button: HTMLElement): string[] {
  return Array.from(button.querySelectorAll("span"), (span) => {
    return span.style.backgroundColor;
  }).filter(Boolean);
}

test.each([false, true])(
  "color swatches open the existing preview without applying the template (template page: %s)",
  async (page) => {
    serveDeck(context, "<section data-slide>Revenue</section>");
    await setupPage({
      context,
      path: "/",
      host: "app.okou.ai",
      featureSwitches: {
        [FeatureSwitchKey.PresentationColorSwatches]: true,
        [FeatureSwitchKey.PresentationColorThemeSync]: true,
        [FeatureSwitchKey.PresentationTemplatePage]: page,
      },
    });
    const editor = await screen.findByLabelText("Message");
    click(await findAction("button", "Presentation"));
    const card = await findAction("button", deck.title);
    const colors = await findAction("button", "Color Play · " + deck.title);
    const otherCard = await findAction("button", "Numbered boardroom");
    const otherColors = await findAction(
      "button",
      "Color Play · Numbered boardroom",
    );
    const initialSwatches = swatchColors(colors);
    const otherInitialSwatches = swatchColors(otherColors);
    expect(initialSwatches).toStrictEqual([
      "#FFFFFF",
      "#1A1726",
      "#7257E6",
      "#FF6B4A",
      "#AEE63E",
    ]);
    expect(otherInitialSwatches).toStrictEqual([
      "#FFFFFF",
      "#16243B",
      "#2F5BD0",
    ]);
    const initialCover = card.querySelector("img")?.getAttribute("src");
    const otherInitialCover = otherCard
      .querySelector("img")
      ?.getAttribute("src");
    expect(queryAction("button", "Color Play · Chalkboard")).toBeNull();
    colors.focus();
    await userEvent.keyboard("{Enter}");
    const preview = await screen.findByRole("dialog");
    click(await findAction("button", "Deep dive", preview));
    await userEvent.keyboard("{Escape}");
    await waitFor(() => {
      expect(colors).toHaveFocus();
    });
    expect(editor).not.toHaveTextContent(deck.title);
    expect(swatchColors(colors)).toStrictEqual(initialSwatches);
    expect(card.querySelector("img")?.getAttribute("src")).toBe(initialCover);

    click(getAction("tab", "Color Play"));
    expect(
      swatchColors(await findAction("button", "Color Play · Midnight stage")),
    ).toStrictEqual(["#121316", "#F2F2F0", "#C6FF4A"]);
    expect(
      swatchColors(await findAction("button", "Color Play · Neon browser")),
    ).toStrictEqual(["#111016", "#F4F2FA", "#3D7BFF", "#FF3D9A", "#C6FF4A"]);
    click(await findAction("button", "Color Play · " + deck.title));
    const reopened = await screen.findByRole("dialog");
    const deepDiveOption = await findAction("button", "Deep dive", reopened);
    const expectedDeepDiveSwatch = swatchColors(deepDiveOption);
    click(deepDiveOption);
    click(getAction("button", "Use this template", reopened));
    await waitFor(() => {
      expect(editor).toHaveTextContent(deck.title);
    });
    const updatedCard = await findAction("button", deck.title);
    const updatedColors = await findAction(
      "button",
      "Color Play · " + deck.title,
    );
    expect(swatchColors(updatedColors)).toStrictEqual(expectedDeepDiveSwatch);
    expect(swatchColors(updatedColors)).toStrictEqual([
      "#0E2A33",
      "#EAF6F4",
      "#38C7B4",
    ]);
    expect(updatedCard.querySelector("img")?.getAttribute("src")).toContain(
      "-ocean-deep-",
    );
    expect(
      swatchColors(
        await findAction("button", "Color Play · Numbered boardroom"),
      ),
    ).toStrictEqual(otherInitialSwatches);
    expect(
      (await findAction("button", "Numbered boardroom"))
        .querySelector("img")
        ?.getAttribute("src"),
    ).toBe(otherInitialCover);
  },
);

test.each([false, true])(
  "confirmed presentation color theme persists across reload and is reused by direct card selection (template page: %s)",
  async (page) => {
    serveDeck(context, "<section data-slide>Revenue</section>");
    const featureSwitches = {
      [FeatureSwitchKey.PresentationColorSwatches]: true,
      [FeatureSwitchKey.PresentationColorThemeSync]: true,
      [FeatureSwitchKey.PresentationTemplatePage]: page,
    };
    await setupPage({
      context,
      path: "/",
      host: "app.okou.ai",
      featureSwitches,
    });
    click(await findAction("button", "Presentation"));
    click(await findAction("button", "Color Play · " + deck.title));
    const preview = await screen.findByRole("dialog");
    click(await findAction("button", "Deep dive", preview));
    click(getAction("button", "Use this template", preview));
    await waitFor(() => {
      expect(screen.queryByRole("dialog")).toBeNull();
    });

    cleanup();
    const sent = captureTemplateSubmission(context);
    await setupPage({
      context,
      path: "/",
      host: "app.okou.ai",
      featureSwitches,
    });
    const editor = await screen.findByLabelText("Message");
    await fill(editor, "Build the annual review.");
    click(await findAction("button", "Presentation"));
    const restoredCard = await findAction("button", deck.title);
    const restoredColors = await findAction(
      "button",
      "Color Play · " + deck.title,
    );
    expect(swatchColors(restoredColors)).toStrictEqual([
      "#0E2A33",
      "#EAF6F4",
      "#38C7B4",
    ]);
    expect(restoredCard.querySelector("img")?.getAttribute("src")).toContain(
      "-ocean-deep-",
    );
    expect(editor).not.toHaveTextContent(deck.title);

    click(
      page
        ? await findAction("button", "Use template " + deck.title)
        : restoredCard,
    );
    await waitFor(() => {
      expect(editor).toHaveTextContent(deck.title);
    });
    click(await findAction("button", "Send"));
    const parts = (await sent.promise).userMessage?.parts;
    expect(parts).toContainEqual(presentationPart("color-system:ocean-deep"));
  },
);

test("when presentationColorThemeSync is disabled, confirmed theme does not mutate card swatch, cover, or persist across reload", async () => {
  serveDeck(context, "<section data-slide>Revenue</section>");
  const featureSwitches = {
    [FeatureSwitchKey.PresentationColorSwatches]: true,
    [FeatureSwitchKey.PresentationColorThemeSync]: false,
  };
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
    featureSwitches,
  });
  click(await findAction("button", "Presentation"));
  const card = await findAction("button", deck.title);
  const colors = await findAction("button", "Color Play · " + deck.title);
  const initialSwatches = swatchColors(colors);
  const initialCover = card.querySelector("img")?.getAttribute("src");

  click(colors);
  const preview = await screen.findByRole("dialog");
  click(await findAction("button", "Deep dive", preview));
  click(getAction("button", "Use this template", preview));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  expect(swatchColors(colors)).toStrictEqual(initialSwatches);
  expect(card.querySelector("img")?.getAttribute("src")).toBe(initialCover);

  cleanup();
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
    featureSwitches,
  });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Color Play · " + deck.title));
  const reopened = await screen.findByRole("dialog");
  await expect(
    findAction("button", "Deep dive", reopened),
  ).resolves.toHaveAttribute("aria-pressed", "false");
});

test("presentation tabs filter the available designs and keep import in All", async () => {
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  click(await findAction("button", "Presentation"));
  await findAction("button", "Tide");
  const tray = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  expect(getAction("tab", "All", tray)).toHaveAttribute(
    "aria-selected",
    "true",
  );
  expect(within(tray).getByText("Import your own deck")).toBeVisible();
  const allPreviewButtons = queryAllByRoleFast("button", tray).filter(
    (button) => {
      return button.getAttribute("aria-haspopup") === "dialog";
    },
  );
  expect(allPreviewButtons[0]).toHaveAccessibleName("Chalkboard");
  const cover = getAction("button", "Tide", tray);
  expect(cover).toHaveTextContent("Motion");
  expect(tray.querySelectorAll("video[data-ambient]")).toHaveLength(0);
  expect(tray.querySelectorAll('[data-slot="tooltip-trigger"]')).toHaveLength(
    0,
  );
  await userEvent.hover(cover);
  await waitFor(() => {
    expect(cover.querySelector("video")).toHaveAttribute(
      "src",
      expect.stringContaining("/in-motion-v1/ambient-tide-hover-v2.mp4"),
    );
  });
  await userEvent.unhover(cover);
  await waitFor(() => {
    expect(cover.querySelector("video")).toBeNull();
  });
  const viewport = () => {
    return getAction("button", "Tide", tray).closest<HTMLElement>(
      '[data-slot="scroll-area-viewport"]',
    )!;
  };
  getAction("tab", "All", tray).focus();
  viewport().scrollTop = 180;
  fireEvent.scroll(viewport());
  await userEvent.keyboard("{ArrowRight}");
  await waitFor(() => {
    expect(getAction("tab", "In Motion", tray)).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  expect(viewport().scrollTop).toBe(0);
  for (const title of [
    "Tide",
    "Soundings",
    "Air",
    "Voile",
    "Canopy",
    "Borealis",
    "Prism",
    "Groove",
  ]) {
    expect(getAction("button", title, tray)).toHaveTextContent(title);
  }
  expect(within(tray).queryByText(/^Ambient /u)).toBeNull();
  expect(within(tray).queryByText("The Internet Beneath the Sea")).toBeNull();
  expect(within(tray).queryByText("Import your own deck")).toBeNull();
  expect(queryAction("button", deck.title, tray)).toBeNull();
  click(getAction("tab", "Color Play", tray));
  await findAction("button", deck.title, tray);
  expect(queryAction("button", "Color Play · " + deck.title, tray)).toBeNull();
  expect(queryAction("button", "Tide", tray)).toBeNull();
  expect(queryAction("button", "Chalkboard", tray)).toBeNull();
  expect(queryAction("button", "Mediterranean", tray)).toBeNull();
  click(getAction("tab", "Signature Styles", tray));
  await findAction("button", "Chalkboard", tray);
  const signaturePreviewButtons = queryAllByRoleFast("button", tray).filter(
    (button) => {
      return button.getAttribute("aria-haspopup") === "dialog";
    },
  );
  expect(signaturePreviewButtons[0]).toHaveAccessibleName("Chalkboard");
  expect(getAction("button", "Mediterranean", tray)).toBeVisible();
  expect(getAction("button", "Bold Signal", tray)).toBeVisible();
  expect(getAction("button", "Fluted Glass", tray)).toBeVisible();
  expect(queryAction("button", deck.title, tray)).toBeNull();
  click(getAction("tab", "All", tray));
  await within(tray).findByText("Import your own deck");
});

test("an Ambient preview has one isolated player and accepts status only from that player", async () => {
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  click(await findAction("button", "Presentation"));
  const preview = await findAction("button", "Prism");
  preview.focus();
  await userEvent.keyboard("{Enter}");
  const modal = await screen.findByRole("dialog");
  const frame = await within(modal).findByTitle<HTMLIFrameElement>(
    "Why Neon Won’t Print",
  );
  expect(modal.querySelectorAll("iframe")).toHaveLength(1);
  expect(frame).toHaveAttribute("sandbox", "allow-same-origin allow-scripts");
  expect(frame.src).toContain(
    "/in-motion-v1/ambient-prism-preview.html#preview",
  );
  // The page test environment disables remote iframe loading. Give the frame
  // a browsing context before simulating messages from the external deck.
  frame.srcdoc = "<!doctype html><title>In Motion</title>";
  // srcdoc has a null origin in the test browser. Capture the outbound
  // delivery at the external frame boundary and check its actual target.
  const delivery = vi
    .spyOn(frame.contentWindow!, "postMessage")
    .mockImplementation(() => {});
  const data = {
    type: "ambient-state",
    page: 0,
    paused: false,
    background: false,
  };
  const player = {
    origin: "https://static.vm0.io",
    source: frame.contentWindow,
  };
  context.mocks.browser.message(data, { ...player, source: window });
  expect(getAction("button", "Background only", modal)).toBeDisabled();
  context.mocks.browser.message(data, { ...player, origin: "null" });
  expect(getAction("button", "Background only", modal)).toBeDisabled();
  act(() => {
    context.mocks.browser.message(data, player);
  });
  await userEvent.click(getAction("button", "Background only", modal));
  expect(delivery).toHaveBeenCalledWith(
    { type: "ambient-control", action: "background" },
    player.origin,
  );
  act(() => {
    context.mocks.browser.message({ ...data, background: true }, player);
  });
  const content = await findAction("button", "Show content", modal);
  expect(content).toBeEnabled();
  const stage = within(modal).getByRole("group", {
    name: "Prism slide preview",
  });
  content.focus();
  await userEvent.keyboard("{Shift>}{Tab}{/Shift}");
  expect(stage).toHaveFocus();
  await userEvent.click(getAction("button", "Preview next slide", modal));
  expect(stage).toHaveFocus();
  expect(delivery).toHaveBeenCalledWith(
    { type: "ambient-control", action: "next" },
    player.origin,
  );
  act(() => {
    context.mocks.browser.message("ambient-close", player);
  });
  await waitFor(() => {
    expect(preview).toHaveFocus();
  });
  await userEvent.keyboard("[Space]");
  const reopened = await screen.findByRole("dialog");
  expect(getAction("button", "Background only", reopened)).toBeDisabled();
  click(getAction("button", "Use this template", reopened));
  await waitFor(() => {
    expect(screen.getByLabelText("Message")).toHaveTextContent("Prism");
  });
});

test("the selected Ambient scene reaches the request as its own template", async () => {
  const sent = captureTemplateSubmission(context);
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Present the coastal survey.");
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Use template Soundings"));
  await waitFor(() => {
    return expect(editor).toHaveTextContent("Soundings");
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual(
    expect.objectContaining({
      type: "template",
      template: {
        type: "presentation",
        selection: {
          templateId: "template:html-ppt-ambient-soundings",
          previewUrl: expect.stringContaining("/ambient-soundings.html"),
        },
      },
    }),
  );
});

test("selecting Chalkboard submits its fixed-theme HTML template without a colorSystemId", async () => {
  const sent = captureTemplateSubmission(context);
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Explain gravitational time dilation.");
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Use template Chalkboard"));
  await waitFor(() => {
    return expect(editor).toHaveTextContent("Chalkboard");
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({
    type: "template",
    titleSnapshot: "Chalkboard",
    template: {
      type: "presentation",
      selection: {
        templateId: "template:html-ppt-chalkboard",
        previewUrl: expect.stringContaining("/chalkboard.html"),
      },
    },
  });
});

test("CMF templates appear in Signature Styles with hover motion, live preview player, and fixed-theme submission", async () => {
  const sent = captureTemplateSubmission(context);
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Present the architectural glass monograph.");
  click(await findAction("button", "Presentation"));
  await findAction("button", "Fluted Glass");
  const tray = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  const cover = getAction("button", "Fluted Glass", tray);
  expect(cover).toHaveTextContent("Motion");
  expect(cover.querySelector("video")).toBeNull();
  await userEvent.hover(cover);
  await waitFor(() => {
    expect(cover.querySelector("video")).toHaveAttribute(
      "src",
      expect.stringContaining("/cmf-v1/cmf-fluted-glass-hover-v2.mp4"),
    );
  });
  await userEvent.unhover(cover);
  await waitFor(() => {
    expect(cover.querySelector("video")).toBeNull();
  });
  click(getAction("tab", "In Motion", tray));
  await waitFor(() => {
    expect(getAction("tab", "In Motion", tray)).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  expect(queryAction("button", "Fluted Glass", tray)).toBeNull();
  click(getAction("tab", "Color Play", tray));
  await waitFor(() => {
    expect(getAction("tab", "Color Play", tray)).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  expect(queryAction("button", "Fluted Glass", tray)).toBeNull();
  click(getAction("tab", "Signature Styles", tray));
  await findAction("button", "Fluted Glass", tray);
  click(getAction("button", "Fluted Glass", tray));
  const modal = await screen.findByRole("dialog");
  const frame =
    await within(modal).findByTitle<HTMLIFrameElement>("Light & Structure");
  expect(frame).toHaveAttribute("sandbox", "allow-same-origin allow-scripts");
  expect(frame.src).toContain("/cmf-v1/cmf-fluted-glass-preview.html#preview");
  click(getAction("button", "Use this template", modal));
  await waitFor(() => {
    return expect(editor).toHaveTextContent("Fluted Glass");
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({
    type: "template",
    titleSnapshot: "Fluted Glass",
    template: {
      type: "presentation",
      selection: {
        templateId: "template:html-ppt-cmf-fluted-glass",
        previewUrl: expect.stringContaining("/cmf-v1/cmf-fluted-glass.html"),
      },
    },
  });
});

test("chat-composer-presentation-gallery-mediterranean fixed-theme template preserves root theme attributes and inline raster images without a theme picker", async () => {
  const mediterranean = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
    return item.slug === "mediterranean";
  });
  if (!mediterranean) {
    throw new Error("Missing mediterranean presentation template");
  }
  const rasterDataUrl =
    "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q==";
  const sent = captureTemplateSubmission(context);
  context.mocks.http.get(mediterranean.embedUrl, () => {
    return HttpResponse.html(
      `<!doctype html><html lang="en" data-color-system="riviera"><head><style>:root[data-color-system="riviera"]{--paper:#fcf8ed;}</style></head><body><section class="slide"><img src="${rasterDataUrl}" alt="Riviera cliff" /><img src="data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=" alt="Blocked svg" /><a href="data:text/html,blocked">Link</a>Casa Maris</section><section class="slide">Contents</section></body></html>`,
    );
  });
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  const editor = await screen.findByLabelText("Message");
  const prompt = "Create a Mediterranean coastal brand deck.";
  await fill(editor, prompt);
  click(await findAction("button", "Presentation"));
  click(await findAction("button", mediterranean.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 2");
  expect(within(modal).queryByText("Theme")).toBeNull();
  const stageFrame = within(modal).getByTitle(
    `${mediterranean.title} HTML preview`,
  );
  const srcDoc = stageFrame.getAttribute("srcdoc") ?? "";
  expect(srcDoc).toContain('data-color-system="riviera"');
  expect(srcDoc).toContain(rasterDataUrl);
  expect(srcDoc).not.toContain("data:image/svg+xml");
  expect(srcDoc).not.toContain("data:text/html");
  click(await findAction("button", "Use this template", modal));
  await waitFor(() => {
    return expect(editor).toHaveTextContent(mediterranean.title);
  });
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({ type: "text", text: prompt });
  expect(parts).toContainEqual({
    type: "template",
    titleSnapshot: mediterranean.title,
    template: {
      type: "presentation",
      selection: {
        templateId: mediterranean.templateId,
        previewUrl: mediterranean.embedUrl,
      },
    },
  });
});

test("Chalkboard template preview steps through data-beat elements on stage click while keeping filmstrip thumbnails in final state", async () => {
  const chalkboard = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
    return item.slug === "chalkboard";
  });
  if (!chalkboard) {
    throw new Error("Missing chalkboard presentation template");
  }
  context.mocks.http.get(chalkboard.embedUrl, () => {
    return HttpResponse.html(
      `<!doctype html><html lang="en"><body>
        <div class="slide"><section class="mural">
          <p>Opening question</p>
          <p data-beat="1">First reveal</p>
          <p data-beat="2">Second reveal</p>
          <p data-beat="0">Zero beat ignored</p>
          <p data-beat="invalid">Invalid beat ignored</p>
        </section></div>
        <div class="slide"><section class="mural">
          <p>Slide two opening</p>
          <p data-beat="1">Slide two reveal</p>
        </section></div>
      </body></html>`,
    );
  });
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
  });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", chalkboard.title));
  const modal = await screen.findByRole("dialog");
  await within(modal).findByText("1 / 2");

  const stage = await within(modal).findByRole("group", {
    name: `${chalkboard.title} slide preview`,
  });
  const stageFrames = Array.from(
    stage.querySelectorAll<HTMLIFrameElement>("iframe[data-slide-index]"),
  );
  expect(stageFrames).toHaveLength(2);
  const [slideOneFrame, slideTwoFrame] = stageFrames;
  expect(slideOneFrame).toHaveAttribute("sandbox", "allow-same-origin");

  // Wait for both stage iframes and filmstrip thumbnails to finish loading.
  await waitFor(() => {
    expect(
      slideOneFrame?.contentDocument?.querySelector('[data-beat="1"]'),
    ).toHaveClass("waiting");
    expect(
      slideTwoFrame?.contentDocument?.querySelector('[data-beat="1"]'),
    ).toHaveClass("waiting");
  });

  const slideOneDoc = slideOneFrame!.contentDocument!;
  const slideTwoDoc = slideTwoFrame!.contentDocument!;
  const beatOne = slideOneDoc.querySelector('[data-beat="1"]')!;
  const beatTwo = slideOneDoc.querySelector('[data-beat="2"]')!;
  const zeroBeat = slideOneDoc.querySelector('[data-beat="0"]')!;
  const invalidBeat = slideOneDoc.querySelector('[data-beat="invalid"]')!;

  expect(beatOne).toHaveClass("waiting");
  expect(beatOne).toHaveAttribute("aria-hidden", "true");
  expect(beatTwo).toHaveClass("waiting");
  expect(zeroBeat).not.toHaveClass("waiting");
  expect(invalidBeat).not.toHaveClass("waiting");

  // Fixed-theme filmstrip thumbnails stay on static images without extra iframes.
  expect(
    modal.querySelectorAll<HTMLIFrameElement>("iframe:not([data-slide-index])"),
  ).toHaveLength(0);
  expect(
    getAction("button", "Preview slide 1", modal).querySelector("img"),
  ).not.toBeNull();

  // First click reveals beat 1 with animation class.
  const user = userEvent.setup();
  await user.click(stage);
  expect(beatOne).not.toHaveClass("waiting");
  expect(beatOne).toHaveClass("arrived");
  expect(beatOne).not.toHaveAttribute("aria-hidden");
  expect(beatTwo).toHaveClass("waiting");

  // Second click reveals beat 2.
  await user.click(stage);
  expect(beatOne).not.toHaveClass("waiting");
  expect(beatOne).not.toHaveClass("arrived");
  expect(beatTwo).not.toHaveClass("waiting");
  expect(beatTwo).toHaveClass("arrived");

  // Third click advances to slide 2 at beat 0.
  await user.click(stage);
  await within(modal).findByText("2 / 2");
  expect(slideTwoDoc.querySelector('[data-beat="1"]')).toHaveClass("waiting");

  // Shift+Click at slide 2 beat 0 returns to slide 1 final beat without arrived animation.
  await user.keyboard("{Shift>}");
  await user.click(stage);
  await user.keyboard("{/Shift}");
  await within(modal).findByText("1 / 2");
  expect(beatOne).not.toHaveClass("waiting");
  expect(beatTwo).not.toHaveClass("waiting");
  expect(beatTwo).not.toHaveClass("arrived");

  // Clicking the next-slide arrow jumps directly to slide 2 at beat 0.
  await user.click(await findAction("button", "Preview next slide", modal));
  await within(modal).findByText("2 / 2");
  expect(slideTwoDoc.querySelector('[data-beat="1"]')).toHaveClass("waiting");
});
