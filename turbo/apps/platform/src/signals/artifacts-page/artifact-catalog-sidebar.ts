import { command, computed, state } from "ccstate";
import { createArtifactDiagramPreviewSignals } from "../artifact-diagram-preview.ts";
import { createZoomableImageCanvasSignals } from "../zoomable-image-canvas.ts";
import { detach, Reason, resetSignal } from "../utils.ts";
import { refreshWorkspaceLayout$ } from "../chat-page/workspace-layout.ts";
import {
  createCatalogArtifactPreviewSignals,
  createCatalogPreviewSessionsRefresh$,
} from "./artifact-catalog-preview.ts";
import {
  createCatalogSelectionSignals,
  libraryDetailRequest,
  type LibraryDetailRequest,
} from "./create-artifact-catalog-signals.ts";

import { favoritePreview$, libraryArtifactId$ } from "./artifact-location.ts";
/** The org-wide catalog owns a preview without inventing a chat thread. */
export function createArtifactCatalogSidebarSignals() {
  const session$ = state<{ id: string; ownerSignal: AbortSignal } | null>(null);
  const internalFullscreen$ = state(false);
  const resetOpenSignal$ = resetSignal();
  const imageCanvas = createZoomableImageCanvasSignals();
  const diagram = createArtifactDiagramPreviewSignals();
  const detailRequest$ = state<LibraryDetailRequest | null>(null);
  const readOwner$ = command(({ get }) => {
    const session = get(session$);
    return session?.id === get(libraryArtifactId$)
      ? session.ownerSignal
      : undefined;
  });
  const catalog = createCatalogSelectionSignals(libraryArtifactId$, {
    reloadVersion$: state(0),
    detailRequest$,
  });
  const preview = createCatalogArtifactPreviewSignals(catalog, diagram.open$);
  const refreshPreviewSessions$ = createCatalogPreviewSessionsRefresh$(
    catalog,
    readOwner$,
  );

  const close$ = command(({ set }, signal: AbortSignal) => {
    // Reopening replaces a pending dismissal before its paint can commit.
    const dismissal = set(resetOpenSignal$, signal);
    set(session$, null);
    set(detailRequest$, null);
    set(internalFullscreen$, false);

    set(imageCanvas.reset$);
    set(diagram.dispose$);
    if (!dismissal.aborted) {
      detach(
        set(refreshWorkspaceLayout$, dismissal),
        Reason.DomCallback,
        "catalog sidebar dismissal",
      );
    }
  });

  return {
    reload$: catalog.reloadSelectedArtifactDetail$,
    open$: computed((get) => {
      return get(libraryArtifactId$) !== null;
    }),
    openArtifact$: command(
      async ({ get, set }, artifactId: string, signal: AbortSignal) => {
        signal.throwIfAborted();
        const openSignal = set(resetOpenSignal$, signal);
        set(diagram.dispose$);
        openSignal.addEventListener(
          "abort",
          () => {
            set(diagram.dispose$);
          },
          { once: true },
        );
        set(imageCanvas.reset$);

        set(session$, { id: artifactId, ownerSignal: openSignal });
        const favorite = get(favoritePreview$);
        set(detailRequest$, () => {
          return libraryDetailRequest(favorite, openSignal);
        });
        const detail = await get(catalog.selectedArtifactDetail$);
        signal.throwIfAborted();
        openSignal.throwIfAborted();
        if (!detail) {
          return;
        }
        if (detail.kind === "shared-thread") {
          window.location.assign(
            `/share/threads/${encodeURIComponent(detail.sharedThread.id)}`,
          );
          return;
        }
        await set(refreshPreviewSessions$, openSignal);
        signal.throwIfAborted();
        openSignal.throwIfAborted();
        const selectedPreview = await set(
          catalog.ensureSelectedArtifactPreview$,
          artifactId,
          openSignal,
        );
        signal.throwIfAborted();
        openSignal.throwIfAborted();
        if (selectedPreview) {
          await set(
            selectedPreview.refreshOnOpen$,
            preview.contentReady$,
            openSignal,
          );
          signal.throwIfAborted();
          openSignal.throwIfAborted();
        }
        await set(refreshWorkspaceLayout$, openSignal);
      },
    ),
    close$,
    refreshPreviewSessions$,
    fullscreen$: computed((get) => {
      return get(internalFullscreen$);
    }),
    toggleFullscreen$: command(async ({ set }, signal: AbortSignal) => {
      signal.throwIfAborted();
      set(imageCanvas.reset$);
      set(internalFullscreen$, (fullscreen) => {
        return !fullscreen;
      });
      await set(refreshWorkspaceLayout$, signal);
    }),
    detail$: catalog.selectedArtifactDetail$,
    imageCanvas,
    diagram,
    preview,
  };
}
