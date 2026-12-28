import { uuid } from "zod";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import {
  remoteBatchItems,
  remoteApprovalScope,
  matchesRemoteScope,
  currentServiceAction,
  type RemoteBatchItem,
} from "@okouai/api-contracts/validators/remote-device-approval";
import {
  computerAccessDurationSchema,
  accessDurations,
  computerAccessHours,
  type ComputerAccessDuration,
} from "@okouai/api-contracts/validators/computer-access";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import {
  remoteDeviceDirectory$,
  invalidateRemoteDeviceDirectory$,
} from "../remote-devices.ts";
import { computers$ } from "../computer-signals.ts";
import { reverify$ } from "../reverification.ts";
import { jsonParseOr } from "../utils.ts";
import {
  runChatActionCallback$,
  createCardReceipt,
  type CardInputReceipts,
} from "./action-callback.ts";
import {
  chatActionIdMatches,
  type ChatActionContext,
} from "./chat-action-context.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export function parseRemoteBatch(
  { url, value }: TrustedPlatformLink,
  context: ChatActionContext | undefined,
) {
  const params = url.searchParams;
  const actionId = params.get("actionId") ?? "";
  const threadId = params.get("threadId") ?? "";
  const callbackPrompt = params.get("callbackPrompt") ?? "";
  const items = params.get("items") ?? "";
  const parsed = remoteBatchItems.safeParse(jsonParseOr(items, null));
  const first = parsed.data?.[0];
  if (
    !context ||
    !chatActionIdMatches(threadId, context.threadId) ||
    !uuid().safeParse(actionId).success ||
    !callbackPrompt.trim() ||
    [...callbackPrompt].length > 200 ||
    params.size !== 4 ||
    url.hash ||
    url.username ||
    url.password ||
    new TextEncoder().encode(url.href).length > 8192 ||
    !parsed.success ||
    !first
  ) {
    return { status: "invalid", originalUrl: value } as const;
  }
  return {
    status: "valid",
    descriptor: {
      ...first,
      actionId,
      threadId,
      callbackPrompt,
      originalUrl: value,
      batch: {
        rows: parsed.data,
        request: { items, callbackPrompt, threadId, actionId },
      },
    },
  } as const;
}
export type RemoteBatch = Extract<
  ReturnType<typeof parseRemoteBatch>,
  { status: "valid" }
>["descriptor"]["batch"];

function rowStatus(item: RemoteBatchItem) {
  return computed(async (get) => {
    const device = (await get(remoteDeviceDirectory$)).find((d) => {
      return d.id === item.deviceId;
    });
    const scope = device && remoteApprovalScope(device, item.service);
    const computer = (await get(computers$)).get(item.deviceId);
    const offline = computer && (await get(computer.online$)) === false;
    const time = now();
    const valid = Boolean(
      device &&
      !offline &&
      scope &&
      matchesRemoteScope(item, scope.services) &&
      scope.services.every((p) => {
        return currentServiceAction(p, time) !== "deny";
      }),
    );
    const allowed =
      valid &&
      scope?.services.every((p) => {
        return currentServiceAction(p, time) === "allow";
      });
    const expirations =
      scope?.services.flatMap((permission) => {
        return permission.expiresAt ? [Date.parse(permission.expiresAt)] : [];
      }) ?? [];
    return {
      item,
      device,
      valid,
      allowed,
      expiresAt:
        allowed && expirations.length ? Math.min(...expirations) : null,
    };
  });
}

export function createRemoteApprovalDuration() {
  const duration$ = state<ComputerAccessDuration>("1h");
  return {
    duration$: computed((get) => {
      return get(duration$);
    }),
    selectDuration$: command(({ set }, duration: ComputerAccessDuration) => {
      set(duration$, duration);
    }),
  };
}

interface StandaloneBatch {
  rows: RemoteBatchItem[];
  request: { actionId: string; status: "pending" | "approved" | "denied" };
}

