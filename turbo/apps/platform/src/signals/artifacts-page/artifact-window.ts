import { artifactTitles$ } from "./owned-artifacts.ts";
import { artifactDisplayTitle } from "../../views/okou-page/artifact-display.ts";
import {
  artifactReferencePath,
  parseArtifactReference,
} from "@okouai/api-contracts/validators/artifact-references";
import { command, computed } from "ccstate";
import { createElement } from "react";
import { uuid } from "zod";
import { NotFoundPage } from "../../views/not-found-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { apiClient$ } from "../api-client.ts";
import {
  imageLocation$,
  readGallery$,
  type ImageLocation,
} from "../chat-page/image-panel.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { ROUTES } from "../route-paths.ts";
import { panelSearchParams$ } from "../route.ts";
import { artifactCatalogSidebar } from "./artifact-catalog-instance.ts";
import { artifactIdFromCatalogSearchParams } from "./artifact-location.ts";
import { readCatalogDetail } from "./create-artifact-catalog-signals.ts";

export function fileWindowPath(id: string) {
  return uuid().safeParse(id).success ? artifactReferencePath(id) : undefined;
}

export function imageWindowPath(image: ImageLocation) {
  return (
    ROUTES.artifactWindow +
    "?" +
    panelParams({ type: "image", ...image }).toString()
  );
}

// Only carry the selected identity into the new window. A private grant, the
// surrounding page, and the original panel's lifetime all stay behind.
export const artifactWindowHref$ = computed((get) => {
  const params = get(panelSearchParams$);
  const image = get(imageLocation$);
  const attachmentId = image?.imageId ?? params.get("pnl_attachmentId");
  if (attachmentId?.startsWith("ref:")) {
    const path = "/artifacts/" + attachmentId.slice(4);
    return parseArtifactReference(path) ? path : undefined;
  }
  if (attachmentId?.startsWith("file:")) {
    const path = fileWindowPath(attachmentId.slice(5));
    if (path) {
      return path;
    }
  }
  if (image) {
    return imageWindowPath(image);
  }
  const artifactId = artifactIdFromCatalogSearchParams(params);
  if (!artifactId) {
    return undefined;
  }
  const destination = panelParams({
    type: "artifact",
    artifactId,
    threadId: params.get("pnl_threadId") ?? undefined,
    artifactSource:
      params.get("pnl_artifactSource") === "favorite" ? "favorite" : undefined,
  });
  return ROUTES.artifactWindow + "?" + destination.toString();
});

// The catalog ID is not the file ID. Resolve the same authorized selection in
// the destination so closing or replacing the opener cannot cancel the click.
export const setupArtifactWindow$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const params = get(panelSearchParams$);
    const artifactId = artifactIdFromCatalogSearchParams(params);
    const image = get(imageLocation$);
    if (artifactId) {
      const threadId = params.get("pnl_threadId");
      const detail = threadId
        ? await readCatalogDetail(get(apiClient$), artifactId, threadId)
        : await get(artifactCatalogSidebar.detail$);
      signal.throwIfAborted();
      if (detail) {
        const address =
          "file" in detail
            ? artifactReferencePath(detail.file.id, detail.file.filename)
            : detail.kind === "shared-thread"
              ? "/share/threads/" + encodeURIComponent(detail.sharedThread.id)
              : detail.site.url;
        const url = new URL(address, location.origin);
        if (
          (url.protocol === "https:" || url.origin === location.origin) &&
          !url.username &&
          !url.password
        ) {
          window.location.replace(url.href);
          return;
        }
      }
    } else if (image) {
      // Legacy galleries use opaque message-local keys. Keep the resolved
      // resource in an image element, never in browser history.
      const images = await set(readGallery$, image, signal);
      const entry = images.find((item) => {
        return item.id === image.imageId;
      });
      if (entry) {
        const src = await get(entry.ref.imageUrl$);
        signal.throwIfAborted();
        const info = await get(entry.ref.presignedToken$);
        signal.throwIfAborted();
        const title = artifactDisplayTitle(
          get(artifactTitles$),
          entry.ref,
          info ?? undefined,
        );
        set(updateDocumentTitle$, title);
        set(
          updatePage$,
          createElement("img", {
            src,
            alt: title,
            className: "size-full object-contain",
          }),
        );
        await set(hideAppSkeleton$, signal);
        return;
      }
    }
    signal.throwIfAborted();
    set(updatePage$, createElement(NotFoundPage));
    await set(hideAppSkeleton$, signal);
  },
);
