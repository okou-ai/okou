import { liveArtifactFile$ } from "./artifact-file-share-access.service";
import type { SharedThreadAttachmentCopy } from "./shared-thread-attachments.service";
import type { PublicShareSegment } from "./chat-user-message.service";
import { randomUUID } from "node:crypto";
import type { SharedThreadAudience } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import {
  CURRENT_LINK_LAYOUT,
  linkLayoutSegment,
} from "@okouai/api-contracts/contracts/link-layout";
import { command } from "ccstate";
import { artifactFilenameExtension } from "@okouai/api-contracts/contracts/artifact-delivery";
import {
  artifactShareReferencePath,
  parseArtifactReference,
} from "@okouai/api-contracts/contracts/artifact-references";
import type { SharedMessage } from "@okouai/api-contracts/contracts/shared-threads";
import {
  sharedThreadArtifactPolicySchema,
  type SharedThreadArtifactPolicy,
} from "@okouai/api-contracts/contracts/shared-thread-artifacts";
import { apiBackendUrl } from "../../lib/api-backend-url";
import { env } from "../../lib/env";
import { hostedLinkOrigin } from "../../lib/link-layout";
import { artifactHash } from "../../lib/file-url";
import {
  copyArtifactShareObject,
  downloadS3BufferWithMaxBytes$,
  putS3Object,
  putHostedSitesS3Object,
} from "../external/s3";
import { settle } from "../utils";
import { mapConcurrent } from "../../lib/map-concurrent";
import {
  recordSharedThreadPhase,
  measureSharedThreadPhase,
} from "./shared-thread-telemetry";
import {
  ARTIFACT_REFERENCE_PATTERN as REFERENCE_PATTERN,
  artifactTextReferences,
} from "../../lib/artifact-text-references";
import {
  artifactFileReference,
  privateArtifactRecord$,
  privateArtifactsBucket,
  type PrivateArtifactRecord,
} from "./private-artifact-storage.service";
import { uploadedArtifactPreviewImageUrl$ } from "./uploaded-artifact.service";
import {
  ArtifactDeliveryAliasConflict,
  registerArtifactDelivery$,
} from "./artifact-delivery.service";
import {
  allocateSharedThreadArtifactReference$,
  artifactReferenceRecord$,
} from "./artifact-reference.service";

const MAX_RESOURCES = 100;

export class SharedThreadArtifactUnavailable extends Error {
  constructor() {
    super("A selected artifact or hosted dependency cannot be shared");
  }
}

type SnapshotTarget = SharedThreadArtifactPolicy["resources"][string];

interface SnapshotCopy {
  readonly bucket: string;
  readonly sourceKey: string;
  readonly sourceEtag?: string;
  readonly crossBucketSource?: {
    readonly bucket: string;
    readonly maxBytes: number;
  };
  readonly targetKey: string;
  readonly hosted: boolean;
  readonly body?: Buffer;
  readonly contentType?: string;
}

interface SnapshotResource {
  readonly token: string;
  readonly reference: string;
  readonly url: string;
  readonly deliveryUrl: string;
  readonly target: SnapshotTarget;
  readonly sourceKey?: string;
  readonly previewImageUrl?: string | null;
}

export interface SharedThreadArtifactPlan {
  readonly messages: SharedMessage[];
  readonly policy: SharedThreadArtifactPolicy;
  readonly copies: readonly SnapshotCopy[];
  readonly privateAttachmentIds: ReadonlySet<string>;
}

export function sharedThreadArtifactsBucket(): string {
  const bucket = env("R2_HOSTED_SITES_BUCKET_NAME");
  if (!bucket) {
    throw new Error("Shared conversation artifact storage is not configured");
  }
  return bucket;
}

function resourceUrl(token: string, target: SnapshotTarget): string {
  if (target.kind === "file") {
    const origin = env("PUBLIC_ARTIFACT_SHARES_BASE_URL");
    if (!origin) {
      throw new Error("Public artifact delivery is not configured");
    }
    return new URL(
      `/${token}${artifactFilenameExtension(target.filename)}`,
      origin,
    ).href;
  }
  return `${hostedLinkOrigin(CURRENT_LINK_LAYOUT, token)}/`;
}

