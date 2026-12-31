import { useLastResolved, useSet } from "ccstate-react";
import { Quote } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button, cn } from "@okouai/ui";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { quoteMedia$ } from "../../signals/chat-page/chat-thread-feedback.ts";
import { detach, Reason } from "../../signals/utils.ts";
import type { MediaQuote } from "../../lib/media-quote.ts";
import { isSafeMediaUrl } from "../../lib/media-url.ts";
import { attachmentFilenameFromUrl } from "./attachment-url.ts";

export function useChatMediaQuoteEnabled(): boolean {
  return (
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ChatMediaQuote] ===
    true
  );
}

export function MediaQuoteButton({
  threadId,
  kind,
  label,
  url,
  thumbnail,
  grouped = false,
}: MediaQuote & {
  readonly threadId: string;
  readonly thumbnail?: string;
  readonly grouped?: boolean;
}) {
  const { t } = useTranslation();
  const enabled = useChatMediaQuoteEnabled();
  const quote = useSet(quoteMedia$);
  const signal = useViewSignal();
  if (!enabled || !isSafeMediaUrl(url)) {
    return null;
  }
  const title = label.trim() || attachmentFilenameFromUrl(url);
  const action = t(($) => {
    return $.chat.feedback.quote;
  });
  const image = kind === "image";
  const button = (
    <Button
      type="button"
      variant="quiet"
      size={image ? "sm" : "xs"}
      aria-label={`${action} ${title}`}
      className={cn(
        "pointer-events-auto gap-1.5",
        "[@media(hover:hover)_and_(pointer:fine)]:pointer-events-none [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:pointer-events-auto group-hover/quote:opacity-100 group-focus-within/quote:pointer-events-auto group-focus-within/quote:opacity-100",
        image
          ? "bg-overlay/50 px-2.5 text-on-filled hover:bg-overlay/70 hover:text-on-filled"
          : "px-2 text-foreground",
        image && !grouped && "absolute right-2 top-2",
        grouped && "min-w-8 shrink @max-[9rem]/image-actions:px-2",
      )}
      onClick={() => {
        detach(
          quote(threadId, { kind, url, label: title }, thumbnail, signal),
          Reason.DomCallback,
        );
      }}
    >
      <Quote />
      <span
        className={cn(
          "truncate",
          grouped && "@max-[9rem]/image-actions:hidden",
        )}
      >
        {action}
      </span>
    </Button>
  );
  if (image) {
    return button;
  }
  // The site card's title keeps its full width at rest. The action covers the
  // end of it and fades the text out, so nothing in the header moves. Clicks on
  // the fade still reach the card.
  return (
    <span className="pointer-events-none absolute right-px top-px flex h-[39px] items-center rounded-tr-lg bg-linear-to-r from-transparent to-background to-[28px] pl-8 pr-1.5 [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:opacity-100 group-focus-within/quote:opacity-100">
      {button}
    </span>
  );
}
