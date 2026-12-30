import { fetchResource } from "../../lib/resource-fetch.ts";
import { openDB, type DBSchema } from "idb";
import type { ArtifactDirectory } from "@okouai/core/artifact-replay";
import type { ArtifactDirectoryRow } from "@okouai/api-contracts/contracts/artifact-sync";

interface CatalogDatabase extends DBSchema {
  artifacts: { key: string; value: ArtifactDirectoryRow };
  metadata: { key: string; value: number };
  artifactThumbnails: { key: string; value: Blob };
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
      db.createObjectStore("artifactThumbnails");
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
    return throughSeq === undefined
      ? undefined
      : { ...scope, throughSeq, rows };
  }
  async function save(
    previous: ArtifactDirectory | undefined,
    next: ArtifactDirectory,
  ) {
    const tx = (await open()).transaction(
      ["metadata", "artifacts", "artifactThumbnails"],
      "readwrite",
    );
    const meta = tx.objectStore("metadata");
    const rows = tx.objectStore("artifacts");
    const images = tx.objectStore("artifactThumbnails");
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
    const urls = new Set(
      next.rows.map((row) => {
        return row.artifact.thumbnail?.url;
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
    for (const { artifact } of previous?.rows ?? []) {
      if (artifact.thumbnail && !urls.has(artifact.thumbnail.url)) {
        writes.push(images.delete(artifact.thumbnail.url));
      }
    }
    await Promise.all([...writes, meta.put(next.throughSeq, "seq"), tx.done]);
    return next;
  }
  async function image(url: string) {
    return (await open()).get("artifactThumbnails", url);
  }
  async function saveImage(id: string, url: string, blob: Blob) {
    const tx = (await open()).transaction(
      ["artifacts", "artifactThumbnails"],
      "readwrite",
    );
    const current = await tx.objectStore("artifacts").get(id);
    if (current?.artifact.thumbnail?.url === url) {
      await Promise.all([
        tx.objectStore("artifactThumbnails").put(blob, url),
        tx.done,
      ]);
    } else {
      await tx.done;
    }
  }
  async function retire() {
    const db = await database;
    const tx = db.transaction(
      ["metadata", "artifacts", "artifactThumbnails"],
      "readwrite",
    );
    await Promise.all([
      tx.objectStore("metadata").clear(),
      tx.objectStore("artifacts").clear(),
      tx.objectStore("artifactThumbnails").clear(),
      tx.done,
    ]);
    db.close();
  }
  return {
    read,
    save,
    image,
    fetchImage(src: string) {
      return fetchResource(src, {}, signal);
    },
    saveImage,
    retire,
    async close() {
      (await database).close();
    },
  };
}