interface ResourceReference {
  readonly id: string;
  readonly kind?: "file" | "html";
  readonly suffix: string;
  readonly key?: string;
}

type SnapshotSource =
  ResourceReference | { readonly kind: "snapshot"; readonly url: string };

function signedFileReference(url: URL): ResourceReference {
  const [bucket, ...segments] = decodeURIComponent(url.pathname.slice(1)).split(
    "/",
  );
  const key = segments.join("/");
  const id = /^private-artifacts\/([^/]+)\//u.exec(key)?.[1];
  if (bucket !== env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME") || !id) {
    throw new SharedThreadArtifactUnavailable();
  }
  return { id, key, suffix: url.hash };
}

const resourceReference$ = command(
  async (
    { set },
    value: string,
    signal: AbortSignal,
  ): Promise<SnapshotSource | null> => {
    const reference = parseArtifactReference(value, env("APP_URL"));
    if (reference) {
      if (reference.id) {
        return { id: reference.id, suffix: reference.fragment };
      }
      const record = await set(
        artifactReferenceRecord$,
        reference.hash,
        signal,
      );
      signal.throwIfAborted();
      if (record?.version === 3) {
        // Existing public snapshot links retain their original parent grant.
        return { kind: "snapshot", url: new URL(value, env("APP_URL")).href };
      }
      // Legacy share aliases grant viewing only. Source references still have
      // their ownership checked before any independent snapshot is published.
      if (record?.version !== 2) {
        throw new SharedThreadArtifactUnavailable();
      }
      // Hosted sites are public publications. Their links are shared as links,
      // never copied into a conversation snapshot.
      if (record.target.kind === "html") {
        return null;
      }
      return { id: record.target.id, suffix: reference.fragment };
    }
    const file = artifactFileReference(value);
    if (file) {
      return { id: file.id, suffix: "" };
    }
    const apiOrigin = apiBackendUrl();
    if (!URL.canParse(value)) {
      return null;
    }
    const url = new URL(value);
    if (url.username || url.password) {
      throw new SharedThreadArtifactUnavailable();
    }
    // Resolve managed signed dependencies by their owned storage identity;
    // possession of a signature itself never authorizes publication.
    if (url.hostname.endsWith(".r2.cloudflarestorage.com")) {
      return signedFileReference(url);
    }
    if (
      url.searchParams.has("X-Amz-Signature") ||
      (url.origin === new URL(apiOrigin).origin &&
        url.pathname.startsWith("/api/"))
    ) {
      throw new SharedThreadArtifactUnavailable();
    }
    return null;
  },
);

interface SnapshotOwner {
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly audience?: SharedThreadAudience;
}

/**
 * New shared conversations and their artifact snapshots are written only in
 * the current layout. The shared thread row stores this same segment, which
 * addresses the snapshot's policy and copies.
 */
export const SHARED_THREAD_LINK_LAYOUT_SEGMENT =
  linkLayoutSegment(CURRENT_LINK_LAYOUT);

