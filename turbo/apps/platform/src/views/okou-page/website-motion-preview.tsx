import { pageSignal$ } from "../../signals/page-signal.ts";
import { useSet, useGet } from "ccstate-react";
import type { TemplatePreviewEvents } from "./template-card.tsx";
import { detach, Reason } from "../../signals/utils.ts";
import {
  startAmbientClip$,
  stopAmbientClip$,
} from "../../signals/okou-page/website-motion-preview.ts";

export function useAmbientClipEvents(): TemplatePreviewEvents {
  const signal = useGet(pageSignal$);
  const start = useSet(startAmbientClip$);
  const stop = useSet(stopAmbientClip$);
  return {
    onPointerEnter: (event) => {
      if (event.pointerType === "mouse") {
        detach(start(event.currentTarget, "hover", signal), Reason.DomCallback);
      }
    },
    onPointerLeave: (event) => {
      if (event.pointerType === "mouse") {
        stop(event.currentTarget, "hover");
      }
    },
    onFocus: (event) => {
      if (event.currentTarget.matches(":focus-visible")) {
        detach(start(event.currentTarget, "focus", signal), Reason.DomCallback);
      }
    },
    onBlur: (event) => {
      stop(event.currentTarget, "focus");
    },
  };
}

export function TemplateCoverImage({
  coverUrl,
  previewVideoUrl,
  ambient,
}: {
  readonly coverUrl: string;
  readonly previewVideoUrl?: string | undefined;
  readonly ambient?: boolean;
}) {
  return (
    <>
      <img
        src={coverUrl}
        alt=""
        loading="lazy"
        className="h-full w-full object-cover"
      />
      {previewVideoUrl &&
        (ambient ? (
          <span
            key={previewVideoUrl}
            data-ambient-slot=""
            data-preview-url={previewVideoUrl}
            aria-hidden="true"
            className="pointer-events-none absolute inset-0"
          />
        ) : (
          <video
            key={previewVideoUrl}
            data-preview-url={previewVideoUrl}
            muted
            playsInline
            loop
            preload="none"
            aria-hidden
            disablePictureInPicture
            onPlaying={(event) => {
              if (!event.currentTarget.paused) {
                event.currentTarget.dataset.playing = "";
              }
            }}
            onError={(event) => {
              delete event.currentTarget.dataset.playing;
              delete event.currentTarget.dataset.active;
            }}
            className="pointer-events-none absolute inset-0 size-full object-cover opacity-0 data-[playing]:opacity-100 motion-reduce:hidden motion-safe:transition-opacity motion-safe:duration-200"
          />
        ))}
    </>
  );
}
