import { command, type Command } from "ccstate";
import { gunzipSync } from "node:zlib";
import { entriesSync } from "tar";
import { validateTemplateGuidanceFiles } from "@okouai/core/template-guidance-bundle";
import { presentationTemplates } from "@okouai/db/runtime/presentation-template";
import { userTemplates } from "@okouai/db/schema/user-template";
import { and, eq, getTableColumns, or, sql } from "drizzle-orm";

import { badRequestMessage } from "../../lib/error";
import { safeSync } from "../utils";
import { writeDb$ } from "../external/db";
import {
  publishPresentationTemplatesChangedForOrgSafely$,
  publishPresentationTemplatesChangedForMemberSafely$,
} from "../external/realtime";
import { downloadS3BufferWithMaxBytes } from "../external/s3";
import { templateArtifactBucket } from "./private-artifact-storage.service";
import {
  resolvePresentationTemplatePreviewPresignedUrls$,
  resolvedTemplatePreviewAssets,
  type AccessibleTemplatePreviewAsset,
} from "./system-storage-presigned-url-cache.service";
import { publishTemplateGuidanceBundle$ } from "./template-guidance-bundle.service";
import { uploadedArtifactObject$ } from "./uploaded-artifact.service";
import {
  parseTemplatePreviewAssetId,
  userTemplateStorageVersionId,
} from "./user-template-data.service";

/**
 * The parts of publishing a compiled template that do not depend on what the
 * template produces: resolving the run's own uploads, validating its pages,
 * and turning its package archive into validated files.
 *
 * Presentation templates and user templates both receive a `.tar.gz` of
 * guidance from a reverse run, so this owns the archive's safety rules once.
 * What differs between them — accepted source types, size ceilings, required
 * package entries — arrives as arguments rather than being hard-coded here.
 */
export interface ResolvedUpload {
  readonly bucket: string;
  readonly storageKey: string;
  readonly filename: string;
  readonly contentType: string;
  readonly sizeBytes: number;
}

interface PackageFile {
  readonly path: string;
  readonly content: Buffer;
}

/**
 * Resolve the caller's own uploads, the same way `/uploads/complete` does: an
 * id resolves to an object only when that object's stored metadata names this
 * user. Ownership is therefore never taken from the request body, and this
 * works for browser and run uploads, including private ownership records and
 * historical public objects without a stored file metadata row.
 */