function batchStatus(items: RemoteBatchItem[]) {
  const entries = items.map(rowStatus);
  return computed(async (get) => {
    const rows = await Promise.all(
      entries.map((entry) => {
        return get(entry);
      }),
    );
    const pending = rows.filter((row) => {
      return !row.allowed;
    });
    const durations = computerAccessDurationSchema.options.filter((value) => {
      return pending.every((row) => {
        return accessDurations(row.device?.accessDurations).includes(value);
      });
    });
    return {
      rows,
      pending: pending.length,
      durations,
      valid: rows.every((row) => {
        return row.valid;
      }),
    };
  });
}

function batchDuration() {
  const { duration$, selectDuration$ } = createRemoteApprovalDuration();
  const preview$ = computed((get) => {
    const hours = computerAccessHours[get(duration$)];
    return hours === null ? null : now() + hours * 3_600_000;
  });
  return { duration$, selectDuration$, preview$ };
}

export function createRemoteBatchSignals(
  batch: RemoteBatch | StandaloneBatch,
  receipts$?: CardInputReceipts,
) {
  const { request } = batch;
  const receipt =
    "threadId" in request
      ? createCardReceipt(request.threadId, request.actionId, receipts$)
      : null;
  const decision$ = state("status" in request ? request.status : null);
  const receiptStatus$ = computed((get) => {
    return receipt ? get(receipt.status$) : null;
  });
  const { duration$, selectDuration$, preview$ } = batchDuration();
  const saved$ = state(false);
  const continued$ = state(false);
  const status$ = batchStatus(batch.rows);
  const confirm$ = command(
    async ({ get, set }, decision: "approve" | "deny", signal: AbortSignal) => {
      const client = get(apiClient$)(remoteDevicesContract);
      if (get(decision$) !== null && get(decision$) !== "pending") {
        return;
      }
      if (decision === "deny") {
        if ("threadId" in request) {
          return;
        }
        await accept(
          client.decideAccess({
            params: { actionId: request.actionId },
            body: { action: decision },
            fetchOptions: { signal },
          }),
          [204],
          signal,
        );
        signal.throwIfAborted();
        set(decision$, "denied");
        return;
      }
      const status = await get(status$);
      signal.throwIfAborted();
      const expiresIn = get(duration$);
      if (!status.valid || get(continued$)) {
        return;
      }
      if (receipt && (await set(receipt.check$, signal))) {
        return;
      }
      signal.throwIfAborted();
      if (!get(saved$)) {
        if (
          !status.pending ||
          !status.durations.includes(expiresIn) ||
          !(await set(reverify$, signal))
        ) {
          return;
        }
        signal.throwIfAborted();
        const result = await accept(
          "threadId" in request
            ? client.approveBatch({
                body: { ...request, expiresIn },
                fetchOptions: { signal },
              })
            : client.decideAccess({
                params: { actionId: request.actionId },
                body: { action: decision, expiresIn },
                fetchOptions: { signal },
              }),
          [204, 409],
          signal,
        );
        signal.throwIfAborted();
        set(invalidateRemoteDeviceDirectory$);
        if (result.status === 409) {
          throw new Error(result.body.error.message);
        }
        if ("status" in request) {
          set(decision$, "approved");
          return;
        }
        set(saved$, true);
      } else if (status.pending) {
        return;
      }
      signal.throwIfAborted();
      if (!receipt || !("threadId" in request)) {
        return;
      }
      if (get(receipt.status$)) {
        return;
      }
      await set(
        runChatActionCallback$,
        {
          threadId: request.threadId,
          callbackPrompt: request.callbackPrompt,
          callbackIds: {
            clientEventId: request.actionId,
            chatThreadSortEventId: request.actionId,
          },
        },
        signal,
      );
      signal.throwIfAborted();
      set(continued$, true);
    },
  );
  return {
    batch,
    receiptStatus$,
    decision$: computed((get) => {
      return get(decision$);
    }),
    status$,
    duration$,
    selectDuration$,
    preview$,
    saved$: computed((get) => {
      return get(saved$);
    }),
    continued$: computed((get) => {
      return get(continued$);
    }),
    confirm$,
  };
}
export type RemoteBatchSignals = ReturnType<typeof createRemoteBatchSignals>;
