import { walletUserContract } from "@okouai/api-contracts/client/wallet";
import { walletChangedPayloadSchema } from "@okouai/api-contracts/validators/realtime";
import { command, computed, state, type Command, type State } from "ccstate";

import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { authenticatedIdentity$ } from "../auth.ts";
import { apiClient$ } from "../api-client.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";
import { createDeferredPromise, waitLoopUntil } from "../utils.ts";
import { runChatActionCallback$ } from "./action-callback.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import type { ChatActionContext } from "./chat-action-context.ts";

export interface WalletActionDescriptor {
  readonly action: "connect" | "approve" | "continue";
  readonly hostname: string;
  readonly originalUrl: string;
}

/** These cards navigate to the provider; a URL never proves approval or payment. */
export function parseWalletActionUrl(
  url: URL,
  originalUrl: string,
): WalletActionDescriptor | null {
  if (url.protocol !== "https:" || url.username || url.password || url.port) {
    return null;
  }

  let action: WalletActionDescriptor["action"];
  if (
    url.hostname === "login.link.com" &&
    url.pathname === "/auth" &&
    url.searchParams
      .get("scope")
      ?.split(/\s+/u)
      .some((scope) => {
        return (
          scope === "payment_methods.agentic" ||
          scope === "userinfo:read" ||
          scope === "financial_insights.transactions.read"
        );
      })
  ) {
    action = "connect";
  } else if (url.hostname === "app.link.com") {
    // Link's wallet app also hosts payment-method updates, verification and
    // other requires_action destinations. Keep those provider-owned routes
    // navigable without guessing an action type or a completion state.
    action = /^\/(?:activity\/)?approve(?:\/|$)/u.test(url.pathname)
      ? "approve"
      : "continue";
  } else if (
    url.hostname === "hooks.stripe.com" &&
    /^\/(?:redirect\/authenticate|3d_secure_2\/hosted)(?:\/|$)/u.test(
      url.pathname,
    )
  ) {
    action = "continue";
  } else {
    return null;
  }

  return { action, hostname: url.hostname, originalUrl };
}

interface SharedWalletSubscription {
  readonly revision$: State<number>;
  readonly ensureSubscribed$: Command<void, [AbortSignal]>;
  readonly waitForNextChange: (signal: AbortSignal) => Promise<void>;
}

function createWalletConnectSignals(
  oauthState: string,
  context: ChatActionContext,
  shared: SharedWalletSubscription,
) {
  const status$ = computed(async (get) => {
    get(shared.revision$);
    const result = await accept(
      get(apiClient$)(walletUserContract).connectStatus({
        body: { state: oauthState },
      }),
      [200, 403],
    );
    return result.status === 200
      ? result.body
      : { status: "unavailable" as const };
  });
  const continueAfterAuthorization$ = command(
    async ({ get, set }, signal: AbortSignal) => {
      let revision = get(shared.revision$);
      let status = await get(status$);
      signal.throwIfAborted();
      if (status.status === "pending") {
        set(shared.ensureSubscribed$, signal);
        await waitLoopUntil(
          async (loopSignal) => {
            // A notification can invalidate the read while it is still pending.
            if (revision === get(shared.revision$)) {
              await shared.waitForNextChange(loopSignal);
              loopSignal.throwIfAborted();
            }
            revision = get(shared.revision$);
            status = await get(status$);
            loopSignal.throwIfAborted();
            return status.status !== "pending";
          },
          0,
          signal,
        );
        signal.throwIfAborted();
      }
      if (status.status !== "authorized") {
        return false;
      }
      await set(
        runChatActionCallback$,
        {
          threadId: context.threadId,
          callbackPrompt: i18n.t(($) => {
            return $.chat.walletAction.callbackPrompt;
          }),
          // The authorization identifies this continuation in both event
          // tables, so other tabs cannot create another run.
          callbackIds: {
            clientEventId: status.authorizationId,
            chatThreadSortEventId: status.authorizationId,
          },
        },
        signal,
      );
      signal.throwIfAborted();
      return true;
    },
  );
  return { status$, start$: continueAfterAuthorization$ };
}

export type WalletConnectSignals = ReturnType<
  typeof createWalletConnectSignals
>;

function createWalletApprovalSignals(
  approvalUrl: string,
  context: ChatActionContext,
  shared: SharedWalletSubscription,
) {
  const status$ = computed(async (get) => {
    get(shared.revision$);
    const response = await accept(
      get(apiClient$)(walletUserContract).spendStatus({
        body: { threadId: context.threadId, approvalUrl },
      }),
      [200, 403],
    );
    return response.status === 200
      ? response.body
      : { status: "unavailable" as const };
  });
  return { status$ };
}

export type WalletApprovalSignals = ReturnType<
  typeof createWalletApprovalSignals
>;
export type WalletActionSignals = WalletActionDescriptor & {
  readonly connect: WalletConnectSignals | null;
  readonly approval: WalletApprovalSignals | null;
};

export function createWalletCardSignalsRegistry(context: ChatActionContext) {
  const revision$ = state(0);
  const subscribed$ = state(false);
  const waiters = new Set<() => void>();
  let hasSubscribable = false;

  const onWalletChanged$ = command(
    async ({ get, set }, payload: unknown, signal: AbortSignal) => {
      const parsed = walletChangedPayloadSchema.safeParse(payload);
      if (!parsed.success) {
        return false;
      }
      const identity = await get(authenticatedIdentity$);
      signal.throwIfAborted();
      if (parsed.data.orgId !== identity.orgId) {
        return false;
      }
      set(revision$, (version) => {
        return version + 1;
      });
      for (const wake of waiters) {
        wake();
      }
      return false;
    },
  );

  const ensureSubscribed$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (get(subscribed$)) {
      return;
    }
    set(subscribed$, true);
    signal.addEventListener(
      "abort",
      () => {
        set(subscribed$, false);
      },
      { once: true },
    );
    set(
      setAblyPayloadLoop$,
      {
        scope: "member",
        topic: "wallet:changed",
        loopCommand$: onWalletChanged$,
      },
      signal,
    );
  });

  const shared: SharedWalletSubscription = {
    revision$,
    ensureSubscribed$,
    waitForNextChange(signal: AbortSignal) {
      const deferred = createDeferredPromise<void>(signal);
      if (!deferred.settled()) {
        const onAbort = () => {
          waiters.delete(onWake);
        };
        const onWake = () => {
          signal.removeEventListener("abort", onAbort);
          waiters.delete(onWake);
          if (!deferred.settled()) {
            deferred.resolve();
          }
        };
        waiters.add(onWake);
        signal.addEventListener("abort", onAbort, { once: true });
      }
      return deferred.promise;
    },
  };

  const registry = createCardSignalsRegistry(
    (descriptor: WalletActionDescriptor) => {
      return descriptor.originalUrl;
    },
    (descriptor): WalletActionSignals => {
      const oauthState = new URL(descriptor.originalUrl).searchParams.get(
        "state",
      );
      const approval =
        descriptor.action === "approve"
          ? createWalletApprovalSignals(descriptor.originalUrl, context, shared)
          : null;
      const connect =
        descriptor.action === "connect" &&
        oauthState &&
        oauthState.length >= 43 &&
        oauthState.length <= 128
          ? createWalletConnectSignals(oauthState, context, shared)
          : null;
      if (connect || approval) {
        hasSubscribable = true;
      }
      return { ...descriptor, approval, connect };
    },
  );
  const subscribe$ = command(({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (hasSubscribable) {
      set(ensureSubscribed$, signal);
    }
  });
  return { ...registry, subscribe$ };
}
