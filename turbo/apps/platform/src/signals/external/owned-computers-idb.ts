import { openDB, type DBSchema } from "idb";
import type { RemoteDeviceRow } from "@okouai/api-contracts/contracts/remote-device-sync";

export interface ComputerSnapshot {
  throughSeq: number;
  rows: RemoteDeviceRow[];
}
interface Directory extends DBSchema {
  owners: { key: string; value: ComputerSnapshot };
}

// Directory size is bounded by personal installations. Store one atomic value
// per member and compare cursors inside the transaction across browser tabs.
export async function computerCache(key: string, signal: AbortSignal) {
  const db = await openDB<Directory>("okou-owned-computers", 1, {
    upgrade(store) {
      store.createObjectStore("owners");
    },
  });
  if (signal.aborted) {
    db.close();
  }
  signal.throwIfAborted();
  return {
    async read() {
      const tx = db.transaction("owners");
      const [saved] = await Promise.all([tx.store.get(key), tx.done]);
      return saved;
    },
    async commit(
      previous: ComputerSnapshot | undefined,
      next: ComputerSnapshot,
    ) {
      signal.throwIfAborted();
      const tx = db.transaction("owners", "readwrite");
      // An abort can reject both the first request and the transaction.
      const [saved] = await Promise.all([write(), tx.done]);
      return saved;

      async function write() {
        const current = await tx.store.get(key);
        if (current?.throughSeq !== previous?.throughSeq || signal.aborted) {
          return current;
        }
        await tx.store.put(next, key);
        return next;
      }
    },
    retire() {
      return db.delete("owners", key);
    },
    close() {
      db.close();
    },
  };
}
