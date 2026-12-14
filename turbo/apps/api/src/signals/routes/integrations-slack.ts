import { command, computed, type Computed } from "ccstate";
import type { infer as zInfer } from "zod";
import {
  slackOrgStatusSchema,
  integrationsSlackContract,
} from "@okouai/api-contracts/contracts/integrations-slack";
import { integrationsSlackDownloadFileContract } from "@okouai/api-contracts/contracts/integrations";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { and, eq } from "drizzle-orm";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { queryOf } from "../context/request";
import { request$ } from "../context/hono";
import { slackOrgStatus } from "../services/slack-data.service";
import { resolveSlackReadInstallation$ } from "../services/slack-read-access.service";
import { publishSlackAdminSignal$ } from "../services/slack-connect.service";
import {
  getFileInfo,
  isSlackApiClientError,
  isSlackFileShared,
} from "../../lib/slack-client";
import {
  fetchSlackFile,
  isSlackFileFetchError,
  MAX_SLACK_FILE_SIZE_BYTES,
} from "../external/slack-file-fetcher";
import { createSlackClient } from "../external/slack-message-client";
import { writeDb$ } from "../external/db";
import { publishUserSignal } from "../external/realtime";
import { decryptPersistentSecretValue } from "../services/crypto.utils";
import { userFeatureSwitchContext } from "../services/feature-switches.service";
import { getOAuthApiOrigin } from "../../lib/oauth-origin";
import { buildAppHomeView } from "../../lib/slack-webhook-blocks";
import {
  buildDownloadFileHeaders,
  jsonErrorResponse,
} from "../../lib/uploads-constants";
import type { RouteEntry } from "../route-entry";
import { settle } from "../utils";
import {
  removeSlackWorkspaceInstallation$,
  slackAccountConnection,
} from "../services/slack-workspace-identity.service";

const slackStatusInput$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  return {
    apiOrigin: getOAuthApiOrigin(get(request$).raw),
    orgId: auth.orgId,
    userId: auth.userId,
    orgRole: auth.orgRole,
  } as const;
});

const slackStatus$ = slackOrgStatus(slackStatusInput$);
const slackAccountOwner$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  return { orgId: auth.orgId, userId: auth.userId };
});
const accountConnection$ = slackAccountConnection(slackAccountOwner$);

const getSlackStatusInner$ = computed(async (get) => {
  const status = await get(slackStatus$);

  const statusFields = status.isConnected
    ? {
        workspaceName: status.workspaceName,
      }
    : {
        installUrl: status.installUrl,
        connectUrl: status.connectUrl,
      };
  const body: zInfer<typeof slackOrgStatusSchema> = {
    isConnected: status.isConnected,
    isInstalled: status.isInstalled,
    isAdmin: status.isAdmin,
    ...(!status.isInstalled && status.installUrl
      ? { installUrl: status.installUrl }
      : {}),
    ...statusFields,
    ...(status.scopeMismatch !== null && {
      scopeMismatch: status.scopeMismatch,
      reinstallUrl: status.reinstallUrl,
    }),
  };

  return { status: 200 as const, body };
});

function contractErrorResponse(
  status: 403 | 404,
  message: string,
  code: "FORBIDDEN" | "NOT_FOUND",
) {
  return {
    status,
    body: { error: { message, code } },
  };
}

const deleteSlackIntegrationQuery$ = queryOf(
  integrationsSlackContract.disconnect,
);

function decryptSlackInstallationToken(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly encryptedBotToken: string;
}): Computed<Promise<string>> {
  return computed(async (get): Promise<string> => {
    return await decryptPersistentSecretValue(
      args.encryptedBotToken,
      await get(userFeatureSwitchContext(args.orgId, args.userId)),
    );
  });
}

