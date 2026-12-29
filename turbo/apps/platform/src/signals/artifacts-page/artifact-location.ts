import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import { uuid } from "zod";
import { panelSearchParams$, pathParams$ } from "../route.ts";
import { workspacePanelToggleEnabled$ } from "../external/feature-switch.ts";
import { artifactIdPathParamsSchema } from "@okouai/api-contracts/validators/artifact-catalog";
import { computed } from "ccstate";

export function artifactIdFromCatalogSearchParams(params: URLSearchParams) {
  if (params.get("pnl_type") !== "artifact") {
    return null;
  }
  const artifactId = params.get("pnl_artifactId");
  return artifactIdPathParamsSchema.safeParse({ artifactId }).success
    ? artifactId
    : null;
}
export const favoritePreview$ = computed((get) => {
  return get(panelSearchParams$).get("pnl_artifactSource") === "favorite";
});
export const fromArtifactsPanel$ = computed((get) => {
  return (
    get(workspacePanelToggleEnabled$) &&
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
