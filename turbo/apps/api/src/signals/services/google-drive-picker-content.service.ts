import { command } from "ccstate";
import { base64, object, type infer as Infer } from "zod";
import type { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import {
  badRequestMessage,
  providerUnavailable,
  resourceUnavailable,
} from "../../lib/error";
import { now } from "../../lib/time";
import { safeSync, settle } from "../utils";
import {
  DRIVE_MCP,
  DRIVE_MCP_ENDPOINT,
  workspaceMcpOnly,
} from "./google-workspace-access";
import {
  chatGoogleDriveAccount$,
  driveActionDenied$,
  matchingDriveOAuth$,
} from "./artifact-google-drive-authorization.service";
import { effectivePickerAccount$ } from "./google-drive-picker.service";
import {
  loadDriveConnection$,
  refreshDriveAccessToken$,
} from "./google-drive-artifact-sync.service";
import {
  consumeDriveAnswer$,
  requestDriveApproval$,
  uploadFingerprint,
} from "./google-drive-review.service";
import { completeResult } from "./google-drive-mcp.service";
import { callWorkspaceMcp } from "./google-workspace-mcp";

type Download = Infer<typeof googleDrivePickerContract.download.body> & {
  readonly orgId: string;
  readonly userId: string;
  readonly featureSwitchContext: FeatureSwitchContext;
};

const fileContent = object({ content: base64() });

// Picker has its own explicitly selected regular account. Use the chat's
// MCP connection only when both grants identify the same Google account.
const downloadAccess$ = command(
  async ({ set }, args: Download, signal: AbortSignal) => {
    const { orgId, userId, connectionId, chatThreadId, featureSwitchContext } =
      args;
    const denied = resourceUnavailable("Google Drive access is unavailable");
    if (
      !workspaceMcpOnly(featureSwitchContext, DRIVE_MCP) ||
      (await set(driveActionDenied$, args, "download", signal))
    ) {
      return denied;
    }
    const account = await set(
      effectivePickerAccount$,
      { orgId, userId, chatThreadId, requestedConnectionId: connectionId },
      signal,
    );
    if (account.kind !== "account" || account.authMethod !== "oauth") {
      return denied;
    }
    const resolution = await set(
      chatGoogleDriveAccount$,
      { orgId, userId, threadId: chatThreadId, featureSwitchContext },
      signal,
    );
    if (resolution.type === "unavailable") {
      return denied;
    }
    const picker = { status: 200, body: { kind: "picker" } } as const;
    if (resolution.type !== "resolved") {
      return args.answer ? denied : picker;
    }
    const match = await set(
      matchingDriveOAuth$,
      args,
      resolution.connectorId,
      signal,
    );
    if (!match) {
      return denied;
    }
    if (match.connectionId !== connectionId) {
      return args.answer ? denied : picker;
    }
    if (!match.allowed || match.needsReconnect) {
      return denied;
    }
    const grant = await set(
      loadDriveConnection$,
      { orgId, userId, resolution, featureSwitchContext, download: true },
      signal,
    );
    if (grant.type !== "ready") {
      return denied;
    }
    const { connection } = grant.tokens;
    if (
      connection.connectorSlug !== DRIVE_MCP ||
      !connection.externalId ||
      !connection.externalEmail
    ) {
      return denied;
    }
    let accessToken = grant.tokens.accessToken;
    if (
      connection.tokenExpiresAt &&
      connection.tokenExpiresAt.getTime() <= now() + 60_000
    ) {
      const refresh = await set(
        refreshDriveAccessToken$,
        { orgId, userId, connection, featureSwitchContext },
        signal,
      );
      if (refresh.type !== "ok") {
        return denied;
      }
      accessToken = refresh.accessToken;
    }
    return {
      accessToken,
      subject: connection.externalId,
      email: connection.externalEmail,
      connectionId: connection.connectorId,
    };
  },
);

export const downloadPickedFile$ = command(
  async ({ set }, args: Download, signal: AbortSignal) => {
    const access = await set(downloadAccess$, args, signal);
    signal.throwIfAborted();
    if ("status" in access) {
      return access;
    }
    const { orgId, userId, chatThreadId, fileId, exportMimeType, answer } =
      args;
    const input = { fileId, ...(exportMimeType ? { exportMimeType } : {}) };
    const toolName = "download_file_content";
    const owner = {
      orgId,
      userId,
      chatThreadId,
      connectionId: access.connectionId,
      email: access.email,
      fingerprint: uploadFingerprint(
        { toolName, input, subject: access.subject, picker: args.connectionId },
        null,
      ),
    };
    const prior = answer
      ? await set(consumeDriveAnswer$, owner, answer, signal)
      : null;
    if (answer && prior?.step.phase !== "download") {
      return badRequestMessage(
        "This Drive confirmation is no longer available.",
      );
    }
    const response = await settle(
      callWorkspaceMcp(
        { endpoint: DRIVE_MCP_ENDPOINT, accessToken: access.accessToken },
        toolName,
        input,
        prior?.replay ?? {},
        signal,
      ),
      signal,
    );
    const unavailable = providerUnavailable(
      "Google Drive did not return the file.",
    );
    if (!response.ok) {
      return unavailable;
    }
    if (answer?.choice === "DENY_ONCE" || response.value.isError) {
      return resourceUnavailable("Google Drive did not allow this download.");
    }
    if (response.value.resultType === "input_required") {
      const approval = await set(
        requestDriveApproval$,
        owner,
        {
          step: { phase: "download", index: 0, parent: fileId },
          toolName,
          result: response.value,
        },
        signal,
      );
      if (!approval) {
        return unavailable;
      }
      return {
        status: 403,
        body: {
          error: {
            code: "GOOGLE_DRIVE_REVIEW_REQUIRED",
            message: "Review this download to continue.",
          },
          approval,
        },
      } as const;
    }
    const decoded = safeSync(() => {
      return fileContent.parse(completeResult(response.value));
    });
    if ("error" in decoded) {
      return unavailable;
    }
    return {
      status: 200,
      body: { kind: "file", content: decoded.ok.content },
    } as const;
  },
);
