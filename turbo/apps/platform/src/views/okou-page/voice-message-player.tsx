import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { cn } from "@okouai/ui/lib/utils";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { Pause, Play, RotateCw } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { VoicePlayer } from "../../signals/chat-page/voice-player.ts";

const heights = Object.freeze([
  5, 9, 16, 12, 6, 18, 24, 14, 7, 13, 20, 10, 5, 11, 18, 23, 14, 6, 12, 17, 8,
  4,
]);

const playerStyles = Object.freeze({
  bubble:
    "h-11 w-48 gap-2 rounded-full bg-brand-subtle ps-2 pe-3 hover:bg-state-hover-overlay active:bg-state-pressed-overlay",
  // The chip keeps its fill; its bare play icon carries the feedback.
  compact:
    "group/player h-8 w-26 gap-1.5 rounded-lg border border-border bg-background ps-1 pe-2",
  // Embedded inside the shared 32px composer chip beside its remove button.
  composer: "group/player h-full w-24 gap-1.5 rounded-md ps-0.5 pe-1",
});

const knobStyles = Object.freeze({
  bubble: "size-7 bg-primary text-primary-foreground",
  compact:
    "size-5.5 text-foreground transition-[background-color,scale] duration-150 ease-out group-hover/player:bg-state-hover group-active/player:bg-state-pressed motion-safe:group-active/player:scale-90 motion-reduce:transition-none",
  composer:
    "size-5.5 text-foreground transition-[background-color,scale] duration-150 ease-out group-hover/player:bg-state-hover group-active/player:bg-state-pressed motion-safe:group-active/player:scale-90 motion-reduce:transition-none",
});

/** Play and Pause share the knob and swap by scaling through each other. */
const KNOB_GLYPH_CLASS =
  "absolute fill-current transition-[opacity,scale] duration-150 ease-out motion-reduce:transition-none";
const HIDDEN_KNOB_GLYPH_CLASS = "scale-50 opacity-0";

function ClipMetadata({ track }: { track: VoicePlayer["tracks"][number] }) {
  const source = useLoadable(track.presignedToken$);
  const recordDuration = useSet(track.recordDuration$);
  const metadata = source.state === "hasData" ? source.data : null;
  if (metadata?.voiceDurationSeconds !== undefined) {
    return null;
  }
  return (
    <audio
      hidden
      preload="metadata"
      src={metadata?.token}
      onDurationChange={(event) => {
        recordDuration(event.currentTarget.duration);
      }}
    />
  );
}

function PlayerKnob({
  variant,
  failed,
  playing,
}: {
  variant: "bubble" | "compact" | "composer";
  failed: boolean;
  playing: boolean;
}) {
  const compact = variant !== "bubble";
  const Icon = failed ? RotateCw : playing ? Pause : Play;
  return (
    <span
      aria-hidden="true"
      className={cn(
        "relative flex shrink-0 items-center justify-center rounded-full",
        knobStyles[variant],
      )}
    >
      {compact && !failed ? (
        <>
          <Play
            size={12}
            className={cn(KNOB_GLYPH_CLASS, playing && HIDDEN_KNOB_GLYPH_CLASS)}
          />
          <Pause
            size={12}
            className={cn(
              KNOB_GLYPH_CLASS,
              !playing && HIDDEN_KNOB_GLYPH_CLASS,
            )}
          />
        </>
      ) : (
        <Icon
          size={compact ? 12 : 14}
          className={failed ? undefined : "fill-current"}
        />
      )}
    </span>
  );
}

export function VoiceMessagePlayer({
  player,
  variant = "bubble",
}: {
  player: VoicePlayer;
  variant?: "bubble" | "compact" | "composer";
}) {
  const compact = variant !== "bubble";
  const bars = compact ? heights.slice(0, 7) : heights;
  const { t } = useTranslation();
  const playback = useGet(player.playback$);
  const elapsed = useGet(player.elapsed$);
  const duration = useLoadable(player.total$);
  const total = duration.state === "hasData" ? duration.data : null;
  const signal = useViewSignal();
  const mount = useSet(player.mount$);
  const [operation, control] = useLoadableSet(player.control$);
  const updateTime = useSet(player.updateTime$);
  const mediaPaused = useSet(player.mediaPaused$);
  const mediaFailed = useSet(player.mediaFailed$);
  const failed = playback === "error" || operation.state === "hasError";
  const time = playback === "ready" ? total : elapsed;
  const playing = playback === "playing";
  const label = failed
    ? t(($) => {
        return $.chat.messageDocument.retryVoice;
      })
    : playing
      ? t(($) => {
          return $.chat.messageDocument.pauseVoice;
        })
      : t(($) => {
          return $.chat.messageDocument.playVoice;
        });
  return (
    <button
      type="button"
      onClick={() => {
        detach(
          control(failed ? "retry" : playing ? "pause" : "play", signal),
          Reason.DomCallback,
        );
      }}
      aria-label={label}
      className={cn(
        "inline-flex max-w-full shrink-0 items-center focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
        playerStyles[variant],
      )}
    >
      <PlayerKnob variant={variant} failed={failed} playing={playing} />
      <svg
        aria-hidden="true"
        className={compact ? "h-4 min-w-0 flex-1" : "h-5 min-w-0 flex-1"}
        viewBox={`0 0 ${bars.length * 5} 24`}
        preserveAspectRatio="none"
      >
        {bars.map((height, i) => {
          const x = i * 5;
          return (
            <rect
              key={x}
              x={x}
              y={(24 - height) / 2}
              width={2.5}
              height={height}
              rx={1.25}
              className={
                total && i / bars.length < elapsed / total
                  ? "fill-brand-text"
                  : "fill-brand-text/30"
              }
            />
          );
        })}
      </svg>
      <span className="min-w-[4ch] shrink-0 text-right text-xs font-medium tabular-nums text-muted-foreground">
        {time === null
          ? "–:––"
          : `${Math.floor(time / 60)}:${String(Math.floor(time % 60)).padStart(2, "0")}`}
      </span>
      <audio
        hidden
        ref={mount}
        onTimeUpdate={(event) => {
          return updateTime(event.currentTarget.currentTime);
        }}
        onPause={(event) => {
          if (
            event.currentTarget.paused &&
            !event.currentTarget.ended &&
            playing &&
            !failed
          ) {
            mediaPaused();
          }
        }}
        onError={() => {
          return mediaFailed();
        }}
        onEnded={() => {
          return detach(control("next", signal), Reason.DomCallback);
        }}
      />
      {player.tracks.map((track) => {
        return <ClipMetadata track={track} key={track.key} />;
      })}
    </button>
  );
}
