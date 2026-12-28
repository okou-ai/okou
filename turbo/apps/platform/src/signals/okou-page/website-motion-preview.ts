import { command } from "ccstate";
import { animationFrame, delay } from "signal-timers";
import { IN_VITEST } from "../../env.ts";
import { detach, onRef, Reason, resetSignal, throwIfAbort } from "../utils.ts";

const REDUCED_MOTION = "(prefers-reduced-motion: reduce)";
const CLIPS = "video[data-preview-url]";
const HOLIDAY_WEBSITES = "[data-holiday-websites]";

async function playPreview(
  video: HTMLVideoElement,
  url: string,
  signal?: AbortSignal,
) {
  signal?.throwIfAborted();
  video.dataset.active = "";
  if (!video.hasAttribute("src")) {
    video.src = url;
  }
  const [playback] = await Promise.allSettled([video.play()]);
  signal?.throwIfAborted();
  if (playback.status === "rejected") {
    const error: unknown = playback.reason;
    // A newer hover or scroll owns an interrupted play. Only the browser's
    // autoplay and unsupported-media denials should retire a preview.
    throwIfAbort(error);
    if (
      !(error instanceof DOMException) ||
      (error.name !== "NotAllowedError" && error.name !== "NotSupportedError")
    ) {
      throw error;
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
  // Keep the paused frame visible when returning to the studio.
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
  const holiday = group.matches(HOLIDAY_WEBSITES);
  if (
    !viewport ||
    document.hidden ||
    window.matchMedia(REDUCED_MOTION).matches ||
    group.dataset.previewPaused !== undefined ||
    (holiday && dataConnection()?.saveData)
  ) {
    for (const video of clips) {
      pause(video, holiday);
    }
    return;
  }
  const bounds = viewport.getBoundingClientRect();
  const left = Math.max(bounds.left, 0);
  const right = Math.min(bounds.right, window.innerWidth);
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
      pause(video, holiday);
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
    const grid = trigger
      ?.closest("[data-template-scroller]")
      ?.querySelector<HTMLElement>(HOLIDAY_WEBSITES);
    if (grid) {
      grid.toggleAttribute("data-preview-paused", open);
      syncPreviews(grid);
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
    if (group.matches(HOLIDAY_WEBSITES)) {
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
const AMBIENT_SLOT = "[data-ambient-slot][data-preview-url]";
const AMBIENT_CLIP = "video[data-ambient]";
const AMBIENT_VIDEO_CLASS =
  "pointer-events-none absolute inset-0 size-full object-cover opacity-0 data-[playing]:opacity-100 motion-reduce:hidden";

function unmountAmbientVideo(video: HTMLVideoElement) {
  pause(video);
  video.removeAttribute("src");
  video.remove();
}

function releaseAmbientInput(video: HTMLVideoElement, input: PreviewInput) {
  delete video.dataset[input];
  if (video.dataset.hover === undefined && video.dataset.focus === undefined) {
    unmountAmbientVideo(video);
  }
}

function mountAmbientVideo(slot: HTMLElement, url: string): HTMLVideoElement {
  const existing = slot.querySelector<HTMLVideoElement>(AMBIENT_CLIP);
  if (existing) {
    return existing;
  }
  const video = document.createElement("video");
  video.dataset.ambient = "";
  video.dataset.previewUrl = url;
  video.muted = true;
  video.playsInline = true;
  video.loop = true;
  video.preload = "none";
  video.setAttribute("aria-hidden", "true");
  video.disablePictureInPicture = true;
  video.className = AMBIENT_VIDEO_CLASS;
  video.addEventListener("playing", () => {
    if (!video.paused) {
      video.dataset.playing = "";
    }
  });
  video.addEventListener("error", () => {
    if (!video.isConnected) {
      return;
    }
    delete slot.dataset.previewUrl;
    unmountAmbientVideo(video);
  });
  slot.replaceChildren(video);
  return video;
}

export const startAmbientClip$ = command(
  async (
    { set },
    tile: HTMLElement,
    input: PreviewInput,
    pageSignal: AbortSignal,
  ) => {
    pageSignal.throwIfAborted();
    const slot = tile.querySelector<HTMLElement>(AMBIENT_SLOT);
    if (
      !slot?.dataset.previewUrl ||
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
    if (!slot.isConnected || !slot.dataset.previewUrl) {
      return;
    }
    const video = mountAmbientVideo(slot, slot.dataset.previewUrl);
    video.dataset[input] = "";
    signal.addEventListener(
      "abort",
      () => {
        releaseAmbientInput(video, input);
      },
      { once: true },
    );
    if (video.paused && !video.error && video.dataset.previewUrl) {
      await playPreview(video, video.dataset.previewUrl, signal);
      if (video.dataset.previewUrl === undefined) {
        delete slot.dataset.previewUrl;
        unmountAmbientVideo(video);
      }
    }
  },
);

export const stopAmbientClip$ = command(
  ({ set }, tile: HTMLElement, input: PreviewInput) => {
    set(input === "hover" ? resetHover$ : resetFocus$);
    const video = tile.querySelector<HTMLVideoElement>(AMBIENT_CLIP);
    if (video) {
      releaseAmbientInput(video, input);
    }
  },
);

function unmountAllAmbientClips() {
  for (const video of document.querySelectorAll<HTMLVideoElement>(
    AMBIENT_CLIP,
  )) {
    unmountAmbientVideo(video);
  }
}

export const stopAllAmbientClips$ = command(({ set }) => {
  set(resetHover$);
  set(resetFocus$);
  unmountAllAmbientClips();
});

export const setupAmbientClips$ = command(({ set }, signal: AbortSignal) => {
  const stop = () => {
    set(stopAllAmbientClips$);
  };
  document.addEventListener("visibilitychange", stop, { signal });
  window
    .matchMedia(REDUCED_MOTION)
    .addEventListener("change", stop, { signal });
  signal.addEventListener("abort", unmountAllAmbientClips, { once: true });
});