const uninstallSlackIntegration$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const [installation] = await db
      .select()
      .from(slackOrgInstallations)
      .where(eq(slackOrgInstallations.orgId, args.orgId))
      .limit(1);
    signal.throwIfAborted();

    if (!installation) {
      return contractErrorResponse(
        404,
        "No Slack installation found",
        "NOT_FOUND",
      );
    }

    const connections = await db
      .select({
        slackUserId: slackOrgConnections.slackUserId,
        userId: slackOrgConnections.userId,
      })
      .from(slackOrgConnections)
      .where(
        eq(slackOrgConnections.slackWorkspaceId, installation.slackWorkspaceId),
      );
    signal.throwIfAborted();

    if (connections.length > 0) {
      const client = createSlackClient(
        await get(
          decryptSlackInstallationToken({
            orgId: args.orgId,
            userId: args.userId,
            encryptedBotToken: installation.encryptedBotToken,
          }),
        ),
      );
      const view = buildAppHomeView({
        isLinked: false,
        isInstalled: false,
        botUserId: "",
        subtitle:
          "Connect your AI agents to Slack and interact with them through messages.",
      });
      await Promise.allSettled(
        connections.map((connection) => {
          return client.publishAppHome(connection.slackUserId, view);
        }),
      );
      signal.throwIfAborted();
    }

    await set(
      removeSlackWorkspaceInstallation$,
      installation.slackWorkspaceId,
      signal,
    );

    await set(
      publishSlackAdminSignal$,
      { orgId: args.orgId, topic: "slack:changed" },
      signal,
    );
    signal.throwIfAborted();

    await publishUserSignal(
      Array.from(
        new Set([
          args.userId,
          ...connections.map((connection) => {
            return connection.userId;
          }),
        ]),
      ),
      "slack:changed",
    );
    signal.throwIfAborted();

    return { status: 200 as const, body: { ok: true } };
  },
);

const disconnectSlackIntegration$ = command(
  async (
    { get, set },
    args: {
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const account = await get(accountConnection$);
    signal.throwIfAborted();
    if (!account) {
      return contractErrorResponse(
        404,
        "No Slack connection found",
        "NOT_FOUND",
      );
    }
    await db
      .delete(slackOrgConnections)
      .where(
        and(
          eq(slackOrgConnections.id, account.connection.id),
          eq(slackOrgConnections.userId, args.userId),
        ),
      );
    signal.throwIfAborted();
    await publishUserSignal([args.userId], "slack:changed");
    signal.throwIfAborted();
    return { status: 200 as const, body: { ok: true } };
  },
);

const deleteSlackIntegration$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const query = get(deleteSlackIntegrationQuery$);
    // Preserve initialization and error ordering before the admin check.
    set(writeDb$);

    if (query.action === "uninstall") {
      if (auth.orgRole !== "admin") {
        return contractErrorResponse(403, "Admin access required", "FORBIDDEN");
      }

      return await set(
        uninstallSlackIntegration$,
        { orgId: auth.orgId, userId: auth.userId },
        signal,
      );
    }

    return await set(
      disconnectSlackIntegration$,
      { userId: auth.userId },
      signal,
    );
  },
);

async function settleSlackError<T>(
  promise: Promise<T>,
  mapError: (error: unknown) => Response | null,
  signal: AbortSignal,
): Promise<
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly response: Response }
> {
  const result = await settle(promise, signal);
  if (result.ok) {
    return result;
  }
  const response = mapError(result.error);
  if (response) {
    return { ok: false, response };
  }
  throw result.error;
}

function slackApiErrorResponse(error: unknown): Response | null {
  if (!isSlackApiClientError(error)) {
    return null;
  }

  if (error.method === "files.info" && error.code === "file_not_found") {
    return jsonErrorResponse(
      404,
      `Slack file not found: ${error.code}`,
      "NOT_FOUND",
    );
  }

  return jsonErrorResponse(
    400,
    `Slack API error: ${error.code}`,
    "SLACK_ERROR",
  );
}

function slackFileFetchErrorResponse(error: unknown): Response | null {
  if (!isSlackFileFetchError(error)) {
    return null;
  }

  switch (error.code) {
    case "invalid-url": {
      return jsonErrorResponse(
        400,
        "Invalid Slack download URL",
        "BAD_REQUEST",
      );
    }
    case "too-large": {
      return jsonErrorResponse(
        413,
        `File exceeds maximum size of ${MAX_SLACK_FILE_SIZE_BYTES} bytes`,
        "PAYLOAD_TOO_LARGE",
      );
    }
    case "download-failed": {
      return jsonErrorResponse(
        502,
        `Failed to download file from Slack: ${error.statusCode ?? "unknown"}`,
        "BAD_GATEWAY",
      );
    }
    case "html-response": {
      return jsonErrorResponse(
        502,
        "Slack returned an unexpected response (likely expired token)",
        "BAD_GATEWAY",
      );
    }
  }

  return null;
}

