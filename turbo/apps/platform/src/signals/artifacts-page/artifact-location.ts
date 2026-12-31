import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import { uuid } from "zod";
import { panelSearchParams$, pathParams$ } from "../route.ts";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { artifactIdPathParamsSchema } from "@okouai/api-contracts/validators/artifact-catalog";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { computed } from "ccstate";
import { classifyChatAttachment } from "../chat-page/parse-body-blocks.ts";

export function artifactIdFromCatalogSearchParams(params: URLSearchParams) {
  if (params.get("pnl_type") !== "artifact") {
    return null;
  }
  const artifactId = params.get("pnl_artifactId");
  return artifactIdPathParamsSchema.safeParse({ artifactId }).success
    ? artifactId
    : null;
}
/** What a list already knows about a file, so its preview opens in place. */
export function artifactPreviewKind(artifact: ArtifactSummary) {
  return artifact.kind === "image" ||
    (artifact.kind === "file" &&
      classifyChatAttachment({ filename: artifact.title }) === "image")
    ? "image"
    : undefined;
}
// Images can open in a dialog. The link names the kind because the panel has
// to pick its surface before the file's details arrive.
export const imagePreviewRequested$ = computed((get) => {
  const params = get(panelSearchParams$);
  const type = params.get("pnl_type");
  return (
    (type === "artifact" || type === "attachment") &&
    params.get("pnl_previewKind") === "image"
  );
});
export const favoritePreview$ = computed((get) => {
  return get(panelSearchParams$).get("pnl_artifactSource") === "favorite";
});
export const fromArtifactsPanel$ = computed((get) => {
  return (
    get(workspaceModeEnabled$) &&
    get(panelSearchParams$).get("pnl_artifactSource") === "panel"
  );
});
export const libraryArtifactId$ = computed((get) => {
  return !get(panelSearchParams$).has("pnl_threadId")
    ? artifactIdFromCatalogSearchParams(get(panelSearchParams$))
    : null;
});
export function threadArtifactId(threadId: string) {
  return computed((get) => {
    const params = get(panelSearchParams$);
    return (params.get("pnl_threadId") ?? "") === threadId
      ? artifactIdFromCatalogSearchParams(params)
      : null;
  });
}

export const sharedArtifactReference$ = computed((get) => {
  const requestedId = String(get(pathParams$)?.artifactShareId ?? "");
  const legacyId = uuid().safeParse(requestedId);
  return legacyId.success
    ? artifactReferencePath(legacyId.data).slice("/artifacts/".length)
    : requestedId;
});
