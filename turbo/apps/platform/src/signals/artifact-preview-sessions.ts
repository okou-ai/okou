import { timeout } from "signal-timers";
import { authenticatedWebFile } from "../lib/message-url.ts";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { command, state } from "ccstate";
import { resetSignal } from "./utils.ts";
import {
  getArtifactShareScope,
  isShareableArtifactReference,
  type ArtifactShareSource,
} from "./artifact-sharing.ts";
import { getHostedSiteShareScope } from "./hosted-site-sharing.ts";
import { isHostedSiteUrl } from "./chat-page/parse-body-blocks.ts";
import {
  artifactFavoriteScope,
  type ArtifactFavoriteSource,
} from "./artifact-favorites.ts";

const resetDesktopShare$ = resetSignal();
const desktopShareRequest$ = state<{ url: string; signal: AbortSignal } | null>(
  null,
);

function sameSharedFile(url: string, source: string) {
  if (url === source) {
    return true;
  }
  const file = authenticatedWebFile(url);
  if (file) {
    return file.id === authenticatedWebFile(source)?.id;
  }
  const ref = parseArtifactReference(url, location.origin);
  return (
    !!ref && ref.hash === parseArtifactReference(source, location.origin)?.hash
  );
}

// A sidebar selection resolves its file asynchronously. Only that same
// file can consume the request, while the originating chat is still mounted.
export const previewAndShareDesktopFile$ = command(
  async (
    { get, set },
    url: string,
    preview: (() => unknown) | undefined,
    signal: AbortSignal,
  ) => {
    // Sharing uses the saved preview mode. Only an explicit preview choice
    // should change the member's preference.
    await preview?.();
    signal.throwIfAborted();
    const sidebar = getArtifactShareScope("sidebar");
    const pending = set(resetDesktopShare$, signal);
    for (const scope of [getArtifactShareScope("dialog"), sidebar]) {
      const source = get(scope.view$)?.source;
      if (source && sameSharedFile(url, source.url)) {
        set(scope.session.show$);
        return;
      }
    }
    const request = { url, signal };
    set(desktopShareRequest$, request);
    const clear = () => {
      if (get(desktopShareRequest$) === request) {
        set(desktopShareRequest$, null);
      }
    };
    pending.addEventListener("abort", clear, { once: true });
    timeout(
      () => {
        set(resetDesktopShare$);
      },
      10_000,
      { signal: pending },
    );
  },
);

interface ArtifactPreviewSelection extends ArtifactShareSource {
  readonly shareAvailable?: boolean;
  readonly managementAvailable?: boolean;
  readonly favoriteTarget?: ArtifactFavoriteSource;
}

function sameShareSource(
  current: ArtifactShareSource | undefined,
  source: ArtifactShareSource,
) {
  return (
    current?.url === source.url &&
    current.artifactId === source.artifactId &&
    current.fileId === source.fileId &&
    current.artifactShareIdentity$ === source.artifactShareIdentity$
  );
}

const selectArtifactPreviewFavorite$ = command(
  (
    { get, set },
    surface: "dialog" | "sidebar",
    source: ArtifactPreviewSelection,
    signal: AbortSignal,
  ) => {
    const favorites = artifactFavoriteScope(surface);
    const favoriteSource =
      source.favoriteTarget ??
      (source.shareAvailable !== false ? { url: source.url } : null);
    const currentFavorite = get(favorites.source$);
    const sameFavorite =
      favoriteSource &&
      currentFavorite &&
      ("artifactId" in favoriteSource && "artifactId" in currentFavorite
        ? favoriteSource.artifactId === currentFavorite.artifactId
        : "url" in favoriteSource &&
          "url" in currentFavorite &&
          favoriteSource.url === currentFavorite.url);
    if (!sameFavorite && (favoriteSource || currentFavorite)) {
      set(favorites.select$, favoriteSource, signal);
    }
  },
);

/** Opening resets the preview owner first; publication updates keep unchanged sessions. */
export const selectArtifactPreviewSessions$ = command(
  (
    { get, set },
    surface: "dialog" | "sidebar",
    source: ArtifactPreviewSelection,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(selectArtifactPreviewFavorite$, surface, source, signal);
    const managementAvailable = source.managementAvailable !== false;
    const site = getHostedSiteShareScope(surface);
    const siteSession = get(site.session$);
    if (
      siteSession?.sourceUrl !== (managementAvailable ? source.url : "") &&
      (siteSession || (managementAvailable && isHostedSiteUrl(source.url)))
    ) {
      set(
        site.select$,
        {
          url: managementAvailable ? source.url : "",
          ...(source.artifactId ? { artifactId: source.artifactId } : {}),
        },
        signal,
      );
    }
    const sharing = getArtifactShareScope(surface);
    const currentShare = get(sharing.view$)?.source;
    const shareable =
      managementAvailable &&
      source.shareAvailable !== false &&
      isShareableArtifactReference(source.url);
    if (shareable) {
      if (!sameShareSource(currentShare, source)) {
        set(
          sharing.select$,
          {
            url: source.url,
            artifactId: source.artifactId,
            fileId: source.fileId,
            artifactShareIdentity$: source.artifactShareIdentity$,
          },
          signal,
        );
      }
    } else if (currentShare) {
      set(sharing.select$, null, signal);
    }
    if (surface === "sidebar") {
      const requested = get(desktopShareRequest$);
      if (requested) {
        set(resetDesktopShare$);
        if (
          shareable &&
          !requested.signal.aborted &&
          sameSharedFile(requested.url, source.url)
        ) {
          set(sharing.session.show$);
        }
      }
    }
  },
);
