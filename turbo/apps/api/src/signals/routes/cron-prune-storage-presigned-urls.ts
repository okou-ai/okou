import { cronPruneStoragePresignedUrlsContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { pruneStoragePresignedUrlCache$ } from "../services/cron-prune-storage-presigned-urls.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronPruneStoragePresignedUrlsRoutes: readonly RouteEntry[] = [
  {
    route: cronPruneStoragePresignedUrlsContract.prune,
    handler: cronSuccessRoute(pruneStoragePresignedUrlCache$),
  },
];