export const resolveTemplateUploads$ = command(
  async (
    { set },
    args: {
      readonly ownerUserId: string;
      readonly orgId: string;
      readonly ids: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, ResolvedUpload>> => {
    const resolved = new Map<string, ResolvedUpload>();
    for (const id of new Set(args.ids)) {
      const object = await set(
        uploadedArtifactObject$,
        {
          userId: args.ownerUserId,
          orgId: args.orgId,
          id,
          resolvePrivateUrl: false,
        },
        signal,
      );
      signal.throwIfAborted();
      if (object) {
        resolved.set(id, {
          bucket: object.bucket,
          storageKey: object.key,
          filename: object.filename,
          contentType: object.contentType,
          sizeBytes: object.size,
        });
      }
    }
    return resolved;
  },
);

export function checkTemplatePages(
  pages: readonly ResolvedUpload[],
  policy: {
    readonly contentType: string;
    readonly maxPageBytes: number;
    readonly maxTotalBytes: number;
    /** What the images are called in a rejection: "Page" or "Example". */
    readonly item?: string;
  },
): string | null {
  const item = policy.item ?? "Page";
  const wrongType = pages.findIndex((page) => {
    return page.contentType !== policy.contentType;
  });
  if (wrongType !== -1) {
    return `${item} ${(wrongType + 1).toString()} must be a ${policy.contentType}`;
  }
  const oversized = pages.findIndex((page) => {
    return page.sizeBytes > policy.maxPageBytes;
  });
  if (oversized !== -1) {
    return `${item} ${(oversized + 1).toString()} must be no larger than ${policy.maxPageBytes.toString()} bytes`;
  }
  const total = pages.reduce((sum, page) => {
    return sum + page.sizeBytes;
  }, 0);
  if (total > policy.maxTotalBytes) {
    return `${item} images must total ${policy.maxTotalBytes.toString()} bytes or fewer`;
  }
  return null;
}

/**
 * `maxOutputLength` stops zlib at the cap instead of letting a small archive
 * expand toward the process memory limit, and it reports that stop as
 * `ERR_BUFFER_TOO_LARGE` rather than as a corrupt-archive error.
 */
function isTooLargeDecompressed(error: unknown): boolean {
  return (
    typeof error === "object" &&
    error !== null &&
    "code" in error &&
    error.code === "ERR_BUFFER_TOO_LARGE"
  );
}

/**
 * A package path has to be a plain relative file path. Anything that could
 * escape the extraction root, or that is not a regular file, is rejected rather
 * than sanitised, so a rejected package is obvious instead of quietly reshaped.
 */
function unsafePackagePath(path: string): boolean {
  return (
    path.length === 0 ||
    path.startsWith("/") ||
    path.includes("\\") ||
    path.split("/").some((segment) => {
      return segment === "" || segment === "." || segment === "..";
    })
  );
}

function readPackageEntries(archive: Buffer): readonly PackageFile[] {
  const files: PackageFile[] = [];
  for (const entry of entriesSync(archive)) {
    if (entry.type === "File") {
      files.push({ path: entry.path, content: Buffer.from(entry.bytes()) });
    }
  }
  return files;
}

export interface TemplatePackageLimits {
  readonly maxBytes: number;
  readonly maxFiles: number;
  readonly maxFileBytes: number;
  readonly requiredPaths: readonly string[];
}

function checkPackage(
  files: readonly PackageFile[],
  limits: TemplatePackageLimits,
): string | null {
  if (files.length === 0) {
    return "The package archive is empty";
  }
  if (files.length > limits.maxFiles) {
    return `A package may contain at most ${limits.maxFiles.toString()} files`;
  }
  const unsafe = files.find((file) => {
    return unsafePackagePath(file.path);
  });
  if (unsafe) {
    return `Unsafe package path: ${unsafe.path}`;
  }
  const oversized = files.find((file) => {
    return file.content.length > limits.maxFileBytes;
  });
  if (oversized) {
    return `Package file ${oversized.path} exceeds ${limits.maxFileBytes.toString()} bytes`;
  }
  const paths = new Set(
    files.map((file) => {
      return file.path;
    }),
  );
  if (paths.size !== files.length) {
    return "The package contains duplicate paths";
  }
  const missing = limits.requiredPaths.find((path) => {
    return !paths.has(path);
  });
  if (missing) {
    return `The package must contain ${missing}`;
  }
  const empty = limits.requiredPaths.find((path) => {
    const file = files.find((candidate) => {
      return candidate.path === path;
    });
    return file !== undefined && file.content.toString("utf8").trim() === "";
  });
  if (empty) {
    return `${empty} must not be empty`;
  }
  return null;
}

type TemplatePackageResult =
  | { readonly kind: "files"; readonly files: readonly PackageFile[] }
  | { readonly kind: "rejected"; readonly message: string };

/**
 * Download, decompress and validate one package archive.
 *
 * A caller-supplied archive is the one input that can be malformed rather than
 * merely wrong, so gunzip and tar failures come back as a rejection message for
 * the caller to turn into a 400 instead of propagating as a 500. The download
 * cap bounds the compressed bytes only, so the same cap is applied to the
 * decompressed output: without it a small archive could expand until it
 * exhausted the API process.
 */
export const loadTemplatePackage$ = command(
  async (
    { get },
    args: {
      readonly upload: ResolvedUpload;
      readonly limits: TemplatePackageLimits;
    },
    signal: AbortSignal,
  ): Promise<TemplatePackageResult> => {
    const { upload, limits } = args;
    if (upload.sizeBytes > limits.maxBytes) {
      return {
        kind: "rejected",
        message: `The package must be ${limits.maxBytes.toString()} bytes or smaller`,
      };
    }
    const archive = await get(
      downloadS3BufferWithMaxBytes(
        upload.bucket,
        upload.storageKey,
        limits.maxBytes,
        signal,
      ),
    );
    signal.throwIfAborted();
    const decompressed = safeSync(() => {
      return gunzipSync(archive, { maxOutputLength: limits.maxBytes });
    });
    if ("error" in decompressed) {
      return {
        kind: "rejected",
        message: isTooLargeDecompressed(decompressed.error)
          ? `The package must unpack to ${limits.maxBytes.toString()} bytes or fewer`
          : "The package archive could not be read as a .tar.gz",
      };
    }
    const read = safeSync(() => {
      return readPackageEntries(decompressed.ok);
    });
    signal.throwIfAborted();
    if ("error" in read) {
      return {
        kind: "rejected",
        message: "The package archive could not be read as a .tar.gz",
      };
    }
    const packageError = checkPackage(read.ok, limits);
    if (packageError !== null) {
      return { kind: "rejected", message: packageError };
    }
    const validated = safeSync(() => {
      return validateTemplateGuidanceFiles(read.ok);
    });
    return "error" in validated
      ? { kind: "rejected", message: "Invalid template guidance package" }
      : { kind: "files", files: validated.ok };
  },
);

export type TemplateRejected = {
  readonly kind: "rejected";
  readonly response: ReturnType<typeof badRequestMessage>;
};

export function templateRejected(message: string): TemplateRejected {
  return { kind: "rejected", response: badRequestMessage(message) };
}

export function checkTemplateSource(
  source: ResolvedUpload,
  policy: {
    readonly accepted: readonly string[];
    readonly maxBytes: number;
    readonly typeLabel: string;
    readonly sizeLabel: string;
  },
): string | null {
  if (!policy.accepted.includes(source.contentType)) {
    return `${policy.typeLabel} must be one of: ${policy.accepted.join(", ")}`;
  }
  if (source.sizeBytes > policy.maxBytes) {
    return `${policy.sizeLabel} must be ${policy.maxBytes.toString()} bytes or smaller`;
  }
  return null;
}

export const resolveRequiredTemplateUploads$ = command(
  async (
    { set },
    args: {
      readonly ownerUserId: string;
      readonly orgId: string;
      readonly ids: readonly string[];
    },
    signal: AbortSignal,
  ) => {
    const uploads = await set(resolveTemplateUploads$, args, signal);
    signal.throwIfAborted();
    const missing = args.ids.find((id) => {
      return !uploads.has(id);
    });
    if (missing) {
      return templateRejected(`Uploaded file not found: ${missing}`);
    }
    return { kind: "ok" as const, uploads };
  },
);

export const publishValidatedTemplatePackage$ = command(
  async (
    { set },
    args: {
      readonly upload: ResolvedUpload;
      readonly limits: TemplatePackageLimits;
    },
    signal: AbortSignal,
  ) => {
    const packageResult = await set(loadTemplatePackage$, args, signal);
    signal.throwIfAborted();
    if (packageResult.kind === "rejected") {
      return templateRejected(packageResult.message);
    }
    const guidanceBundle = await set(
      publishTemplateGuidanceBundle$,
      packageResult.files,
      signal,
    );
    signal.throwIfAborted();
    return { kind: "ok" as const, guidanceBundle };
  },
);

export function visibleUserTemplatesWhere(auth: {
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(userTemplates.orgId, auth.orgId),
    or(
      eq(userTemplates.ownerUserId, auth.userId),
      eq(userTemplates.visibility, "organization"),
    ),
  );
}

export function visiblePresentationTemplatesWhere(auth: {
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(presentationTemplates.orgId, auth.orgId),
    or(
      eq(presentationTemplates.ownerUserId, auth.userId),
      eq(presentationTemplates.visibility, "public"),
    ),
  );
}

export const templateReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "agent:read",
} as const;

export const templateWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "agent:write",
} as const;

