import { command, computed, state } from "ccstate";
import { createAttachmentPreviewSignals } from "../attachment-resource-url.ts";
import { onRef, resetSignal } from "../utils.ts";
import { canonicalUserMessageFileUrl } from "./user-message-files.ts";

function createVoiceTrack({ fileId }: { fileId: string }, index: number) {
  const url = canonicalUserMessageFileUrl(fileId);
  const { presignedToken$, resourceUrl$, refresh$ } =
    createAttachmentPreviewSignals(url);
  const mediaDuration$ = state<number | null>(null);
  return {
    key: `${fileId}-${index}`,
    presignedToken$,
    resourceUrl$,
    refresh$,
    duration$: computed(async (get) => {
      const measured = get(mediaDuration$);
      return (await get(presignedToken$))?.voiceDurationSeconds ?? measured;
    }),
    recordDuration$: command(({ set }, seconds: number) => {
      set(mediaDuration$, Number.isFinite(seconds) ? seconds : null);
    }),
  };
}

export function createVoicePlayer(clips: readonly { fileId: string }[]) {
  const tracks = clips.map(createVoiceTrack);
  const total$ = computed(async (get) => {
    const durations = await Promise.all(
      tracks.map((track) => {
        return get(track.duration$);
      }),
    );
    let sum = 0;
    for (const duration of durations) {
      if (duration === null) {
        return null;
      }
      sum += duration;
    }
    return sum;
  });
  const cursor$ = state({ index: 0, offset: 0 });
  const elapsed$ = state(0);
  const playback$ = state<"ready" | "playing" | "paused" | "error">("ready");
  const owner$ = state<{ audio: HTMLAudioElement; signal: AbortSignal } | null>(
    null,
  );
  const resetAttempt$ = resetSignal();
  const mount$ = onRef(
    command(({ set }, audio: HTMLAudioElement, signal: AbortSignal) => {
      set(owner$, { audio, signal });
      signal.addEventListener("abort", () => {
        audio.pause();
        audio.removeAttribute("src");
        audio.load();
        set(owner$, null);
        set(cursor$, { index: 0, offset: 0 });
        set(elapsed$, 0);
        set(playback$, "ready");
      });
    }),
  );
  const updateTime$ = command(({ get, set }, time: number) => {
    if (get(playback$) !== "ready") {
      set(elapsed$, get(cursor$).offset + time);
    }
  });
  const control$ = command(
    async (
      { get, set },
      action: "play" | "pause" | "next" | "retry",
      parentSignal: AbortSignal,
    ) => {
      const owner = get(owner$);
      if (!owner) {
        return;
      }
      const { audio } = owner;
      const signal = set(resetAttempt$, owner.signal, parentSignal);
      if (action === "pause") {
        audio.pause();
        set(playback$, "paused");
        return;
      }
      let { index, offset } = get(cursor$);
      if (action === "next") {
        const track = tracks[index]!;
        const measured = Number.isFinite(audio.duration)
          ? audio.duration
          : audio.currentTime;
        set(track.recordDuration$, measured);
        const duration = await get(track.duration$);
        signal.throwIfAborted();
        index += 1;
        offset += duration ?? 0;
        if (index === tracks.length) {
          set(cursor$, { index: 0, offset: 0 });
          set(elapsed$, 0);
          set(playback$, "ready");
          return;
        }
        set(cursor$, { index, offset });
        set(elapsed$, offset);
      }
      const resume =
        action === "play" &&
        get(playback$) === "paused" &&
        !audio.ended &&
        audio.src;
      set(playback$, "playing");
      if (!resume) {
        const track = tracks[index]!;
        if (action === "retry") {
          set(track.refresh$);
        }
        const url = await get(track.resourceUrl$);
        signal.throwIfAborted();
        // Reuse the element activated by the user across clip boundaries.
        audio.src = url;
      }
      await audio.play();
    },
  );
  return {
    tracks,
    total$,
    elapsed$: computed((get) => {
      return get(elapsed$);
    }),
    playback$: computed((get) => {
      return get(playback$);
    }),
    mount$,
    control$,
    updateTime$,
    mediaPaused$: command(({ set }) => {
      set(playback$, "paused");
    }),
    mediaFailed$: command(({ set }) => {
      set(playback$, "error");
    }),
  };
}
export type VoicePlayer = ReturnType<typeof createVoicePlayer>;
