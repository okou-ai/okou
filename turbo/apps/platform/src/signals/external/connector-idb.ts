import { openDB, type DBSchema } from "idb";
import type { ConnectorSyncPage } from "@okouai/api-contracts/contracts/connector-sync";

type Owner = Pick<ConnectorSyncPage, "userId" | "orgId">;
interface DirectoryDatabase extends DBSchema {
  members: { key: string; value: ConnectorSyncPage };
}
function replay<Row extends { id: string }>(
  rows: Row[],
  page: { upserts: Row[]; deletes: string[]; reset: boolean },
) {
  if (page.reset) {
    return page.upserts;
  }
  const byId = new Map(
    rows.map((row) => {
      return [row.id, row];
    }),
  );
  for (const id of page.deletes) {
    byId.delete(id);
  }
  for (const row of page.upserts) {
    byId.set(row.id, row);
  }
  return [...byId.values()];
}

interface Stream<Row> {
  throughSeq: number;
  reset: boolean;
  deletes: string[];
  upserts: Row[];
}

function mergeStream<Row extends { id: string }>(
  base: number | undefined,
  current: Stream<Row> | undefined,
  page: Stream<Row>,
): Stream<Row> {
  if (!page.reset && (base === undefined || page.throughSeq < base)) {
    throw new Error("Invalid connector directory cursor");
  }
  if (
    current &&
    current.throughSeq >= page.throughSeq &&
    !(page.reset && base === current.throughSeq)
  ) {
    return current;
  }
  return {
    throughSeq: page.throughSeq,
    reset: true,
    deletes: [],
    upserts: replay(current?.upserts ?? [], page),
  };
}

export function connectorCache(owner: Owner, signal: AbortSignal) {
  const key = JSON.stringify([owner.userId, owner.orgId]);
  const database = openDB<DirectoryDatabase>("okou-member-connectors", 1, {
    upgrade(db) {
      db.createObjectStore("members");
    },
  });
  function verify(page: ConnectorSyncPage) {
    if (page.userId !== owner.userId || page.orgId !== owner.orgId) {
      throw new Error("Connector directory owner changed");
    }
  }
  async function read() {
    const saved = await (await database).get("members", key);
    if (saved) {
      verify(saved);
    }
    return saved;
  }
  async function save(
    base: ConnectorSyncPage | undefined,
    page: ConnectorSyncPage,
  ) {
    verify(page);
    const db = await database;
    signal.throwIfAborted();
    const tx = db.transaction("members", "readwrite");
    const current = await tx.store.get(key);
    if (current) {
      verify(current);
    }
    // A later response from another tab cannot regress either cursor. Every
    // delta covers the whole suffix after its request's base, including deletes.
    if (base && !current) {
      await tx.done;
      return;
    }
    const accounts = mergeStream(
      base?.accounts.throughSeq,
      current?.accounts,
      page.accounts,
    );
    const permissions = mergeStream(
      base?.permissions.throughSeq,
      current?.permissions,
      page.permissions,
    );
    const next = { ...owner, accounts, permissions };
    signal.throwIfAborted();
    if (accounts !== current?.accounts || permissions !== current.permissions) {
      await tx.store.put(next, key);
    }
    await tx.done;
    return next;
  }
  return {
    read,
    save,
    async close() {
      (await database).close();
    },
    async retire() {
      const db = await database;
      await db.delete("members", key);
      db.close();
    },
  };
}
