import { array, string, unknown as zUnknown } from "zod";

import {
  runContextResponseSchema,
  runContextStorageMountSchema,
  type RunContextStorageMount,
} from "../validators/run-routes";

function parseArchiveStorageMounts(value: unknown): RunContextStorageMount[] {
  if (!Array.isArray(value)) {
    return [];
  }
  return value.flatMap((entry) => {
    const candidate =
      typeof entry === "object" &&
      entry !== null &&
      !Array.isArray(entry) &&
      "archiveBytes" in entry &&
      entry.archiveBytes === null
        ? Object.fromEntries(
            Object.entries(entry).filter(([key]) => {
              return key !== "archiveBytes";
            }),
          )
        : entry;
    const parsed = runContextStorageMountSchema.safeParse(candidate);
    return parsed.success ? [parsed.data] : [];
  });
}

function parseArchiveCleanupPaths(value: unknown): string[] | undefined {
  const parsed = array(string()).safeParse(value);
  return parsed.success && parsed.data.length > 0 ? parsed.data : undefined;
}

export const runContextArchiveSchema = runContextResponseSchema
  .omit({ storageMounts: true, cleanupPaths: true })
  .extend({
    storageMounts: zUnknown().optional(),
    cleanupPaths: zUnknown().optional(),
  })
  .transform((context) => {
    const {
      storageMounts: rawStorageMounts,
      cleanupPaths: rawCleanupPaths,
      ...canonical
    } = context;
    const cleanupPaths = parseArchiveCleanupPaths(rawCleanupPaths);
    return {
      ...canonical,
      storageMounts: parseArchiveStorageMounts(rawStorageMounts),
      ...(cleanupPaths === undefined ? {} : { cleanupPaths }),
    };
  });
