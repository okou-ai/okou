import { editableFileArtifactId$ } from "../services/artifact-content-edits.service";
import {
  resolveInvitedArtifactFile$,
  resolveLiveArtifactFile$,
  signArtifactFileUrls$,
} from "../services/artifact-file-share-access.service";
import { officialStaticTemplatePreview } from "@okouai/core/official-static-template-preview";
import { inferMimetype } from "../../lib/mimetype";
import { readableHostedSiteMetadata$ } from "../services/hosted-site-preview.service";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { env } from "../../lib/env";
import { command, type Command } from "ccstate";
import {
  artifactReferencesContract,
  type DownloadFallbackFrom,
  parseArtifactReference,
} from "@okouai/api-contracts/contracts/artifact-references";
import {
  messageArtifactAddress,
  messageArtifactDriveStatus$,
  messageArtifactPreview,
  ownedMessageArtifact$,
} from "../services/message-artifact.service";
import { logger } from "../../lib/log";
import { driveArtifactRestriction$ } from "../services/artifact-google-drive-authorization.service";
import { notFound } from "../../lib/error";
import { authContext$, organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import {
  authorization$,
  requestLogContext$,
  setResHeader$,
} from "../context/hono";
import { pathParamsOf, queryOf } from "../context/request";
import { s3ObjectHead } from "../external/s3";
import { appDownloadPaywalled$ } from "../services/artifact-paywall.service";

import { uploadedArtifactPreviewImageUrl$ } from "../services/uploaded-artifact.service";
import {
  resolveArtifactShare$,
  resolveArtifactTargetShare$,
  lookupPublicArtifactUrl$,
  type PublicArtifactMiss,
} from "../services/artifact-shares.service";
import {
  artifactReferenceRecord$,
  type ArtifactReferenceRecord,
} from "../services/artifact-reference.service";
import { completedPrivateAttachmentSize } from "../services/private-artifact-storage.service";
import { resolveSharedThreadArtifactReference$ } from "../services/shared-thread-artifact-reference.service";
import type { RouteEntry } from "../route-entry";
import { getOwnedArtifactCatalogFromReference$ } from "../services/artifact-catalog.service";

const log = logger("api:artifact-download");

const artifactUnavailable = () => {
  return notFound("Artifact unavailable");
};

const chatReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  agentAccess: true,
} as const;

const withPrivateHeaders = <T>(handler: Command<Promise<T>, [AbortSignal]>) => {
  return command(async ({ set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    set(setResHeader$, "Referrer-Policy", "no-referrer");
    return await set(handler, signal);
  });
};

function okOrUnavailable<T>(body: T | null) {
  return body ? { status: 200 as const, body } : artifactUnavailable();
}

function byUrlPreviewResponse(args: {
  readonly url: string;
  readonly filename: string;
  readonly title?: string;
  readonly contentType: string;
  readonly size?: number | null;
  readonly previewImageUrl?: string | null;
  readonly artifactKind?: string;
}) {
  return {
    status: 200 as const,
    body: {
      url: args.url,
      filename: args.filename,
      ...(args.title ? { title: args.title } : {}),
      contentType: args.contentType,
      ...(typeof args.size === "number" ? { size: args.size } : {}),
      preview: messageArtifactPreview(args),
    },
  };
}

const ownerArtifact$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const { reference } = get(
    pathParamsOf(artifactReferencesContract.ownerArtifact),
  );
  const artifact = await set(
    getOwnedArtifactCatalogFromReference$,
    {
      reference,
      userId: auth.userId,
      orgId: auth.orgId,
    },
    signal,
  );
  return artifact
    ? { status: 200 as const, body: { artifactId: artifact.id } }
    : notFound("Artifact not found");
});

