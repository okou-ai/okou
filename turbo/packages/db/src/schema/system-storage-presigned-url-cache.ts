import { index, pgTable, timestamp } from "drizzle-orm/pg-core";
import { systemStoragePresignedUrlCacheColumns } from "../columns/system-storage-presigned-url-cache";

export const systemStoragePresignedUrlCache = pgTable(
  "system_storage_presigned_url_cache",
  {
    ...systemStoragePresignedUrlCacheColumns(),
    lastRequestedAt: timestamp("last_requested_at"),
  },
  (table) => {
    return [
      index("idx_system_storage_presigned_url_cache_last_requested_at").on(
        table.lastRequestedAt,
      ),
      index("idx_system_storage_presigned_url_cache_expires_at").on(
        table.expiresAt,
        table.cacheKey,
      ),
    ];
  },
);
