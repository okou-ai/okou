import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { resolveArtifactImageTransformOrigin } from "./platform-host.ts";
import { isSafeMediaUrl } from "./media-url.ts";

export interface MediaQuote {
  readonly kind: "image" | "site";
  readonly label: string;
  readonly url: string;
  readonly thumbnail?: string;
}

const QUOTE_THUMBNAIL_SIZE = { width: 96, height: 96 } as const;

// Use ordinary Markdown in the existing quote field. Older clients and the
// model can read it without needing a second message or attachment format.
export function formatMediaQuote({ kind, label, url }: MediaQuote): string {
  const fallback = URL.canParse(url) ? new URL(url).hostname : url;
  const title = label.replace(/[[\]\\\r\n]/gu, " ").trim() || fallback;
  return `${kind === "image" ? "!" : ""}[${title}](<${url}>)`;
}

export function formatMediaQuotes(items: readonly MediaQuote[]): string {
  return items.map(formatMediaQuote).join("\n");
}

export function mediaQuotes(item: {
  readonly quote: string;
  readonly source?: unknown;
  readonly eventId?: string | null;
  readonly suggestionContext?: unknown;
}): MediaQuote[] | undefined {
  if (
    item.source ||
    item.eventId ||
    item.suggestionContext ||
    !/^!?\[/u.test(item.quote)
  ) {
    return;
  }
  const result: MediaQuote[] = [];
  for (const line of item.quote.split("\n")) {
    const match = /^(!?)\[([^\]]+)\]\(<([^<>\s]+)>\)$/u.exec(line);
    if (!match || !isSafeMediaUrl(match[3])) {
      return;
    }
    result.push({
      kind: match[1] ? "image" : "site",
      label: match[2],
      url: match[3],
    });
  }
  return result;
}

export function mediaQuoteThumbnailUrl(
  media: MediaQuote,
  knownThumbnail?: string,
): string | undefined {
  const candidate = knownThumbnail ?? media.thumbnail;
  if (candidate && isSafeMediaUrl(candidate)) {
    return candidate;
  }
  if (media.kind !== "image" || !isSafeMediaUrl(media.url)) {
    return undefined;
  }
  return r2ImageTransformUrl(
    media.url,
    QUOTE_THUMBNAIL_SIZE,
    resolveArtifactImageTransformOrigin(),
  );
}

export function withQuotedMediaDocument(
  document: UserMessageInputDocument | null,
  quotedMedia: readonly MediaQuote[],
): UserMessageInputDocument | null {
  if (quotedMedia.length === 0) {
    return document;
  }
  const feedback = {
    type: "feedback" as const,
    quote: formatMediaQuotes(quotedMedia),
    note: [],
  };
  if (!document) {
    return { version: 1, parts: [feedback] };
  }
  return { version: 1, parts: [feedback, ...document.parts] };
}