const allocateSnapshotReference$ = command(
  async (
    { set },
    args: SnapshotOwner & {
      readonly id: string;
      readonly kind: "file" | "html";
      readonly filename: string;
      readonly reservedTokens: Set<string>;
    },
    signal: AbortSignal,
  ) => {
    const startedAt = performance.now();
    for (let attempt = 0; attempt < 10; attempt += 1) {
      const token = artifactHash(
        args.threadId,
        `${args.kind}:${args.id}:${attempt}`,
      );
      if (args.reservedTokens.has(token)) {
        continue;
      }
      // Reserve before awaiting storage: aliases with different extensions
      // still share the same token namespace in the snapshot policy.
      args.reservedTokens.add(token);
      const registered = await settle(
        set(
          registerArtifactDelivery$,
          {
            alias:
              args.kind === "file"
                ? `${token}${artifactFilenameExtension(args.filename)}`
                : token,
            targetKind: args.kind,
            record: {
              version: 1,
              kind: "thread-resource",
              publicBrand: SHARED_THREAD_LINK_LAYOUT_SEGMENT,
              threadId: args.threadId,
              publicToken: token,
              targetKind: args.kind,
              targetId: args.id,
            },
          },
          signal,
        ),
        signal,
      );
      if (registered.ok) {
        const reference = await set(
          allocateSharedThreadArtifactReference$,
          {
            threadId: args.threadId,
            publicBrand: SHARED_THREAD_LINK_LAYOUT_SEGMENT,
            publicToken: token,
            target: { kind: args.kind, id: args.id },
          },
          signal,
        );
        recordSharedThreadPhase({
          shareId: args.threadId,
          phase: "alias",
          durationMs: Math.round(performance.now() - startedAt),
          attempts: attempt + 1,
        });
        return {
          token,
          reference,
          url: new URL(
            artifactShareReferencePath(reference, args.filename),
            env("APP_URL"),
          ).href,
        };
      }
      if (!(registered.error instanceof ArtifactDeliveryAliasConflict)) {
        throw registered.error;
      }
    }
    throw new Error(
      "Unable to allocate a unique conversation artifact reference",
    );
  },
);

const privateFileSnapshot$ = command(
  async (
    { set },
    args: SnapshotOwner & {
      readonly reservedTokens: Set<string>;
      readonly preparedFile?: PrivateArtifactRecord;
    },
    reference: ResourceReference,
    signal: AbortSignal,
  ) => {
    if (reference.kind === "html") {
      return null;
    }
    const original =
      args.preparedFile ??
      (await set(privateArtifactRecord$, reference.id, signal));
    signal.throwIfAborted();
    if (original) {
      const file = await set(liveArtifactFile$, original, signal);
      if (
        !file ||
        file.userId !== args.userId ||
        file.orgId !== args.orgId ||
        !file.isReady ||
        (reference.key !== undefined && reference.key !== original.key)
      ) {
        throw new SharedThreadArtifactUnavailable();
      }
      const {
        token,
        reference: snapshotReference,
        url,
      } = await set(
        allocateSnapshotReference$,
        { ...args, id: file.id, kind: "file", filename: file.filename },
        signal,
      );
      const target: SnapshotTarget = {
        kind: "file",
        id: file.id,
        key: `private-artifacts/${file.id}/thread-shares/${args.threadId}/${token}/${encodeURIComponent(file.filename)}`,
        filename: file.filename,
        contentType: file.contentType,
      };
      const resource = {
        token,
        reference: snapshotReference,
        target,
        url,
        sourceKey: file.key,
        previewImageUrl: await set(
          privateFileSnapshotPreviewImage$,
          file,
          signal,
        ),
        deliveryUrl: resourceUrl(token, target),
      };
      signal.throwIfAborted();
      const copy: SnapshotCopy = {
        bucket: file.bucket,
        sourceKey: file.key,
        targetKey: target.key,
        hosted: false,
      };
      return { resource, copy };
    }
    return null;
  },
);

// Historical public uploads need a fresh private copy for a managed share;
// publishing another public attachment URL would bypass conversation access.
const legacyAttachmentSnapshot$ = command(
  async (
    { set },
    args: SnapshotOwner & {
      readonly reservedTokens: Set<string>;
      readonly id: string;
    },
    attachment: SharedThreadAttachmentCopy,
    signal: AbortSignal,
  ) => {
    const { token, reference, url } = await set(
      allocateSnapshotReference$,
      {
        ...args,
        kind: "file",
        filename: attachment.attachment.filename,
      },
      signal,
    );
    const target: SnapshotTarget = {
      kind: "file",
      id: args.id,
      key: `private-artifacts/${args.id}/thread-shares/${args.threadId}/${token}/${encodeURIComponent(attachment.attachment.filename)}`,
      filename: attachment.attachment.filename,
      contentType: attachment.attachment.contentType,
    };
    return {
      resource: {
        token,
        reference,
        url,
        target,
        deliveryUrl: resourceUrl(token, target),
        previewImageUrl: null,
      },
      copy: {
        bucket: privateArtifactsBucket(),
        crossBucketSource: {
          bucket: attachment.bucket,
          maxBytes: attachment.attachment.size,
        },
        sourceKey: attachment.sourceKey,
        targetKey: target.key,
        contentType: attachment.attachment.contentType,
        hosted: false,
      },
    };
  },
);

