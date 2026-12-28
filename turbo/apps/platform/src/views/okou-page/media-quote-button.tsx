import { useGet, useLastResolved, useSet } from "ccstate-react";
import { MessageCircle } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button, cn } from "@okouai/ui";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  featureSwitches$,
  imagePreviewModeEnabled$,
} from "../../signals/external/feature-switch.ts";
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
  besideExpand = false,
}: MediaQuote & {
  readonly threadId: string;
  readonly thumbnail?: string;
  readonly besideExpand?: boolean;
}) {
  const { t } = useTranslation();
  const enabled = useChatMediaQuoteEnabled();
  const previewActions = useGet(imagePreviewModeEnabled$);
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
    <Button
      type="button"
      variant="quiet"
      size="xs"
      aria-label={`${action} ${title}`}
      className={cn(
        "absolute size-8 rounded-full p-0",
        "[@media(hover:hover)_and_(pointer:fine)]:pointer-events-none [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:pointer-events-auto group-hover/quote:opacity-100 group-focus-within/quote:pointer-events-auto group-focus-within/quote:opacity-100",
        kind === "image"
          ? cn(
              "top-2 bg-overlay/50 text-on-filled hover:bg-overlay/70 hover:text-on-filled",
              besideExpand ? "right-12" : "right-2",
              besideExpand &&
                previewActions &&
                "xl:@[8rem]/media-frame:left-2 xl:@[8rem]/media-frame:right-auto xl:@max-[8rem]/media-frame:top-12 xl:@max-[8rem]/media-frame:right-2",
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
  );
}
