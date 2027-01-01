import { command, computed, state } from "ccstate";
import type { BuiltinPresentationTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { fetchResource } from "../../lib/resource-fetch.ts";
import { readableAttachmentResourceUrl } from "../../views/okou-page/attachment-url.ts";
import {
  applyPresentationBeatStep,
  applyPresentationPreviewThemeStyle,
  collectPresentationBeats,
  previewPresentationSlides,
  type PresentationPreviewSlideDocument,
} from "../../views/okou-page/presentation-html-preview.ts";

const MAX_CACHED_TEMPLATE_PREVIEWS = 8;

export interface CachedTemplatePreview {
  readonly embedUrl: string;
  readonly slides: readonly PresentationPreviewSlideDocument[];
}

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

function applyFrameTheme(
  frame: HTMLIFrameElement,
  themeCss: string,
): Document | null {
  // A replacement document can exist before its head does. Its load event
  // will apply the latest selection even if we skip this repaint.
  const frameDocument = frame.contentDocument;
  if (frameDocument === null || frameDocument.head === null) {
    return null;
  }
  applyPresentationPreviewThemeStyle(frameDocument, themeCss);
  return frameDocument;
}

function beatStepForIndex(beats: readonly number[], beatIndex: number): number {
  const clamped = Math.max(0, Math.min(beats.length, beatIndex));
  return clamped > 0 ? (beats[clamped - 1] ?? 0) : 0;
}

async function loadTemplatePreview(
  item: BuiltinPresentationTemplateItem,
): Promise<CachedTemplatePreview> {
  const response = await fetchResource(
    readableAttachmentResourceUrl(item.embedUrl),
    { mode: "cors" },
  );
  if (!response.ok) {
    throw new Error(`Failed to load template HTML (${response.status})`);
  }
  const slides = previewPresentationSlides({
    html: await response.text(),
    sourceUrl: item.embedUrl,
  });
  if (slides.length === 0) {
    throw new Error("Presentation template preview has no slides");
  }
  return { embedUrl: item.embedUrl, slides };
}

function equalNumberLists(
  previous: readonly number[] | undefined,
  next: readonly number[],
): boolean {
  return (
    previous !== undefined &&
    previous.length === next.length &&
    previous.every((value, index) => {
      return value === next[index];
    })
  );
}

function pruneDisconnectedFrames(
  thumbnails: Set<HTMLIFrameElement>,
  stageFrames: Map<number, HTMLIFrameElement>,
): void {
  for (const frame of thumbnails) {
    if (!frame.isConnected) {
      thumbnails.delete(frame);
    }
  }
  for (const [index, frame] of stageFrames) {
    if (!frame.isConnected) {
      stageFrames.delete(index);
    }
  }
}

function connectedStageDocument(
  stageFrames: Map<number, HTMLIFrameElement>,
  slideIndex: number,
): Document | null {
  const frame = stageFrames.get(slideIndex);
  if (frame === undefined) {
    return null;
  }
  if (!frame.isConnected) {
    stageFrames.delete(slideIndex);
    return null;
  }
  return frame.contentDocument;
}

function resolveSlideBeats(
  stageSlideBeats: ReadonlyMap<number, readonly number[]>,
  slideIndex: number,
  frameDocument: Document,
): readonly number[] {
  return (
    stageSlideBeats.get(slideIndex) ?? collectPresentationBeats(frameDocument)
  );
}

function createAdvanceBeatCommand({
  internalSelection$,
  stageFrames,
  stageSlideBeats$,
  beatIndex$,
}: {
  readonly internalSelection$: ReturnType<
    typeof state<TemplatePreviewSelection | null>
  >;
  readonly stageFrames: Map<number, HTMLIFrameElement>;
  readonly stageSlideBeats$: ReturnType<
    typeof state<ReadonlyMap<number, readonly number[]>>
  >;
  readonly beatIndex$: ReturnType<typeof state<number>>;
}) {
  return command(
    ({ get, set }, { delta, slideCount }: AdvanceTemplatePreviewBeat) => {
      const selection = get(internalSelection$);
      if (selection === null) {
        return;
      }
      const slideIndex = selection.index;
      const frameDocument = connectedStageDocument(stageFrames, slideIndex);
      if (frameDocument === null) {
        return;
      }
      const beats = resolveSlideBeats(
        get(stageSlideBeats$),
        slideIndex,
        frameDocument,
      );
      if (beats.length === 0) {
        return;
      }
      const nextBeatIndex = Math.min(get(beatIndex$), beats.length) + delta;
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
      const nextDocument = connectedStageDocument(stageFrames, nextSlideIndex);
      const nextBeats =
        nextDocument !== null
          ? resolveSlideBeats(
              get(stageSlideBeats$),
              nextSlideIndex,
              nextDocument,
            )
          : [];
      const targetBeatIndex =
        delta > 0
          ? 0
          : nextDocument !== null
            ? nextBeats.length
            : Number.MAX_SAFE_INTEGER;
      set(internalSelection$, { ...selection, index: nextSlideIndex });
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
}

function createPreviewFrameSignals(
  internalSelection$: ReturnType<typeof state<TemplatePreviewSelection | null>>,
) {
  // Only loaded frames participate in repaint and beat navigation. They are
  // registered on iframe load, pruned once disconnected, and cleared on reset.
  const thumbnails = new Set<HTMLIFrameElement>();
  const stageFrames = new Map<number, HTMLIFrameElement>();
  const stageSlideBeats$ = state<ReadonlyMap<number, readonly number[]>>(
    new Map(),
  );
  const beatIndex$ = state<number>(0);
  const activeSlideHasBeats$ = computed((get) => {
    const index = get(internalSelection$)?.index ?? 0;
    return (get(stageSlideBeats$).get(index)?.length ?? 0) > 0;
  });
  const onFrameLoad$ = command(
    (
      { get, set },
      frame: HTMLIFrameElement,
      slideIndex: number | undefined,
    ) => {
      const selection = get(internalSelection$);
      const frameDocument = applyFrameTheme(frame, selection?.themeCss ?? "");
      frame.dataset.loaded = "true";
      if (frameDocument === null) {
        return;
      }
      pruneDisconnectedFrames(thumbnails, stageFrames);
      if (slideIndex === undefined) {
        thumbnails.add(frame);
        return;
      }
      stageFrames.set(slideIndex, frame);
      const beats = collectPresentationBeats(frameDocument);
      const previousBeats = get(stageSlideBeats$).get(slideIndex);
      if (
        (beats.length > 0 || previousBeats !== undefined) &&
        !equalNumberLists(previousBeats, beats)
      ) {
        set(stageSlideBeats$, (previous) => {
          const next = new Map(previous);
          if (beats.length === 0) {
            next.delete(slideIndex);
          } else {
            next.set(slideIndex, beats);
          }
          return next;
        });
      }
      if (beats.length === 0) {
        return;
      }
      const activeIndex = selection?.index ?? 0;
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
  const repaint$ = command((_, themeCss: string) => {
    pruneDisconnectedFrames(thumbnails, stageFrames);
    for (const frame of thumbnails) {
      applyFrameTheme(frame, themeCss);
    }
    for (const frame of stageFrames.values()) {
      applyFrameTheme(frame, themeCss);
    }
  });
  const resetAll$ = command(({ get, set }) => {
    thumbnails.clear();
    stageFrames.clear();
    if (get(stageSlideBeats$).size > 0) {
      set(stageSlideBeats$, new Map());
    }
    if (get(beatIndex$) !== 0) {
      set(beatIndex$, 0);
    }
  });
  const resetSlide$ = command(({ get, set }, slideIndex: number) => {
    if (get(beatIndex$) !== 0) {
      set(beatIndex$, 0);
    }
    const frameDocument = connectedStageDocument(stageFrames, slideIndex);
    if (frameDocument === null) {
      return;
    }
    const beats = resolveSlideBeats(
      get(stageSlideBeats$),
      slideIndex,
      frameDocument,
    );
    if (beats.length > 0) {
      applyPresentationBeatStep(frameDocument, 0, false);
    }
  });
  const advanceBeat$ = createAdvanceBeatCommand({
    internalSelection$,
    stageFrames,
    stageSlideBeats$,
    beatIndex$,
  });
  return {
    activeSlideHasBeats$,
    onFrameLoad$,
    repaint$,
    resetAll$,
    resetSlide$,
    advanceBeat$,
  };
}

function createTemplatePreviewSignals() {
  const internalItem$ = state<BuiltinPresentationTemplateItem | null>(null);
  const internalSelection$ = state<TemplatePreviewSelection | null>(null);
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

  // Bounded LRU cache owned by this composer preview session. Content-addressed
  // built-in template HTML is immutable, so reopening a recently viewed template
  // resolves synchronously without refetching or reparsing the deck.
  const slideDocumentCache = new Map<string, CachedTemplatePreview>();

  async function fetchAndCacheSlideDocuments(
    item: BuiltinPresentationTemplateItem,
  ): Promise<CachedTemplatePreview> {
    const loaded = await loadTemplatePreview(item);
    slideDocumentCache.delete(item.embedUrl);
    slideDocumentCache.set(item.embedUrl, loaded);
    if (slideDocumentCache.size > MAX_CACHED_TEMPLATE_PREVIEWS) {
      const oldest = slideDocumentCache.keys().next().value;
      if (oldest !== undefined) {
        slideDocumentCache.delete(oldest);
      }
    }
    return loaded;
  }

  function loadOrReuseSlideDocuments(
    item: BuiltinPresentationTemplateItem,
  ): CachedTemplatePreview | Promise<CachedTemplatePreview> {
    const cached = slideDocumentCache.get(item.embedUrl);
    if (cached !== undefined) {
      slideDocumentCache.delete(item.embedUrl);
      slideDocumentCache.set(item.embedUrl, cached);
      return cached;
    }
    return fetchAndCacheSlideDocuments(item);
  }

  // One pair of documents per slide (full stage + font-light thumbnail),
  // without a baked theme. Themes are applied to live frames in place
  // (`onFrameLoad$` / `repaint$`), so switching themes repaints instead of
  // reloading iframes.
  const slideDocuments$ = computed((get) => {
    const item = get(item$);
    return item === null ? null : loadOrReuseSlideDocuments(item);
  });
  const frames = createPreviewFrameSignals(internalSelection$);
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
      set(frames.resetAll$);
    } else if (slideChanged) {
      set(frames.resetSlide$, selection.index);
    }
    if (previousSelection?.themeCss !== selection.themeCss) {
      set(frames.repaint$, selection.themeCss);
    }
  });
  const clear$ = command(({ set }) => {
    set(internalItem$, null);
    set(internalSelection$, null);
    set(frames.resetAll$);
  });
  return {
    item$,
    selection$,
    slideDocuments$,
    activeSlideHasBeats$: frames.activeSlideHasBeats$,
    onFrameLoad$: frames.onFrameLoad$,
    select$,
    advanceBeat$: frames.advanceBeat$,
    clear$,
  };
}

export function createPresentationTemplatePreviewSignals() {
  const opened = createTemplatePreviewSignals();
  return {
    openedTemplateItem$: opened.item$,
    openedTemplateSelection$: opened.selection$,
    openedTemplateSlideDocuments$: opened.slideDocuments$,
    openedTemplateActiveSlideHasBeats$: opened.activeSlideHasBeats$,
    onOpenedTemplateFrameLoad$: opened.onFrameLoad$,
    openPresentationTemplate$: opened.select$,
    selectOpenedTemplate$: opened.select$,
    advanceOpenedTemplateBeat$: opened.advanceBeat$,
    clearPresentationTemplatePreviews$: opened.clear$,
  };
}
