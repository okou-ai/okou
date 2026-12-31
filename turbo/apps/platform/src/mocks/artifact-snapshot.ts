import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import type { TestContext } from "../signals/__tests__/test-helpers.ts";
import {
  artifactSyncContract,
  type ArtifactSyncPage,
} from "@okouai/api-contracts/contracts/artifact-sync";
import { mockedClerk } from "../__tests__/mock-auth.ts";

export function artifactSnapshot(
  artifacts: readonly ArtifactSummary[],
  threadId: string | null = null,
  favoriteIds: readonly string[] = [],
): ArtifactSyncPage {
  const userId = mockedClerk.user?.id;
  const orgId = mockedClerk.organization?.id;
  if (!userId || !orgId) {
    throw new Error("Artifact sync requires a signed-in member");
  }
  return {
    userId,
    orgId,
    reset: true,
    throughSeq: artifacts.length,
    more: false,
    upserts: artifacts.map((artifact) => {
      return { artifact, threadId: artifact.sourceChatThread?.id ?? threadId };
    }),
    deletes: [],
    favorites: {
      reset: true,
      throughSeq: favoriteIds.length,
      more: false,
      upserts: favoriteIds.map((artifactId) => {
        return { artifactId, createdAt: "2026-11-27T12:00:00.000000Z" };
      }),
      deletes: [],
    },
  };
}

// A static directory returns a checkpoint once and empty deltas on reconnect.
export function serveArtifactDirectory(
  context: TestContext,
  artifacts: readonly ArtifactSummary[],
  threadId: string | null = null,
  favoriteIds: readonly string[] = [],
) {
  context.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
    const page = artifactSnapshot(artifacts, threadId, favoriteIds);
    if (query.favoritesSince === page.favorites?.throughSeq && page.favorites) {
      page.favorites = { ...page.favorites, reset: false, upserts: [] };
    }
    if (Number(query.since) === page.throughSeq) {
      return respond(200, { ...page, reset: false, upserts: [] });
    }
    return respond(200, page);
  });
}
