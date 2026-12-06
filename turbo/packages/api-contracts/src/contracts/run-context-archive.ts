import { unknown as zUnknown } from "zod";

import {
  runContextResponseSchema,
  runContextStorageMountSchema,
  type RunContextStorageMount,
} from "../validators/run-routes";

export function normalizeRunContextStorageMounts(
  value: unknown,
): RunContextStorageMount[] {
  if (!Array.isArray(value)) {
    return [];
  }
  return value.flatMap((entry) => {
    // Axiom can pad omitted optional properties inside object arrays as null.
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

export function normalizeRunContextCleanupPaths(
  value: unknown,
): string[] | undefined {
  if (!Array.isArray(value)) {
    return undefined;
  }
  const paths = [
    ...new Set(
      value.filter((item): item is string => {
        return typeof item === "string" && item.length > 0;
      }),
    ),
  ];
  return paths.length > 0 ? paths : undefined;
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
    const cleanupPaths = normalizeRunContextCleanupPaths(rawCleanupPaths);
    return {
      ...canonical,
      storageMounts: normalizeRunContextStorageMounts(rawStorageMounts),
      ...(cleanupPaths === undefined ? {} : { cleanupPaths }),
    };
  });
