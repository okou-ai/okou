import { command, state } from "ccstate";
import { messageArtifactKey } from "../views/okou-page/attachment-url.ts";
import { chatMediaQuoteEnabled$ } from "./external/feature-switch.ts";
import { onRef } from "./utils.ts";

const FRAME_ASPECT_RATIO_PROPERTY = "--artifact-video-aspect-ratio";

const sidebarPlayer$ = state<HTMLVideoElement | null>(null);
const pendingPosition$ = state<{ key: string; time: number } | null>(null);

// A sidebar can be open already or mount after the file resolves. Transfer
// the position once, keyed by the stable artifact rather than a signed source.
export const transferVideoPosition$ = command(
  ({ get, set }, url: string, player?: HTMLVideoElement | null) => {
    set(pendingPosition$, null);
    if (!player || player.ended || !get(chatMediaQuoteEnabled$)) {
      return;
    }
    if (!player.paused) {
      player.pause();
    }
    const key = messageArtifactKey(url);
    const target = get(sidebarPlayer$);
    if (target?.dataset.videoKey === key) {
      target.currentTime = player.currentTime;
    } else if (player.currentTime > 0) {
      set(pendingPosition$, { key, time: player.currentTime });
    }
  },
);

/**
 * Publishes the decoded frame ratio to CSS, which fits the player inside its
 * stage. Before metadata arrives, or after the source is emptied, the stage
 * keeps its fallback ratio.
 */
export const artifactVideoFrameRef$ = onRef(
  command(({ get, set }, video: HTMLVideoElement, signal: AbortSignal) => {
    set(sidebarPlayer$, video);
    signal.addEventListener("abort", () => {
      if (get(sidebarPlayer$) === video) {
        set(sidebarPlayer$, null);
      }
    });
    const position = get(pendingPosition$);
    if (position && position.key === video.dataset.videoKey) {
      if (get(chatMediaQuoteEnabled$)) {
        video.currentTime = position.time;
      }
      set(pendingPosition$, null);
    }

    const sync = () => {
      if (video.videoWidth > 0 && video.videoHeight > 0) {
        video.style.setProperty(
          FRAME_ASPECT_RATIO_PROPERTY,
          `${String(video.videoWidth)} / ${String(video.videoHeight)}`,
        );
      } else {
        video.style.removeProperty(FRAME_ASPECT_RATIO_PROPERTY);
      }
    };
    // `resize` reports a stream whose frame size changes mid-playback.
    for (const type of ["loadedmetadata", "resize", "emptied"]) {
      video.addEventListener(type, sync, { signal });
    }
    sync();
  }),
);
