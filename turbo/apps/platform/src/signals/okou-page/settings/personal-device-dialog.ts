import type { grokDeviceAuthContract } from "@okouai/api-contracts/client/grok-device-auth";
import type { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/client/claude-code-device-auth";
import type { codexDeviceAuthContract } from "@okouai/api-contracts/client/codex-device-auth";
import { command, computed, state, type Command } from "ccstate";

import { accept } from "../../../lib/accept.ts";
import { apiClient$ } from "../../api-client.ts";
import { reloadThirdPartySubscriptions$ } from "../../external/third-party-subscriptions.ts";
import { subscriptionReload$ } from "../../external/user-models.ts";
import { resetSignal } from "../../utils.ts";
import type { SubscriptionLinkingProvider } from "../subscription-linking.ts";

export type PersonalDeviceAuthArgs =
  | { readonly mode: "connect"; readonly showPlanUsageNotice?: boolean }
  | { readonly mode: "reconnect"; readonly modelProviderId: string };

export function createPersonalDeviceDialog<
  Result,
  Pending extends { readonly status: "pending"; readonly sessionToken: string },
  Failure extends {
    readonly status: "expired" | "error";
    readonly message: string;
  },
>(
  contract:
    | typeof claudeCodeDeviceAuthContract
    | typeof codexDeviceAuthContract
    | typeof grokDeviceAuthContract,
  provider: SubscriptionLinkingProvider,
) {
  const dialog$ = state<PersonalDeviceAuthArgs | null>(null);
  const flow$ = state<{ readonly status: "idle" } | Pending | Failure>({
    status: "idle",
  });
  const internalOperation$ = state<Promise<Result> | null>(null);
  const reset$ = resetSignal();

  const requestBody$ = computed((get) => {
    const dialog = get(dialog$);
    if (dialog?.mode === "reconnect") {
      return {
        scope: "personal",
        mode: "reconnect",
        ...(dialog.modelProviderId
          ? { modelProviderId: dialog.modelProviderId }
          : {}),
      } as const;
    }
    return { scope: "personal", mode: "add" } as const;
  });

  const clear$ = command(({ set }) => {
    set(dialog$, null);
    set(flow$, { status: "idle" });
    set(internalOperation$, null);
  });

  const close$ = command(async ({ get, set }, signal: AbortSignal) => {
    const flow = get(flow$);
    set(reset$);
    set(clear$);
    // Approval can race with dismissal. Recheck this provider without
    // blocking an immediate sign-in with a different one.
    if (flow.status !== "pending" || !flow.sessionToken) {
      set(reloadThirdPartySubscriptions$, provider);
      return;
    }
    const beforeCancel = get(subscriptionReload$);
    const client = get(apiClient$)(contract);
    await accept(
      client.cancel({
        body: { sessionToken: flow.sessionToken },
        fetchOptions: { signal },
      }),
      [200],
    ).finally(() => {
      // A later sign-in may already be refreshing other accounts.
      const unchanged = get(subscriptionReload$) === beforeCancel;
      set(reloadThirdPartySubscriptions$, unchanged ? provider : undefined);
    });
    signal.throwIfAborted();
  });
  return {
    open$: command(({ set }, args: PersonalDeviceAuthArgs) => {
      set(dialog$, args);
    }),
    run$: command(
      (
        { set },
        execute$: Command<Promise<Result>, [AbortSignal]>,
        signal: AbortSignal,
      ) => {
        set(flow$, { status: "idle" });
        const operation = set(execute$, signal);
        set(internalOperation$, operation);
        return operation;
      },
    ),
    showPending$: command(({ set }, session: Pending) => {
      set(flow$, session);
    }),
    showFailure$: command(({ set }, failure: Failure) => {
      set(flow$, failure);
    }),
    reset$,
    requestBody$,
    clear$,
    close$,
    dialogState$: computed((get) => {
      const dialog = get(dialog$);
      return {
        open: dialog !== null,
        mode: dialog?.mode ?? "connect",
        showPlanUsageNotice:
          dialog?.mode === "connect" && dialog.showPlanUsageNotice === true,
      };
    }),
    flowState$: computed((get) => {
      return get(flow$);
    }),
    operation$: computed((get) => {
      return get(internalOperation$);
    }),
  };
}
