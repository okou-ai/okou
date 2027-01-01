import { useGet, useSet } from "ccstate-react";
import { Check, Link2 } from "lucide-react";
import type { DragEvent } from "react";
import { useTranslation } from "react-i18next";
import { Button, cn, CopyButton } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import type { MediaQuote } from "../../lib/media-quote.ts";
import {
  copyMediaLink$,
  mediaLinkUrl,
  MEDIA_DRAG_TYPE,
  setDraggedMedia$,
} from "../../signals/chat-page/media-link.ts";
import { chatMediaQuoteEnabled$ } from "../../signals/external/feature-switch.ts";
import {
  attachmentFilenameFromUrl,
  publicAttachmentUrl,
} from "./attachment-url.ts";

export function useMediaLink(item: MediaQuote | undefined, grouped = false) {
  const enabled = useGet(chatMediaQuoteEnabled$);
  const drag = useSet(setDraggedMedia$);
  if (!enabled || !item) {
    return;
  }
  const url = mediaLinkUrl(publicAttachmentUrl(item.url));
  if (!url) {
    return;
  }
  const media = {
    ...item,
    url,
    label: item.label.trim() || attachmentFilenameFromUrl(url),
  };
  const dragProps = {
    draggable: true,
    onDragStart(event: DragEvent) {
      const data = event.dataTransfer;
      data.clearData();
      data.setData("text/plain", media.url);
      data.setData("text/uri-list", media.url);
      data.setData(MEDIA_DRAG_TYPE, media.url);
      data.effectAllowed = "copy";
      drag(media);
    },
    onDragEnd() {
      drag(null);
    },
  };
  return {
    dragProps,
    button: <MediaLinkButton media={media} grouped={grouped} {...dragProps} />,
  };
}

function MediaLinkButton({
  media,
  grouped,
  ...dragProps
}: {
  media: MediaQuote;
  grouped: boolean;
  draggable: boolean;
  onDragStart: (event: DragEvent) => void;
  onDragEnd: () => void;
}) {
  const { t } = useTranslation();
  const copy = useSet(copyMediaLink$);
  const signal = useViewSignal();
  const site = media.kind === "site";
  const button = (
    <CopyButton
      key={media.url}
      copyAction={() => {
        return copy(media, signal);
      }}
      onCopyFailed={() => {
        toast.error(
          t(($) => {
            return $.artifacts.toasts.copyLinkFailed;
          }),
        );
      }}
      render={({ onClick, ref }, { copied }) => {
        const label = copied
          ? t(($) => {
              return $.artifacts.sharing.copied;
            })
          : t(($) => {
              return $.artifacts.sharing.copyLink;
            });
        return (
          <Button
            ref={ref}
            type="button"
            variant="quiet"
            size={site ? "icon-xs" : "icon-sm"}
            showTooltip
            aria-label={`${label} ${media.label}`}
            className={cn(
              "pointer-events-auto",
              !grouped &&
                "[@media(hover:hover)_and_(pointer:fine)]:pointer-events-none [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:pointer-events-auto group-hover/quote:opacity-100 group-focus-within/quote:pointer-events-auto group-focus-within/quote:opacity-100",
              !site &&
                "bg-overlay/50 text-on-filled hover:bg-overlay/70 hover:text-on-filled",
              !site && !grouped && "absolute right-2 top-2",
            )}
            onClick={onClick}
            {...dragProps}
          >
            {copied ? <Check /> : <Link2 />}
          </Button>
        );
      }}
    />
  );
  if (!site) {
    return button;
  }
  // Keep the title at full width until hover. The fade passes clicks through.
  return (
    <span className="pointer-events-none absolute right-px top-px flex h-[39px] items-center rounded-tr-lg bg-linear-to-r from-transparent to-background to-[28px] pl-8 pr-1.5 [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:opacity-100 group-focus-within/quote:opacity-100">
      {button}
    </span>
  );
}
