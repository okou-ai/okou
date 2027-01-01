import { command, state } from "ccstate";
import type { MediaQuote } from "../../lib/media-quote.ts";
import { tryParseUrl } from "../../lib/message-url.ts";
import { isSafeMediaUrl } from "../../lib/media-url.ts";
import { chatMediaQuoteEnabled$ } from "../external/feature-switch.ts";
import { writeToClipboard } from "../okou-page/clipboard.ts";
import {
  classifyChatAttachment,
  isPreviewableChatUrl,
  previewAttachmentFromUrl,
} from "./parse-body-blocks.ts";

export function mediaLinkUrl(value: string): string | undefined {
  const url = tryParseUrl(value, location.origin);
  if (!url || !isSafeMediaUrl(url.href) || url.username || url.password) {
    return;
  }
  // Preview API URLs can carry deployment credentials. Never put those
  // credentials on the clipboard, in a drag payload or in a saved quote.
  if (url.searchParams.has("x-vercel-protection-bypass")) {
    url.searchParams.delete("x-vercel-protection-bypass");
    url.searchParams.delete("x-vercel-set-bypass-cookie");
  }
  return url.href;
}

// Only the stable link leaves Okou. Keep the card title and potentially
// signed preview thumbnail local to the current app session.
const copiedMedia$ = state<MediaQuote | null>(null);
const draggedMedia$ = state<MediaQuote | null>(null);
export const MEDIA_DRAG_TYPE = "application/x-okou-media-link";

export const copyMediaLink$ = command(
  async ({ get, set }, media: MediaQuote, signal: AbortSignal) => {
    if (!get(chatMediaQuoteEnabled$)) {
      return false;
    }
    const copied = await writeToClipboard(media.url);
    signal.throwIfAborted();
    if (copied) {
      set(copiedMedia$, media);
    }
    return copied;
  },
);

export const setDraggedMedia$ = command(({ set }, media: MediaQuote | null) => {
  set(draggedMedia$, media);
});

// A link copied in another tab has no local title or poster. Only promote
// standalone Okou media links, leaving prose and other URLs to the editor.
function linkedMedia(text: string): MediaQuote | undefined {
  if (!isSafeMediaUrl(text) || /[\s<>]/u.test(text)) {
    return;
  }
  const url = mediaLinkUrl(text);
  if (!url || !isPreviewableChatUrl(url)) {
    return;
  }
  const attachment = previewAttachmentFromUrl(url);
  const kind = classifyChatAttachment(attachment);
  if (kind !== "image" && kind !== "video" && kind !== "html") {
    return;
  }
  return {
    kind: kind === "html" ? "site" : kind,
    label: attachment.filename,
    url,
  };
}

export const transferredMedia$ = command(
  ({ get }, source: "paste" | "drop", url: string) => {
    if (!get(chatMediaQuoteEnabled$)) {
      return;
    }
    const item = get(source === "paste" ? copiedMedia$ : draggedMedia$);
    return item?.url === url ? item : linkedMedia(url);
  },
);
