import { createStore } from "ccstate";
import type { BuiltinPresentationTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "@okouai/core/presentation-template-items";
import { expect, onTestFinished, test } from "vitest";
import { createPresentationTemplatePreviewSignals } from "../presentation-template-preview.ts";

function mountPreviewFrame(bodyHtml: string): HTMLIFrameElement {
  const frame = document.createElement("iframe");
  frame.srcdoc = `<!doctype html><html><head></head><body>${bodyHtml}</body></html>`;
  document.body.append(frame);
  onTestFinished(() => {
    frame.remove();
  });
  return frame;
}

function sampleTemplate(): BuiltinPresentationTemplateItem {
  const firstTemplate = PRESENTATION_TEMPLATE_PICKER_ITEMS[0];
  if (!firstTemplate) {
    throw new Error("Expected at least one presentation template");
  }
  return {
    ...firstTemplate,
    previewImages: [...firstTemplate.previewImages],
    cardPreviewImagesByTheme: { ...firstTemplate.cardPreviewImagesByTheme },
  };
}

test("frame loads mark loaded, repaint connected frames on theme change, and prune disconnected frames", () => {
  const store = createStore();
  const preview = createPresentationTemplatePreviewSignals();
  const item = sampleTemplate();
  store.set(preview.openPresentationTemplate$, {
    item,
    index: 0,
    themeId: "light",
    themeCss: ":root { --bg: #ffffff; }",
  });

  const stageFrame = mountPreviewFrame('<section class="slide">One</section>');
  const thumbFrame = mountPreviewFrame(
    '<section class="slide">Thumb</section>',
  );
  const detachedThumb = mountPreviewFrame(
    '<section class="slide">Detached</section>',
  );

  store.set(preview.onOpenedTemplateFrameLoad$, stageFrame, 0);
  store.set(preview.onOpenedTemplateFrameLoad$, thumbFrame, undefined);
  store.set(preview.onOpenedTemplateFrameLoad$, detachedThumb, undefined);

  expect(stageFrame.dataset.loaded).toBe("true");
  expect(thumbFrame.dataset.loaded).toBe("true");
  expect(store.get(preview.openedTemplateActiveSlideHasBeats$)).toBeFalsy();
  expect(stageFrame.contentDocument?.head.textContent).toContain("#ffffff");
  expect(thumbFrame.contentDocument?.head.textContent).toContain("#ffffff");

  expect(detachedThumb.contentDocument?.head.textContent).toContain("#ffffff");

  detachedThumb.remove();
  store.set(preview.selectOpenedTemplate$, {
    item,
    index: 0,
    themeId: "dark",
    themeCss: ":root { --bg: #0e2a33; }",
  });

  expect(stageFrame.contentDocument?.head.textContent).toContain("#0e2a33");
  expect(thumbFrame.contentDocument?.head.textContent).toContain("#0e2a33");
  expect(detachedThumb.isConnected).toBeFalsy();
});

test("beat metadata updates only when a slide gains, changes, or loses beats", () => {
  const store = createStore();
  const preview = createPresentationTemplatePreviewSignals();
  store.set(preview.openPresentationTemplate$, {
    item: sampleTemplate(),
    index: 0,
    themeId: "default",
    themeCss: "",
  });

  const beatSlide = mountPreviewFrame(
    '<section class="slide"><p data-beat="1">First</p><p data-beat="2">Second</p></section>',
  );
  store.set(preview.onOpenedTemplateFrameLoad$, beatSlide, 0);
  expect(store.get(preview.openedTemplateActiveSlideHasBeats$)).toBeTruthy();
  expect(
    beatSlide.contentDocument?.querySelector('[data-beat="1"]'),
  ).toHaveClass("waiting");

  store.set(preview.advanceOpenedTemplateBeat$, { delta: 1, slideCount: 1 });
  expect(
    beatSlide.contentDocument?.querySelector('[data-beat="1"]'),
  ).toHaveClass("arrived");

  // Reloading the slide without beats clears its beat presence.
  const plainSlide = mountPreviewFrame(
    '<section class="slide">Plain</section>',
  );
  store.set(preview.onOpenedTemplateFrameLoad$, plainSlide, 0);
  expect(store.get(preview.openedTemplateActiveSlideHasBeats$)).toBeFalsy();

  // Restoring beats and clearing preview resets state and drops loaded frames.
  store.set(preview.onOpenedTemplateFrameLoad$, beatSlide, 0);
  expect(store.get(preview.openedTemplateActiveSlideHasBeats$)).toBeTruthy();
  store.set(preview.clearPresentationTemplatePreviews$);
  expect(store.get(preview.openedTemplateActiveSlideHasBeats$)).toBeFalsy();
});
