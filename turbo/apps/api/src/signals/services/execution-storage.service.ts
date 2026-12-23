import type { StartupMemoryInput } from "@okouai/api-contracts/contracts/runners";
import {
  MEMORY_ARTIFACT_NAME,
  SYSTEM_ORG_ID,
} from "@okouai/core/storage-names";
import type { PersistedStorageMount } from "@okouai/db/types";
import { command } from "ccstate";
import { env } from "../../lib/env";
import { publicPresignedGetUrlSigner$ } from "../external/s3";
import type { MemberMemoryOwner } from "./member-memory";
import {
  createMemberMemoryHead,
  type MemberMemoryHead,
} from "./member-memory-head.service";
import { isMemberMemoryIdentity } from "./member-memory-records";
import {
  persistStoragePresignedUrls$,
  readOnlyStorageSigningRequest,
  signStoragePresignedUrls,
  type StoragePresignedUrlCacheWrite,
} from "./system-storage-presigned-url-cache.service";

/** The accepted source and its existing persisted projection travel together. */
export interface AcceptedMemoryMount {
  readonly mount: PersistedStorageMount & {
    readonly version: string;
    readonly writeback: true;
    readonly missingRootPolicy: "preserveParentVersion";
  };
  readonly head: MemberMemoryHead;
}

export function buildMemberMemoryMount(
  owner: MemberMemoryOwner,
  head: MemberMemoryHead,
): AcceptedMemoryMount {
  const mount = {
    ...owner,
    name: MEMORY_ARTIFACT_NAME,
    storageId: head.storageId,
    version: head.versionId,
    writeback: true as const,
    missingRootPolicy: "preserveParentVersion" as const,
  };
  if (!isMemberMemoryIdentity(mount) || mount.orgId === SYSTEM_ORG_ID) {
    throw new Error("Execution writeback requires member Memory");
  }
  return { mount, head };
}

export interface ExecutionMemoryInput {
  readonly memory: NonNullable<StartupMemoryInput>;
  readonly cacheWrites: readonly StoragePresignedUrlCacheWrite[];
}

interface ExecutionMemoryArchive {
  readonly entry:
    | { readonly empty: true }
    | { readonly archiveUrl: string; readonly archiveSize: number };
  readonly cacheWrites: readonly StoragePresignedUrlCacheWrite[];
}

export function executionMemoryInput(
  mount: AcceptedMemoryMount["mount"],
  archive: ExecutionMemoryArchive,
): ExecutionMemoryInput {
  return {
    memory: {
      storageId: mount.storageId,
      versionId: mount.version,
      missingRootPolicy: mount.missingRootPolicy,
      ...archive.entry,
    },
    cacheWrites: archive.cacheWrites,
  };
}

/** Prepare the selected Memory archive for direct dispatch. */
export const prepareExecutionMemoryArchive$ = command(
  async (
    { get },
    owner: MemberMemoryOwner,
    head: MemberMemoryHead,
    signal: AbortSignal,
  ): Promise<ExecutionMemoryArchive> => {
    signal.throwIfAborted();
    const { s3Key, archiveSize, isEmpty, archiveCache, versionId } = head;
    if (isEmpty) {
      return { entry: { empty: true }, cacheWrites: [] };
    }
    if (!Number.isSafeInteger(archiveSize) || archiveSize <= 0) {
      throw new Error("Nonempty Memory archive size is invalid");
    }
    const request = readOnlyStorageSigningRequest({
      bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
      objectKey: `${s3Key}/archive.tar.gz`,
      storageVersionId: versionId,
      resolvedOrgId: owner.orgId,
    });
    const signed = await signStoragePresignedUrls({
      requests: [request],
      rows: archiveCache ? [archiveCache] : [],
      sign: get(publicPresignedGetUrlSigner$),
    });
    signal.throwIfAborted();
    const archiveUrl = signed.results.get(request.cacheKey)?.url;
    if (!archiveUrl) {
      throw new Error("Prepared Memory archive URL is missing");
    }
    return {
      entry: {
        archiveUrl,
        archiveSize,
      },
      cacheWrites: signed.freshValues,
    };
  },
);

// A cache miss never requires passing a bearer URL to a task. Recheck the
// owner's HEAD and sign only if the same revision still needs a cache entry.
export const warmMemoryArchive$ = command(
  async (
    { get, set },
    input: MemberMemoryOwner & { readonly versionId: string },
    signal: AbortSignal,
  ) => {
    const head = await get(createMemberMemoryHead(input));
    signal.throwIfAborted();
    if (head?.versionId !== input.versionId) {
      return;
    }
    const archive = await set(
      prepareExecutionMemoryArchive$,
      input,
      head,
      signal,
    );
    await set(persistStoragePresignedUrls$, archive.cacheWrites, signal);
  },
);
