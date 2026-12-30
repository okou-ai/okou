import { ownedArtifactLists$ } from "../context/artifact-directory";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { syncArtifacts$ } from "../services/artifact-sync.service";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { resolveArtifactLibraryPreviews$ } from "../services/artifact-library-previews.service";
import { setResHeader$ } from "../context/hono";
import { command } from "ccstate";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";

import { notFound, resourceUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import {
  getArtifactCatalogEntry$,
  listArtifactCatalog$,
} from "../services/artifact-catalog.service";
import {
  driveArtifactRestriction$,
  ownedGoogleDriveThreadContext$,
} from "../services/artifact-google-drive-authorization.service";
import { googleDriveArtifactDetailStatus$ } from "../services/google-drive-artifact-sync.service";
import { deleteArtifact$ } from "../services/artifact-deletion.service";
import { resolveArtifactSitePreview$ } from "../services/hosted-site-preview.service";
import { readArtifactChatReferences$ } from "../services/artifact-mention.service";
import type { RouteEntry } from "../route-entry";

const listArtifactCatalogInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const query = get(queryOf(artifactCatalogContract.list));
    const result = await set(
      listArtifactCatalog$,
      {
        ...query,
        orgId: auth.orgId,
        userId: auth.userId,
        ownedOnly: get(ownedArtifactLists$),
      },
      signal,
    );
    signal.throwIfAborted();
    if (!result) {
      return resourceUnavailable("Artifact cursor does not match this query");
    }

    const references =
      query.direction !== undefined && auth.tokenType === "session"
        ? await set(
            readArtifactChatReferences$,
            auth,
            result.artifacts.map(({ id }) => {
              return id;
            }),
            signal,
          )
        : undefined;
    return {
      status: 200 as const,
      body: {
        artifacts: result.artifacts.map((artifact) => {
          const chatReference = references?.get(artifact.id);
          return chatReference ? { ...artifact, chatReference } : artifact;
        }),
        nextCursor: result.nextCursor,
      },
    };
  },
);

const resolveLibraryPreviewsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const body = await get(
      bodyResultOf(artifactLibraryPreviewsContract.resolve),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const { artifactIds } = body.data;
    const previews = await set(
      resolveArtifactLibraryPreviews$,
      {
        artifactIds,
        expected: body.data.expected,
        orgId: auth.orgId,
        userId: auth.userId,
      },
      signal,
    );
    return { status: 200 as const, body: { previews } };
  },
);

const getArtifactCatalogEntryInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(artifactCatalogContract.get));
    const query = get(queryOf(artifactCatalogContract.get));
    const artifact = await set(
      getArtifactCatalogEntry$,
      {
        includeEditors: !query.sourceKind && !query.chatThreadId,
        artifactId: params.artifactId,
        sourceKind: query.sourceKind,
        orgId: auth.orgId,
        userId: auth.userId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!artifact) {
      return notFound("Artifact not found");
    }

    if (query.forChat) {
      set(setResHeader$, "Cache-Control", "private, no-store");
      if (auth.tokenType !== "session") {
        return resourceUnavailable("Artifact reference is unavailable");
      }
      const references = await set(
        readArtifactChatReferences$,
        auth,
        [artifact.id],
        signal,
      );
      const chatReference = references.get(artifact.id);
      return chatReference
        ? { status: 200 as const, body: { ...artifact, chatReference } }
        : notFound("Artifact reference is unavailable");
    }
    if (!query.chatThreadId) {
      return { status: 200 as const, body: artifact };
    }
    const context = {
      threadId: query.chatThreadId,
      orgId: auth.orgId,
      userId: auth.userId,
    };
    const ownedContext = await set(
      ownedGoogleDriveThreadContext$,
      context,
      signal,
    );
    signal.throwIfAborted();
    if (!ownedContext) {
      return notFound("Chat thread not found");
    }
    const drive =
      artifact.kind === "shared-thread" ||
      (await get(driveArtifactRestriction$))
        ? {}
        : await set(
            googleDriveArtifactDetailStatus$,
            {
              ...context,
              artifactId: artifact.id,
            },
            signal,
          );
    signal.throwIfAborted();
    return { status: 200 as const, body: { ...artifact, ...drive } };
  },
);

const previewArtifactCatalogEntryInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const { artifactId } = get(pathParamsOf(artifactCatalogContract.preview));
    const preview = await set(
      resolveArtifactSitePreview$,
      { artifactId, orgId: auth.orgId, userId: auth.userId },
      signal,
    );
    return preview
      ? { status: 200 as const, body: preview }
      : notFound("Artifact preview not found");
  },
);

const deleteArtifactInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const { artifactId } = get(pathParamsOf(artifactCatalogContract.delete));
    return await set(
      deleteArtifact$,
      { artifactId, orgId: auth.orgId, userId: auth.userId },
      signal,
    );
  },
);

const catalogAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  agentAccess: true,
} as const;

const sync$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { userId, orgId } = get(organizationAuthContext$);
  const { since } = get(queryOf(artifactSyncContract.read));
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await set(syncArtifacts$, { userId, orgId }, since, signal);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});
export const artifactCatalogRoutes: readonly RouteEntry[] = [
  {
    route: artifactSyncContract.read,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["session"],
      },
      sync$,
    ),
  },
  {
    route: artifactLibraryPreviewsContract.resolve,
    handler: authRoute(catalogAuth, resolveLibraryPreviewsInner$),
  },
  {
    route: artifactCatalogContract.list,
    handler: authRoute(catalogAuth, listArtifactCatalogInner$),
  },
  {
    route: artifactCatalogContract.get,
    handler: authRoute(catalogAuth, getArtifactCatalogEntryInner$),
  },
  {
    route: artifactCatalogContract.preview,
    handler: authRoute(catalogAuth, previewArtifactCatalogEntryInner$),
  },
  {
    route: artifactCatalogContract.delete,
    handler: authRoute(catalogAuth, deleteArtifactInner$),
  },
];
