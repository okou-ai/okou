import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { artifactCatalogRoutes } from "../../artifact-catalog";

export interface PersonalArtifactFilter {
  readonly kind?: ArtifactSummary["kind"];
  readonly chatThreadId?: string;
}

// Publication tests locate their output in the same owned snapshot as the clients.
export async function readPersonalArtifacts(
  context: TestContext,
  headers: { readonly authorization?: string },
  filter: PersonalArtifactFilter = {},
) {
  const api = setupApp({ context, routes: artifactCatalogRoutes })(
    artifactSyncContract,
  );
  const { body } = await accept(api.read({ headers, query: {} }), [200]);
  if (!body.reset || body.more) {
    throw new Error("Expected a complete personal snapshot");
  }
  return {
    artifacts: body.upserts
      .filter(({ threadId, artifact }) => {
        return (
          (!filter.kind || artifact.kind === filter.kind) &&
          (!filter.chatThreadId || filter.chatThreadId === threadId)
        );
      })
      .map(({ artifact }) => {
        return artifact;
      }),
  };
}
