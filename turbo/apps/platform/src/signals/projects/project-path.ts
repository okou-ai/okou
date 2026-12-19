import { authenticatedIdentity$ } from "../auth.ts";
import { command, computed } from "ccstate";
import { record, string } from "zod";
import { localStorageSignals } from "../external/local-storage.ts";
import { jsonParseOr } from "../utils.ts";

// Only the device knows its home. Never change the absolute workspace
// binding used for file search and remote execution.
const homesStorage$ = computed(async (get) => {
  const { orgId, userId } = await get(authenticatedIdentity$);
  return localStorageSignals(`project-device-homes:${orgId}:${userId}`);
});
const schema = record(string(), string());
function parseHomes(value: string | null): Record<string, string> {
  return schema.safeParse(jsonParseOr<unknown>(value ?? "{}", null)).data ?? {};
}
export const projectHomes$ = computed(async (get) => {
  const storage = await get(homesStorage$);
  return parseHomes(get(storage.get$));
});
export const rememberProjectHome$ = command(
  async (
    { get, set },
    connectionId: string,
    home: string,
    signal: AbortSignal,
  ) => {
    const storage = await get(homesStorage$);
    signal.throwIfAborted();
    const previous = parseHomes(set(storage.readFresh$));
    if (previous[connectionId] !== home) {
      set(storage.set$, JSON.stringify({ ...previous, [connectionId]: home }));
    }
  },
);

export function formatDisplayPath(
  path: string,
  home: string | undefined,
): string {
  if (!home || home === "/") {
    return path;
  }
  return path === home || path.startsWith(`${home}/`)
    ? `~${path.slice(home.length)}`
    : path;
}

export function folderBasename(rawPath: string): string {
  const trimmed = rawPath.trim().replace(/\/+$/, "");
  const parts = trimmed.split("/").filter(Boolean);
  return parts.length > 0 ? parts[parts.length - 1]! : trimmed;
}
