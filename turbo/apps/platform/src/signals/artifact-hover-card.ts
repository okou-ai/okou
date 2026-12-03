import { command, computed, state } from "ccstate";
import type { AttachmentPreviewSignals } from "./attachment-resource-url.ts";
import {
  getArtifactShareScope,
  isShareableArtifactReference,
} from "./artifact-sharing.ts";
import { getHostedSiteShareScope } from "./hosted-site-sharing.ts";
import { isHostedSiteUrl } from "./chat-page/parse-body-blocks.ts";
import { createShareLinkCopy } from "./share-link-copy.ts";
import { resetSignal } from "./utils.ts";

export interface ArtifactHoverCardTarget {
  readonly key: string;
  readonly url: string;
  readonly artifactShareIdentity$: AttachmentPreviewSignals["artifactShareIdentity$"];
}

type HoverCardSubmenuKind = "share" | "download";

const internalActiveKey$ = state<string | null>(null);
const internalShareMenuOpen$ = state(false);
const internalDownloadMenuOpen$ = state(false);
const resetHoverCardSession$ = resetSignal();
const linkCopy = createShareLinkCopy();

export const activeArtifactHoverCardKey$ = computed((get) => {
  return get(internalActiveKey$);
});

export const copiedArtifactHoverCardUrl$ = linkCopy.copiedUrl$;

export const openArtifactHoverCard$ = command(
  (
    { get, set },
    target: ArtifactHoverCardTarget,
    parentSignal: AbortSignal,
  ): void => {
    parentSignal.throwIfAborted();
    const sessionSignal = set(resetHoverCardSession$, parentSignal);
    set(internalActiveKey$, target.key);
    set(internalShareMenuOpen$, false);
    set(internalDownloadMenuOpen$, false);
    set(linkCopy.clear$);

    const sharing = getArtifactShareScope("hover-card");
    if (isShareableArtifactReference(target.url)) {
      set(
        sharing.select$,
        {
          url: target.url,
          artifactShareIdentity$: target.artifactShareIdentity$,
        },
        sessionSignal,
      );
    } else {
      set(sharing.select$, null, sessionSignal);
    }

    const site = getHostedSiteShareScope("hover-card");
    set(
      site.select$,
      { url: isHostedSiteUrl(target.url) ? target.url : "" },
      sessionSignal,
    );

    sessionSignal.addEventListener(
      "abort",
      () => {
        if (get(internalActiveKey$) === target.key) {
          set(internalActiveKey$, null);
          set(internalShareMenuOpen$, false);
          set(internalDownloadMenuOpen$, false);
          set(linkCopy.clear$);
        }
      },
      { once: true },
    );
  },
);

export const closeArtifactHoverCard$ = command(
  ({ get, set }, key: string, reason?: string): void => {
    if (get(internalActiveKey$) !== key) {
      return;
    }
    // Keep the parent hover card open while the pointer interacts with a
    // portaled Share popover or Download dropdown menu.
    if (
      (get(internalShareMenuOpen$) || get(internalDownloadMenuOpen$)) &&
      reason === "trigger-hover"
    ) {
      return;
    }
    set(internalActiveKey$, null);
    set(internalShareMenuOpen$, false);
    set(internalDownloadMenuOpen$, false);
    set(linkCopy.clear$);
    set(resetHoverCardSession$);
  },
);

export const setArtifactHoverCardSubmenuOpen$ = command(
  ({ set }, kind: HoverCardSubmenuKind, open: boolean): void => {
    if (kind === "share") {
      set(internalShareMenuOpen$, open);
    } else {
      set(internalDownloadMenuOpen$, open);
    }
  },
);

export const copyArtifactHoverCardLink$ = command(
  ({ set }, url: string, signal: AbortSignal) => {
    return set(linkCopy.copy$, url, signal);
  },
);
