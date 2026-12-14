import { codexDeviceAuthContract } from "@okouai/api-contracts/client/codex-device-auth";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command } from "ccstate";
import { delay } from "signal-timers";

import { i18n } from "../../../i18n/index.ts";
import { accept } from "../../../lib/accept.ts";
import { now } from "../../../lib/time.ts";
import { apiClient$ } from "../../api-client.ts";
import { brandName$, type BrandName } from "../../branding.ts";
import { reloadThirdPartySubscriptions$ } from "../../external/third-party-subscriptions.ts";
import { waitLoopUntil } from "../../utils.ts";
import {
  createPersonalDeviceDialog,
  type PersonalDeviceAuthArgs,
} from "./personal-device-dialog.ts";

interface Pending {
  readonly status: "pending";
  readonly sessionToken: string;
  readonly browserUrl: string;
  readonly verificationCode: string;
  readonly expiresAtMs: number;
  readonly pollIntervalMs: number;
  readonly errorMessage: string | null;
}

type Failure = {
  readonly status: "expired" | "error";
  readonly message: string;
};
export type CodexDeviceAuthFlowState =
  { readonly status: "idle" } | Pending | Failure;

const CODEX_DEVICE_AUTH_MIN_POLL_MS = 1000;

const dialog = createPersonalDeviceDialog<boolean, Pending, Failure>(
  codexDeviceAuthContract,
);

export const codexDeviceAuthDialogStatePersonal$ = dialog.dialogState$;
export const codexDeviceAuthFlowStatePersonal$ = dialog.flowState$;
export const codexDeviceAuthRunOperationPersonal$ = dialog.operation$;
export const closeCodexDeviceAuthDialogPersonal$ = dialog.close$;

function codexDeviceAuthErrorMessage(
  error: {
    readonly code: string;
    readonly message: string;
  },
  brandName: BrandName,
): string {
  if (error.code === "CODEX_AUTH_JSON_SHAPE_INVALID") {
    return i18n.t(
      ($) => {
        return $.settings.models.deviceAuth.codex.invalidTokenFormat;
      },
      { brandName },
    );
  }
  if (error.code === "CODEX_FREE_PLAN_REJECTED") {
    return i18n.t(
      ($) => {
        return $.settings.models.deviceAuth.codex.freePlanRejected;
      },
      { brandName },
    );
  }
  return error.message;
}

const start$ = command(
  async ({ get }, signal: AbortSignal): Promise<Pending> => {
    const client = get(apiClient$)(codexDeviceAuthContract, { apiBase: "api" });
    const { body } = await accept(
      client.start({
        body: get(dialog.requestBody$),
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    return {
      status: "pending",
      sessionToken: body.sessionToken,
      browserUrl: body.browserUrl,
      verificationCode: body.verificationCode,
      expiresAtMs: now() + body.expiresIn * 1000,
      pollIntervalMs: Math.max(
        body.interval * 1000,
        CODEX_DEVICE_AUTH_MIN_POLL_MS,
      ),
      errorMessage: null,
    };
  },
);

const execute$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(dialog.flow$, { status: "idle" });
  const session = await set(start$, signal);
  signal.throwIfAborted();
  set(dialog.flow$, session);

  const expire = () => {
    set(dialog.flow$, {
      status: "expired",
      message: i18n.t(($) => {
        return $.settings.models.deviceAuth.codex.expired;
      }),
    });
    return true;
  };
  // Only this owner writes poll results. Replacement and close both abort it.
  let completed = false;
  await waitLoopUntil(
    async (loopSignal) => {
      if (session.expiresAtMs <= now()) {
        return expire();
      }

      const client = get(apiClient$)(codexDeviceAuthContract, {
        apiBase: "api",
      });
      const completion = await accept(
        client.complete({
          body: { sessionToken: session.sessionToken },
          fetchOptions: { signal: loopSignal },
        }),
        [200, 400, 404],
      );
      loopSignal.throwIfAborted();
      if (completion.status !== 200) {
        set(dialog.flow$, {
          status: "error",
          message: codexDeviceAuthErrorMessage(
            completion.body.error,
            get(brandName$),
          ),
        });
        return true;
      }
      if (completion.body.status === "complete") {
        completed = true;
        return true;
      }

      set(dialog.flow$, {
        ...session,
        errorMessage: completion.body.errorMessage,
      });
      const remainingMs = session.expiresAtMs - now();
      if (remainingMs <= 0) {
        return expire();
      }
      await delay(Math.min(session.pollIntervalMs, remainingMs), {
        signal: loopSignal,
      });
      loopSignal.throwIfAborted();
      return false;
    },
    0,
    signal,
  );
  return completed;
});

export const runCodexDeviceAuthPersonal$ = command(
  async ({ set }, parentSignal: AbortSignal) => {
    const signal = set(dialog.reset$, parentSignal);
    const operation = set(execute$, signal);
    set(dialog.internalOperation$, operation);
    const completed = await operation.finally(() => {
      set(reloadThirdPartySubscriptions$);
    });
    signal.throwIfAborted();
    if (completed) {
      toast.success(
        i18n.t(($) => {
          return $.settings.models.deviceAuth.codex.connectedToast;
        }),
      );
      set(dialog.clear$);
    }
    return completed;
  },
);

export const openCodexDeviceAuthDialogPersonal$ = command(
  async ({ set }, args: PersonalDeviceAuthArgs, signal: AbortSignal) => {
    set(dialog.dialog$, args);
    await set(runCodexDeviceAuthPersonal$, signal);
  },
);
