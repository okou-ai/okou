import { pgTable } from "drizzle-orm/pg-core";
import { systemStoragePresignedUrlCacheColumns } from "../columns/system-storage-presigned-url-cache";

export const systemStoragePresignedUrlCache = pgTable(
  "system_storage_presigned_url_cache",
  systemStoragePresignedUrlCacheColumns(),
);
