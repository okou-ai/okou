import { command } from "ccstate";
import { animationFrame, delay } from "signal-timers";
import { IN_VITEST } from "../../env.ts";
import { detach, onRef, Reason, resetSignal } from "../utils.ts";

const REDUCED_MOTION = "(prefers-reduced-motion: reduce)";
const CLIPS = "video[data-preview-url]";

async function playPreview(video: HTMLVideoElement, url: string) {
  video.dataset.active = "";
  if (!video.hasAttribute("src")) {
    video.src = url;
  }
  const [playback] = await Promise.allSettled([video.play()]);
  if (playback.status === "rejected") {
    const error: unknown = playback.reason;
    // Scrolling out while play() is pending interrupts the request. A browser
    // blocking autoplay or an unusable asset should leave the poster alone.
    if (error instanceof DOMException && error.name === "AbortError") {
      return;
    }
    delete video.dataset.playing;
    delete video.dataset.active;
    delete video.dataset.previewUrl;
  }
}

function pause(video: HTMLVideoElement, keepFrame = false) {
  if (!video.paused) {
    video.pause();
  }
  // Keep the paused frame visible when returning to the rail.
  if (!keepFrame) {
    delete video.dataset.playing;
    delete video.dataset.active;
  }
}

function dataConnection() {
  if (
    "connection" in navigator &&
    navigator.connection instanceof EventTarget &&
    "saveData" in navigator.connection
  ) {
    return navigator.connection;
  }
  return undefined;
}

function previewsPaused(rail: HTMLElement | null) {
  return (
    document.hidden ||
    window.matchMedia(REDUCED_MOTION).matches ||
    (rail &&
      (rail.dataset.previewPaused !== undefined || dataConnection()?.saveData))
  );
}

// The template page scrolls within its own bounds. In the tray the viewport
// extends under the composer, so the root defines the visible area.
function syncPreviews(group: HTMLElement) {
  const clips = group.querySelectorAll<HTMLVideoElement>(CLIPS);
  if (!clips.length) {
    return;
  }
  const viewport = group.closest(
    '[data-template-scroller], [data-slot="scroll-area-root"]',
  );
  const rail = group.closest<HTMLElement>("[data-rail]");
  if (!viewport || previewsPaused(rail)) {
    for (const video of clips) {
      pause(video, !!rail);
    }
    return;
  }
  const bounds = viewport.getBoundingClientRect();
  const horizontal = rail?.getBoundingClientRect() ?? bounds;
  const left = Math.max(bounds.left, horizontal.left, 0);
  const right = Math.min(bounds.right, horizontal.right, window.innerWidth);
  for (const video of clips) {
    const rect = video.getBoundingClientRect();
    const visible =
      rect.width > 0 &&
      rect.height > 0 &&
      rect.left < right &&
      rect.right > left &&
      rect.top < Math.min(bounds.bottom, window.innerHeight) &&
      rect.bottom > Math.max(bounds.top, 0);
    if (!visible) {
      pause(video, !!rail);
    } else if (video.paused && !video.error && video.dataset.previewUrl) {
      detach(playPreview(video, video.dataset.previewUrl), Reason.DomCallback);
    }
  }
}

export const holidayDialogChanged$ = command(
  (
    _,
    open: boolean,
    { trigger }: { readonly trigger: Element | undefined },
  ) => {
    const rail = trigger
      ?.closest("[data-template-scroller]")
      ?.querySelector<HTMLElement>('[data-rail="holiday"]');
    if (rail) {
      rail.toggleAttribute("data-preview-paused", open);
      syncPreviews(rail);
    }
  },
);

// Filtering can move a retained card into view without a scroll event.
export const commitWebsitePreviews$ = command((_, group: HTMLElement) => {
  syncPreviews(group);
});

export const bindWebsitePreviews$ = onRef(
  command((_, group: HTMLElement, signal: AbortSignal) => {
    let scheduled = false;
    const refresh = () => {
      if (scheduled) {
        return;
      }
      scheduled = true;
      animationFrame(
        () => {
          scheduled = false;
          syncPreviews(group);
        },
        { signal },
      );
    };
    group
      .closest('[data-template-scroller], [data-slot="scroll-area-viewport"]')
      ?.addEventListener("scroll", refresh, {
        passive: true,
        signal,
      });
    window.addEventListener("resize", refresh, { signal });
    const sync = () => {
      syncPreviews(group);
    };
    const rail = group.closest("[data-rail]");
    if (rail) {
      rail.addEventListener("scroll", refresh, { passive: true, signal });
      dataConnection()?.addEventListener("change", sync, { signal });
    }
    document.addEventListener("visibilitychange", sync, { signal });
    window
      .matchMedia(REDUCED_MOTION)
      .addEventListener("change", sync, { signal });
    signal.addEventListener(
      "abort",
      () => {
        for (const video of group.querySelectorAll<HTMLVideoElement>(CLIPS)) {
          pause(video);
        }
      },
      { once: true },
    );
  }),
);

// A mouse and a keyboard can be previewing different cards at the same time.
const resetHover$ = resetSignal();
const resetFocus$ = resetSignal();
type PreviewInput = "hover" | "focus";
const AMBIENT_CLIP = "video[data-ambient]";

export const startAmbientClip$ = command(
  async (
    { set },
    tile: HTMLElement,
    input: PreviewInput,
    pageSignal: AbortSignal,
  ) => {
    pageSignal.throwIfAborted();
    const video = tile.querySelector<HTMLVideoElement>(AMBIENT_CLIP);
    if (
      !video?.dataset.previewUrl ||
      document.hidden ||
      window.matchMedia(REDUCED_MOTION).matches
    ) {
      return;
    }
    const signal = set(
      input === "hover" ? resetHover$ : resetFocus$,
      pageSignal,
    );
    await delay(IN_VITEST ? 0 : 200, { signal });
    signal.throwIfAborted();
    if (video.isConnected && video.dataset.previewUrl) {
      await playPreview(video, video.dataset.previewUrl);
    }
  },
);

export const stopAmbientClip$ = command(
  ({ set }, tile: HTMLElement, input: PreviewInput) => {
    set(input === "hover" ? resetHover$ : resetFocus$);
    const video = tile.querySelector<HTMLVideoElement>(AMBIENT_CLIP);
    if (video) {
      pause(video);
    }
  },
);

export const setupAmbientClips$ = command(({ set }, signal: AbortSignal) => {
  const pauseClips = () => {
    for (const video of document.querySelectorAll<HTMLVideoElement>(
      `${AMBIENT_CLIP}[data-active]`,
    )) {
      pause(video);
    }
  };
  const stop = () => {
    set(resetHover$);
    set(resetFocus$);
    pauseClips();
  };
  document.addEventListener("visibilitychange", stop, { signal });
  window
    .matchMedia(REDUCED_MOTION)
    .addEventListener("change", stop, { signal });
  signal.addEventListener("abort", pauseClips, { once: true });
});
