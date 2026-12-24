import type { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/client/claude-code-device-auth";
import type { codexDeviceAuthContract } from "@okouai/api-contracts/client/codex-device-auth";
import { command, computed, state } from "ccstate";

import { accept } from "../../../lib/accept.ts";
import { apiClient$ } from "../../api-client.ts";
import { reloadThirdPartySubscriptions$ } from "../../external/third-party-subscriptions.ts";
import { resetSignal } from "../../utils.ts";

export type PersonalDeviceAuthArgs =
  | { readonly mode: "connect"; readonly showPlanUsageNotice?: boolean }
  | { readonly mode: "reconnect"; readonly modelProviderId: string };

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.dialog$
export function createPersonalDeviceDialog<
  Result,
  Pending extends { readonly status: "pending"; readonly sessionToken: string },
  Failure extends {
    readonly status: "expired" | "error";
    readonly message: string;
  },
>(
  contract:
    typeof claudeCodeDeviceAuthContract | typeof codexDeviceAuthContract,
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
    if (flow.status !== "pending" || !flow.sessionToken) {
      set(reloadThirdPartySubscriptions$);
      return;
    }
    const client = get(apiClient$)(contract, { apiBase: "api" });
    await accept(
      client.cancel({
        body: { sessionToken: flow.sessionToken },
        fetchOptions: { signal },
      }),
      [200],
    ).finally(() => {
      set(reloadThirdPartySubscriptions$);
    });
    signal.throwIfAborted();
  });
  return {
    dialog$,
    flow$,
    internalOperation$,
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
