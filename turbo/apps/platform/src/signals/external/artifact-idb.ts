import { openDB, type DBSchema } from "idb";
import type { ArtifactDirectory } from "@okouai/core/artifact-replay";
import type { ArtifactDirectoryRow } from "@okouai/api-contracts/contracts/artifact-sync";

// A single structured clone commits both the relationship map and its cursor.
// Keep the version-1 stores readable by already open directory-only tabs.
export interface FavoriteCheckpoint {
  readonly throughSeq: number;
  readonly rows: ReadonlyMap<string, string>;
}

interface CatalogDatabase extends DBSchema {
  artifacts: { key: string; value: ArtifactDirectoryRow };
  metadata: { key: string; value: number | FavoriteCheckpoint };
}

export function artifactCache(
  scope: { userId: string; orgId: string },
  signal: AbortSignal,
) {
  const name = "okou-artifacts-" + JSON.stringify([scope.userId, scope.orgId]);
  const database = openDB<CatalogDatabase>(name, 1, {
    upgrade(db) {
      db.createObjectStore("artifacts", { keyPath: "artifact.id" });
      db.createObjectStore("metadata");
    },
  });
  async function open() {
    const db = await database;
    if (signal.aborted) {
      db.close();
    }
    signal.throwIfAborted();
    return db;
  }
  async function read(): Promise<ArtifactDirectory | undefined> {
    const tx = (await open()).transaction(["metadata", "artifacts"]);
    const [throughSeq, rows] = await Promise.all([
      tx.objectStore("metadata").get("seq"),
      tx.objectStore("artifacts").getAll(),
      tx.done,
    ]);
    return typeof throughSeq !== "number"
      ? undefined
      : { ...scope, throughSeq, rows };
  }
  async function save(
    previous: ArtifactDirectory | undefined,
    next: ArtifactDirectory,
  ) {
    const tx = (await open()).transaction(
      ["metadata", "artifacts"],
      "readwrite",
    );
    // An abort can reject both the initial get and the transaction.
    const [saved] = await Promise.all([writeDirectory(), tx.done]);
    return saved;

    async function writeDirectory() {
      const meta = tx.objectStore("metadata");
      const rows = tx.objectStore("artifacts");
      const seq = await meta.get("seq");
      if (seq !== previous?.throughSeq) {
        // Another tab may already have advanced part or all of this suffix.
        if (typeof seq !== "number" || seq >= next.throughSeq) {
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
      await Promise.all([...writes, meta.put(next.throughSeq, "seq")]);
      return next;
    }
  }
  async function readFavorites() {
    const tx = (await open()).transaction("metadata");
    const [saved] = await Promise.all([tx.store.get("favorites"), tx.done]);
    return typeof saved === "object" ? saved : undefined;
  }
  async function saveFavorites(
    previous: FavoriteCheckpoint | null | undefined,
    next: FavoriteCheckpoint | null,
  ) {
    const tx = (await open()).transaction("metadata", "readwrite");
    const [result] = await Promise.all([writeFavorites(), tx.done]);
    return result;

    async function writeFavorites() {
      const saved = await tx.store.get("favorites");
      const latest = typeof saved === "object" ? saved : undefined;
      if (
        latest?.throughSeq !== previous?.throughSeq &&
        (!latest || !next || latest.throughSeq >= next.throughSeq)
      ) {
        return latest;
      }
      // A pre-stream server cannot maintain a saved cursor across rollback.
      if (next) {
        await tx.store.put(next, "favorites");
      } else {
        await tx.store.delete("favorites");
      }
      return next;
    }
  }
  async function retire() {
    const db = await database;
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
    readFavorites,
    saveFavorites,
    retire,
    async close() {
      (await database).close();
    },
  };
}