const slackDownloadInstallation$ = command(
  async ({ set }, signal: AbortSignal) => {
    const result = await settleSlackError(
      set(resolveSlackReadInstallation$, {}, signal),
      slackApiErrorResponse,
      signal,
    );
    if (!result.ok) {
      return result.response;
    }
    const installation = result.value;
    if ("status" in installation) {
      return installation;
    }
    if (installation.kind !== "connected") {
      return jsonErrorResponse(
        404,
        "No Slack installation found for this org",
        "NOT_FOUND",
      );
    }
    return installation;
  },
);

const getSlackDownloadFileInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    get(organizationAuthContext$);
    const query = get(queryOf(integrationsSlackDownloadFileContract.download));
    const fileId = query.file_id;

    if (!fileId) {
      return jsonErrorResponse(
        400,
        "file_id query parameter is required",
        "BAD_REQUEST",
      );
    }

    const installation = await set(slackDownloadInstallation$, signal);
    signal.throwIfAborted();
    if ("status" in installation) {
      return installation;
    }
    const fileInfoResult = await settleSlackError(
      getFileInfo(installation.botToken, fileId, signal),
      slackApiErrorResponse,
      signal,
    );
    if (!fileInfoResult.ok) {
      return fileInfoResult.response;
    }
    const fileInfo = fileInfoResult.value;
    if (fileInfo.id !== fileId) {
      return jsonErrorResponse(
        404,
        "Slack file is unavailable to your connected account",
        "NOT_FOUND",
      );
    }
    const access = await settleSlackError(
      isSlackFileShared(
        installation.botToken,
        installation.slackUserId,
        fileInfo,
        signal,
        installation.source,
      ),
      slackApiErrorResponse,
      signal,
    );
    if (!access.ok) {
      return access.response;
    }
    if (!access.value) {
      return jsonErrorResponse(
        404,
        "Slack file is unavailable to your connected account",
        "NOT_FOUND",
      );
    }

    const downloadUrl = fileInfo.url_private_download ?? fileInfo.url_private;
    if (!downloadUrl) {
      return jsonErrorResponse(
        404,
        "File does not have a downloadable URL",
        "NOT_FOUND",
      );
    }

    if (fileInfo.size > MAX_SLACK_FILE_SIZE_BYTES) {
      return jsonErrorResponse(
        413,
        `File exceeds maximum size of ${MAX_SLACK_FILE_SIZE_BYTES} bytes`,
        "PAYLOAD_TOO_LARGE",
      );
    }

    const fileResponseResult = await settleSlackError(
      fetchSlackFile(downloadUrl, installation.botToken, signal),
      slackFileFetchErrorResponse,
      signal,
    );
    if (!fileResponseResult.ok) {
      return fileResponseResult.response;
    }
    const fileResponse = fileResponseResult.value;

    const responseContentType = fileResponse.headers.get("content-type") ?? "";
    if (responseContentType.includes("text/html")) {
      return jsonErrorResponse(
        502,
        "Slack returned an unexpected response (likely expired token)",
        "BAD_GATEWAY",
      );
    }

    const contentType =
      fileInfo.mimetype || responseContentType || "application/octet-stream";
    return new Response(fileResponse.body, {
      status: 200,
      headers: buildDownloadFileHeaders({
        contentType,
        filename: fileInfo.name ?? fileId,
        contentLength: fileResponse.headers.get("content-length"),
      }),
    });
  },
);

const slackReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

const slackDownloadAuth = {
  ...slackReadAuth,
  requiredCapability: "slack:read",
} as const;

export const integrationsSlackRoutes: readonly RouteEntry[] = [
  {
    route: integrationsSlackContract.getStatus,
    handler: authRoute(slackReadAuth, getSlackStatusInner$),
  },
  {
    route: integrationsSlackContract.disconnect,
    handler: authRoute(slackReadAuth, deleteSlackIntegration$),
  },
  {
    route: integrationsSlackDownloadFileContract.download,
    handler: authRoute(slackDownloadAuth, getSlackDownloadFileInner$),
  },
];
