import { openDB, type DBSchema } from "idb";
import type { ConnectorSyncPage } from "@okouai/api-contracts/contracts/connector-sync";

type Owner = Pick<ConnectorSyncPage, "userId" | "orgId">;
interface DirectoryDatabase extends DBSchema {
  members: { key: string; value: ConnectorSyncPage };
}

interface Stream<Row> {
  throughSeq: number;
  reset: boolean;
  deletes: string[];
  upserts: Row[];
}

function mergeStream<Row extends { id: string }>(
  base: Stream<Row> | undefined,
  current: Stream<Row> | undefined,
  page: Stream<Row>,
): Stream<Row> {
  if (
    current &&
    current.throughSeq >= page.throughSeq &&
    !(page.reset && base?.throughSeq === current.throughSeq)
  ) {
    return current;
  }
  if (page.reset) {
    return page;
  }
  if (!base || page.throughSeq < base.throughSeq) {
    throw new Error("Invalid connector directory cursor");
  }
  // A delta covers the full suffix of the requested snapshot. Disk may
  // already have been retired or replaced by another tab during the request.
  const rows = new Map(
    base.upserts.map((row) => {
      return [row.id, row];
    }),
  );
  for (const id of page.deletes) {
    rows.delete(id);
  }
  for (const row of page.upserts) {
    rows.set(row.id, row);
  }
  return {
    throughSeq: page.throughSeq,
    reset: true,
    deletes: [],
    upserts: [...rows.values()],
  };
}

export async function connectorCache(owner: Owner, signal: AbortSignal) {
  const key = JSON.stringify([owner.userId, owner.orgId]);
  const db = await openDB<DirectoryDatabase>("okou-member-connectors", 1, {
    upgrade(db) {
      db.createObjectStore("members");
    },
  });
  function verify(page: ConnectorSyncPage) {
    if (page.userId !== owner.userId || page.orgId !== owner.orgId) {
      throw new Error("Connector directory owner changed");
    }
  }
  // A request can fail before the transaction aborts, and a commit can
  // fail after the request succeeds. Neither cancels the member session.
  async function complete<T>(request: Promise<T>, done: Promise<void>) {
    const [result, commit] = await Promise.allSettled([request, done]);
    signal.throwIfAborted();
    if (result.status === "rejected") {
      throw new Error("Connector cache request failed", {
        cause: result.reason,
      });
    }
    if (commit.status === "rejected") {
      throw new Error("Connector cache transaction failed", {
        cause: commit.reason,
      });
    }
    return result.value;
  }
  async function read() {
    const tx = db.transaction("members");
    const saved = await complete(tx.store.get(key), tx.done);
    if (saved) {
      verify(saved);
    }
    return saved;
  }
  function save(base: ConnectorSyncPage | undefined, page: ConnectorSyncPage) {
    verify(page);
    signal.throwIfAborted();
    const tx = db.transaction("members", "readwrite");
    return complete(write(), tx.done);

    async function write() {
      const current = await tx.store.get(key);
      if (current) {
        verify(current);
      }
      // Keep the live view current without recreating a retired record.
      const retired = base !== undefined && current === undefined;
      const accounts = mergeStream(
        base?.accounts,
        current?.accounts,
        page.accounts,
      );
      const permissions = mergeStream(
        base?.permissions,
        current?.permissions,
        page.permissions,
      );
      const next = { ...owner, accounts, permissions };
      signal.throwIfAborted();
      if (
        !retired &&
        (accounts !== current?.accounts || permissions !== current.permissions)
      ) {
        await tx.store.put(next, key);
      }
      return next;
    }
  }
  return {
    read,
    save,
    close() {
      db.close();
    },
    async retire() {
      await db.delete("members", key);
      db.close();
    },
  };
}
