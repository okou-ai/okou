import { useGet, useLastResolved, useSet } from "ccstate-react";
import { Check } from "lucide-react";
import {
  Button,
  Dialog,
  DialogContent,
  DialogTrigger,
  useMediaQuery,
} from "@okouai/ui";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "./sidebar-breakpoint.ts";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  embeddedGuide$,
  guideFrameRef$,
  guideTrophyRef$,
  guideOpen$,
  guideBadge$,
  setGuideOpen$,
} from "../../signals/okou-page/embedded-guide.ts";

export function EmbeddedGuide() {
  const desktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  const session = useGet(authenticatedSessionKey$);
  const guide = useLastResolved(embeddedGuide$);
  const open = useGet(guideOpen$);
  const badge = useGet(guideBadge$);
  const change = useSet(setGuideOpen$);
  const trophyRef = useSet(guideTrophyRef$);
  const frameRef = useSet(guideFrameRef$);

  if (!guide || guide.key !== session) {
    return null;
  }
  const label = badge?.label ?? guide.label;
  return (
    <Dialog key={guide.key} open={open} onOpenChange={change}>
      <DialogTrigger
        aria-label={label}
        title={label}
        render={
          <Button
            variant="quiet"
            size="icon"
            highlightWhenOpen
            className="relative h-14 w-11 shrink-0 flex-col items-center justify-center gap-0 self-center justify-self-center p-0"
          />
        }
      >
        <img
          ref={trophyRef}
          src={
            badge?.trophy ??
            platformStaticAssetUrl(
              "views/okou-page/assets/guide-trophy-b67fca711323.svg",
            )
          }
          alt=""
          className="h-9 w-11 shrink-0 object-contain"
        />
        {badge?.complete ? (
          <span className="absolute right-0 bottom-1 flex size-3.5 items-center justify-center rounded-full bg-primary text-primary-foreground [&_svg]:size-2.5">
            <Check aria-hidden="true" />
          </span>
        ) : (
          <span className="text-[11px] leading-3 tabular-nums">
            {badge?.text}
          </span>
        )}
      </DialogTrigger>
      <DialogContent
        keepMounted
        mode={desktop ? "windowed" : "fullscreen"}
        maxWidth="5xl"
        height={688}
        scrollable={false}
        showCloseButton={false}
        contentClassName="flex p-0"
        aria-label={guide.label}
      >
        <iframe
          ref={frameRef}
          src={guide.src}
          title={guide.label}
          referrerPolicy="no-referrer"
          allow="display-capture 'src'; clipboard-write 'src'"
          className="block min-h-0 min-w-0 flex-1 border-0"
        />
      </DialogContent>
    </Dialog>
  );
}
