import { command } from "ccstate";
import { animationFrame, timeout } from "signal-timers";
import {
  detach,
  onRef,
  onDomEventFn,
  Reason,
  resetSignalByOwner,
} from "../utils.ts";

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

function pause(video: HTMLVideoElement) {
  if (!video.paused) {
    video.pause();
  }
  delete video.dataset.playing;
  delete video.dataset.active;
}

// The scroll viewport extends under the composer. Its root represents
// the visible part of the tray for both the plain and filtered shelves.
function syncPreviews(group: HTMLElement) {
  const clips = group.querySelectorAll<HTMLVideoElement>(CLIPS);
  if (!clips.length) {
    return;
  }
  const viewport = group.closest('[data-slot="scroll-area-root"]');
  if (
    !viewport ||
    document.hidden ||
    window.matchMedia(REDUCED_MOTION).matches
  ) {
    for (const video of clips) {
      pause(video);
    }
    return;
  }
  const bounds = viewport.getBoundingClientRect();
  for (const video of clips) {
    const rect = video.getBoundingClientRect();
    const visible =
      rect.width > 0 &&
      rect.height > 0 &&
      rect.left < Math.min(bounds.right, window.innerWidth) &&
      rect.right > Math.max(bounds.left, 0) &&
      rect.top < Math.min(bounds.bottom, window.innerHeight) &&
      rect.bottom > Math.max(bounds.top, 0);
    if (!visible) {
      pause(video);
    } else if (video.paused && !video.error && video.dataset.previewUrl) {
      detach(playPreview(video, video.dataset.previewUrl), Reason.DomCallback);
    }
  }
}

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
      .closest('[data-slot="scroll-area-viewport"]')
      ?.addEventListener("scroll", refresh, {
        passive: true,
        signal,
      });
    window.addEventListener("resize", refresh, { signal });
    const sync = () => {
      syncPreviews(group);
    };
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

const resetPreview$ = resetSignalByOwner<HTMLVideoElement>();

// A presentation clip is the bare scene. Only load it for deliberate hover or
// keyboard focus, leaving the complete cover visible while browsing the grid.
export const bindAmbientClip$ = onRef(
  command(({ set }, video: HTMLVideoElement, signal: AbortSignal) => {
    const tile = video.closest("button");
    if (!tile) {
      return;
    }
    const reduced = window.matchMedia(REDUCED_MOTION);
    const stop = () => {
      set(resetPreview$, video, signal);
      pause(video);
    };
    const start = () => {
      timeout(
        onDomEventFn(() => {
          if (reduced.matches || document.hidden || !video.dataset.previewUrl) {
            return;
          }
          return playPreview(video, video.dataset.previewUrl);
        }),
        200,
        { signal: set(resetPreview$, video, signal) },
      );
    };
    tile.addEventListener(
      "pointerenter",
      (event) => {
        if (event.pointerType === "mouse") {
          start();
        }
      },
      { signal },
    );
    tile.addEventListener(
      "focus",
      () => {
        if (tile.matches(":focus-visible")) {
          start();
        }
      },
      { signal },
    );
    tile.addEventListener("pointerleave", stop, { signal });
    tile.addEventListener("blur", stop, { signal });
    document.addEventListener("visibilitychange", stop, { signal });
    reduced.addEventListener("change", stop, { signal });
    signal.addEventListener(
      "abort",
      () => {
        pause(video);
      },
      { once: true },
    );
  }),
);
