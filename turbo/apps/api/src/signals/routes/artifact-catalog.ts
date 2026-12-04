import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { resolveArtifactLibraryPreviews$ } from "../services/artifact-library-previews.service";
import { setResHeader$ } from "../context/hono";
import { command } from "ccstate";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { notFound, resourceUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import {
  getArtifactCatalogEntry$,
  listArtifactCatalog$,
} from "../services/artifact-catalog.service";
import { ownedGoogleDriveThreadContext$ } from "../services/artifact-google-drive-authorization.service";
import { googleDriveArtifactDetailStatus$ } from "../services/google-drive-artifact-sync.service";
import { deleteArtifact$ } from "../services/artifact-deletion.service";
import {
  canUseArtifactLibraryReferences,
  readArtifactChatReferences$,
} from "../services/artifact-mention.service";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import type { RouteEntry } from "../route-entry";

const listArtifactCatalogInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const query = get(queryOf(artifactCatalogContract.list));
    if (
      query.direction !== undefined ||
      query.category !== undefined ||
      query.projectId !== undefined
    ) {
      const featureContext = await set(
        loadUserFeatureSwitchContext$,
        auth.orgId,
        auth.userId,
        signal,
      );
      signal.throwIfAborted();
      if (!isFeatureEnabled(FeatureSwitchKey.ArtifactLibrary, featureContext)) {
        return resourceUnavailable("Artifact library is not available");
      }
    }
    const result = await set(
      listArtifactCatalog$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        limit: query.limit,
        cursor: query.cursor,
        kind: query.kind,
        category: query.category,
        projectId: query.projectId,
        chatThreadId: query.chatThreadId,
        keyword: query.keyword,
        direction: query.direction,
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
        ...(query.projectId ? { projectId: query.projectId } : {}),
      },
    };
  },
);

const resolveLibraryPreviewsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const featureContext = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    if (!isFeatureEnabled(FeatureSwitchKey.ArtifactLibrary, featureContext)) {
      return resourceUnavailable("Artifact library is not available");
    }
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
      const featureContext = await set(
        loadUserFeatureSwitchContext$,
        auth.orgId,
        auth.userId,
        signal,
      );
      signal.throwIfAborted();
      if (
        !canUseArtifactLibraryReferences(
          auth.tokenType === "session",
          featureContext,
        )
      ) {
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
      artifact.kind === "shared-thread"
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

export const artifactCatalogRoutes: readonly RouteEntry[] = [
  {
    route: artifactLibraryPreviewsContract.resolve,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
      },
      resolveLibraryPreviewsInner$,
    ),
  },
  {
    route: artifactCatalogContract.list,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
      },
      listArtifactCatalogInner$,
    ),
  },
  {
    route: artifactCatalogContract.get,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
      },
      getArtifactCatalogEntryInner$,
    ),
  },
  {
    route: artifactCatalogContract.delete,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "artifact:write",
      },
      deleteArtifactInner$,
    ),
  },
];
