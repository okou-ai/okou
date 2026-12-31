import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { artifactSnapshot } from "../../../mocks/artifact-snapshot.ts";
import { mockMessageArtifactDetails } from "./chat-attachment-test-helpers.ts";
import { catalogFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import {
  artifactCatalogContract,
  type ArtifactDetail,
  type ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  browserContract,
  type BrowserSession,
} from "@okouai/api-contracts/contracts/browser";
import {
  connectorCatalogContract,
  type PublicConnectorCatalogStatusItem,
} from "@okouai/api-contracts/contracts/connector-catalog";
import { builtinConnectorsMainContract } from "@okouai/api-contracts/contracts/connectors";

import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import { screen, within } from "@testing-library/react";
import { click, queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

export const NAVIGATION_ARTIFACT_THREAD_ID =
  "b0000000-0000-4000-a000-000000000920";
export const NAVIGATION_ARTIFACT_RUN_ID = "navigation-artifact-run";
const GOOGLE_DRIVE_CONNECTION_ID = "d0000000-0000-4000-a000-000000000921";

const CREATED_AT = "2026-09-01T12:00:00.000Z";
const UPDATED_AT = "2026-09-01T12:01:00.000Z";

export async function openResourceArtifact(
  title: string,
  container: ParentNode = document.body,
) {
  click(buttonNamed("Artifacts and chats", container));
  const resources = await screen.findByRole("dialog", {
    name: "Artifacts and chats",
  });
  const label = await within(resources).findByText(title);
  const artifact = label.closest("button");
  if (!artifact) {
    throw new Error(`Expected an artifact button for ${title}`);
  }
  click(artifact);
}

export function artifactSummary(
  id: string,
  kind: Exclude<ArtifactSummary["kind"], "shared-thread">,
  title: string,
): ArtifactSummary {
  return {
    id,
    kind,
    title,
    thumbnail: null,
    createdAt: CREATED_AT,
    updatedAt: UPDATED_AT,
  };
}

export function fileArtifactDetail(
  summary: ArtifactSummary,
  options: {
    readonly contentType: string;
    readonly fileId: string;
    readonly filename: string;
    readonly url: string;
  },
): ArtifactDetail {
  return {
    ...summary,
    kind: "file",
    file: {
      id: options.fileId,
      filename: options.filename,
      contentType: options.contentType,
      size: 128,
      url: options.url,
      previewImageUrl: null,
    },
  };
}

export function imageArtifactDetail(
  summary: ArtifactSummary,
  options: {
    readonly fileId: string;
    readonly filename: string;
    readonly url: string;
  },
): ArtifactDetail {
  return {
    ...summary,
    kind: "image",
    file: {
      id: options.fileId,
      filename: options.filename,
      contentType: "image/png",
      size: 1024,
      url: options.url,
      previewImageUrl: null,
    },
    model: "gpt-image-1",
    provider: "openai",
  };
}

export function hostedSiteArtifactDetail(
  summary: ArtifactSummary,
  options: {
    readonly siteId: string;
    readonly slug: string;
    readonly url: string;
  },
): ArtifactDetail {
  return {
    ...summary,
    kind: "hosted-site",
    site: {
      id: options.siteId,
      slug: options.slug,
      publicSlug: options.slug,
      url: options.url,
      deploymentVersion: 3,
      entrypoint: "index.html",
      spaFallback: true,
    },
  };
}

interface MockArtifactRunFile {
  readonly id: string;
  readonly artifactId?: string;
  readonly googleDriveConnectionId?: string;
  readonly filename: string;
  readonly contentType: string;
  readonly size: number;
  readonly url: string;
  readonly createdAt: string;
  readonly googleDriveSync?: ArtifactDetail["googleDriveSync"];
}

interface MockArtifactRun {
  readonly runId: string;
  readonly files: readonly MockArtifactRunFile[];
}

export function artifactRun(options: {
  readonly artifactId?: string;
  readonly googleDriveConnectionId?: string;
  readonly contentType: string;
  readonly fileId: string;
  readonly filename: string;
  readonly googleDriveSync?: ArtifactDetail["googleDriveSync"];
  readonly url: string;
}): MockArtifactRun {
  return {
    runId: NAVIGATION_ARTIFACT_RUN_ID,
    files: [
      {
        id: options.fileId,
        ...(options.artifactId ? { artifactId: options.artifactId } : {}),
        ...(options.googleDriveConnectionId
          ? { googleDriveConnectionId: options.googleDriveConnectionId }
          : {}),
        filename: options.filename,
        contentType: options.contentType,
        size: 128,
        url: options.url,
        createdAt: CREATED_AT,
        ...(options.googleDriveSync === undefined
          ? {}
          : { googleDriveSync: options.googleDriveSync }),
      },
    ],
  };
}

interface MockArtifactConversationOptions {
  readonly artifactRuns?: () => readonly MockArtifactRun[];
  readonly browserSession?: () => BrowserSession | null;
  readonly catalog: readonly ArtifactSummary[];
  readonly chatEvents?: MockChatEventInput[];
  readonly details?: ReadonlyMap<string, ArtifactDetail | null>;
  readonly getDetail?: (artifactId: string) => ArtifactDetail | null;
  readonly onDetailQuery?: (chatThreadId: string | undefined) => void;
  readonly activeRunIds?: readonly string[];
}

export function mockArtifactConversation(
  context: TestContext,
  options: MockArtifactConversationOptions,
): void {
  mockChatLifecycle(context, {
    threadId: NAVIGATION_ARTIFACT_THREAD_ID,
    threadTitle: "Artifact navigation",
    chatEvents: options.chatEvents,
    activeRunIds: options.activeRunIds ? [...options.activeRunIds] : undefined,
  });

  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(
      200,
      artifactSnapshot(options.catalog, NAVIGATION_ARTIFACT_THREAD_ID),
    );
  });
  context.mocks.api(
    artifactCatalogContract.get,
    ({ params, query, respond }) => {
      options.onDetailQuery?.(query.chatThreadId);
      const detail = options.getDetail
        ? options.getDetail(params.artifactId)
        : (options.details?.get(params.artifactId) ?? null);
      return detail === null
        ? respond(404, {
            error: {
              code: "ARTIFACT_NOT_FOUND",
              message: "Artifact not found",
            },
          })
        : respond(200, detail);
    },
  );
  mockMessageArtifactDetails(context, () => {
    return (options.artifactRuns?.() ?? []).flatMap((run) => {
      return run.files;
    });
  });
  context.mocks.api(browserContract.get, ({ respond }) => {
    const browser = options.browserSession?.() ?? null;
    return browser === null
      ? respond(404, {
          error: {
            code: "BROWSER_NOT_FOUND",
            message: "Managed browser not found",
          },
        })
      : respond(200, { browser });
  });
  context.mocks.api(builtinConnectorsMainContract.list, ({ respond }) => {
    return respond(200, {
      connectors: [],
    });
  });
  context.mocks.api(connectorCatalogContract.status, ({ respond }) => {
    return respond(200, { connectors: [] });
  });
}