const resolveFileReference$ = command(
  async (
    { get, set },
    args: {
      readonly id: string;
      readonly ownerKind: "file" | "html" | "artifact" | undefined;
    },
    signal: AbortSignal,
  ) => {
    const { id, ownerKind } = args;
    const auth = get(authContext$);
    const live = await set(resolveLiveArtifactFile$, id, signal);
    signal.throwIfAborted();
    if (live) {
      const { file, artifact: activeArtifact } = live;
      if (ownerKind === "html") {
        return artifactUnavailable();
      }
      if (file.userId !== auth.userId || file.orgId !== auth.orgId) {
        if (ownerKind) {
          return artifactUnavailable();
        }
        const invited = await set(
          resolveInvitedArtifactFile$,
          { file, userId: auth.userId, artifact: activeArtifact },
          signal,
        );
        const shared =
          invited ??
          (await set(
            resolveArtifactTargetShare$,
            { target: { kind: "file", id }, userId: auth.userId },
            signal,
          ));
        return okOrUnavailable(shared);
      }
      // Older attachment composers do not call complete after a single PUT.
      // Verify the owned object exists before signing its preview; multipart
      // uploads remain unreadable until R2 publishes the completed object.
      const object = await get(s3ObjectHead(file.bucket, file.key));
      signal.throwIfAborted();
      if (object.kind === "missing") {
        return artifactUnavailable();
      }
      const signed = await set(signArtifactFileUrls$, file, signal);
      const previewImageUrl =
        activeArtifact?.thumbnail?.url ??
        (await set(uploadedArtifactPreviewImageUrl$, file, signal));
      signal.throwIfAborted();
      const sizeBytes =
        completedPrivateAttachmentSize(file) ??
        completedPrivateAttachmentSize({
          sizeBytes: object.contentLength ?? null,
        });
      return {
        status: 200 as const,
        body: {
          ...signed,
          filename: file.filename,
          contentType: file.contentType,
          ...(sizeBytes !== null ? { sizeBytes } : {}),
          ...(previewImageUrl ? { previewImageUrl } : {}),
          ...(activeArtifact
            ? { artifactId: activeArtifact.id, title: activeArtifact.title }
            : {}),
          target: { kind: "file" as const, id },
        },
      };
    }
    return null;
  },
);

const resolveReference$ = command(
  async (
    { get, set },
    {
      reference,
      ownerKind,
      record: knownRecord,
    }: {
      readonly reference: string;
      readonly ownerKind?: "file" | "html" | "artifact";
      readonly record?: ArtifactReferenceRecord | null;
    },
    signal: AbortSignal,
  ) => {
    const auth = get(authContext$);
    const parsed = parseArtifactReference(`/artifacts/${reference}`);
    if (!parsed) {
      return artifactUnavailable();
    }
    let id = parsed.id;
    let targetKind: "file" | "html" | undefined;
    if (id === null) {
      const record =
        knownRecord === undefined
          ? await set(artifactReferenceRecord$, parsed.hash, signal)
          : knownRecord;
      signal.throwIfAborted();
      if (!record) {
        return artifactUnavailable();
      }
      if (record.version === 3 || record.version === 1) {
        if (ownerKind) {
          return artifactUnavailable();
        }
        const shared =
          record.version === 3
            ? await set(
                resolveSharedThreadArtifactReference$,
                { ...record, viewerId: auth.userId },
                signal,
              )
            : await set(
                resolveArtifactShare$,
                { id: record.shareId, userId: auth.userId },
                signal,
              );
        return okOrUnavailable(shared);
      }
      id = record.target.id;
      targetKind = record.target.kind;
    }
    if (targetKind !== "html") {
      const file = await set(resolveFileReference$, { id, ownerKind }, signal);
      if (file) {
        return file;
      }
    }
    if (targetKind || ownerKind) {
      return artifactUnavailable();
    }
    return okOrUnavailable(
      await set(resolveArtifactShare$, { id, userId: auth.userId }, signal),
    );
  },
);

