import { command, computed, state } from "ccstate";
import { createElement } from "react";
import {
  GOOGLE_WORKSPACE_MIME_TYPES,
  googleWorkspaceConversion,
  type GoogleDriveUploadMode,
} from "@okouai/core/google-workspace-conversion";
import { toast } from "@okouai/ui/components/ui/sonner";
import { artifactGoogleDriveContract } from "@okouai/api-contracts/client/artifact-google-drive";
import { requestDriveReview$ } from "./drive-review.ts";
import type {
  DriveUploadAnswer,
  artifactGoogleDriveContract as SourceArtifactGoogleDriveContract,
} from "@okouai/api-contracts/contracts/artifact-google-drive";
import type { ChatThreadArtifactGoogleDriveRecovery } from "@okouai/api-contracts/contracts/chat-threads";
import { accept } from "../../lib/accept.ts";
import { i18n } from "../../i18n/index.ts";
import { onAttachmentReleased$ } from "../attachment-lifetime.ts";
import { apiClient$ } from "../api-client.ts";
import type { infer as zInfer } from "zod";

type GoogleDriveUploadedFile = zInfer<
  (typeof SourceArtifactGoogleDriveContract.uploadFromChat.responses)[200]
>;

type ArtifactGoogleDriveUploadParams = {
  readonly artifactId: string;
  readonly filename?: string | undefined;
  readonly mode: GoogleDriveUploadMode;
  readonly threadId: string;
  readonly connectionId?: string;
  readonly successMessage?: string;
};

type ArtifactGoogleDriveSyncParams = ArtifactGoogleDriveUploadParams & {
  readonly recoveryAtStart?: ChatThreadArtifactGoogleDriveRecovery | undefined;
};

type GoogleDriveUploadDenied = {
  readonly status: 403;
  readonly body: zInfer<
    (typeof SourceArtifactGoogleDriveContract.uploadFromChat.responses)[403]
  >;
};

type ArtifactGoogleDriveSyncResult =
  | {
      readonly kind: "scope-required";
      readonly response: GoogleDriveUploadDenied;
      readonly recovery: NonNullable<
        GoogleDriveUploadDenied["body"]["recovery"]
      >;
    }
  | { readonly kind: "uploaded"; readonly file: GoogleDriveUploadedFile }
  | { readonly kind: "retry-manually" }
  | { readonly kind: "conversion-unconfirmed" };

const requestArtifactUpload$ = command(
  async (
    { get, set },
    params: ArtifactGoogleDriveUploadParams,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const client = get(apiClient$)(artifactGoogleDriveContract);
    const send = (review: {
      answer?: DriveUploadAnswer;
      authorizedConnectionId?: string;
    }) => {
      return accept(
        client.uploadFromChat({
          params: { artifactId: params.artifactId },
          body: {
            ...review,
            chatThreadId: params.threadId,
            mode: params.mode,
            ...(params.connectionId
              ? { connectionId: params.connectionId }
              : {}),
          },
          fetchOptions: { signal },
        }),
        [200, 400, 403, 503],
        signal,
      );
    };
    let authorizedConnectionId: string | undefined;
    let attempted = await send({});
    signal.throwIfAborted();
    while (
      attempted.status === 403 &&
      attempted.body.error.code === "GOOGLE_DRIVE_REVIEW_REQUIRED"
    ) {
      const { approval, oauth } = attempted.body;
      if (!params.connectionId || (!approval && !oauth)) {
        break;
      }
      if (approval) {
        const choice = await set(
          requestDriveReview$,
          { approval, filename: params.filename },
          signal,
        );
        signal.throwIfAborted();
        if (!choice) {
          return null;
        }
        attempted = await send({
          ...(authorizedConnectionId ? { authorizedConnectionId } : {}),
          answer: { requestId: approval.requestId, choice },
        });
        signal.throwIfAborted();
        if (choice === "DENY_ONCE") {
          return null;
        }
      } else if (oauth) {
        const confirmed = await set(
          requestDriveReview$,
          { oauth, filename: params.filename },
          signal,
        );
        signal.throwIfAborted();
        if (!confirmed) {
          return null;
        }
        authorizedConnectionId = confirmed;
        attempted = await send({ authorizedConnectionId });
        signal.throwIfAborted();
      }
    }
    return attempted;
  },
);

