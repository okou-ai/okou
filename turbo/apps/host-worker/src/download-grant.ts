import {
  HOSTED_SITE_OWNER_DOWNLOAD_LIFETIME_MS,
  hostedSiteDownloadGrantSchema,
  hostedSiteOwnerDownloadGrantSchema,
  isHostedSiteDownloadPath,
} from "@okouai/api-contracts/contracts/hosted-site-access";
import type { infer as Infer } from "zod";

type OwnerGrant = Infer<typeof hostedSiteOwnerDownloadGrantSchema>;
interface GrantBucket {
  get(key: string): Promise<{
    readonly size: number;
    readonly body: ReadableStream;
  } | null>;
}
interface CachedGrant {
  readonly grant: OwnerGrant | null;
  readonly expiresAt: number;
  readonly size: number;
}

const MAX_ENTRIES = 128;
const MAX_BYTES = 2 * 1024 * 1024;

/** Parsed records only: no request, response body or file bytes survive a read. */
class DownloadGrantCache {
  readonly entries = new Map<string, CachedGrant>();
  readonly pending = new Map<string, Promise<OwnerGrant | null>>();
  size = 0;

  remove(token: string) {
    const entry = this.entries.get(token);
    if (entry) this.size -= entry.size;
    this.entries.delete(token);
  }

  store(token: string, entry: CachedGrant) {
    this.remove(token);
    if (entry.size > MAX_BYTES || entry.expiresAt <= Date.now()) return;
    for (const [key, cached] of this.entries) {
      if (cached.expiresAt <= Date.now()) this.remove(key);
    }
    while (
      this.entries.size >= MAX_ENTRIES ||
      this.size + entry.size > MAX_BYTES
    ) {
      const oldest = this.entries.keys().next();
      if (oldest.done) break;
      this.remove(oldest.value);
    }
    this.entries.set(token, entry);
    this.size += entry.size;
  }
}

// Isolates and bindings have independent caches; a cold isolate rereads R2.
const caches = new WeakMap<GrantBucket, DownloadGrantCache>();

async function loadGrant(
  bucket: GrantBucket,
  token: string,
  cache: DownloadGrantCache,
): Promise<OwnerGrant | null> {
  const object = await bucket.get(`site-downloads/${token}.json`);
  if (!object) return null;
  const stored = hostedSiteDownloadGrantSchema.parse(
    await new Response(object.body).json(),
  );
  const grant =
    stored.mode === "owner-deployment"
      ? hostedSiteOwnerDownloadGrantSchema.parse(stored)
      : null;
  cache.store(token, {
    grant,
    expiresAt: Date.parse(stored.expiresAt),
    size: grant ? object.size : 0,
  });
  return grant;
}

/** Live grants retain per-request API authorization, including cache hits. */
export async function readOwnerDownloadGrant(
  bucket: GrantBucket,
  token: string,
): Promise<OwnerGrant | null> {
  let cache = caches.get(bucket);
  if (!cache) {
    cache = new DownloadGrantCache();
    caches.set(bucket, cache);
  }
  const cached = cache.entries.get(token);
  if (cached) {
    cache.remove(token);
    cache.store(token, cached);
    return cached.grant;
  }
  const pending = cache.pending.get(token);
  if (pending) return pending;
  const result = loadGrant(bucket, token, cache);
  // Bound retained in-flight entries as well as the completed LRU.
  if (cache.pending.size < MAX_ENTRIES) cache.pending.set(token, result);
  try {
    return await result;
  } finally {
    if (cache.pending.get(token) === result) cache.pending.delete(token);
  }
}

export function ownerDownloadFile(
  grant: OwnerGrant,
  deploymentId: string,
  path: string,
) {
  const now = Date.now();
  const issuedAt = Date.parse(grant.issuedAt);
  const expiresAt = Date.parse(grant.expiresAt);
  if (
    grant.deploymentId !== deploymentId ||
    issuedAt > now ||
    expiresAt <= now ||
    expiresAt - issuedAt > HOSTED_SITE_OWNER_DOWNLOAD_LIFETIME_MS ||
    grant.prefix.startsWith("shared-artifacts/") ||
    !isHostedSiteDownloadPath(path) ||
    !Object.hasOwn(grant.files, path)
  )
    return null;
  const file = grant.files[path];
  if (!file) return null;
  return { key: `${grant.prefix}${path}`, ...file };
}
