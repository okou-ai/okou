import { openDB, type DBSchema } from "idb";
import { observeClientOperation } from "../../lib/client-telemetry.ts";
import { now } from "../../lib/time.ts";
import type { PanelType } from "../panel-routes.ts";
import { runIndexedDbTransaction } from "./indexeddb-client.ts";

interface Owner {
  readonly userId: string;
  readonly orgId: string;
}

export interface PanelTab {
  readonly id: string;
  readonly query: string;
  readonly icon: PanelType;
  readonly title: string;
  readonly opened?: number;
}

interface PanelDatabase extends DBSchema {
  tabs: {
    key: [string, string, string];
    value: Owner &
      PanelTab & {
        opened: number;
        // The first open is itself the last interaction until a later visit.
        lastActive?: number;
      };
    indexes: { byWorkspace: [string, string] };
  };
}

async function openTabStore() {
  const db = await observeClientOperation(
    { event_name: "indexeddb.open", database: "panel_tabs" },
    () => {
      return openDB<PanelDatabase>("okou-panel-tabs", 1, {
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

export async function readPanelTabs({ userId, orgId }: Owner) {
  using store = await openTabStore();
  return await runIndexedDbTransaction(
    {
      database: "panel_tabs",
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

export async function writePanelTab(
  { userId, orgId }: Owner,
  id: string,
  tab: PanelTab | null,
) {
  using store = await openTabStore();
  await runIndexedDbTransaction(
    {
      database: "panel_tabs",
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
      const time = now();
      await track(
        tx.store.put({
          ...tab,
          userId,
          orgId,
          opened: opened ?? time,
          ...(opened !== undefined && { lastActive: time }),
        }),
      );
    },
  );
}
