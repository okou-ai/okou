import { command } from "ccstate";
import { onRef } from "./utils.ts";

const FRAME_ASPECT_RATIO_PROPERTY = "--artifact-video-aspect-ratio";

/**
 * Publishes the decoded frame ratio to CSS, which fits the player inside its
 * stage. Before metadata arrives, or after the source is emptied, the stage
 * keeps its fallback ratio.
 */
export const artifactVideoFrameRef$ = onRef(
  command((_context, video: HTMLVideoElement, signal: AbortSignal) => {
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
