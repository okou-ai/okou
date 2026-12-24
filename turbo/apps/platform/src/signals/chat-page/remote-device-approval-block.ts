import {
  remoteBatchPath,
  currentServiceAction,
  parseApprovalParams,
  deviceApprovalKey,
  remoteApprovalScope,
  type ApprovalService,
} from "@okouai/api-contracts/validators/remote-device-approval";
import {
  accessDurations,
  type ComputerAccessDuration,
} from "@okouai/api-contracts/validators/computer-access";
import {
  createRemoteBatchSignals,
  parseRemoteBatch,
  type RemoteBatch,
} from "./remote-batch.ts";
import { reverify$ } from "../reverification.ts";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import {
  hash$,
  historyState$,
  pathname$,
  replaceSearchParams$,
  searchParams$,
} from "../route.ts";
import { onRef } from "../utils.ts";
import {
  deviceAccessAllowed,
  invalidateRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
  subscribeRemoteDevicesChanged$,
} from "../remote-devices.ts";
import { directoryRevision$ } from "../remote-device-directory.ts";
import { computers$ } from "../computer-signals.ts";
import {
  readCardReceipt,
  runChatActionCallback$,
  type CardInputReceipts,
} from "./action-callback.ts";
import {
  chatActionIdMatches,
  type ChatActionContext,
  type ChatActionParseResult,
} from "./chat-action-context.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import { currentLeftThread$ } from "./chat-thread-pane-state.ts";
import {
  type TrustedPlatformLink,
  parseTrustedPlatformLink,
} from "./trusted-platform-url.ts";

export interface RemoteDeviceApprovalDescriptor {
  readonly service?: ApprovalService;
  readonly batch?: RemoteBatch;
  readonly originalUrl: string;
  readonly deviceId: string;
  readonly actionId: string;
  readonly reason: string;
  readonly threadId: string;
  readonly callbackPrompt: string | null;
}

export function parseRemoteDeviceApprovalUrl(
  { url, value }: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): ChatActionParseResult<RemoteDeviceApprovalDescriptor> {
  if (url.pathname === remoteBatchPath) {
    return parseRemoteBatch({ url, value }, context);
  }
  const threadId = url.pathname.match(/^\/chats\/([^/]+)$/u)?.[1];
  if (!threadId || !url.searchParams.has(deviceApprovalKey)) {
    return { status: "unrelated" };
  }
  const parsed = parseApprovalParams(url.searchParams);
  const callbackPrompt = url.searchParams.get("callbackPrompt");
  const queryThreadIds = url.searchParams.getAll("threadId");
  if (
    !context ||
    !chatActionIdMatches(threadId, context.threadId) ||
    !parsed ||
    callbackPrompt?.trim() === "" ||
    queryThreadIds.length > 1 ||
    (queryThreadIds[0] !== undefined &&
      (callbackPrompt === null ||
        !chatActionIdMatches(queryThreadIds[0], context.threadId)))
  ) {
    return { status: "invalid", originalUrl: value };
  }
  return {
    status: "valid",
    descriptor: {
      ...parsed,
      originalUrl: value,
      threadId: context.threadId,
      callbackPrompt,
    },
  };
}

function approvalStatus(action: RemoteDeviceApprovalDescriptor) {
  return computed(async (get) => {
    const device = (await get(remoteDeviceDirectory$)).find(({ id }) => {
      return id === action.deviceId;
    });
    const computer = device?.connections[0];
    let offline = false;
    const signals = computer && (await get(computers$)).get(computer.id);
    if (signals) {
      offline = (await get(signals.online$)) === false;
    }
    if (!device || !device.services) {
      return offline || !device || action.service
        ? ({ device: undefined, allowed: false, scope: undefined } as const)
        : ({
            device,
            allowed: deviceAccessAllowed(device, now()),
            scope: undefined,
          } as const);
    }
    const scope = remoteApprovalScope(device, action.service);
    const time = now();
    if (
      offline ||
      !scope ||
      scope.services.some((item) => {
        return currentServiceAction(item, time) === "deny";
      })
    ) {
      return { device: undefined, allowed: false, scope: undefined } as const;
    }
    const allowed = scope.services.every((item) => {
      return currentServiceAction(item, time) === "allow";
    });
    return { device, scope, allowed } as const;
  });
}