const byUrl$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { url } = get(queryOf(artifactReferencesContract.byUrl));
  const address = messageArtifactAddress(url);
  if (!address) {
    return artifactUnavailable();
  }
  const template = officialStaticTemplatePreview(address.url);
  if (template) {
    return byUrlPreviewResponse({
      ...template,
      url,
      contentType: template.contentType ?? inferMimetype(template.filename),
    });
  }
  const owner = get(organizationAuthContext$);
  const record =
    address.reference?.id === null
      ? await set(artifactReferenceRecord$, address.reference.hash, signal)
      : null;
  signal.throwIfAborted();
  const detail = await set(
    ownedMessageArtifact$,
    owner,
    { ...address, record },
    signal,
  );
  if (detail) {
    return { status: 200 as const, body: detail };
  }
  // References shared by a different owner and conversation snapshots keep their
  // established read authority. A grant never exposes the owner's controls.
  if (address.reference) {
    const result = await set(
      resolveReference$,
      {
        reference: address.reference.hash + address.reference.extension,
        record,
      },
      signal,
    );
    if (result.status === 200) {
      return byUrlPreviewResponse({
        url,
        filename: result.body.filename,
        title: "title" in result.body ? result.body.title : undefined,
        contentType: result.body.contentType,
        previewImageUrl: result.body.previewImageUrl,
        artifactKind:
          result.body.target.kind === "html" ? "hosted-site" : undefined,
      });
    }
  }
  if (address.siteSlug) {
    const site = await set(
      readableHostedSiteMetadata$,
      {
        publicSlug: address.siteSlug,
        hostname: address.url.hostname,
        userId: owner.userId,
      },
      signal,
    );
    if (site) {
      return byUrlPreviewResponse({
        url,
        filename: site.filename,
        title: site.title,
        contentType: "text/html",
        size: site.size,
        artifactKind: site.artifactKind,
      });
    }
  }
  return artifactUnavailable();
});

const resolve$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { kind } = get(queryOf(artifactReferencesContract.resolve));
  const { reference } = get(pathParamsOf(artifactReferencesContract.resolve));
  const resolved = await set(
    resolveReference$,
    { reference, ownerKind: kind === "editable-file" ? undefined : kind },
    signal,
  );
  if (resolved.status !== 200) {
    return resolved;
  }
  const auth = get(authContext$);
  const editorArtifactId =
    !("sharedThreadSnapshot" in resolved.body) &&
    resolved.body.target.kind === "file"
      ? await set(
          editableFileArtifactId$,
          resolved.body.target.id,
          auth,
          signal,
        )
      : undefined;
  if (kind === "editable-file" && !editorArtifactId) {
    return notFound("File editing is unavailable");
  }
  const body = {
    ...resolved.body,
    ...(editorArtifactId ? { editorArtifactId } : {}),
  };
  // Standalone conversation snapshots retain their independent sharing authority.
  if (
    resolved.status === 200 &&
    !("sharedThreadSnapshot" in resolved.body) &&
    (await set(appDownloadPaywalled$, signal))
  ) {
    const downloadUrl = new URL(
      artifactDownloadsContract.download.path.replace(
        ":reference",
        encodeURIComponent(reference),
      ),
      env("OKOU_API_BACKEND_URL"),
    ).href;
    return {
      ...resolved,
      body: { ...body, downloadUrl, downloadAllowed: false },
    };
  }
  return { ...resolved, body };
});

const resolvePublicReference$ = command(
  async (
    { get, set },
    {
      reference,
      downloadFallbackFrom,
    }: { reference: string; downloadFallbackFrom?: DownloadFallbackFrom },
    signal: AbortSignal,
  ) => {
    // Keep the authority decision private; only a terminal download miss is diagnostic.
    function unavailable(
      reason:
        | PublicArtifactMiss
        | "invalid_reference"
        | "reference_record_missing"
        | "shared_snapshot_unavailable",
    ) {
      signal.throwIfAborted();
      if (downloadFallbackFrom) {
        log.warn("Attachment download unavailable", {
          ...get(requestLogContext$),
          downloadFallbackFrom,
          reason,
        });
      }
      return notFound("Artifact unavailable");
    }
    const parsed = parseArtifactReference(`/artifacts/${reference}`);
    if (!parsed) {
      return unavailable("invalid_reference");
    }
    const record =
      parsed.id === null
        ? await set(artifactReferenceRecord$, parsed.hash, signal)
        : null;
    signal.throwIfAborted();
    if (record?.version === 3) {
      const shared = await set(
        resolveSharedThreadArtifactReference$,
        record,
        signal,
      );
      return shared
        ? {
            status: 200 as const,
            body: {
              url: shared.url,
              expiresAt: shared.expiresAt,
              downloadUrl: shared.downloadUrl,
              sharedThreadSnapshot: shared.sharedThreadSnapshot,
              ...("site" in shared ? { site: shared.site } : {}),
              preview: {
                filename: shared.filename,
                contentType: shared.contentType,
                ...(shared.previewImageUrl
                  ? { previewImageUrl: shared.previewImageUrl }
                  : {}),
              },
            },
          }
        : unavailable("shared_snapshot_unavailable");
    }
    const target =
      parsed.id !== null
        ? { id: parsed.id }
        : record?.version === 1
          ? { id: record.shareId, kind: "share" as const }
          : record?.target;
    if (!target) {
      return unavailable("reference_record_missing");
    }
    const result = await set(lookupPublicArtifactUrl$, target, signal);
    return result.unavailable !== undefined
      ? unavailable(result.unavailable)
      : { status: 200 as const, body: result };
  },
);

