import { openDB, type DBSchema } from "idb";
import type { ArtifactDirectory } from "@okouai/core/artifact-replay";
import type { ArtifactDirectoryRow } from "@okouai/api-contracts/contracts/artifact-sync";

interface CatalogDatabase extends DBSchema {
  artifacts: { key: string; value: ArtifactDirectoryRow };
  metadata: { key: string; value: number };
}

export async function openArtifactCache(
  scope: { userId: string; orgId: string },
  signal: AbortSignal,
) {
  const name = "okou-artifacts-" + JSON.stringify([scope.userId, scope.orgId]);
  const db = await openDB<CatalogDatabase>(name, 1, {
    upgrade(db) {
      db.createObjectStore("artifacts", { keyPath: "artifact.id" });
      db.createObjectStore("metadata");
    },
  });
  if (signal.aborted) {
    db.close();
    signal.throwIfAborted();
  }
  async function read(): Promise<ArtifactDirectory | undefined> {
    signal.throwIfAborted();
    const tx = db.transaction(["metadata", "artifacts"]);
    const [throughSeq, rows] = await Promise.all([
      tx.objectStore("metadata").get("seq"),
      tx.objectStore("artifacts").getAll(),
      tx.done,
    ]);
    return throughSeq === undefined
      ? undefined
      : { ...scope, throughSeq, rows };
  }
  async function save(
    previous: ArtifactDirectory | undefined,
    next: ArtifactDirectory,
  ) {
    signal.throwIfAborted();
    const tx = db.transaction(["metadata", "artifacts"], "readwrite");
    const meta = tx.objectStore("metadata");
    const rows = tx.objectStore("artifacts");
    const seq = await meta.get("seq");
    if (seq !== previous?.throughSeq) {
      // Another tab may already have advanced part or all of this suffix.
      if (seq === undefined || seq >= next.throughSeq) {
        await tx.done;
        return read();
      }
      previous = { ...scope, throughSeq: seq, rows: await rows.getAll() };
    }
    const before = new Map(
      previous?.rows.map((row) => {
        return [row.artifact.id, row];
      }),
    );
    const writes: Promise<unknown>[] = [];
    if (!previous) {
      writes.push(rows.clear());
    }
    for (const row of next.rows) {
      if (before.get(row.artifact.id) !== row) {
        writes.push(rows.put(row));
      }
      before.delete(row.artifact.id);
    }
    for (const id of before.keys()) {
      writes.push(rows.delete(id));
    }
    await Promise.all([...writes, meta.put(next.throughSeq, "seq"), tx.done]);
    return next;
  }
  async function retire() {
    const tx = db.transaction(["metadata", "artifacts"], "readwrite");
    await Promise.all([
      tx.objectStore("metadata").clear(),
      tx.objectStore("artifacts").clear(),
      tx.done,
    ]);
    db.close();
  }
  return {
    read,
    save,
    retire,
    close() {
      db.close();
    },
  };
}
