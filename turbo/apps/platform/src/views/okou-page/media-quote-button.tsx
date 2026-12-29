import { useLastResolved, useSet } from "ccstate-react";
import { MessageCircle } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button, cn, TooltipHint } from "@okouai/ui";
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
  return (
    <TooltipHint
      delay={200}
      render={
        <Button
          type="button"
          variant="quiet"
          size="xs"
          aria-label={`${action} ${title}`}
          className={cn(
            "size-8 p-0",
            grouped ? "pointer-events-auto" : "absolute rounded-full",
            "[@media(hover:hover)_and_(pointer:fine)]:pointer-events-none [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:pointer-events-auto group-hover/quote:opacity-100 group-focus-within/quote:pointer-events-auto group-focus-within/quote:opacity-100",
            kind === "image"
              ? cn(
                  "bg-overlay/50 text-on-filled hover:bg-overlay/70 hover:text-on-filled",
                  !grouped && "right-2 top-2",
                )
              : "right-1.5 top-1 bg-background/95 text-muted-foreground hover:bg-muted hover:text-foreground",
          )}
          onClick={() => {
            detach(
              quote(threadId, { kind, url, label: title }, thumbnail, signal),
              Reason.DomCallback,
            );
          }}
        >
          <MessageCircle className="size-4" />
        </Button>
      }
    >
      <p className="text-xs">{action}</p>
    </TooltipHint>
  );
}