export const uploadArtifactToGoogleDrive$ = command(
  async (
    { set },
    params: ArtifactGoogleDriveUploadParams,
    signal: AbortSignal,
  ): Promise<ArtifactGoogleDriveSyncResult> => {
    const attempted = await set(requestArtifactUpload$, params, signal);
    signal.throwIfAborted();
    if (!attempted) {
      return { kind: "retry-manually" };
    }
    if (
      (attempted.status === 400 &&
        attempted.body.error.code === "GOOGLE_DRIVE_STORAGE_FULL") ||
      (attempted.status === 503 &&
        (attempted.body.error.code === "GOOGLE_DRIVE_UPLOAD_UNCONFIRMED" ||
          attempted.body.error.code === "GOOGLE_DRIVE_UPLOAD_UNAVAILABLE"))
    ) {
      toast.error(attempted.body.error.message);
      return { kind: "retry-manually" };
    }
    if (
      attempted.status === 403 &&
      attempted.body.error.code === "GOOGLE_DRIVE_SCOPE_REQUIRED" &&
      attempted.body.recovery
    ) {
      return {
        kind: "scope-required",
        response: attempted,
        recovery: attempted.body.recovery,
      };
    }
    // Preserve normal error presentation for unrelated denials, without sending
    // another request or treating a generic 403 as a consent problem.
    const response = await accept(Promise.resolve(attempted), [200], signal);
    const target = googleWorkspaceConversion(params.filename ?? "")?.target;
    if (
      params.mode === "google" &&
      (!target ||
        response.body.mimeType !== GOOGLE_WORKSPACE_MIME_TYPES[target])
    ) {
      toast.warning(
        i18n.t(($) => {
          return $.artifacts.googleDrive.conversionUnconfirmed;
        }),
      );
      return { kind: "conversion-unconfirmed" };
    }
    toast.success(
      params.successMessage ??
        i18n.t(
          ($) => {
            return $.artifacts.googleDrive.syncedFiles;
          },
          { count: 1 },
        ),
      {
        action: response.body.webViewLink
          ? createElement(
              "a",
              {
                href: response.body.webViewLink,
                target: "_blank",
                rel: "noopener noreferrer",
                className:
                  "ml-4 shrink-0 underline underline-offset-4 hover:opacity-80",
              },
              i18n.t(($) => {
                return $.artifacts.googleDrive.viewIt;
              }),
            )
          : undefined,
      },
    );
    return { kind: "uploaded", file: response.body };
  },
);

type GoogleDriveArtifactOperation = {
  readonly connectionId: string | undefined;
  readonly ready: boolean;
  readonly recoveryAtStart?: ChatThreadArtifactGoogleDriveRecovery | undefined;
  readonly recovery?: NonNullable<GoogleDriveUploadDenied["body"]["recovery"]>;
  readonly googleImport?: GoogleDriveUploadedFile | undefined;
};

type GoogleDriveArtifactOperations = ReadonlyMap<
  string,
  ReadonlyMap<string | undefined, GoogleDriveArtifactOperation>
>;

function driveOperationKey(target: { threadId: string; artifactId: string }) {
  return `${target.threadId}:${target.artifactId}`;
}

const operations$ = state<GoogleDriveArtifactOperations>(new Map());

const recordDriveOperation$ = command(
  (
    { get, set },
    key: string,
    operation: GoogleDriveArtifactOperation,
    signal: AbortSignal,
  ) => {
    const operations = get(operations$);
    const accounts = new Map(operations.get(key));
    accounts.set(operation.connectionId, operation);
    set(operations$, new Map(operations).set(key, accounts));
    set(
      onAttachmentReleased$,
      () => {
        const current = get(operations$);
        const account = current.get(key);
        if (account?.get(operation.connectionId) !== operation) {
          return;
        }
        const remaining = new Map(account);
        remaining.delete(operation.connectionId);
        const next = new Map(current);
        if (remaining.size) {
          next.set(key, remaining);
        } else {
          next.delete(key);
        }
        set(operations$, next);
      },
      signal,
    );
  },
);