const privateFileSnapshotPreviewImage$ = command(
  async (
    { set },
    file: Pick<
      PrivateArtifactRecord,
      "id" | "userId" | "orgId" | "contentType"
    >,
    signal: AbortSignal,
  ) => {
    if (!file.contentType.startsWith("video/")) {
      return null;
    }
    return await set(
      uploadedArtifactPreviewImageUrl$,
      { id: file.id, userId: file.userId, orgId: file.orgId },
      signal,
    );
  },
);

function snapshotPolicy(
  args: SnapshotOwner,
  resources: ReadonlyMap<string, SnapshotResource>,
  previews: NonNullable<SharedThreadArtifactPolicy["previews"]>,
): SharedThreadArtifactPolicy {
  return sharedThreadArtifactPolicySchema.parse({
    ...(args.audience === undefined
      ? { version: 1 }
      : { version: 2, audience: args.audience, revision: randomUUID() }),
    threadId: args.threadId,
    ownerId: args.userId,
    orgId: args.orgId,
    publicBrand: SHARED_THREAD_LINK_LAYOUT_SEGMENT,
    status: "preparing",
    resources: Object.fromEntries(
      [...resources.values()].map((resource) => {
        return [resource.token, resource.target];
      }),
    ),
    ...(Object.keys(previews).length ? { previews } : {}),
  });
}

type SnapshotText = string | readonly PublicShareSegment[];

function snapshotTextReferences(content: SnapshotText): string[] {
  if (typeof content === "string") {
    return artifactTextReferences(content);
  }
  const references = new Set<string>();
  for (const { text } of content) {
    for (const reference of artifactTextReferences(text)) {
      references.add(reference);
    }
  }
  return [...references];
}

function replaceSnapshotReferences(
  content: SnapshotText,
  replacements: ReadonlyMap<string, string>,
): string {
  function replaceLinks(text: string, afterLabel = false, beforeLabel = false) {
    return text.replace(REFERENCE_PATTERN, (match, offset: number) => {
      const value = match.replace(/[.,;!]+$/u, "");
      const url = replacements.get(value) ?? value;
      const result = url + match.slice(value.length);
      // Public readers linkify the final plain text. Without a boundary they
      // can miss the scheme after a label or swallow the next label as a path.
      const left = afterLabel && offset === 0;
      const right = beforeLabel && offset + match.length === text.length;
      if ((left || right) && /^https?:\/\//u.test(url)) {
        return `${left ? " " : ""}${result}${right ? " " : ""}`;
      }
      return result;
    });
  }
  if (typeof content === "string") {
    return replaceLinks(content);
  }
  return content
    .map(({ text, workspaceLabel }, index) => {
      return (
        replaceLinks(text, index > 0, workspaceLabel !== "") + workspaceLabel
      );
    })
    .join("");
}

function snapshotReferenceUrl(
  reference: ResourceReference,
  resource: SnapshotResource,
): string {
  const fragmentIndex = reference.suffix.indexOf("#");
  const path =
    fragmentIndex === -1
      ? reference.suffix
      : reference.suffix.slice(0, fragmentIndex);
  const fragment =
    fragmentIndex === -1 ? "" : reference.suffix.slice(fragmentIndex);
  if (path) {
    throw new SharedThreadArtifactUnavailable();
  }
  return `${resource.url}${fragment}`;
}

