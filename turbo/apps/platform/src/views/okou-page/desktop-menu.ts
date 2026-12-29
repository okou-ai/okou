import { useLoadableSet } from "ccstate-react/experimental";
import {
  openDesktopFile$,
  type DesktopFilePreview,
} from "../../signals/okou-page/desktop-file.ts";
import { useSet } from "ccstate-react";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import type { MouseEvent } from "react";
import { inSelection, type DesktopMenuChoice } from "../../lib/desktop-menu.ts";
import { downloadAttachment$ } from "../../signals/attachment-download.ts";
import { isShareableArtifactReference } from "../../signals/artifact-sharing.ts";
import { quoteMedia$ } from "../../signals/chat-page/chat-thread-feedback.ts";
import { isSafeMediaUrl } from "../../lib/media-url.ts";
import { useChatMediaQuoteEnabled } from "./media-quote-button.tsx";
import { detach, Reason } from "../../signals/utils.ts";

type Actions = Record<
  string,
  ((choice: DesktopMenuChoice) => unknown) | undefined
>;

// Capture the object's own commands at click time. Only command names and an
// optional file identity cross the bridge. An older Desktop lets the event pass.
export function desktopMenu(
  event: MouseEvent,
  groups: readonly Actions[],
  signal: AbortSignal,
  file?: { key: string; name: string },
) {
  const show = window.okouDesktop?.contextMenu;
  if (!show || event.defaultPrevented || inSelection(event.nativeEvent)) {
    return;
  }
  const commands = new Map<string, (choice: DesktopMenuChoice) => unknown>();
  const items: string[] = [];
  for (const group of groups) {
    const start = items.length;
    for (const [id, run] of Object.entries(group)) {
      if (run) {
        if (start && items.length === start) {
          items.push("-");
        }
        commands.set(id, run);
        items.push(id);
      }
    }
  }
  if (items.length === 0) {
    return;
  }
  event.preventDefault();
  const owner = event.currentTarget;
  async function choose(menu: NonNullable<typeof show>) {
    const choice = await menu(items, file);
    if (!choice || signal.aborted || !owner.isConnected) {
      return;
    }
    await commands.get(choice.action)?.(choice);
  }
  detach(choose(show), Reason.DomCallback, "desktop context menu");
}

interface FileTarget {
  url: string;
  filename: string;
  label?: string;
  image?: boolean;
  threadId?: string;
  preview?: DesktopFilePreview | (() => unknown);
  shareAvailable?: boolean;
}

export function useDesktopFileMenu() {
  const signal = useViewSignal();
  const download = useSet(downloadAttachment$);
  const [opening, open] = useLoadableSet(openDesktopFile$);
  const quote = useSet(quoteMedia$);
  const canQuote = useChatMediaQuoteEnabled();
  return (event: MouseEvent, target: FileTarget) => {
    const { url, filename, image, threadId, preview } = target;
    const transfer = (choice: DesktopMenuChoice) => {
      return download({ filename, url, desktop: choice }, signal);
    };
    const quoteImage =
      image && threadId && canQuote && isSafeMediaUrl(url)
        ? () => {
            return quote(
              threadId,
              { kind: "image", url, label: target.label || filename },
              undefined,
              signal,
            );
          }
        : undefined;
    const openPreview =
      typeof preview === "function"
        ? preview
        : preview
          ? () => {
              return open(preview, undefined, signal);
            }
          : undefined;
    const shareFile =
      typeof preview !== "function" &&
      opening.state !== "loading" &&
      target.shareAvailable !== false &&
      isShareableArtifactReference(url)
        ? () => {
            return open(preview, url, signal);
          }
        : undefined;
    desktopMenu(
      event,
      [
        { preview: openPreview },
        image
          ? {
              copyImage: transfer,
              saveImage: transfer,
              openFile: transfer,
              reveal: transfer,
            }
          : { saveFile: transfer, openFile: transfer, reveal: transfer },
        { quote: quoteImage, shareFile },
      ],
      signal,
      { key: url, name: filename },
    );
  };
}