const read$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { reference } = get(pathParamsOf(artifactReferencesContract.read));
  const result = await set(resolveReference$, { reference }, signal);
  if (result.status === 200) {
    return {
      status: 200 as const,
      body: {
        url: result.body.url,
        filename: result.body.filename,
        contentType: result.body.contentType,
      },
    };
  }
  // Public content remains readable outside its originating organization,
  // just as it is in the artifact viewer.
  const published = await set(resolvePublicReference$, { reference }, signal);
  return published.status === 200
    ? {
        status: 200 as const,
        body: { url: published.body.url, ...published.body.preview },
      }
    : published;
});

const authorizedRead$ = authRoute({ agentAccess: true }, read$);

const authorizedResolve$ = authRoute({}, resolve$);
const authorizedTypedResolve$ = authRoute({ agentAccess: true }, resolve$);

export const artifactReferenceRoutes: readonly RouteEntry[] = [
  {
    route: artifactReferencesContract.byUrl,
    handler: authRoute(chatReadAuth, byUrl$),
  },
  {
    route: artifactReferencesContract.driveStatus,
    handler: authRoute(
      chatReadAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setResHeader$, "Cache-Control", "private, no-store");
        const restricted = await get(driveArtifactRestriction$);
        signal.throwIfAborted();
        if (restricted) {
          return restricted;
        }
        const { publicationId } = get(
          pathParamsOf(artifactReferencesContract.driveStatus),
        );
        const { chatThreadId } = get(
          queryOf(artifactReferencesContract.driveStatus),
        );
        return okOrUnavailable(
          await set(
            messageArtifactDriveStatus$,
            get(organizationAuthContext$),
            publicationId,
            chatThreadId,
            signal,
          ),
        );
      }),
    ),
  },
  {
    route: artifactReferencesContract.ownerArtifact,
    handler: authRoute(chatReadAuth, ownerArtifact$),
  },
  {
    route: artifactReferencesContract.read,
    handler: withPrivateHeaders(authorizedRead$),
  },
  {
    route: artifactDownloadsContract.publicFiles,
    handler: withPrivateHeaders(
      command(async ({ get, set }, signal: AbortSignal) => {
        const { reference } = get(
          pathParamsOf(artifactDownloadsContract.publicFiles),
        );
        const result = await set(
          resolvePublicReference$,
          { reference },
          signal,
        );
        return result.status === 200 &&
          "site" in result.body &&
          result.body.site
          ? { status: 200 as const, body: result.body.site }
          : artifactUnavailable();
      }),
    ),
  },
  {
    route: artifactReferencesContract.publicUrl,
    handler: withPrivateHeaders(
      command(async ({ get, set }, signal: AbortSignal) => {
        const { reference } = get(
          pathParamsOf(artifactReferencesContract.publicUrl),
        );
        const { downloadFallbackFrom } = get(
          queryOf(artifactReferencesContract.publicUrl),
        );
        return await set(
          resolvePublicReference$,
          { reference, downloadFallbackFrom },
          signal,
        );
      }),
    ),
  },
  {
    route: artifactReferencesContract.resolve,
    handler: withPrivateHeaders(
      command(async ({ get, set }, signal: AbortSignal) => {
        const { kind } = get(queryOf(artifactReferencesContract.resolve));
        if (kind === undefined && !get(authorization$)) {
          const { reference } = get(
            pathParamsOf(artifactReferencesContract.resolve),
          );
          const parsed = parseArtifactReference(`/artifacts/${reference}`);
          const record =
            parsed?.id === null
              ? await set(artifactReferenceRecord$, parsed.hash, signal)
              : null;
          signal.throwIfAborted();
          if (record?.version === 3) {
            return okOrUnavailable(
              await set(resolveSharedThreadArtifactReference$, record, signal),
            );
          }
        }
        return await set(
          kind === undefined ? authorizedResolve$ : authorizedTypedResolve$,
          signal,
        );
      }),
    ),
  },
];