const prepareSharedThreadPreviews$ = command(
  async (
    { set },
    args: SnapshotOwner & {
      readonly resources: Map<string, SnapshotResource>;
      readonly copies: SnapshotCopy[];
      readonly reservedTokens: Set<string>;
    },
    signal: AbortSignal,
  ) => {
    const { resources, copies } = args;
    const previews: NonNullable<SharedThreadArtifactPolicy["previews"]> = {};
    for (const resource of resources.values()) {
      if (!resource.previewImageUrl) {
        continue;
      }
      const reference = await set(
        resourceReference$,
        resource.previewImageUrl,
        signal,
      );
      signal.throwIfAborted();
      if (!reference || reference.kind === "snapshot") {
        throw new SharedThreadArtifactUnavailable();
      }
      let preview = resources.get(reference.id);
      if (!preview) {
        if (resources.size >= MAX_RESOURCES) {
          throw new SharedThreadArtifactUnavailable();
        }
        const snapshot = await set(
          privateFileSnapshot$,
          args,
          reference,
          signal,
        );
        if (!snapshot) {
          throw new SharedThreadArtifactUnavailable();
        }
        preview = snapshot.resource;
        resources.set(reference.id, preview);
        copies.push(snapshot.copy);
      }
      if (reference.key && reference.key !== preview.sourceKey) {
        throw new SharedThreadArtifactUnavailable();
      }
      signal.throwIfAborted();
      if (
        preview.target.kind !== "file" ||
        !preview.target.contentType.startsWith("image/")
      ) {
        throw new SharedThreadArtifactUnavailable();
      }
      previews[resource.token] = {
        token: preview.token,
        reference: preview.reference,
      };
    }
    return previews;
  },
);

function legacyAttachmentReferences(args: {
  readonly audience?: SharedThreadAudience;
  readonly attachmentCopies: ReadonlyMap<string, SharedThreadAttachmentCopy>;
}) {
  return new Map(
    args.audience === undefined
      ? []
      : [...args.attachmentCopies].flatMap(([id, copy]) => {
          return copy.privateRecord ? [] : [[copy.attachment.url, id] as const];
        }),
  );
}

export interface SharedThreadArtifactInput {
  readonly messages: readonly SharedMessage[];
  readonly segmentsByMessage: ReadonlyMap<
    number,
    readonly PublicShareSegment[]
  >;
  readonly attachmentCopies: ReadonlyMap<string, SharedThreadAttachmentCopy>;
}

