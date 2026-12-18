import { command, computed, state } from "ccstate";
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
  readonly stageFrames: ReadonlyMap<number, HTMLIFrameElement>;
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
      const frameDocument =
        stageFrames.get(slideIndex)?.contentDocument ?? null;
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
      const nextDocument =
        stageFrames.get(nextSlideIndex)?.contentDocument ?? null;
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
  // Only loaded frames participate in repaint and beat navigation. Their
  // lifetime belongs to this preview's refs, not to reactive selection state.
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
  const syncLoad$ = command(
    (
      { get, set },
      frame: HTMLIFrameElement,
      slideIndex: number | undefined,
    ) => {
      const selection = get(internalSelection$);
      const frameDocument = applyFrameTheme(frame, selection?.themeCss ?? "");
      if (frameDocument === null) {
        return;
      }
      if (slideIndex === undefined) {
        thumbnails.add(frame);
        return;
      }
      stageFrames.set(slideIndex, frame);
      const beats = collectPresentationBeats(frameDocument);
      set(stageSlideBeats$, (previous) => {
        const next = new Map(previous);
        next.set(slideIndex, beats);
        return next;
      });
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
  const setFrameRef$ = onRef(
    command(({ set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      const slideIndex =
        frame.dataset.slideIndex === undefined
          ? undefined
          : Number(frame.dataset.slideIndex);
      frame.addEventListener(
        "load",
        onDomEventFn(() => {
          set(syncLoad$, frame, slideIndex);
        }),
        { signal },
      );
      signal.addEventListener("abort", () => {
        if (slideIndex === undefined) {
          thumbnails.delete(frame);
        } else if (stageFrames.get(slideIndex) === frame) {
          stageFrames.delete(slideIndex);
        }
      });
    }),
  );
  const repaint$ = command((_, themeCss: string) => {
    for (const frame of thumbnails) {
      applyFrameTheme(frame, themeCss);
    }
    for (const frame of stageFrames.values()) {
      applyFrameTheme(frame, themeCss);
    }
  });
  const resetAll$ = command(({ set }) => {
    set(stageSlideBeats$, new Map());
    set(beatIndex$, 0);
  });
  const resetSlide$ = command(({ get, set }, slideIndex: number) => {
    set(beatIndex$, 0);
    const frameDocument = stageFrames.get(slideIndex)?.contentDocument ?? null;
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
    setFrameRef$,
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

  // Only the selected template controls loading. Slide and theme changes reuse
  // this computed's result without retaining previously visited templates.
  // Keep an empty preview synchronous; only a selected template starts loading.
  const template$ = computed((get) => {
    const item = get(item$);
    return item === null ? null : loadTemplatePreview(item);
  });
  // One document per slide, without a theme. A theme is applied to the frames
  // showing them in place (`setFrameRef$`), so switching it repaints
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
    template$,
    selection$,
    slideDocuments$,
    activeSlideHasBeats$: frames.activeSlideHasBeats$,
    setFrameRef$: frames.setFrameRef$,
    select$,
    advanceBeat$: frames.advanceBeat$,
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
    setOpenedTemplateFrameRef$: opened.setFrameRef$,
    openPresentationTemplate$: opened.select$,
    selectOpenedTemplate$: opened.select$,
    advanceOpenedTemplateBeat$: opened.advanceBeat$,
    clearPresentationTemplatePreviews$: opened.clear$,
  };
}