export function googleDriveCatalogItem(
  connectionStatus: "connected" | "not-connected" | "reconnect-required",
): PublicConnectorCatalogStatusItem {
  return catalogFixture({
    slug: "google-drive",
    label: "Google Drive",
    description: "Store generated files in Google Drive.",
    icon: {
      url: "https://icons.example.test/google-drive.svg",
      invertInDarkMode: false,
    },
    category: "storage",
    generation: [],
    tags: ["storage"],
    authMethods: [
      {
        id: "oauth",
        label: "Google",
        description: null,
        grantKind: "auth-code",
        supportsRefresh: true,
        manualFields: [],
        startOptions: [],
      },
    ],
    permissionSummary: {
      hasPermissions: false,
      permissionCount: 0,
      hasCategories: false,
      hasDefaultPolicyOverrides: false,
    },
    singleAuthCodeAuthMethodId: "oauth",
    connectNotice: null,
    account:
      connectionStatus === "not-connected"
        ? undefined
        : {
            id: GOOGLE_DRIVE_CONNECTION_ID,
            authMethod: "oauth",
            externalUsername: "drive-user",
            externalEmail: "drive-user@example.test",
            reconnectReason:
              connectionStatus === "reconnect-required"
                ? "authorization_expired_or_revoked"
                : null,
            connectionStatus,
          },
  });
}

function queryButtonNamed(
  name: string,
  container: ParentNode = document.body,
): HTMLElement | null {
  return (
    queryAllByRoleFast("button", container).find((candidate) => {
      return (
        candidate.getAttribute("aria-label") === name ||
        candidate.textContent?.trim() === name
      );
    }) ?? null
  );
}

export function buttonNamed(
  name: string,
  container: ParentNode = document.body,
): HTMLElement {
  const button = queryButtonNamed(name, container);
  if (!button) {
    throw new Error(`Button not found: ${name}`);
  }
  return button;
}
