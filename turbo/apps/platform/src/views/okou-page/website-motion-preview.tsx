import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cn, RailViewport } from "@okouai/ui";
import { useLastResolved, useSet } from "ccstate-react";
import type { ComponentPropsWithoutRef, RefCallback } from "react";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import {
  bindWebsitePreviews$,
  commitWebsitePreviews$,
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

export function TemplateCoverImage({
  coverUrl,
  previewVideoUrl,
  hoverVideoRef,
}: {
  readonly coverUrl: string;
  readonly previewVideoUrl?: string | undefined;
  readonly hoverVideoRef?: RefCallback<HTMLVideoElement>;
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
          ref={hoverVideoRef}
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
            hoverVideoRef
              ? "hidden data-[active]:block"
              : "motion-safe:transition-opacity motion-safe:duration-200",
          )}
        />
      )}
    </>
  );
}
