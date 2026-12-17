import { command, computed, state, type Computed } from "ccstate";
import type { BuiltinPresentationTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { fetchResource } from "../../lib/resource-fetch.ts";
import { onDomEventFn, onRef } from "../utils.ts";
import { readableAttachmentResourceUrl } from "../../views/okou-page/attachment-url.ts";
import {
  applyPresentationBeatStep,
  applyPresentationPreviewThemeStyle,
  collectPresentationBeats,
  parsePresentationPreviewDraft,
  previewPresentationHtml,
} from "../../views/okou-page/presentation-html-preview.ts";

interface TemplatePreviewSelection {
  readonly index: number;
  readonly themeId: string;
  readonly themeCss: string;
}

export interface SelectTemplatePreview extends TemplatePreviewSelection {
  readonly item: BuiltinPresentationTemplateItem;
}

export interface AdvanceTemplatePreviewBeat {
  readonly delta: 1 | -1;
  readonly slideCount: number;
}

function applyFrameTheme(frame: HTMLIFrameElement, themeCss: string): void {
  // A registered frame is mounted and same-origin (`allow-same-origin`), so it
  // always has a document; one that does not is a broken sandbox, not a state.
  const frameDocument = frame.contentDocument;
  if (frameDocument === null) {
    throw new Error("A themed template preview frame has no document");
  }
  applyPresentationPreviewThemeStyle(frameDocument, themeCss);
}

function beatStepForIndex(beats: readonly number[], beatIndex: number): number {
  const clamped = Math.max(0, Math.min(beats.length, beatIndex));
  return clamped > 0 ? (beats[clamped - 1] ?? 0) : 0;
}

/**
 * The frames showing a template's slides, and the theme they are painted in.
 * A frame takes the current theme each time its document loads, and
 * `repaint$` restyles every mounted frame in place when the theme changes.
 */
function createThemedFrameSignals(themeCss$: Computed<string>) {
  const frames$ = state<ReadonlySet<HTMLIFrameElement>>(new Set());
  const setFrameRef$ = onRef(
    command(({ get, set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      frame.addEventListener(
        "load",
        onDomEventFn(() => {
          applyFrameTheme(frame, get(themeCss$));
        }),
        { signal },
      );
      set(frames$, (frames) => {
        return new Set(frames).add(frame);
      });
      signal.addEventListener("abort", () => {
        set(frames$, (frames) => {
          const next = new Set(frames);
          next.delete(frame);
          return next;
        });
      });
    }),
  );
  const repaint$ = command(({ get }, themeCss: string) => {
    for (const frame of get(frames$)) {
      applyFrameTheme(frame, themeCss);
    }
  });
  return { setFrameRef$, repaint$ };
}

async function loadTemplatePreview(item: BuiltinPresentationTemplateItem) {
  const response = await fetchResource(
    readableAttachmentResourceUrl(item.embedUrl),
    { mode: "cors" },
  );
  if (!response.ok) {
    throw new Error(`Failed to load template HTML (${response.status})`);
  }
  const draft = parsePresentationPreviewDraft(await response.text());
  if (draft.slides.length === 0) {
    throw new Error("Presentation template preview has no slides");
  }
  return { item, draft };
}

function createTemplatePreviewSignals() {
  const internalItem$ = state<BuiltinPresentationTemplateItem | null>(null);
  const internalSelection$ = state<TemplatePreviewSelection | null>(null);
  const stageFrames$ = state<ReadonlyMap<number, HTMLIFrameElement>>(new Map());
  const stageSlideBeats$ = state<ReadonlyMap<number, readonly number[]>>(
    new Map(),
  );
  const beatIndex$ = state<number>(0);
  const item$ = computed((get) => {
    return get(internalItem$);
  });
  const selection$ = computed((get) => {
    const item = get(item$);
    const selection = get(internalSelection$);
    return item && selection
      ? { ...selection, slug: item.slug, embedUrl: item.embedUrl }
      : null;
  });
  const activeSlideHasBeats$ = computed((get) => {
    const index = get(internalSelection$)?.index ?? 0;
    return (get(stageSlideBeats$).get(index)?.length ?? 0) > 0;
  });

  // Only the selected template controls loading. Slide and theme changes reuse
  // this computed's result without retaining previously visited templates.
  // Keep an empty preview synchronous; only a selected template starts loading.
  const template$ = computed((get) => {
    const item = get(item$);
    return item === null ? null : loadTemplatePreview(item);
  });
  const themeCss$ = computed((get) => {
    return get(internalSelection$)?.themeCss ?? "";
  });
  // One document per slide, without a theme. A theme is applied to the frames
  // showing them in place (`setThemedFrameRef$`), so switching it repaints
  // the slides instead of reloading every frame.
  const slideDocuments$ = computed(async (get) => {
    const template = await get(template$);
    return (
      template?.draft.slides.map((slide) => {
        return {
          id: slide.id,
          html: previewPresentationHtml({
            activeSlideId: slide.id,
            html: template.draft.html,
            sourceUrl: template.item.embedUrl,
          }),
        };
      }) ?? []
    );
  });
  const themedFrames = createThemedFrameSignals(themeCss$);
  const syncStageFrameLoad$ = command(
    ({ get, set }, frame: HTMLIFrameElement, slideIndex: number) => {
      applyFrameTheme(frame, get(themeCss$));
      const frameDocument = frame.contentDocument;
      if (frameDocument === null) {
        return;
      }
      const beats = collectPresentationBeats(frameDocument);
      set(stageSlideBeats$, (previous) => {
        const next = new Map(previous);
        next.set(slideIndex, beats);
        return next;
      });
      if (beats.length === 0) {
        return;
      }
      const activeIndex = get(internalSelection$)?.index ?? 0;
      const targetIndex =
        slideIndex === activeIndex
          ? Math.min(get(beatIndex$), beats.length)
          : 0;
      applyPresentationBeatStep(
        frameDocument,
        beatStepForIndex(beats, targetIndex),
        false,
      );
    },
  );
  const setStageFrameRef$ = onRef(
    command(({ set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      const slideIndex = Number(frame.dataset.slideIndex);
      if (!Number.isInteger(slideIndex) || slideIndex < 0) {
        return;
      }
      frame.addEventListener(
        "load",
        onDomEventFn(() => {
          set(syncStageFrameLoad$, frame, slideIndex);
        }),
        { signal },
      );
      set(stageFrames$, (frames) => {
        const next = new Map(frames);
        next.set(slideIndex, frame);
        return next;
      });
      signal.addEventListener("abort", () => {
        set(stageFrames$, (frames) => {
          if (frames.get(slideIndex) !== frame) {
            return frames;
          }
          const next = new Map(frames);
          next.delete(slideIndex);
          return next;
        });
      });
    }),
  );
  const repaintStageFrames$ = command(({ get }, themeCss: string) => {
    for (const frame of get(stageFrames$).values()) {
      applyFrameTheme(frame, themeCss);
    }
  });
  const select$ = command(({ get, set }, selection: SelectTemplatePreview) => {
    const previousItem = get(internalItem$);
    const previousSelection = get(internalSelection$);
    const templateChanged =
      previousItem?.slug !== selection.item.slug ||
      previousItem.embedUrl !== selection.item.embedUrl;
    const slideChanged = previousSelection?.index !== selection.index;
    set(internalItem$, selection.item);
    set(internalSelection$, {
      index: selection.index,
      themeId: selection.themeId,
      themeCss: selection.themeCss,
    });
    if (templateChanged) {
      set(stageSlideBeats$, new Map());
      set(beatIndex$, 0);
    } else if (slideChanged) {
      set(beatIndex$, 0);
      const frame = get(stageFrames$).get(selection.index);
      const frameDocument = frame?.contentDocument ?? null;
      if (frameDocument !== null) {
        const beats =
          get(stageSlideBeats$).get(selection.index) ??
          collectPresentationBeats(frameDocument);
        if (beats.length > 0) {
          applyPresentationBeatStep(frameDocument, 0, false);
        }
      }
    }
    set(themedFrames.repaint$, selection.themeCss);
    set(repaintStageFrames$, selection.themeCss);
  });
  const advanceBeat$ = command(
    ({ get, set }, { delta, slideCount }: AdvanceTemplatePreviewBeat) => {
      const selection = get(internalSelection$);
      if (selection === null) {
        return;
      }
      const slideIndex = selection.index;
      const frame = get(stageFrames$).get(slideIndex);
      const frameDocument = frame?.contentDocument ?? null;
      if (frameDocument === null) {
        return;
      }
      const beats =
        get(stageSlideBeats$).get(slideIndex) ??
        collectPresentationBeats(frameDocument);
      if (beats.length === 0) {
        return;
      }
      const currentBeatIndex = Math.min(get(beatIndex$), beats.length);
      const nextBeatIndex = currentBeatIndex + delta;
      if (nextBeatIndex >= 0 && nextBeatIndex <= beats.length) {
        set(beatIndex$, nextBeatIndex);
        applyPresentationBeatStep(
          frameDocument,
          beatStepForIndex(beats, nextBeatIndex),
          delta > 0,
        );
        return;
      }
      const nextSlideIndex = slideIndex + delta;
      if (nextSlideIndex < 0 || nextSlideIndex >= slideCount) {
        return;
      }
      const nextFrame = get(stageFrames$).get(nextSlideIndex);
      const nextDocument = nextFrame?.contentDocument ?? null;
      const nextBeats =
        nextDocument !== null
          ? (get(stageSlideBeats$).get(nextSlideIndex) ??
            collectPresentationBeats(nextDocument))
          : [];
      const targetBeatIndex =
        delta > 0
          ? 0
          : nextDocument !== null
            ? nextBeats.length
            : Number.MAX_SAFE_INTEGER;
      set(internalSelection$, {
        ...selection,
        index: nextSlideIndex,
      });
      set(beatIndex$, targetBeatIndex);
      if (nextDocument !== null && nextBeats.length > 0) {
        applyPresentationBeatStep(
          nextDocument,
          beatStepForIndex(nextBeats, targetBeatIndex),
          false,
        );
      }
    },
  );
  const clear$ = command(({ set }) => {
    set(internalItem$, null);
    set(internalSelection$, null);
    set(stageSlideBeats$, new Map());
    set(beatIndex$, 0);
  });
  return {
    item$,
    template$,
    selection$,
    slideDocuments$,
    activeSlideHasBeats$,
    setThemedFrameRef$: themedFrames.setFrameRef$,
    setStageFrameRef$,
    select$,
    advanceBeat$,
    clear$,
  };
}

export function createPresentationTemplatePreviewSignals() {
  const opened = createTemplatePreviewSignals();
  return {
    openedTemplateItem$: opened.item$,
    openedTemplate$: opened.template$,
    openedTemplateSelection$: opened.selection$,
    openedTemplateSlideDocuments$: opened.slideDocuments$,
    openedTemplateActiveSlideHasBeats$: opened.activeSlideHasBeats$,
    setOpenedTemplateFrameRef$: opened.setThemedFrameRef$,
    setOpenedTemplateStageFrameRef$: opened.setStageFrameRef$,
    openPresentationTemplate$: opened.select$,
    selectOpenedTemplate$: opened.select$,
    advanceOpenedTemplateBeat$: opened.advanceBeat$,
    clearPresentationTemplatePreviews$: opened.clear$,
  };
}
