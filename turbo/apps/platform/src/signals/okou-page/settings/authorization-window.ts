import { isChatActionLocation } from "../../integration-continuation.ts";
import type { ConnectorAccountIdentityFields } from "@okouai/api-contracts/contracts/connector-accounts";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import { openIsolatedWindowAt } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state } from "ccstate";
import type { PlatformConnectorCatalogStatusItem } from "../../connector-domain.ts";
import { i18n } from "../../../i18n/index.ts";
import { createDeferredPromise, type DeferredPromise } from "../../utils.ts";

export type AuthorizationWindowConnector =
  | {
      readonly kind: "builtin";
      readonly label: string;
      readonly icon: PublicConnectorCatalogIcon;
    }
  | {
      readonly kind: "custom";
      readonly id: string;
      readonly label: string;
      readonly iconDataUrl: string | null;
    };

/** The account named under the title, when the initiating surface knows it. */
export interface AuthorizationWindowAccount extends ConnectorAccountIdentityFields {
  readonly authMethod: string;
}

export interface AuthorizationWindowRequest {
  readonly connector: AuthorizationWindowConnector;
  readonly reconnect: boolean;
  readonly account: AuthorizationWindowAccount | null;
  readonly url: string;
  readonly standalone: boolean;
  readonly review?: Pick<
    PlatformConnectorCatalogStatusItem,
    "scopeDiff$" | "connectNotice"
  >;
}

export function authorizationWindowFeatures(standalone: boolean) {
  return standalone ? undefined : "width=600,height=700";
}

/**
 * `blocked` means the browser refused the window despite the click; `dismissed`
 * means the user closed the dialog, which abandons the attempt like closing the
 * provider window does.
 */
export type AuthorizationWindowOutcome =
  | { readonly kind: "opened"; readonly window: Window }
  | { readonly kind: "reviewed" }
  | { readonly kind: "blocked" }
  | { readonly kind: "dismissed" };

const pending$ = state<{
  readonly request: AuthorizationWindowRequest;
  readonly outcome: DeferredPromise<AuthorizationWindowOutcome>;
} | null>(null);

export const authorizationWindowRequest$ = computed((get) => {
  return get(pending$)?.request ?? null;
});

/**
 * After an identity prompt or a refused window, the dialog supplies
 * a fresh user gesture to open the provider's window.
 */
export const requestAuthorizationWindow$ = command(
  async (
    { get, set },
    request: AuthorizationWindowRequest,
    signal: AbortSignal,
  ): Promise<AuthorizationWindowOutcome> => {
    signal.throwIfAborted();
    const pending = {
      request,
      outcome: createDeferredPromise<AuthorizationWindowOutcome>(
        { rejection: "owner" },
        signal,
      ),
    };
    set(pending$, pending);
    const outcome = await pending.outcome.promise.finally(() => {
      if (get(pending$) === pending) {
        set(pending$, null);
      }
    });
    signal.throwIfAborted();
    if (
      outcome.kind === "blocked" &&
      (!request.standalone || isChatActionLocation(window.location))
    ) {
      toast.warning(
        i18n.t(($) => {
          return $.connectors.authorizationWindow.blocked;
        }),
      );
    }
    return outcome;
  },
);

/** Runs inside the dialog button's click, so the window counts as user-opened. */
export const openRequestedAuthorizationWindow$ = command(({ get, set }) => {
  const pending = get(pending$);
  if (!pending) {
    return;
  }
  const { url, standalone } = pending.request;
  set(pending$, null);
  // Desktop opens the provider externally once the reviewed attempt starts.
  if (pending.request.review && window.okouDesktop?.connector) {
    pending.outcome.resolve({ kind: "reviewed" });
    return;
  }
  pending.outcome.resolve(
    openIsolatedWindowAt(url, authorizationWindowFeatures(standalone)),
  );
});

export const cancelAuthorizationWindowRequest$ = command(({ get, set }) => {
  const pending = get(pending$);
  if (!pending) {
    return;
  }
  set(pending$, null);
  pending.outcome.resolve({ kind: "dismissed" });
});
