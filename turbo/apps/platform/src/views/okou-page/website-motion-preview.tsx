import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cn, RailViewport } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import type { TemplatePreviewEvents } from "./template-card.tsx";
import type { ComponentPropsWithoutRef } from "react";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import {
  bindWebsitePreviews$,
  commitWebsitePreviews$,
  startAmbientClip$,
  stopAmbientClip$,
} from "../../signals/okou-page/website-motion-preview.ts";

// Keep the same scroll window and focus while the switch is resolving.
function inactive() {
  return undefined;
}

/** One set of scroll and motion listeners for the whole shelf or result grid. */
export function TemplatePreviewGroup({
  websiteRevision,
  ...props
}: ComponentPropsWithoutRef<"div"> & { readonly websiteRevision?: string }) {
  const enabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.WebsiteMotionPreviews];
  const bind = useSet(bindWebsitePreviews$);
  const commit = useSet(commitWebsitePreviews$);
  if (!websiteRevision) {
    return <div {...props} />;
  }
  return (
    <RailViewport
      {...props}
      contentRevision={websiteRevision}
      onViewportMount={enabled ? bind : inactive}
      onContentCommit={enabled ? commit : inactive}
    />
  );
}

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
      {previewVideoUrl && (
        <video
          key={previewVideoUrl}
          data-ambient={ambient ? "" : undefined}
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
          className={cn(
            "pointer-events-none absolute inset-0 size-full object-cover opacity-0 data-[playing]:opacity-100 motion-reduce:hidden",
            ambient
              ? "hidden data-[active]:block"
              : "motion-safe:transition-opacity motion-safe:duration-200",
          )}
        />
      )}
    </>
  );
}
