import { artifactAccessContract } from "@okouai/api-contracts/client/artifact-access";
import { command, computed } from "ccstate";
import { createElement } from "react";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { i18n } from "../i18n/index.ts";
import { clerk$ } from "./auth.ts";
import { apiClient$ } from "./api-client.ts";
import { pathParams$ } from "./route.ts";
import { updatePage$ } from "./react-router.ts";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import { updateDocumentTitle$ } from "./document-title.ts";
import {
  createSharedArtifactPreview,
  createSharedArtifactViewerSignals,
  type SharedArtifactContent,
} from "./shared-artifact-page.ts";
import { SharedArtifactPage } from "../views/shared-artifact-page/shared-artifact-page.tsx";
import { getArtifactShareScope } from "./artifact-sharing.ts";
import { artifactPreviewDeletionScope } from "./artifact-deletion.ts";
import { artifactFavoriteScope } from "./artifact-favorites.ts";

const sharedArtifactViewer$ = computed((get) => {
  get(pathParams$);
  return createSharedArtifactViewerSignals();
});

const resolveSharedArtifact$ = command(
  async (
    { get },
    reference: string,
    signedIn: boolean,
    signal: AbortSignal,
  ): Promise<SharedArtifactContent | null> => {
    if (signedIn) {
      const result = await accept(
        get(apiClient$)(artifactReferencesContract).resolve({
          params: { reference },
          fetchOptions: { signal, cache: "no-store" },
        }),
        [200, 400, 401, 403, 404],
        signal,
      );
      if (result.status === 200) {
        return result.body;
      }
    }
    const result = await accept(
      get(apiClient$)(artifactReferencesContract, {
        getToken: () => {
          return Promise.resolve(null);
        },
      }).publicUrl({
        params: { reference },
        fetchOptions: { signal, cache: "no-store" },
      }),
      [200, 400, 404],
      signal,
    );
    if (result.status !== 200) {
      return null;
    }
    return {
      ...result.body.preview,
      url: result.body.url,
      expiresAt: result.body.expiresAt,
      editorArtifactId: result.body.editorArtifactId,
      sharedThreadSnapshot: result.body.sharedThreadSnapshot,
    };
  },
);

// This route owns access checks so signed-out visitors can preview public
// artifacts and choose when to sign in for unavailable ones.
export const setupSharedArtifact$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const requestedId = String(get(pathParams$)?.artifactShareId ?? "");
    const legacyId = uuid().safeParse(requestedId);
    const id = legacyId.success
      ? artifactReferencePath(legacyId.data).slice("/artifacts/".length)
      : requestedId;
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (!clerk.loaded) {
      return;
    }
    const content = await set(
      resolveSharedArtifact$,
      id,
      Boolean(clerk.user),
      signal,
    );
    if (
      clerk.user &&
      clerk.organization &&
      content?.editorArtifactId &&
      !content.sharedThreadSnapshot
    ) {
      await accept(
        get(apiClient$)(artifactAccessContract).visitEditorLink({
          params: { artifactId: content.editorArtifactId },
          body: undefined,
          fetchOptions: { signal },
        }),
        [200, 401, 403, 404],
        signal,
      );
      signal.throwIfAborted();
    }
    const referenceUrl = new URL(
      `/artifacts/${encodeURIComponent(id)}`,
      location.origin,
    );
    referenceUrl.hash = location.hash;
    const viewer = get(sharedArtifactViewer$);
    signal.addEventListener(
      "abort",
      () => {
        set(viewer.diagram.dispose$);
      },
      { once: true },
    );
    const artifact = content
      ? createSharedArtifactPreview(
          content,
          referenceUrl.href,
          viewer.diagram.open$,
        )
      : null;
    set(
      getArtifactShareScope("viewer").select$,
      artifact?.publicUrl === null && !artifact.sharedThreadSnapshot
        ? {
            url: referenceUrl.href,
            copyUrl: window.location.href,
            artifactShareIdentity$: artifact.preview.artifactShareIdentity$,
          }
        : null,
      signal,
    );
    set(
      artifactPreviewDeletionScope("page").select$,
      artifact && !artifact.sharedThreadSnapshot
        ? {
            artifactId: id,
            sourceKind: "reference",
          }
        : null,
      signal,
    );
    set(
      artifactFavoriteScope("page").select$,
      artifact && !artifact.sharedThreadSnapshot
        ? { url: referenceUrl.href }
        : null,
      signal,
    );
    set(
      updateDocumentTitle$,
      artifact?.filename ??
        i18n.t(($) => {
          return $.artifacts.title;
        }),
    );
    set(
      updatePage$,
      createElement(SharedArtifactPage, {
        key: id,
        artifact,
        viewer,
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
