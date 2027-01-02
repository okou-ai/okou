import { ElapsedTime, TooltipHint, TooltipProvider } from "@okouai/ui";
import { Button } from "@okouai/ui/components/ui/button";
import { cn } from "@okouai/ui/lib/utils";
import { useGet, useSet } from "ccstate-react";
import { CornerDownLeft, X } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
import { returnToLastVoiceComposer$ } from "../../signals/okou-page/root-voice-navigation.ts";
import {
  discardRootVoiceRecording$,
  rootVoiceCapture$,
  rootVoiceLevelSamples$,
  rootVoiceSampleLimit$,
  showRootVoiceFloatingBubble$,
} from "../../signals/okou-page/root-voice-recording.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { VOICE_DRAFT_PCM_SAMPLE_RATE } from "../../signals/voice-io/voice-draft-pcm.ts";
import { VoiceLevelWaveform } from "./voice-level-waveform.tsx";

const VOICE_MESSAGE_TIME_LEFT_NOTICE_MS = 60_000;
const VOICE_MESSAGE_TIME_LEFT_WARNING_MS = 10_000;

function formatVoiceClock(totalSeconds: number): string {
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = (totalSeconds % 60).toString().padStart(2, "0");
  return `${minutes}:${seconds}`;
}

function formatBubbleClock(
  elapsedTime: number,
  sampleLimit: number,
): ReactNode {
  const remaining =
    (sampleLimit / VOICE_DRAFT_PCM_SAMPLE_RATE) * 1000 - elapsedTime;
  if (remaining > VOICE_MESSAGE_TIME_LEFT_NOTICE_MS) {
    return formatVoiceClock(Math.floor(elapsedTime / 1000));
  }
  const timeLeft = i18n.t(
    ($) => {
      return $.chat.voice.timeLeft;
    },
    {
      time: formatVoiceClock(Math.max(0, Math.ceil(remaining / 1000))),
    },
  );
  return remaining <= VOICE_MESSAGE_TIME_LEFT_WARNING_MS ? (
    <span className="text-destructive">{timeLeft}</span>
  ) : (
    timeLeft
  );
}

function RootVoiceFloatingBubbleContent() {
  const { t } = useTranslation();
  const capture = useGet(rootVoiceCapture$);
  const sampleLimit = useGet(rootVoiceSampleLimit$);
  const samples = useGet(rootVoiceLevelSamples$);
  const rootSignal = useGet(rootSignal$);
  const discard = useSet(discardRootVoiceRecording$);
  const returnToComposer = useSet(returnToLastVoiceComposer$);
  const recording = capture !== null;
  const discardLabel = t(($) => {
    return $.chat.voice.discardRecording;
  });
  const backLabel = t(($) => {
    return $.chat.workspace.back;
  });

  return (
    // Shell-level floating bar hosted in AppLayout; sits at z-40 above earlier
    // shell/fullscreen siblings while staying below z-50 Dialog/Sheet portals.
    <div
      data-root-voice-bubble
      className="pointer-events-none fixed inset-x-0 bottom-safe-or-4 z-40 flex justify-center px-4"
    >
      <TooltipProvider delay={300}>
        <div
          role="region"
          aria-label={t(($) => {
            return $.chat.voice.input;
          })}
          className="pointer-events-auto flex min-h-10 items-center gap-2 rounded-full border border-border bg-card px-1.5 py-1 shadow-lg"
        >
          <TooltipHint
            role="tooltip"
            side="top"
            render={
              <Button
                type="button"
                variant="quiet"
                size="icon-sm"
                shape="round"
                className="text-muted-foreground"
                aria-label={discardLabel}
                disabled={!recording}
                onClick={() => {
                  detach(discard(rootSignal), Reason.DomCallback);
                }}
              >
                <X />
              </Button>
            }
          >
            {discardLabel}
          </TooltipHint>
          <span
            className={cn(
              "size-2 shrink-0 rounded-full transition-colors duration-300",
              recording
                ? "bg-destructive motion-safe:animate-pulse"
                : "bg-muted-foreground/40",
            )}
            aria-hidden="true"
          />
          {recording ? (
            <ElapsedTime
              startTime={capture.startedAt}
              className="min-w-10 shrink-0 whitespace-nowrap text-sm text-foreground tabular-nums"
            >
              {(elapsedTime) => {
                return formatBubbleClock(elapsedTime, sampleLimit);
              }}
            </ElapsedTime>
          ) : (
            <time
              dateTime="PT0S"
              className="min-w-10 shrink-0 whitespace-nowrap text-sm text-muted-foreground tabular-nums"
            >
              0:00
            </time>
          )}
          <div className="flex w-28 min-w-0 items-center">
            <VoiceLevelWaveform
              samples={samples}
              live={recording}
              frozen={false}
            />
          </div>
          <TooltipHint
            role="tooltip"
            side="top"
            render={
              <Button
                type="button"
                variant="quiet"
                size="icon-sm"
                shape="round"
                className="text-muted-foreground hover:text-foreground"
                aria-label={backLabel}
                onClick={() => {
                  detach(returnToComposer(rootSignal), Reason.DomCallback);
                }}
              >
                <CornerDownLeft />
              </Button>
            }
          >
            {backLabel}
          </TooltipHint>
        </div>
      </TooltipProvider>
    </div>
  );
}

export function RootVoiceFloatingBubble() {
  const visible = useGet(showRootVoiceFloatingBubble$);
  if (!visible) {
    return null;
  }
  return <RootVoiceFloatingBubbleContent />;
}
