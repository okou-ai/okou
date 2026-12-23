import { artifactIdPathParamsSchema } from "@okouai/api-contracts/validators/artifact-catalog";
import { computed } from "ccstate";
import { searchParams$ } from "../route.ts";

export function artifactIdFromCatalogSearchParams(params: URLSearchParams) {
  if (params.get("panel") !== "artifact") {
    return null;
  }
  const artifactId = params.get("artifactId");
  return artifactIdPathParamsSchema.safeParse({ artifactId }).success
    ? artifactId
    : null;
}
export const favoritePreview$ = computed((get) => {
  return get(searchParams$).get("artifactSource") === "favorite";
});
export const libraryArtifactId$ = computed((get) => {
  return !get(searchParams$).has("threadId")
    ? artifactIdFromCatalogSearchParams(get(searchParams$))
    : null;
});
export function threadArtifactId(threadId: string) {
  return computed((get) => {
    const params = get(searchParams$);
    return (params.get("threadId") ?? "") === threadId
      ? artifactIdFromCatalogSearchParams(params)
      : null;
  });
}
