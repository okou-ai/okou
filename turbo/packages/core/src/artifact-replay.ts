import type {
  ArtifactDirectoryRow,
  ArtifactSyncPage,
} from "@okouai/api-contracts/contracts/artifact-sync";

export interface ArtifactDirectory {
  userId: string;
  orgId: string;
  throughSeq: number;
  rows: ArtifactDirectoryRow[];
}

// Only confirmed, complete pages can advance a checkpoint. A page is a
// disjoint set of last writes, so its order does not affect replay.
export function replayArtifactPage(
  scope: { userId: string; orgId: string },
  current: ArtifactDirectory | undefined,
  page: ArtifactSyncPage,
): ArtifactDirectory {
  if (
    page.userId !== scope.userId ||
    page.orgId !== scope.orgId ||
    (current &&
      (current.userId !== scope.userId || current.orgId !== scope.orgId))
  ) {
    throw new Error("Artifact sync scope changed");
  }
  if (!page.reset) {
    if (!current || page.throughSeq < current.throughSeq) {
      throw new Error("Invalid artifact cursor");
    }
    if (page.throughSeq === current.throughSeq) {
      if (page.more || page.upserts.length || page.deletes.length) {
        throw new Error("Invalid artifact cursor");
      }
      // A favorite can advance while every directory row stays unchanged.
      return current;
    }
  }
  const rows = new Map(
    (page.reset ? [] : (current?.rows ?? [])).map((row) => {
      return [row.artifact.id, row];
    }),
  );
  for (const id of page.deletes) rows.delete(id);
  for (const row of page.upserts) rows.set(row.artifact.id, row);
  return {
    userId: scope.userId,
    orgId: scope.orgId,
    throughSeq: page.throughSeq,
    rows: [...rows.values()],
  };
}