export const googleDriveArtifactOperation$ = computed((get) => {
  const operations = get(operations$);
  return (target: {
    readonly threadId: string;
    readonly artifactId: string;
    readonly connectionId?: string | undefined;
    readonly recovery?: ChatThreadArtifactGoogleDriveRecovery | undefined;
  }) => {
    const accounts = operations.get(driveOperationKey(target));
    if (!accounts) {
      return undefined;
    }
    const { connectionId, recovery } = target;
    // First connection can acknowledge the snapshot before a new account ID
    // reaches the view. A later recovery snapshot takes precedence.
    const operation =
      connectionId !== undefined
        ? accounts.get(connectionId)
        : recovery?.action === "connect"
          ? [...accounts.values()].find((candidate) => {
              return candidate.recoveryAtStart === recovery;
            })
          : undefined;
    return recovery && recovery !== operation?.recoveryAtStart
      ? undefined
      : operation;
  };
});

// Retain the selected account and acknowledged native import for menu state.
// Explicit saves still reach the API so every attempt gets current feedback.
export const syncArtifactAndRefresh$ = command(
  async (
    { get, set },
    params: ArtifactGoogleDriveSyncParams,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const key = driveOperationKey(params);
    const scopeAtStart = get(operations$)
      .get(key)
      ?.get(params.connectionId)?.recovery;
    const result = await set(uploadArtifactToGoogleDrive$, params, signal);
    signal.throwIfAborted();
    // Another upload may have completed or the user may have switched accounts.
    const operations = get(operations$);
    const connectionId =
      result.kind === "scope-required"
        ? result.recovery.connectionId
        : params.connectionId;
    const account = operations.get(key)?.get(connectionId);
    if (result.kind === "scope-required") {
      // This lookup failed before any file upload. Offer exact-account OAuth
      // only on the user's next action; never replay this request here.
      set(
        recordDriveOperation$,
        key,
        {
          connectionId,
          recoveryAtStart: params.recoveryAtStart,
          ready: false,
          recovery: result.recovery,
          googleImport: account?.googleImport,
        },
        signal,
      );
      await accept(Promise.resolve(result.response), [200], signal, {
        expectedErrors: { 403: ["GOOGLE_DRIVE_SCOPE_REQUIRED"] },
      });
      return;
    }
    if (result.kind === "uploaded" || result.kind === "retry-manually") {
      // The account is still connected. Keep it ready for manual retry
      // unless another request has since found that it needs consent.
      const pendingScope = account?.recovery;
      const needsReconnect =
        pendingScope !== undefined && pendingScope !== scopeAtStart;
      set(
        recordDriveOperation$,
        key,
        {
          connectionId,
          recoveryAtStart: needsReconnect
            ? account?.recoveryAtStart
            : params.recoveryAtStart,
          ready: !needsReconnect,
          ...(needsReconnect ? { recovery: pendingScope } : {}),
          googleImport:
            result.kind === "uploaded" && params.mode === "google"
              ? result.file
              : account?.googleImport,
        },
        signal,
      );
    } else if (account) {
      set(recordDriveOperation$, key, { ...account, ready: false }, signal);
    }
  },
);

/** A confirmed reconnect restores the action, but never resumes an upload. */
export const finishArtifactDriveReconnect$ = command(
  (
    { get, set },
    params: {
      readonly artifactId: string;
      readonly threadId: string;
      readonly connectionId: string;
    },
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    const operations = get(operations$);
    const key = driveOperationKey(params);
    const account = operations.get(key)?.get(params.connectionId);
    if (!account?.recovery) {
      return;
    }
    set(
      recordDriveOperation$,
      key,
      {
        connectionId: params.connectionId,
        ready: true,
        recoveryAtStart: account.recoveryAtStart,
        googleImport: account.googleImport,
      },
      signal,
    );
  },
);
