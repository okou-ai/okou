import { updatePanelParams$, detachedNavigateTo$ } from "./route.ts";
import { command } from "ccstate";
import {
  artifactPreviewDeletionScope,
  type ArtifactDeletionSession,
} from "./artifact-deletion.ts";
import { artifactCatalogRowDeletionScope } from "./artifacts-page/artifact-catalog-row-actions.ts";
import { libraryArtifactId$ } from "./artifacts-page/artifact-location.ts";
import { closeArtifactCatalogPreview$ } from "./artifacts-page/artifact-catalog-signals.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-page/chat-thread-pane-state.ts";
import { closeDeletedThreadArtifact$ } from "./chat-page/panel-coordinator.ts";
import { closeLightboxWithDialogExit$ } from "./okou-page/attachment-chips.ts";

/**
 * The preview surface an artifact is deleted from. The deletion command
 * derives the surface's own completion from it, so a view describes where it
 * is instead of passing what happens after the deletion.
 */
export type ArtifactDeletionOrigin =
  /** A message gallery on any workspace page. */
  | { readonly kind: "image-panel" }
  /** The standalone artifact page, which returns to the catalog. */
  | { readonly kind: "artifact-page" }
  /** The lightbox preview dialog. */
  | { readonly kind: "preview-dialog" }
  /** The artifacts page sidebar. */
  | { readonly kind: "catalog-sidebar" }
  /** The sidebar of the chat thread with this id. */
  | { readonly kind: "thread-sidebar"; readonly threadId: string };

export type ArtifactDeletionConfirmationOrigin =
  ArtifactDeletionOrigin | { readonly kind: "catalog-row" };

export function artifactDeletionSurface(
  origin: ArtifactDeletionOrigin,
): "dialog" | "sidebar" | "page" {
  switch (origin.kind) {
    case "artifact-page": {
      return "page";
    }
    case "preview-dialog": {
      return "dialog";
    }
    case "image-panel":
    case "catalog-sidebar":
    case "thread-sidebar": {
      return "sidebar";
    }
  }
}

function artifactDeletionSession(origin: ArtifactDeletionConfirmationOrigin) {
  return origin.kind === "catalog-row"
    ? artifactCatalogRowDeletionScope.session$
    : artifactPreviewDeletionScope(artifactDeletionSurface(origin)).session$;
}

export const closeArtifactDeletion$ = command(
  (
    { get, set },
    origin: ArtifactDeletionConfirmationOrigin,
    session: ArtifactDeletionSession,
  ) => {
    if (get(artifactDeletionSession(origin)) !== session) {
      return;
    }
    set(session.close$);
    if (origin.kind === "catalog-row") {
      set(artifactCatalogRowDeletionScope.dismiss$);
    }
  },
);

/** Deletes the surface's pending artifact, then leaves that surface. */
export const confirmArtifactDeletion$ = command(
  async (
    { get, set },
    origin: ArtifactDeletionConfirmationOrigin,
    session: ArtifactDeletionSession,
    surfaceSignal: AbortSignal,
    signal: AbortSignal,
  ): Promise<void> => {
    if (get(artifactDeletionSession(origin)) !== session) {
      return;
    }
    const target = get(session.target$);
    await set(
      session.confirm$,
      () => {
        if (get(artifactDeletionSession(origin)) !== session) {
          return;
        }
        switch (origin.kind) {
          case "catalog-row": {
            set(artifactCatalogRowDeletionScope.dismiss$);
            if (target?.id === get(libraryArtifactId$)) {
              set(closeArtifactCatalogPreview$, surfaceSignal);
            }
            return;
          }
          case "image-panel": {
            set(updatePanelParams$, new URLSearchParams());
            return;
          }
          case "artifact-page": {
            set(detachedNavigateTo$, "/artifacts");
            return;
          }
          case "preview-dialog": {
            // The preview may belong to a chat that outlives this page.
            set(closeLightboxWithDialogExit$, surfaceSignal);
            return;
          }
          case "catalog-sidebar": {
            set(closeArtifactCatalogPreview$, surfaceSignal);
            return;
          }
          case "thread-sidebar": {
            const thread = [
              get(currentLeftThread$),
              get(currentRightThread$),
            ].find((candidate) => {
              return candidate?.threadId === origin.threadId;
            });
            if (thread && !surfaceSignal.aborted) {
              // Closing the preview ends the deletion's view, not its chat.
              set(closeDeletedThreadArtifact$, thread, surfaceSignal);
            } else {
              set(updatePanelParams$, new URLSearchParams());
            }
            return;
          }
        }
      },
      signal,
    );
  },
);
