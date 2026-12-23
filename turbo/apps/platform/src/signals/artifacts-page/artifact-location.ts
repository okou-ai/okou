import { artifactIdPathParamsSchema } from "@okouai/api-contracts/validators/artifact-catalog";
import { computed } from "ccstate";
import { searchParams$, pathParams$, pathname$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
export function artifactIdFromCatalogSearchParams(params: URLSearchParams) {
  if (params.get("panel") !== "artifact") {
    return null;
  }
  const artifactId = params.get("artifactId");
  return artifactIdPathParamsSchema.safeParse({ artifactId }).success
    ? artifactId
    : null;
}
export const libraryArtifactId$ = computed((get) => {
  return get(pathname$) === ROUTES.artifacts
    ? artifactIdFromCatalogSearchParams(get(searchParams$))
    : null;
});
export function threadArtifactId(threadId: string) {
  return computed((get) => {
    const params = get(searchParams$);
    return (params.get("threadId") ?? get(pathParams$)?.threadId) === threadId
      ? artifactIdFromCatalogSearchParams(params)
      : null;
  });
}
