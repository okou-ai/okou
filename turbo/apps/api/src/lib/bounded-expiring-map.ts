import { now } from "./time";

export interface ExpiringEntry {
  readonly until: number;
}

export function liveExpiringEntry<T extends ExpiringEntry>(
  table: Map<string, T>,
  key: string,
): T | undefined {
  const entry = table.get(key);
  if (entry === undefined) {
    return undefined;
  }
  if (entry.until > now()) {
    return entry;
  }
  table.delete(key);
  return undefined;
}

export function setBoundedExpiringEntry<T extends ExpiringEntry>(
  table: Map<string, T>,
  key: string,
  entry: T,
  maxEntries: number,
): void {
  if ((table.get(key)?.until ?? 0) >= entry.until) {
    return;
  }
  table.delete(key);
  if (table.size >= maxEntries) {
    const current = now();
    for (const [heldKey, held] of table) {
      if (held.until <= current) {
        table.delete(heldKey);
      }
    }
    const oldest = table.keys().next();
    if (table.size >= maxEntries && !oldest.done) {
      table.delete(oldest.value);
    }
  }
  table.set(key, entry);
}
