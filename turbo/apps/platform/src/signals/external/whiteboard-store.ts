import { openDB, type DBSchema } from "idb";
import type { WhiteboardScene } from "../../lib/whiteboard-runtime.ts";

export interface WhiteboardDraftRecord {
  readonly scene: WhiteboardScene | null;
  readonly submitted: boolean;
}

interface WhiteboardDatabase extends DBSchema {
  readonly drafts: {
    readonly key: string;
    readonly value: WhiteboardDraftRecord;
  };
}

async function openWhiteboardDatabase() {
  const database = await openDB<WhiteboardDatabase>(
    "okou-whiteboard-drafts",
    1,
    {
      upgrade(database) {
        database.createObjectStore("drafts");
      },
    },
  );
  database.addEventListener("versionchange", () => {
    database.close();
  });
  return database;
}

export async function readWhiteboardDraft(
  key: string,
): Promise<WhiteboardDraftRecord | null> {
  const database = await openWhiteboardDatabase();
  const [result] = await Promise.allSettled([
    (async () => {
      return await database.get("drafts", key);
    })(),
  ]);
  database.close();
  if (result.status === "rejected") {
    throw result.reason;
  }
  return result.value ?? null;
}

/** The signal owner serializes saves and deletion before entering this boundary. */
export async function writeWhiteboardDraft(
  key: string,
  record: WhiteboardDraftRecord | null,
): Promise<void> {
  const database = await openWhiteboardDatabase();
  const [result] = await Promise.allSettled([
    (async () => {
      if (record) {
        await database.put("drafts", record, key);
      } else {
        await database.delete("drafts", key);
      }
    })(),
  ]);
  database.close();
  if (result.status === "rejected") {
    throw result.reason;
  }
}
