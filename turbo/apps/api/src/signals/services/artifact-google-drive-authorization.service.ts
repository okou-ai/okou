import { command, computed } from "ccstate";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { httpError } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import { DRIVE_MCP, workspaceMcpOnly } from "./google-workspace-access";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { alias } from "drizzle-orm/pg-core";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import { nowDate } from "../../lib/time";
import { and, eq, gt, inArray, isNotNull, isNull, or, sql } from "drizzle-orm";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { artifacts } from "@okouai/db/schema/artifact";
import { files } from "@okouai/db/schema/file";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  hostedDeployments,
  hostedSites,
  privateHostedDeployments,
} from "@okouai/db/runtime/hosted-site";

import { db$, writeDb$ } from "../external/db";
import {
  chatConnectorExecutionFromRows,
  chatConnectorExecutionReadPlan,
} from "./chat-connector-execution";
import { resolveFileUrl$ } from "./private-artifact-storage.service";
import {
  resolveCatalogFileId$,
  resolveCatalogSiteId$,
} from "./artifact-file-share-access.service";

const driveFeatures$ = createUserFeatureSwitchContext(organizationAuthContext$);

// Artifact actions can be performed by a human or an agent. The Google API
// calls run in the host, so the Run firewall alone cannot enforce this split.
export const driveArtifactRestriction$ = computed(async (get) => {
  if (
    get(organizationAuthContext$).tokenType === "session" ||
    !workspaceMcpOnly(await get(driveFeatures$))
  ) {
    return null;
  }
  return httpError(
    403,
    "FORBIDDEN",
    "Use google-workspace-drive-mcp for Drive agent tasks.",
  );
});

type DriveSlug = "google-drive" | typeof DRIVE_MCP;

// Only called for credentials loaded with the exact Drive slug and account ID.
export function driveTokenEnvironmentName(slug: string) {
  return slug === DRIVE_MCP ? "GOOGLE_DRIVE_MCP_TOKEN" : "GOOGLE_DRIVE_TOKEN";
}

export type DriveConnectorAccountResolution =
  | {
      readonly type: "resolved";
      readonly connectorId: string;
      readonly connectorSlug: DriveSlug;
    }
  | { readonly type: "connect"; readonly connectorSlug?: typeof DRIVE_MCP }
  | { readonly type: "unavailable" };

export const chatGoogleDriveAccount$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly threadId: string;
      readonly featureSwitchContext?: FeatureSwitchContext;
      readonly connectionId?: string;
      readonly runId?: string;
    },
    signal: AbortSignal,
  ): Promise<DriveConnectorAccountResolution> => {
    const { orgId, userId, threadId, runId } = args;
    const auth = get(organizationAuthContext$);
    const allowDriveMcp =
      !runId &&
      auth.tokenType === "session" &&
      auth.userId === userId &&
      auth.orgId === orgId &&
      args.featureSwitchContext !== undefined &&
      workspaceMcpOnly(args.featureSwitchContext);
    const rows = await set(writeDb$)
      .select()
      .from(
        chatConnectorExecutionReadPlan(
          runId
            ? { kind: "run", runId, orgId, userId }
            : { kind: "chat", chatThreadId: threadId, orgId, userId },
          allowDriveMcp ? DRIVE_MCP : "google-drive",
        ).as("drive_chat_accounts"),
      );
    signal.throwIfAborted();
    if (!rows.length) {
      return !runId && (await set(ownedGoogleDriveThreadContext$, args, signal))
        ? {
            type: "connect",
            ...(allowDriveMcp ? { connectorSlug: DRIVE_MCP } : {}),
          }
        : { type: "unavailable" };
    }
    return resolveChatDriveAccount(rows, args, allowDriveMcp);
  },
);

export function resolveChatDriveAccount(
  rows: Parameters<typeof chatConnectorExecutionFromRows>[0],
  args: { readonly threadId: string; readonly connectionId?: string },
  allowDriveMcp: boolean,
): DriveConnectorAccountResolution {
  const connectorSlug = allowDriveMcp ? DRIVE_MCP : "google-drive";
  const [current] = chatConnectorExecutionFromRows(rows).selections;
  const pinned = rows[0]?.selectedConnectionId;
  if (
    rows[0]?.chatThreadId !== args.threadId ||
    !current ||
    (pinned && pinned !== current.connectionId) ||
    (args.connectionId && args.connectionId !== current.connectionId)
  ) {
    return { type: "unavailable" };
  }
  return {
    type: "resolved",
    connectorId: current.connectionId,
    connectorSlug,
  };
}

