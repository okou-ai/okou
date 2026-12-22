import { createHash } from "node:crypto";
import { command } from "ccstate";
import type { PrefillManifest } from "@okouai/api-contracts/contracts/prefills";
import { PREFILL_MAX_FILE_BYTES } from "@okouai/api-contracts/validators/prefill-limits";
import { and, eq, inArray, isNull, or, sql } from "drizzle-orm";
import { files as storedFiles } from "@okouai/db/schema/file";
import { mapConcurrent } from "../../lib/map-concurrent";
import { writeDb$ } from "../external/db";
import { streamPrivateAttachment$ } from "../external/s3";
import { allocatePrivateArtifactLocation$ } from "./private-artifact-storage.service";

// UUID imports have always used this namespace. Retain the same private file
// ID when a request is retried across a deployment.
function importedFileId(
  userId: string,
  orgId: string,
  prefillId: string,
  intentId: string,
  index: number,
): string {
  const bytes = createHash("sha256")
    .update(
      JSON.stringify([
        "marketing-handoff-v1",
        userId,
        orgId,
        prefillId,
        intentId,
        index,
      ]),
    )
    .digest()
    .subarray(0, 16);
  bytes[6] = (bytes[6]! & 0x0f) | 0x40;
  bytes[8] = (bytes[8]! & 0x3f) | 0x80;
  const hex = bytes.toString("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

const ATTACHMENT_IMPORT_CONCURRENCY = 4;

interface PendingImport {
  readonly file: PrefillManifest["files"][number];
  readonly location: Awaited<
    ReturnType<typeof allocatePrivateArtifactLocation$.write>
  >;
}

interface ImportBatch {
  readonly userId: string;
  readonly orgId: string;
  readonly pending: readonly PendingImport[];
}

const reserveImportBatch$ = command(
  async (
    { set },
    { userId, orgId, pending }: ImportBatch,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const rows = pending.map(({ file, location }) => {
      return {
        id: location.id,
        orgId,
        ownerUserId: userId,
        storageKey: location.key,
        filename: file.filename,
        contentType: file.contentType,
        checksumSha256: file.hash,
        sizeBytes: null,
        origin: "system" as const,
      };
    });
    const inserted = await db
      .insert(storedFiles)
      .values(rows)
      .onConflictDoNothing({ target: storedFiles.id })
      .returning({ id: storedFiles.id });
    signal.throwIfAborted();
    const created = new Set(
      inserted.map(({ id }) => {
        return id;
      }),
    );
    const retries = rows.filter(({ id }) => {
      return !created.has(id);
    });
    if (retries.length) {
      // A conflict may be a concurrent insert. Check it in a fresh snapshot.
      const existing = await db
        .select({
          id: storedFiles.id,
          storageKey: storedFiles.storageKey,
          filename: storedFiles.filename,
          contentType: storedFiles.contentType,
          checksumSha256: storedFiles.checksumSha256,
        })
        .from(storedFiles)
        .where(
          and(
            inArray(
              storedFiles.id,
              retries.map(({ id }) => {
                return id;
              }),
            ),
            eq(storedFiles.orgId, orgId),
            eq(storedFiles.ownerUserId, userId),
            eq(storedFiles.origin, "system"),
            isNull(storedFiles.deletedAt),
          ),
        );
      signal.throwIfAborted();
      const byId = new Map(
        existing.map((row) => {
          return [row.id, row] as const;
        }),
      );
      for (const row of retries) {
        const prior = byId.get(row.id);
        if (
          !prior ||
          prior.storageKey !== row.storageKey ||
          prior.filename !== row.filename ||
          prior.contentType !== row.contentType ||
          (prior.checksumSha256 !== null &&
            prior.checksumSha256 !== row.checksumSha256)
        ) {
          throw new Error(
            "Private artifact identity belongs to another object",
          );
        }
      }
    }
    return created;
  },
);

// Prefill attachments are system files. They never enter the artifact catalog.
const completeImportBatch$ = command(
  async (
    { set },
    { userId, orgId, pending }: ImportBatch,
    signal: AbortSignal,
  ) => {
    const values = pending.map(({ file, location }) => {
      return sql`(${location.id}::uuid, ${location.key}::text, ${file.size}::bigint, ${file.hash}::text)`;
    });
    const completed = await set(writeDb$)
      .update(storedFiles)
      .set({
        sizeBytes: sql`verified.byte_count`,
        checksumSha256: sql`verified.digest`,
      })
      .from(
        sql`(values ${sql.join(values, sql`, `)}) as verified(file_id, object_key, byte_count, digest)`,
      )
      .where(
        and(
          eq(storedFiles.id, sql`verified.file_id`),
          eq(storedFiles.storageKey, sql`verified.object_key`),
          eq(storedFiles.orgId, orgId),
          eq(storedFiles.ownerUserId, userId),
          eq(storedFiles.origin, "system"),
          isNull(storedFiles.deletedAt),
          or(
            isNull(storedFiles.checksumSha256),
            eq(storedFiles.checksumSha256, sql`verified.digest`),
          ),
        ),
      )
      .returning({ id: storedFiles.id });
    signal.throwIfAborted();
    if (completed.length !== pending.length) {
      throw new Error("An imported attachment is no longer available");
    }
  },
);

export const importPrefillFiles$ = command(
  async (
    { set },
    args: {
      bucket: string;
      prefillId: string;
      files: readonly {
        file: PrefillManifest["files"][number];
        index: number;
        key: string;
      }[];
      userId: string;
      orgId: string;
      intentId: string;
    },
    signal: AbortSignal,
  ) => {
    if (!args.files.length) {
      return [];
    }
    const pending = await mapConcurrent(
      args.files,
      ATTACHMENT_IMPORT_CONCURRENCY,
      async ({ file, index, key }) => {
        if (file.size > PREFILL_MAX_FILE_BYTES) {
          throw new Error("Source file exceeds the attachment limit");
        }
        const location = await set(
          allocatePrivateArtifactLocation$,
          {
            id: importedFileId(
              args.userId,
              args.orgId,
              args.prefillId,
              args.intentId,
              index,
            ),
            filename: file.filename,
          },
          signal,
        );
        return { file, location, key };
      },
    );
    signal.throwIfAborted();
    // Overlapping retries can select the same files in opposite orders. Feed
    // both writes the same ID order and keep selection order for the response.
    const batch = {
      userId: args.userId,
      orgId: args.orgId,
      pending: [...pending].sort((a, b) => {
        return a.location.id.localeCompare(b.location.id);
      }),
    };
    const created = await set(reserveImportBatch$, batch, signal);

    await mapConcurrent(
      pending,
      ATTACHMENT_IMPORT_CONCURRENCY,
      ({ file, location, key }) => {
        return set(
          streamPrivateAttachment$,
          {
            previouslyReserved: !created.has(location.id),
            sourceBucket: args.bucket,
            sourceKey: key,
            destination: location,
            contentType: file.contentType,
            size: file.size,
            sha256: file.hash,
          },
          signal,
        );
      },
    );
    signal.throwIfAborted();

    await set(completeImportBatch$, batch, signal);
    return pending.map(({ file, location }) => {
      return {
        id: location.id,
        url: location.url,
        filename: file.filename,
        contentType: file.contentType,
        size: file.size,
      };
    });
  },
);
