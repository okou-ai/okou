import type { ConnectorAccountIdentityFields } from "@okouai/api-contracts/contracts/connector-accounts";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import { openIsolatedWindow } from "@okouai/ui";
import { command, computed, state } from "ccstate";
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
  readonly features: string | undefined;
}

/**
 * `blocked` means the browser refused the window despite the click; `dismissed`
 * means the user closed the dialog, which abandons the attempt like closing the
 * provider window does.
 */
export type AuthorizationWindowOutcome =
  | { readonly kind: "opened"; readonly window: Window }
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
 * After an identity prompt or a failed opener isolation, the dialog supplies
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
      outcome: createDeferredPromise<AuthorizationWindowOutcome>(signal),
    };
    set(pending$, pending);
    return await pending.outcome.promise.finally(() => {
      if (get(pending$) === pending) {
        set(pending$, null);
      }
    });
  },
);

/** Runs inside the dialog button's click, so the window counts as user-opened. */
export const openRequestedAuthorizationWindow$ = command(({ get, set }) => {
  const pending = get(pending$);
  if (!pending) {
    return;
  }
  const { url, features } = pending.request;
  const opened = openIsolatedWindow(features);
  if (opened.kind === "opened") {
    opened.window.location.href = url;
  }
  set(pending$, null);
  pending.outcome.resolve(
    opened.kind === "opened" ? opened : { kind: "blocked" },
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