// A signed-in member's explicit Save is scoped to this file. An explicit
// deny in either connector still wins, including for resumable uploads.
interface DriveMember {
  readonly orgId: string;
  readonly userId: string;
}
const drivePermissions = Object.freeze({
  save: ["search_files", "create_file", "files.write"],
  download: ["download_file_content", "files.get", "files.export"],
  metadata: ["get_file_metadata", "files.get"],
  status: ["search_files"],
} as const);
export const driveActionDenied$ = command(
  async (
    { set },
    owner: DriveMember,
    operation: keyof typeof drivePermissions,
    signal: AbortSignal,
  ) => {
    const [denial] = await set(writeDb$)
      .select({ id: grants.id })
      .from(grants)
      .where(
        and(
          eq(grants.orgId, owner.orgId),
          eq(grants.userId, owner.userId),
          inArray(grants.connectorSlug, [DRIVE_MCP, "google-drive"]),
          eq(grants.action, "deny"),
          or(isNull(grants.expiresAt), gt(grants.expiresAt, nowDate())),
          inArray(grants.permission, [
            "files.read",
            ...drivePermissions[operation],
          ]),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return Boolean(denial);
  },
);

// Only the Google subject and issuer identify the same account across grants.
// In particular a different default or a matching email is not sufficient.
export const matchingDriveOAuth$ = command(
  async (
    { set },
    owner: DriveMember,
    connectionId: string,
    signal: AbortSignal,
  ) => {
    const source = alias(connectors, "source_drive");
    const [row] = await set(writeDb$)
      .select({
        connectionId: connectors.id,
        sourceEmail: source.externalEmail,
        sourceSubject: source.externalId,
        sourceIssuer: source.externalIssuer,
        allowed: memberConnectorAccountAllowedSql(),
        needsReconnect: connectors.needsReconnect,
      })
      .from(source)
      .leftJoin(
        connectors,
        and(
          eq(connectors.orgId, source.orgId),
          eq(connectors.userId, source.userId),
          eq(connectors.connectorSlug, "google-drive"),
          eq(connectors.authMethod, "oauth"),
          eq(connectors.externalId, source.externalId),
          eq(connectors.externalIssuer, source.externalIssuer),
        ),
      )
      .where(
        and(
          eq(source.orgId, owner.orgId),
          eq(source.userId, owner.userId),
          eq(source.id, connectionId),
          eq(source.connectorSlug, DRIVE_MCP),
          isNotNull(source.externalId),
        ),
      );
    signal.throwIfAborted();
    return row;
  },
);

/** Validate the current view before using its account or agent context. */
export const ownedGoogleDriveThreadContext$ = command(
  async (
    { get },
    args: {
      readonly threadId: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const [thread] = await get(db$)
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, args.threadId),
          eq(chatThreads.orgId, args.orgId),
          eq(chatThreads.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return thread !== undefined;
  },
);

export interface OwnedGoogleDriveArtifact {
  readonly runId: string | null;
  readonly threadId: string | null;
  readonly source: "private-file" | "web" | "hosted";
  readonly externalId: string;
  readonly filename: string | null;
  readonly contentType: string | null;
  readonly url: string | null;
  readonly metadata: Record<string, unknown>;
}

const resolveHostedDriveArtifact$ = command(
  async (
    { set },
    args: {
      readonly siteId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly threadId: string | null;
      readonly title: string;
      readonly defaultArtifactKind: "hosted-site" | "presentation-html";
    },
    signal: AbortSignal,
  ): Promise<OwnedGoogleDriveArtifact | null> => {
    const db = set(writeDb$);
    const ownedSite = and(
      eq(hostedSites.id, args.siteId),
      eq(hostedSites.orgId, args.orgId),
      eq(hostedSites.userId, args.userId),
      isNull(hostedSites.deletedAt),
    );
    const [deployment] = await db
      .select({
        id: hostedDeployments.id,
        siteId: hostedSites.id,
        runId: hostedDeployments.runId,
        artifactUrl: hostedDeployments.artifactUrl,
        url: hostedDeployments.url,
        manifest: hostedDeployments.manifest,
        createdAt: hostedDeployments.createdAt,
        priority: sql`0`.mapWith(pgIntegerDecoder).as("priority"),
      })
      .from(hostedSites)
      .innerJoin(
        hostedDeployments,
        and(
          eq(hostedDeployments.id, hostedSites.activeDeploymentId),
          eq(hostedDeployments.siteId, hostedSites.id),
          eq(hostedDeployments.status, "ready"),
        ),
      )
      .where(ownedSite)
      .unionAll(
        db
          .select({
            id: privateHostedDeployments.id,
            siteId: hostedSites.id,
            runId: privateHostedDeployments.runId,
            artifactUrl: privateHostedDeployments.artifactUrl,
            url: privateHostedDeployments.url,
            manifest: privateHostedDeployments.manifest,
            createdAt: privateHostedDeployments.createdAt,
            priority: sql`1`.mapWith(pgIntegerDecoder).as("priority"),
          })
          .from(hostedSites)
          .innerJoin(
            privateHostedDeployments,
            and(
              eq(privateHostedDeployments.siteId, hostedSites.id),
              eq(privateHostedDeployments.orgId, args.orgId),
              eq(privateHostedDeployments.userId, args.userId),
              eq(privateHostedDeployments.status, "ready"),
            ),
          )
          .where(ownedSite),
      )
      .orderBy(sql`"priority" ASC, "created_at" DESC`)
      .limit(1);
    signal.throwIfAborted();
    if (!deployment) {
      return null;
    }
    const artifactKind =
      deployment.manifest.artifactKind ?? args.defaultArtifactKind;
    return {
      runId: deployment.runId,
      threadId: args.threadId,
      source: "hosted",
      externalId: deployment.id,
      filename: `${args.title}.html`,
      contentType: "text/html",
      url: deployment.artifactUrl ?? deployment.url,
      metadata: {
        artifactKind,
        deploymentId: deployment.id,
        siteId: deployment.siteId,
        ...(deployment.manifest.access
          ? { access: deployment.manifest.access }
          : {}),
      },
    };
  },
);

export const ownedDriveFileById$ = command(
  async (
    { set },
    args: {
      readonly fileId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly threadId: string | null;
      readonly sourceUrl?: string | null;
    },
    signal: AbortSignal,
  ): Promise<OwnedGoogleDriveArtifact | null> => {
    const [file] = await set(writeDb$)
      .select()
      .from(files)
      .where(
        and(
          eq(files.id, args.fileId),
          eq(files.orgId, args.orgId),
          eq(files.ownerUserId, args.userId),
          isNull(files.deletedAt),
          isNotNull(files.sizeBytes),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!file?.storageKey || !file.filename) {
      return null;
    }
    // An owned private file already has an identity. Its public-facing URL
    // would require reading the reference store just to recover that same ID.
    const isPrivate = file.storageKey.startsWith("private-artifacts/");
    const url = isPrivate
      ? null
      : (args.sourceUrl ??
        (await set(
          resolveFileUrl$,
          { id: file.id, storageKey: file.storageKey, filename: file.filename },
          signal,
        )));
    return {
      runId: null,
      threadId: args.threadId,
      source: isPrivate ? "private-file" : "web",
      externalId: file.id,
      filename: file.filename,
      contentType: file.contentType,
      url,
      metadata: {},
    };
  },
);

/** Authorize the stored resource via `artifacts`, `files`, and `hosted_sites` (zero legacy table reads). */
export const ownedGoogleDriveArtifact$ = command(
  async (
    { set },
    args: {
      readonly artifactId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly catalogOnly?: boolean;
    },
    signal: AbortSignal,
  ): Promise<OwnedGoogleDriveArtifact | null> => {
    const db = set(writeDb$);
    const [artifact] = await db
      .select()
      .from(artifacts)
      .where(
        and(
          eq(artifacts.id, args.artifactId),
          eq(artifacts.orgId, args.orgId),
          eq(artifacts.authorUserId, args.userId),
          isNull(artifacts.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    if (artifact) {
      if (artifact.kind === "hosted-site" || artifact.kind === "presentation") {
        const siteId = await set(
          resolveCatalogSiteId$,
          artifact.kind,
          artifact.entityId,
          signal,
        );
        if (!siteId) {
          return null;
        }
        return await set(
          resolveHostedDriveArtifact$,
          {
            siteId,
            orgId: args.orgId,
            userId: args.userId,
            threadId: artifact.chatThreadId,
            title: artifact.title,
            defaultArtifactKind:
              artifact.kind === "presentation"
                ? "presentation-html"
                : "hosted-site",
          },
          signal,
        );
      }
      const fileId = await set(
        resolveCatalogFileId$,
        artifact.kind,
        artifact.entityId,
        signal,
      );
      return fileId
        ? set(
            ownedDriveFileById$,
            {
              fileId,
              orgId: args.orgId,
              userId: args.userId,
              threadId: artifact.chatThreadId,
              sourceUrl: artifact.sourceUrl,
            },
            signal,
          )
        : null;
    }

    if (args.catalogOnly) {
      return null;
    }

    const directFile = await set(
      ownedDriveFileById$,
      {
        fileId: args.artifactId,
        orgId: args.orgId,
        userId: args.userId,
        threadId: null,
      },
      signal,
    );
    if (directFile) {
      return directFile;
    }

    const [deployment] = await db
      .select({
        siteId: hostedDeployments.siteId,
        manifest: hostedDeployments.manifest,
      })
      .from(hostedDeployments)
      .where(
        and(
          eq(hostedDeployments.id, args.artifactId),
          eq(hostedDeployments.orgId, args.orgId),
          eq(hostedDeployments.userId, args.userId),
          eq(hostedDeployments.status, "ready"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!deployment) {
      return null;
    }
    return await set(
      resolveHostedDriveArtifact$,
      {
        siteId: deployment.siteId,
        orgId: args.orgId,
        userId: args.userId,
        threadId: null,
        title: deployment.manifest.title ?? deployment.manifest.publicSlug,
        defaultArtifactKind: deployment.manifest.artifactKind ?? "hosted-site",
      },
      signal,
    );
  },
);
