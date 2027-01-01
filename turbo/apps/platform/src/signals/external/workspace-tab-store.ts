import { openDB, type DBSchema } from "idb";
import { observeClientOperation } from "../../lib/client-telemetry.ts";
import { now } from "../../lib/time.ts";
import { runIndexedDbTransaction } from "./indexeddb-client.ts";

export interface Owner {
  readonly userId: string;
  readonly orgId: string;
}

interface TabDatabase<T> extends DBSchema {
  tabs: {
    key: [string, string, string];
    value: Owner & T & { opened: number; lastActive?: number };
    indexes: { byWorkspace: [string, string] };
  };
}

export function createTabStore<
  T extends { readonly id: string; readonly opened?: number },
>(name: string, database: "panel_tabs" | "main_tabs") {
  async function openTabStore() {
    const db = await observeClientOperation(
      { event_name: "indexeddb.open", database },
      () => {
        return openDB<TabDatabase<T>>(name, 1, {
          upgrade(database) {
            const scope = ["userId", "orgId"];
            const tabs = database.createObjectStore("tabs", {
              keyPath: [...scope, "id"],
            });
            tabs.createIndex("byWorkspace", scope);
          },
        });
      },
    );
    return {
      db,
      [Symbol.dispose]() {
        db.close();
      },
    };
  }

  async function read({ userId, orgId }: Owner) {
    using store = await openTabStore();
    return await runIndexedDbTransaction(
      {
        database,
        template: "tabs.byWorkspace",
        transaction_mode: "readonly",
      },
      () => {
        return store.db.transaction("tabs", "readonly");
      },
      async (tx, track) => {
        const rows = await track(
          tx.store.index("byWorkspace").getAll([userId, orgId]),
        );
        return rows.sort((a, b) => {
          return a.opened - b.opened;
        });
      },
    );
  }

  async function write(
    { userId, orgId }: Owner,
    id: string,
    tab: T | null,
    time = now(),
  ) {
    using store = await openTabStore();
    await runIndexedDbTransaction(
      {
        database,
        template: tab ? "tabs.put" : "tabs.delete",
        transaction_mode: "readwrite",
      },
      () => {
        return store.db.transaction("tabs", "readwrite");
      },
      async (tx, track) => {
        const key: [string, string, string] = [userId, orgId, id];
        if (!tab) {
          await track(tx.store.delete(key));
          return;
        }
        const previous = await track(tx.store.get(key));
        const opened = previous?.opened ?? tab.opened;
        await track(
          tx.store.put({
            ...tab,
            userId,
            orgId,
            opened: opened ?? time,
            // Only the panel picker uses recency. Undo restores the original slot.
            ...(database === "panel_tabs" &&
              opened !== undefined && { lastActive: time }),
          }),
        );
      },
    );
  }

  async function reorder({ userId, orgId }: Owner, ids: readonly string[]) {
    using store = await openTabStore();
    await runIndexedDbTransaction(
      { database, template: "tabs.reorder", transaction_mode: "readwrite" },
      () => {
        return store.db.transaction("tabs", "readwrite");
      },
      async (tx, track) => {
        const rows = await track(
          tx.store.index("byWorkspace").getAll([userId, orgId]),
        );
        const byId = new Map(
          rows.map((row) => {
            return [row.id, row];
          }),
        );
        // Preserve the existing ordering keys. Concurrently opened tabs that
        // were not part of this drag keep their positions and contents.
        const positions = ids
          .flatMap((id) => {
            const row = byId.get(id);
            return row ? [row.opened] : [];
          })
          .sort((a, b) => {
            return a - b;
          });
        let previous = -1;
        let index = 0;
        for (const id of ids) {
          const row = byId.get(id);
          if (!row) {
            continue;
          }
          const opened = Math.max(positions[index++], previous + 1);
          previous = opened;
          if (row.opened !== opened) {
            await track(tx.store.put({ ...row, opened }));
          }
        }
      },
    );
  }
  return { read, write, reorder };
}
