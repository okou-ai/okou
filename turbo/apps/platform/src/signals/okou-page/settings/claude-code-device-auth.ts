import { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/client/claude-code-device-auth";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command } from "ccstate";

import { i18n } from "../../../i18n/index.ts";
import { accept } from "../../../lib/accept.ts";
import { now } from "../../../lib/time.ts";
import { apiClient$ } from "../../api-client.ts";
import { reloadThirdPartySubscriptions$ } from "../../external/third-party-subscriptions.ts";
import {
  createPersonalDeviceDialog,
  type PersonalDeviceAuthArgs,
} from "./personal-device-dialog.ts";

interface Pending {
  readonly status: "pending";
  readonly sessionToken: string;
  readonly browserUrl: string;
  readonly expiresAtMs: number;
  readonly authorizationCode: string;
  readonly errorMessage: string | null;
}

type Expired = { readonly status: "expired"; readonly message: string };
export type ClaudeCodeDeviceAuthFlowState =
  { readonly status: "idle" } | Pending | Expired;

const dialog = createPersonalDeviceDialog<void, Pending, Expired>(
  claudeCodeDeviceAuthContract,
);

export const claudeCodeDeviceAuthDialogStatePersonal$ = dialog.dialogState$;
export const claudeCodeDeviceAuthFlowStatePersonal$ = dialog.flowState$;
export const claudeCodeDeviceAuthStartOperationPersonal$ = dialog.operation$;
export const closeClaudeCodeDeviceAuthDialogPersonal$ = dialog.close$;

const start$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const client = get(apiClient$)(claudeCodeDeviceAuthContract, {
      apiBase: "api",
    });
    const { body } = await accept(
      client.start({
        body: get(dialog.requestBody$),
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(dialog.flow$, {
      status: "pending",
      sessionToken: body.sessionToken,
      browserUrl: body.browserUrl,
      expiresAtMs: now() + body.expiresIn * 1000,
      authorizationCode: "",
      errorMessage: null,
    });
  },
);

export const runClaudeCodeDeviceAuthPersonal$ = command(
  async ({ set }, parentSignal: AbortSignal) => {
    const signal = set(dialog.reset$, parentSignal);
    // A session can outlive startup. Navigation, replacement and close still
    // invalidate the account read even if no code was submitted.
    signal.addEventListener(
      "abort",
      () => {
        set(reloadThirdPartySubscriptions$);
      },
      { once: true },
    );
    set(dialog.flow$, { status: "idle" });
    const operation = set(start$, signal);
    set(dialog.internalOperation$, operation);
    await operation.finally(() => {
      set(reloadThirdPartySubscriptions$);
    });
  },
);

export const openClaudeCodeDeviceAuthDialogPersonal$ = command(
  async ({ set }, args: PersonalDeviceAuthArgs, signal: AbortSignal) => {
    set(dialog.dialog$, args);
    await set(runClaudeCodeDeviceAuthPersonal$, signal);
  },
);

export const setClaudeCodeDeviceAuthAuthorizationCodePersonal$ = command(
  ({ get, set }, authorizationCode: string) => {
    const current = get(dialog.flow$);
    if (current.status === "pending") {
      set(dialog.flow$, { ...current, authorizationCode, errorMessage: null });
    }
  },
);

export const submitClaudeCodeDeviceAuthPersonal$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const current = get(dialog.flow$);
    if (current.status !== "pending") {
      return false;
    }
    if (current.expiresAtMs <= now()) {
      set(reloadThirdPartySubscriptions$);
      set(dialog.flow$, {
        status: "expired",
        message: i18n.t(($) => {
          return $.settings.models.deviceAuth.claude.expired;
        }),
      });
      return false;
    }
    if (!current.authorizationCode.trim()) {
      set(dialog.flow$, {
        ...current,
        errorMessage: i18n.t(($) => {
          return $.settings.models.deviceAuth.claude.codeRequired;
        }),
      });
      return false;
    }

    // Editing the code replaces the form, but only a new session replaces its start.
    const session = get(dialog.internalOperation$);
    set(dialog.flow$, { ...current, errorMessage: null });
    const client = get(apiClient$)(claudeCodeDeviceAuthContract, {
      apiBase: "api",
    });
    const completed = await accept(
      client.complete({
        body: {
          sessionToken: current.sessionToken,
          authorizationCode: current.authorizationCode,
        },
        fetchOptions: { signal },
      }),
      [200, 400],
    ).finally(() => {
      set(reloadThirdPartySubscriptions$);
    });
    signal.throwIfAborted();

    const latest = get(dialog.flow$);
    if (
      latest.status !== "pending" ||
      get(dialog.internalOperation$) !== session
    ) {
      return false;
    }
    if (completed.status === 400) {
      set(dialog.flow$, {
        ...latest,
        errorMessage: completed.body.error.message,
      });
      return false;
    }

    set(dialog.reset$);
    toast.success(
      i18n.t(($) => {
        return $.settings.models.deviceAuth.claude.connectedToast;
      }),
    );
    set(dialog.clear$);
    return true;
  },
);