export const publishTemplateCatalogChangedSafely$ = command(
  async (
    { set },
    sharedVisible: boolean,
    auth: { readonly orgId: string; readonly userId: string },
  ) => {
    if (sharedVisible) {
      await set(publishPresentationTemplatesChangedForOrgSafely$, auth.orgId);
    } else {
      await set(publishPresentationTemplatesChangedForMemberSafely$, auth);
    }
  },
);

export function templatePreviewAsset(args: {
  readonly prefix: string;
  readonly templateId: string;
  readonly objectKey: string;
  readonly orgId: string;
}): AccessibleTemplatePreviewAsset {
  const storageVersionId = userTemplateStorageVersionId(args.objectKey);
  return {
    previewAssetId: `${args.prefix}${args.templateId}:${storageVersionId}`,
    request: {
      bucket: templateArtifactBucket(args.objectKey),
      objectKey: args.objectKey,
      storageVersionId,
      resolvedOrgId: args.orgId,
      publicEndpoint: true,
    },
  };
}

export function templatePreviewAssetsForRow(args: {
  readonly prefix: string;
  readonly templateId: string;
  readonly objectKeys: readonly string[];
  readonly orgId: string;
}): readonly AccessibleTemplatePreviewAsset[] {
  return args.objectKeys.map((objectKey) => {
    return templatePreviewAsset({
      prefix: args.prefix,
      templateId: args.templateId,
      objectKey,
      orgId: args.orgId,
    });
  });
}

export function accessibleTemplatePreviewAssets<
  TRow extends { readonly id: string },
>(args: {
  readonly prefix: string;
  readonly rows: readonly TRow[];
  readonly previewAssetIds: readonly string[];
  readonly orgId: string;
  readonly objectKeysForRow: (row: TRow) => readonly string[];
}): readonly AccessibleTemplatePreviewAsset[] {
  const rowById = new Map(
    args.rows.map((row) => {
      return [row.id, row];
    }),
  );
  return [...new Set(args.previewAssetIds)].flatMap((previewAssetId) => {
    const identity = parseTemplatePreviewAssetId(args.prefix, previewAssetId);
    const row = identity ? rowById.get(identity.templateId) : undefined;
    const objectKey =
      identity && row
        ? args.objectKeysForRow(row).find((key) => {
            return (
              userTemplateStorageVersionId(key) === identity.storageVersionId
            );
          })
        : undefined;
    return row === undefined || objectKey === undefined
      ? []
      : [
          templatePreviewAsset({
            prefix: args.prefix,
            templateId: row.id,
            objectKey,
            orgId: args.orgId,
          }),
        ];
  });
}

