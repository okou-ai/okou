import { literal, number, object, string } from "zod";
import { chatThreadEventSchema } from "@okouai/api-contracts/validators/chat-threads";
import { createHash, randomUUID } from "node:crypto";
import { mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, join } from "node:path";

import {
  chatThreadSnapshotProjectionSchema,
  type ChatThreadEvent,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  replayChatThreadEvents,
  type EventDrivenChatThread,
} from "@okouai/core/chat-thread-event-replay";

import {
  getChatThreadSnapshot,
  listChatThreadEvents,
  type ChatThreadSnapshot,
} from "../../lib/api/domains/chat";
import { decodeSandboxTokenPayload, getApiUrl } from "../../lib/api/config";

const CACHE_VERSION = 3;
const MAX_EVENT_PAGES_PER_SYNC = 1000;

interface ChatThreadCache {
  readonly version: typeof CACHE_VERSION;
  readonly snapshot: ChatThreadSnapshot;
  readonly events: readonly ChatThreadEvent[];
}

interface ChatThreadEventCursor {
  readonly eventId: string;
  readonly seqId: number;
}

const chatThreadCacheSchema = object({
  version: literal(CACHE_VERSION),
  snapshot: object({
    chatThreads: chatThreadSnapshotProjectionSchema.array(),
    latestEventId: string().nullable(),
    latestSeqId: number().int().positive().nullable(),
  }),
  events: chatThreadEventSchema.array(),
});

function parseCache(raw: string): ChatThreadCache | null {
  let value: unknown;
  try {
    value = JSON.parse(raw);
  } catch (error) {
    if (error instanceof SyntaxError) {
      return null;
    }
    throw error;
  }
  const parsed = chatThreadCacheSchema.safeParse(value);
  return parsed.success ? parsed.data : null;
}

function cacheRoot(): string {
  return process.env.XDG_CACHE_HOME?.trim() || join(homedir(), ".cache");
}

async function cachePath(): Promise<string> {
  const token = decodeSandboxTokenPayload();
  if (!token) {
    throw new Error("OKOU_TOKEN does not contain a valid chat cache scope");
  }
  const apiUrl = await getApiUrl();
  const scope = createHash("sha256")
    .update(`${apiUrl}\0${token.orgId}\0${token.userId}`)
    .digest("hex");
  return join(cacheRoot(), "okou", "chat-threads", `${scope}.json`);
}

function isNodeError(error: unknown): error is NodeJS.ErrnoException {
  return error instanceof Error && "code" in error;
}

async function readCache(path: string): Promise<ChatThreadCache | null> {
  let raw: string;
  try {
    raw = await readFile(path, "utf8");
  } catch (error) {
    if (isNodeError(error) && error.code === "ENOENT") {
      return null;
    }
    throw error;
  }
  return parseCache(raw);
}

async function writeCache(path: string, cache: ChatThreadCache): Promise<void> {
  await mkdir(dirname(path), { recursive: true, mode: 0o700 });
  const temporaryPath = `${path}.${process.pid}.${randomUUID()}.tmp`;
  try {
    await writeFile(temporaryPath, `${JSON.stringify(cache)}\n`, {
      encoding: "utf8",
      flag: "wx",
      mode: 0o600,
    });
    await rename(temporaryPath, path);
  } finally {
    await rm(temporaryPath, { force: true });
  }
}

function mergeEvents(
  existing: readonly ChatThreadEvent[],
  incoming: readonly ChatThreadEvent[],
): ChatThreadEvent[] {
  const byId = new Map<string, ChatThreadEvent>();
  for (const event of existing) {
    byId.set(event.id, event);
  }
  for (const event of incoming) {
    byId.set(event.id, event);
  }
  return [...byId.values()].sort((left, right) => {
    return left.seqId - right.seqId;
  });
}

async function freshCache(): Promise<ChatThreadCache> {
  return {
    version: CACHE_VERSION,
    snapshot: await getChatThreadSnapshot(),
    events: [],
  };
}

function latestEventCursor(
  cache: ChatThreadCache,
): ChatThreadEventCursor | undefined {
  const event = cache.events.at(-1);
  if (event) {
    return {
      eventId: event.id,
      seqId: event.seqId,
    };
  }
  if (
    cache.snapshot.latestEventId === null ||
    cache.snapshot.latestSeqId === null
  ) {
    return undefined;
  }
  return {
    eventId: cache.snapshot.latestEventId,
    seqId: cache.snapshot.latestSeqId,
  };
}

export async function syncCachedChatThreads(): Promise<
  EventDrivenChatThread[]
> {
  const path = await cachePath();
  let cache = (await readCache(path)) ?? (await freshCache());
  let cursor = latestEventCursor(cache);

  for (let page = 0; page < MAX_EVENT_PAGES_PER_SYNC; page++) {
    const result = await listChatThreadEvents({
      sinceSeqId: cursor?.seqId,
    });
    if (result.kind === "expired") {
      cache = await freshCache();
      cursor = latestEventCursor(cache);
      continue;
    }

    if (result.events.length > 0) {
      cache = {
        ...cache,
        events: mergeEvents(cache.events, result.events),
      };
      const lastEvent = result.events.at(-1);
      if (lastEvent) {
        cursor = {
          eventId: lastEvent.id,
          seqId: lastEvent.seqId,
        };
      }
    }

    if (page === MAX_EVENT_PAGES_PER_SYNC - 1 && result.hasMore) {
      throw new Error(
        "Chat synchronization is incomplete; no partial list was returned",
      );
    }
    if (!result.hasMore || result.events.length === 0) {
      break;
    }
  }

  await writeCache(path, cache);
  return replayChatThreadEvents(cache.snapshot.chatThreads, cache.events);
}
