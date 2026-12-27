import { command } from "ccstate";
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
  },
);