export const resolveCatalogPreviewAssets$ = command(
  async (
    { set },
    args: {
      readonly assetsByTemplateId: ReadonlyMap<
        string,
        readonly AccessibleTemplatePreviewAsset[]
      >;
    },
  ): Promise<
    ReadonlyMap<string, ReturnType<typeof resolvedTemplatePreviewAssets>>
  > => {
    const urlsByCacheKey = await set(
      resolvePresentationTemplatePreviewPresignedUrls$,
      {
        requests: [...args.assetsByTemplateId.values()].flatMap((assets) => {
          return assets.map((asset) => {
            return asset.request;
          });
        }),
      },
    );
    return new Map(
      [...args.assetsByTemplateId.entries()].map(([templateId, assets]) => {
        return [
          templateId,
          resolvedTemplatePreviewAssets(assets, urlsByCacheKey),
        ];
      }),
    );
  },
);

type OwnedTemplateTable = typeof userTemplates | typeof presentationTemplates;

interface OwnedTemplateKey {
  readonly orgId: string;
  readonly ownerUserId: string;
  readonly templateId: string;
}

function createDeleteOwnedTemplateCommand<TTable extends OwnedTemplateTable>(
  table: TTable,
) {
  return command(
    async (
      { set },
      args: OwnedTemplateKey,
      signal: AbortSignal,
    ): Promise<{
      readonly visibility: TTable["$inferSelect"]["visibility"];
    } | null> => {
      // Source and page objects are normal user uploads. Deleting a template must
      // not delete independently owned attachments that may be reused elsewhere.
      //
      // Concurrent deletes of the same template need no marker column or advisory
      // lock: the row lock a single `DELETE ... RETURNING` takes already lets
      // exactly one caller observe the row, and the loser returns nothing.
      const [deleted] = await set(writeDb$)
        .delete(table)
        .where(
          and(
            eq(table.id, args.templateId),
            eq(table.orgId, args.orgId),
            eq(table.ownerUserId, args.ownerUserId),
          ),
        )
        .returning({ visibility: table.visibility });
      signal.throwIfAborted();
      return deleted ?? null;
    },
  );
}

export const deleteOwnedUserTemplate$ =
  createDeleteOwnedTemplateCommand(userTemplates);
export const deleteOwnedPresentationTemplate$ =
  createDeleteOwnedTemplateCommand(presentationTemplates);

interface OwnedTemplateMetadataUpdate<
  TTable extends OwnedTemplateTable,
> extends OwnedTemplateKey {
  readonly title?: string;
  readonly visibility?: TTable["$inferSelect"]["visibility"];
}

function createUpdateOwnedTemplateMetadataCommand<
  TTable extends OwnedTemplateTable,
>(
  table: TTable,
): Command<
  Promise<{
    readonly row: TTable["$inferSelect"];
    readonly previousVisibility: TTable["$inferSelect"]["visibility"];
  } | null>,
  [OwnedTemplateMetadataUpdate<TTable>, AbortSignal]
>;
function createUpdateOwnedTemplateMetadataCommand(table: OwnedTemplateTable) {
  return command(
    async (
      { set },
      args: OwnedTemplateMetadataUpdate<OwnedTemplateTable>,
      signal: AbortSignal,
    ) => {
      const db = set(writeDb$);
      const whereOwner = and(
        eq(table.id, args.templateId),
        eq(table.orgId, args.orgId),
        eq(table.ownerUserId, args.ownerUserId),
      );
      // Keep the existing row lock in this dependent read so a concurrent edit
      // cannot leave the prior visibility at the statement snapshot and miss a
      // shared-to-private retraction.
      const previous = db
        .$with("previous_template")
        .as(
          db
            .select({ id: table.id, visibility: table.visibility })
            .from(table)
            .where(whereOwner)
            .for("update")
            .limit(1),
        );
      const [mutation] = await db
        .with(previous)
        .update(table)
        .set({
          title: args.title,
          visibility: args.visibility,
          // Sample after the dependent lock-read, since clients use updatedAt to
          // reject older edit responses.
          updatedAt: sql`timezone('UTC', clock_timestamp())`,
          updatedBy: args.ownerUserId,
        })
        .from(previous)
        .where(and(whereOwner, eq(table.id, previous.id)))
        .returning({
          row: getTableColumns(table),
          previousVisibility: previous.visibility,
        });
      signal.throwIfAborted();
      return mutation ?? null;
    },
  );
}

export const updateOwnedUserTemplateMetadata$ =
  createUpdateOwnedTemplateMetadataCommand(userTemplates);
export const updateOwnedPresentationTemplateMetadata$ =
  createUpdateOwnedTemplateMetadataCommand(presentationTemplates);
