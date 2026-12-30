import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";

import { ArtifactLibraryPage } from "../../views/artifacts-page/artifact-library-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { artifactFavoritesEnabled$ } from "../artifact-favorites.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { closeLightboxImmediately$ } from "../okou-page/attachment-chips.ts";
import { historyState$, searchParams$ } from "../route.ts";
import {
  artifactCatalogScrollTargetFromHistoryState,
  cancelArtifactCatalogQuery$,
  initializeArtifactCatalogQueryFromRoute$,
  loadThroughArtifactCatalog$,
  reloadArtifactCatalog$,
} from "./artifact-catalog-signals.ts";

import { libraryArtifactId$ } from "./artifact-location.ts";

export const setupArtifactsPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const sessionKey = get(authenticatedSessionKey$);
    signal.addEventListener(
      "abort",
      () => {
        const changedSession = get(authenticatedSessionKey$) !== sessionKey;
        set(cancelArtifactCatalogQuery$);
        if (changedSession) {
          set(closeLightboxImmediately$);
          // Retire the previous rows even while the next route awaits its guards.
          set(updatePage$, null, "sidebar");
        }
      },
      { once: true },
    );
    const favoritesEnabled = await get(artifactFavoritesEnabled$);
    signal.throwIfAborted();
    const routeSearchParams = new URLSearchParams(get(searchParams$));
    const artifactId = get(libraryArtifactId$);
    // Each visit installs its route-owned query and starts fresh paging.
    set(
      initializeArtifactCatalogQueryFromRoute$,
      routeSearchParams,
      favoritesEnabled,
      signal,
    );
    // The Library spans all chats, so every member artifact change affects its list.
    if (!get(workspaceModeEnabled$)) {
      set(
        setAblyInvalidationLoop$,
        {
          scope: "member",
          topic: artifactChangedTopic,
          invalidations: [reloadArtifactCatalog$],
        },
        signal,
      );
    }
    if (!artifactId) {
      set(closeLightboxImmediately$);
    }
    const scrollToArtifactId =
      artifactId ??
      artifactCatalogScrollTargetFromHistoryState(get(historyState$));
    set(
      updatePage$,
      createElement(ArtifactLibraryPage, {
        key: sessionKey,
        scrollTargetId: scrollToArtifactId,
      }),
      "sidebar",
    );
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.artifacts.title;
      }),
    );
    await set(hideAppSkeleton$, signal);

    if (scrollToArtifactId) {
      await set(loadThroughArtifactCatalog$, scrollToArtifactId, signal);
    }
  },
);
