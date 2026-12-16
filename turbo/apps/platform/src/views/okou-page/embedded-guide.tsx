import { useGet, useLastResolved, useSet } from "ccstate-react";
import { Check, Trophy } from "lucide-react";
import { Button, Popover, PopoverContent, PopoverTrigger } from "@okouai/ui";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  embeddedGuide$,
  guideFrameRef$,
  guideOpen$,
  guideBadge$,
  setGuideOpen$,
} from "../../signals/okou-page/embedded-guide.ts";

export function EmbeddedGuide() {
  const session = useGet(authenticatedSessionKey$);
  const guide = useLastResolved(embeddedGuide$);
  const open = useGet(guideOpen$);
  const badge = useGet(guideBadge$);
  const change = useSet(setGuideOpen$);
  const frameRef = useSet(guideFrameRef$);

  if (!guide || guide.key !== session) {
    return null;
  }
  const label = badge?.label ?? guide.label;
  return (
    <Popover key={guide.key} open={open} onOpenChange={change}>
      <PopoverTrigger
        aria-label={label}
        title={label}
        render={
          <Button
            variant="quiet"
            size="icon"
            iconSize="lg"
            highlightWhenOpen
            className="relative size-11 shrink-0 flex-col gap-0.5 p-0"
          />
        }
      >
        <Trophy aria-hidden="true" />
        {badge?.complete ? (
          <span className="absolute right-1 top-1 flex size-3.5 items-center justify-center rounded-full bg-primary text-primary-foreground [&_svg]:size-2.5">
            <Check aria-hidden="true" />
          </span>
        ) : (
          <span className="text-xs leading-none tabular-nums">
            {badge?.text}
          </span>
        )}
      </PopoverTrigger>
      <PopoverContent
        keepMounted
        side="right"
        sideOffset={10}
        align="end"
        aria-label={guide.label}
        className="w-[min(400px,var(--available-width))] overflow-hidden p-0"
      >
        <iframe
          ref={frameRef}
          src={guide.src}
          title={guide.label}
          referrerPolicy="no-referrer"
          className="block h-[min(660px,var(--available-height))] w-full border-0"
        />
      </PopoverContent>
    </Popover>
  );
}
