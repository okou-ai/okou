import { command, computed, state } from "ccstate";
import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import type {
  PublicConnectorCatalogConnectItem,
  PublicConnectorCatalogAuthMethodDetail,
} from "@okouai/api-contracts/contracts/connector-catalog";
import type {
  DriveOAuthReview,
  DriveUploadApproval,
} from "@okouai/api-contracts/contracts/artifact-google-drive";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { createDeferredPromise } from "../utils.ts";
import {
  cancelBuiltinConnectorConnection$,
  connectBuiltinConnectorOAuthAuthCode$,
  getOnlyAvailableCatalogBrowserAuthMethodDetail,
} from "../okou-page/settings/connectors.ts";
import {
  createWorkspaceApproval,
  type WorkspaceApproval,
} from "./workspace-approval.ts";

type Request = {
  readonly filename?: string | undefined;
} & (
  | { readonly approval: DriveUploadApproval }
  | { readonly oauth: DriveOAuthReview }
);

type Details =
  | {
      readonly kind: "google";
      readonly approval: DriveUploadApproval;
      readonly choices: WorkspaceApproval;
    }
  | {
      readonly kind: "confirm";
      readonly email: string;
      readonly connectionId: string;
    }
  | {
      readonly kind: "authorize";
      readonly email: string;
      readonly connector: PublicConnectorCatalogConnectItem;
      readonly method: PublicConnectorCatalogAuthMethodDetail;
      readonly account:
        | { readonly intent: "add" }
        | { readonly intent: "reconnect"; readonly connectionId: string };
    };

export type Review = Details & {
  readonly id: string;
  readonly filename?: string | undefined;
  readonly owner: string;
  readonly finish: (value: string | null) => void;
  readonly closed: EventTarget;
};

const pending$ = state<Review | null>(null);
export const driveReview$ = computed((get) => {
  const current = get(pending$);
  return current?.owner === get(authenticatedSessionKey$) ? current : null;
});

// A file import outlives its composer, but its approval cannot cross sessions.
export const retireDriveReview$ = command(({ get, set }) => {
  const current = get(pending$);
  if (current && current.owner !== get(authenticatedSessionKey$)) {
    set(pending$, null);
    current.finish(null);
  }
});

const reviewDetails$ = command(
  async (
    { get },
    request: Request,
    signal: AbortSignal,
  ): Promise<Details | null> => {
    if ("approval" in request) {
      const choices = createWorkspaceApproval(request.approval.payload);
      return choices
        ? { kind: "google", approval: request.approval, choices }
        : null;
    }
    const { action, connectionId, email } = request.oauth;
    if (action === "confirm") {
      return connectionId ? { kind: "confirm", connectionId, email } : null;
    }
    if (action === "reconnect" && !connectionId) {
      return null;
    }
    const catalog = await accept(
      get(apiClient$)(connectorCatalogContract).get({
        params: { connectorSlug: "google-drive" },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    const connector = catalog.body.connector;
    const method = getOnlyAvailableCatalogBrowserAuthMethodDetail(connector);
    if (!method || connector.slug !== "google-drive") {
      return null;
    }
    return {
      kind: "authorize",
      email,
      connector,
      method,
      account: connectionId
        ? { intent: "reconnect", connectionId }
        : { intent: "add" },
    };
  },
);

// A response belongs to the initiating view and session. Neither closing the
// dialog nor starting another action can approve a pending request.
export const requestDriveReview$ = command(
  async ({ get, set }, request: Request, signal: AbortSignal) => {
    const owner = get(authenticatedSessionKey$);
    const details = await set(reviewDetails$, request, signal);
    signal.throwIfAborted();
    // A picked file can outlive the view asking the current question.
    // Wait for the dialog to close without inheriting its answer or abort.
    while (
      "approval" in request &&
      request.approval.toolName === "download_file_content"
    ) {
      const current = get(driveReview$);
      if (!current) {
        break;
      }
      const available = createDeferredPromise<void>(
        { rejection: "owner" },
        signal,
      );
      current.closed.addEventListener(
        "close",
        () => {
          available.resolve();
        },
        { once: true, signal },
      );
      await available.promise;
      signal.throwIfAborted();
    }
    if (
      !owner ||
      owner !== get(authenticatedSessionKey$) ||
      !details ||
      get(pending$)
    ) {
      return null;
    }
    const reply = createDeferredPromise<string | null>(
      { rejection: "owner" },
      signal,
    );
    const review: Review = {
      ...details,
      id: crypto.randomUUID(),
      owner,
      filename: request.filename,
      finish: reply.resolve,
      closed: new EventTarget(),
    };
    using _pending = {
      [Symbol.dispose]() {
        if (get(pending$) === review) {
          set(pending$, null);
        }
        review.closed.dispatchEvent(new Event("close"));
      },
    };
    set(pending$, review);
    const value = await reply.promise;
    signal.throwIfAborted();
    return owner === get(authenticatedSessionKey$) ? value : null;
  },
);

export const answerDriveReview$ = command(
  ({ get, set }, review: Review, value: string | null, connecting = false) => {
    if (get(driveReview$) !== review) {
      return;
    }
    if (connecting) {
      set(cancelBuiltinConnectorConnection$);
    }
    set(pending$, null);
    review.finish(value);
  },
);

// Open the provider on the confirmation click to preserve browser user activation.
export const authorizeDriveReview$ = command(
  async ({ get, set }, review: Review, signal: AbortSignal) => {
    if (review.kind !== "authorize" || get(driveReview$) !== review) {
      return;
    }
    const { connector, method, account } = review;
    const result = await set(
      connectBuiltinConnectorOAuthAuthCode$,
      {
        connectorSlug: "google-drive",
        method,
        options: {
          account,
          recoveryConnector: connector,
          connectorIcon: connector.icon,
          connectorLabel: connector.label,
        },
      },
      signal,
    );
    signal.throwIfAborted();
    if (!result) {
      return;
    }
    result.attemptSignal.throwIfAborted();
    if (
      account.intent === "reconnect" &&
      result.connectionId !== account.connectionId
    ) {
      return;
    }
    set(answerDriveReview$, review, result.connectionId);
  },
);
