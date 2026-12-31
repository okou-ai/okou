import { grokDeviceAuthContract } from "@okouai/api-contracts/client/grok-device-auth";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed } from "ccstate";

import { i18n } from "../../../i18n/index.ts";
import { accept } from "../../../lib/accept.ts";
import { now } from "../../../lib/time.ts";
import { apiClient$ } from "../../api-client.ts";
import { featureSwitches$ } from "../../external/feature-switch.ts";
import {
  reloadThirdPartySubscriptions$,
  thirdPartySubscriptions$,
} from "../../external/third-party-subscriptions.ts";
import { waitLoopUntil } from "../../utils.ts";
import {
  createPersonalDeviceDialog,
  type PersonalDeviceAuthArgs,
} from "./personal-device-dialog.ts";

export const grokSignInEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.GrokSubscription];
});

export const grokAccounts$ = computed(async (get) => {
  return (await get(thirdPartySubscriptions$)).grokAccounts ?? [];
});

interface Pending {
  readonly status: "pending";
  readonly sessionToken: string;
  readonly browserUrl: string;
  readonly verificationCode: string;
}

const dialog = createPersonalDeviceDialog<
  boolean,
  Pending,
  { status: "error"; message: string }
>(grokDeviceAuthContract);
export const grokDialog$ = dialog.dialogState$;
export const grokFlow$ = dialog.flowState$;
export const grokOperation$ = dialog.operation$;
export const closeGrokDialog$ = dialog.close$;

function expiredMessage() {
  return i18n.t(($) => {
    return $.connectors.connectDialog.errors.expired;
  });
}

function completionError(error: { code: string; message: string }) {
  switch (error.code) {
    case "GROK_SIGN_IN_DENIED": {
      return i18n.t(($) => {
        return $.connectors.connectDialog.errors.denied;
      });
    }
    case "GROK_SIGN_IN_EXPIRED": {
      return expiredMessage();
    }
    default: {
      return error.message;
    }
  }
}

const signIn$ = command(async ({ get, set }, signal: AbortSignal) => {
  const client = get(apiClient$)(grokDeviceAuthContract, { apiBase: "api" });
  const started = await accept(
    client.start({
      body: get(dialog.requestBody$),
      fetchOptions: { signal },
    }),
    [200, 400, 404, 503],
  );
  signal.throwIfAborted();
  if (started.status !== 200) {
    set(dialog.showFailure$, {
      status: "error",
      message: started.body.error.message,
    });
    return false;
  }
  const { sessionToken, browserUrl, verificationCode, expiresIn, interval } =
    started.body;
  set(dialog.showPending$, {
    status: "pending",
    sessionToken,
    browserUrl,
    verificationCode,
  });
  const expiresAt = now() + expiresIn * 1000;
  let first = true;
  let complete = false;
  await waitLoopUntil(
    async (loopSignal) => {
      if (first) {
        first = false;
        return { nextIntervalMs: Math.min(interval, expiresIn) * 1000 };
      }
      if (now() >= expiresAt) {
        set(dialog.showFailure$, {
          status: "error",
          message: expiredMessage(),
        });
        return true;
      }
      const result = await accept(
        client.complete({
          body: { sessionToken },
          fetchOptions: { signal: loopSignal },
        }),
        [200, 400, 404, 409, 503],
      );
      loopSignal.throwIfAborted();
      if (result.status !== 200) {
        set(dialog.showFailure$, {
          status: "error",
          message: completionError(result.body.error),
        });
        return true;
      }
      if (result.body.status === "pending") {
        return {
          nextIntervalMs: Math.max(
            0,
            Math.min(result.body.interval * 1000, expiresAt - now()),
          ),
        };
      }
      complete = true;
      return true;
    },
    0,
    signal,
  );
  return complete;
});

export const startGrokSignIn$ = command(
  async ({ set }, parentSignal: AbortSignal) => {
    const signal = set(dialog.reset$, parentSignal);
    const connected = await set(dialog.run$, signIn$, signal);
    signal.throwIfAborted();
    if (connected) {
      toast.success(
        i18n.t(($) => {
          return $.settings.models.deviceAuth.grok.connectedToast;
        }),
      );
      set(dialog.clear$);
      set(reloadThirdPartySubscriptions$);
    }
  },
);

export const openGrokSignIn$ = command(
  async ({ set }, args: PersonalDeviceAuthArgs, signal: AbortSignal) => {
    set(dialog.open$, args);
    await set(startGrokSignIn$, signal);
  },
);

export const changeGrokAccount$ = command(
  async (
    { get, set },
    action: "activate" | "disconnect",
    id: string,
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(grokDeviceAuthContract, { apiBase: "api" });
    const args = { params: { id }, fetchOptions: { signal } };
    if (action === "activate") {
      await accept(client.activate({ ...args, body: {} }), [204]);
    } else {
      await accept(client.disconnect(args), [204]);
    }
    signal.throwIfAborted();
    set(reloadThirdPartySubscriptions$);
  },
);