export type ApprovalStep = "save" | "continuation" | "retry";
type ApprovalAttempt =
  | { readonly step: "save"; readonly revision: number }
  | { readonly step: "continuation" };

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.attempt$
function createApprovalProgress(
  action: RemoteDeviceApprovalDescriptor,
  receipts$: CardInputReceipts,
) {
  const status$ = approvalStatus(action);
  const recorded$ = computed((get) => {
    return get(receipts$).has(action.actionId);
  });
  // History can be incomplete on first render. Isolate the lookup so unrelated
  // chat events and device refreshes do not repeat the request.
  const revision$ = state(0);
  const reloadReceipt$ = command(({ set }) => {
    set(revision$, (revision) => {
      return revision + 1;
    });
  });
  const serverReceipt$ = computed((get) => {
    get(revision$);
    return readCardReceipt(get(apiClient$), action.threadId, action.actionId);
  });
  const needsContinuation$ = computed(async (get) => {
    return (
      action.callbackPrompt !== null &&
      (await get(status$)).allowed &&
      !get(recorded$) &&
      (await get(serverReceipt$)) === null
    );
  });
  // Scope a failed operation to the request that produced it. It never
  // determines whether a granted device has an outstanding follow-up.
  const attempt$ = state<ApprovalAttempt | null>(null);
  const errorTarget$ = computed((get) => {
    const attempt = get(attempt$);
    if (
      attempt?.step === "save" &&
      attempt.revision !== get(directoryRevision$)
    ) {
      return null;
    }
    return attempt?.step ?? null;
  });
  const continueTask$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (action.callbackPrompt === null) {
      return;
    }
    set(attempt$, { step: "continuation" });
    const outstanding = await get(needsContinuation$);
    signal.throwIfAborted();
    if (!outstanding) {
      return;
    }
    // A grant can be revoked or a receipt can arrive during the lookup.
    const latest = await get(status$);
    signal.throwIfAborted();
    if (!latest.allowed || get(recorded$)) {
      return;
    }
    await set(
      runChatActionCallback$,
      {
        threadId: action.threadId,
        callbackPrompt: action.callbackPrompt,
        callbackIds: {
          clientEventId: action.actionId,
          chatThreadSortEventId: action.actionId,
        },
      },
      signal,
    );
    set(reloadReceipt$);
  });
  return {
    status$,
    needsContinuation$,
    reloadReceipt$,
    continueTask$,
    attempt$,
    errorTarget$,
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.duration$
function createRemoteDeviceApprovalSignals(
  action: RemoteDeviceApprovalDescriptor,
  receipts$: CardInputReceipts,
) {
  const duration$ = state<ComputerAccessDuration>("1h");
  const cancelled$ = state(false);
  const {
    status$,
    continueTask$,
    needsContinuation$,
    reloadReceipt$,
    attempt$,
    errorTarget$,
  } = createApprovalProgress(action, receipts$);
  const cancel$ = command(({ get, set }) => {
    set(cancelled$, true);
    // Inline cards and the linked dialog can refer to the same device.
    // Only the approval that owns the current URL may dismiss it.
    if (
      get(linkSignals$)?.action === action &&
      get(remoteDeviceApprovalLink$)?.originalUrl === action.originalUrl
    ) {
      set(closeRemoteDeviceApprovalLink$);
    }
  });
  const confirm$ = command(
    async ({ get, set }, step: ApprovalStep, signal: AbortSignal) => {
      if (get(cancelled$)) {
        return;
      }
      if (step === "retry") {
        set(reloadReceipt$);
        return;
      }
      const current = await get(status$);
      signal.throwIfAborted();
      const currentStep = current.allowed ? "continuation" : "save";
      if (!current.device || currentStep !== step) {
        return;
      }
      if (step === "continuation") {
        set(reloadReceipt$);
      } else {
        const duration = get(duration$);
        if (
          !accessDurations(current.device.accessDurations).includes(duration)
        ) {
          return;
        }
        set(attempt$, { step, revision: get(directoryRevision$) });
        if (!(await set(reverify$, signal))) {
          return;
        }
        set(attempt$, { step, revision: get(directoryRevision$) });
        const service = current.scope?.target;
        if (service) {
          await accept(
            get(apiClient$)(remoteDevicesContract).setServiceAccess({
              params: { deviceId: action.deviceId },
              body: {
                service,
                action: "approve",
                ...(duration === "1h" ? {} : { expiresIn: duration }),
                threadId: action.threadId,
              },
              fetchOptions: { signal },
            }),
            [204],
            signal,
          );
        } else {
          await accept(
            get(apiClient$)(remoteDevicesContract).approveConnection({
              params: { threadId: action.threadId },
              body: { deviceId: action.deviceId },
              fetchOptions: { signal },
            }),
            [200],
            signal,
          );
        }
        set(invalidateRemoteDeviceDirectory$);
        await Promise.allSettled([get(remoteDeviceDirectory$)]);
        signal.throwIfAborted();
      }
      await set(continueTask$, signal);
    },
  );
  return {
    action,
    duration$,
    batch: action.batch
      ? createRemoteBatchSignals(action.batch, receipts$)
      : undefined,
    status$,
    needsContinuation$,
    errorTarget$,
    cancelled$: computed((get) => {
      return get(cancelled$);
    }),
    cancel$,
    confirm$,
  };
}

export type RemoteDeviceApprovalSignals = ReturnType<
  typeof createRemoteDeviceApprovalSignals
>;

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.register$.result.duration$
export function createRemoteDeviceApprovalRegistry(
  receipts$: CardInputReceipts,
) {
  return createCardSignalsRegistry(
    (action: RemoteDeviceApprovalDescriptor) => {
      return action.originalUrl;
    },
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.duration$
    (action) => {
      return createRemoteDeviceApprovalSignals(action, receipts$);
    },
    subscribeRemoteDevicesChanged$,
  );
}

export const remoteDeviceApprovalLink$ = computed((get) => {
  const threadId = get(currentLeftThread$)?.threadId;
  const params = get(searchParams$);
  if (!threadId || !params.has(deviceApprovalKey)) {
    return null;
  }
  const link = parseTrustedPlatformLink(
    `${get(pathname$)}?${params.toString()}`,
  );
  const result = link && parseRemoteDeviceApprovalUrl(link, { threadId });
  return result?.status === "valid"
    ? result.descriptor
    : ({ invalid: true, originalUrl: params.toString() } as const);
});

const linkSignals$ = state<RemoteDeviceApprovalSignals | null>(null);
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.duration$
export const remoteDeviceApprovalLinkSignals$ = computed((get) => {
  return get(linkSignals$);
});

export const mountRemoteDeviceApprovalLink$ = onRef(
  command(({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
    const action = get(remoteDeviceApprovalLink$);
    const thread = get(currentLeftThread$);
    if (!thread || !action || "invalid" in action) {
      return;
    }
    const signals = createRemoteDeviceApprovalSignals(
      action,
      thread.cardInputReceipts$,
    );
    set(subscribeRemoteDevicesChanged$, signal);
    set(linkSignals$, signals);
    signal.addEventListener(
      "abort",
      () => {
        if (get(linkSignals$) === signals) {
          set(linkSignals$, null);
        }
      },
      { once: true },
    );
  }),
);

export const closeRemoteDeviceApprovalLink$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  for (const key of [
    deviceApprovalKey,
    "remoteService",
    "reason",
    "actionId",
    "callbackPrompt",
    "threadId",
  ]) {
    params.delete(key);
  }
  set(replaceSearchParams$, params, get(historyState$), get(hash$));
});