/** Discover only the selected messages and their managed static dependencies. */
export const prepareSharedThreadArtifacts$ = command(
  async (
    { set },
    args: SnapshotOwner & SharedThreadArtifactInput,
    signal: AbortSignal,
  ): Promise<{
    messages: SharedMessage[];
    plan: SharedThreadArtifactPlan | null;
  }> => {
    const resources = new Map<string, SnapshotResource>();
    const pendingResources = new Map<string, Promise<SnapshotResource>>();
    const reservedTokens = new Set<string>();
    const copies: SnapshotCopy[] = [];
    const privateAttachmentIds = new Set<string>();
    const legacyAttachmentIds = legacyAttachmentReferences(args);

    async function allocate(reference: ResourceReference) {
      const attachment = args.attachmentCopies.get(reference.id);
      const preparedFile =
        attachment?.privateRecord?.isReady === true
          ? attachment.privateRecord
          : undefined;
      const file =
        args.audience !== undefined && attachment && !attachment.privateRecord
          ? await set(
              legacyAttachmentSnapshot$,
              { ...args, reservedTokens, id: reference.id },
              attachment,
              signal,
            )
          : await set(
              privateFileSnapshot$,
              { ...args, reservedTokens, preparedFile },
              reference,
              signal,
            );
      signal.throwIfAborted();
      if (!file) {
        throw new SharedThreadArtifactUnavailable();
      }
      if (preparedFile) {
        privateAttachmentIds.add(preparedFile.id);
      }
      resources.set(reference.id, file.resource);
      copies.push(file.copy);
      return file.resource;
    }

    async function resolve(
      reference: ResourceReference,
    ): Promise<SnapshotResource> {
      let pending = pendingResources.get(reference.id);
      if (!pending) {
        if (pendingResources.size >= MAX_RESOURCES) {
          throw new SharedThreadArtifactUnavailable();
        }
        pending = allocate(reference);
        pendingResources.set(reference.id, pending);
      }
      const resource = await pending;
      signal.throwIfAborted();
      if (reference.key && reference.key !== resource.sourceKey) {
        throw new SharedThreadArtifactUnavailable();
      }
      return resource;
    }

    // Resolution stays inside the owning action; no reactive capability is
    // passed through a command argument or escaping callback.
    async function rewrite(content: SnapshotText): Promise<string> {
      const replacements = new Map(
        await mapConcurrent(
          snapshotTextReferences(content),
          10,
          async (value) => {
            const source = value.replaceAll("&amp;", "&");
            const attachmentId = legacyAttachmentIds.get(source);
            const reference = attachmentId
              ? { id: attachmentId, suffix: "" }
              : await set(resourceReference$, source, signal);
            signal.throwIfAborted();
            if (!reference) {
              return [value, value] as const;
            }
            if (reference.kind === "snapshot") {
              return [value, reference.url] as const;
            }
            const resource = await resolve(reference);
            signal.throwIfAborted();
            return [value, snapshotReferenceUrl(reference, resource)] as const;
          },
        ),
      );
      signal.throwIfAborted();
      return replaceSnapshotReferences(content, replacements);
    }
    const messages: SharedMessage[] = [];
    for (const message of args.messages) {
      const attachments:
        NonNullable<SharedMessage["attachments"]>[number][] | undefined =
        message.attachments === undefined ? undefined : [];
      for (const attachment of message.attachments ?? []) {
        attachments?.push({
          ...attachment,
          url: await rewrite(attachment.url),
        });
      }
      messages.push({
        ...message,
        content: await rewrite(
          args.segmentsByMessage.get(message.messageIndex) ?? message.content,
        ),
        ...(attachments === undefined ? {} : { attachments }),
      });
    }
    if (resources.size === 0 && args.audience === undefined) {
      return { messages, plan: null };
    }
    const previews = await set(
      prepareSharedThreadPreviews$,
      { ...args, resources, copies, reservedTokens },
      signal,
    );
    const policy = snapshotPolicy(args, resources, previews);
    return {
      messages,
      plan: { messages, policy, copies, privateAttachmentIds },
    };
  },
);

export const copySharedThreadArtifacts$ = command(
  async ({ get, set }, plan: SharedThreadArtifactPlan, signal: AbortSignal) => {
    const result = await settle(
      measureSharedThreadPhase(
        {
          shareId: plan.policy.threadId,
          phase: "copy",
          copyCount: plan.copies.filter((copy) => {
            return copy.body === undefined;
          }).length,
          uploadCount: plan.copies.filter((copy) => {
            return copy.body !== undefined;
          }).length,
          resourceCount: Object.keys(plan.policy.resources).length,
        },
        mapConcurrent(
          plan.copies,
          plan.copies.some((copy) => {
            return copy.crossBucketSource !== undefined;
          })
            ? 1
            : 10,
          async (copy) => {
            signal.throwIfAborted();
            if (copy.crossBucketSource !== undefined) {
              const body = await set(
                downloadS3BufferWithMaxBytes$,
                {
                  bucket: copy.crossBucketSource.bucket,
                  key: copy.sourceKey,
                  maxBytes: copy.crossBucketSource.maxBytes,
                },
                signal,
              );
              await get(
                putS3Object(
                  copy.bucket,
                  copy.targetKey,
                  body,
                  copy.contentType ?? "application/octet-stream",
                  signal,
                ),
              );
              return;
            }
            await (copy.body !== undefined
              ? get(
                  putHostedSitesS3Object(
                    copy.bucket,
                    copy.targetKey,
                    copy.body,
                    copy.contentType ?? "application/octet-stream",
                    signal,
                  ),
                )
              : get(copyArtifactShareObject(copy, signal)));
          },
        ),
      ),
      signal,
    );
    if (!result.ok) {
      if (
        result.error instanceof Error &&
        ["NoSuchKey", "PreconditionFailed"].includes(result.error.name)
      ) {
        throw new SharedThreadArtifactUnavailable();
      }
      throw result.error;
    }
    signal.throwIfAborted();
  },
);
