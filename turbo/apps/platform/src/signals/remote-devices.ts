import { delay } from "signal-timers";
import { now } from "../lib/time.ts";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import type {
  RemoteDeviceAccess,
  RemoteDeviceConnection,
  RemoteDeviceConnectionKind,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { phoneUseDevicesChangedEvent } from "@okouai/api-contracts/validators/phone-use";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state } from "ccstate";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import { searchParams$, updateSearchParams$ } from "./route.ts";
import { onRef } from "./utils.ts";

const revision$ = state(0);
const creation$ = state<{ readonly id: string; readonly name: string } | null>(
  null,
);

// Browsers cannot schedule a single timeout beyond this delay. The open
// composer schedules the remaining time again if the grant is still active.
const MAX_TIMEOUT_MS = 2_147_483_647;
const remoteDeviceClock$ = state(0);
export const composerRemoteDeviceClock$ = computed((get) => {
  return get(remoteDeviceClock$);
});

export const mountComposerRemoteDeviceExpiry$ = onRef(
  command(async ({ set }, element: HTMLTimeElement, signal: AbortSignal) => {
    const remaining = Date.parse(element.dateTime) - now();
    await delay(Math.min(MAX_TIMEOUT_MS, Math.max(0, remaining)), { signal });
    signal.throwIfAborted();
    set(remoteDeviceClock$, (tick) => {
      return tick + 1;
    });
  }),
);

export const focusDeviceMenuControl$ = onRef(
  command((_context, element: HTMLElement, _signal: AbortSignal) => {
    element.focus({ preventScroll: true });
  }),
);

export const remoteDeviceCreation$ = computed((get) => {
  return get(creation$);
});

export const setRemoteDeviceCreationOpen$ = command(
  ({ set }, open: boolean) => {
    set(creation$, open ? { id: crypto.randomUUID(), name: "" } : null);
  },
);

export const updateRemoteDeviceName$ = command(({ get, set }, name: string) => {
  const draft = get(creation$);
  if (draft) {
    set(creation$, { ...draft, name });
  }
});

export const mountRemoteDeviceCreation$ = onRef(
  command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(creation$, null);
      },
      { once: true },
    );
  }),
);

const renameDraft$ = state<{
  readonly deviceId: string;
  readonly name: string | null;
  readonly open: boolean;
  readonly request: Promise<unknown> | null;
} | null>(null);

export const remoteDeviceRenameDraft$ = computed((get) => {
  return get(renameDraft$);
});

export const remoteDeviceRenameRequest$ = computed((get) => {
  return get(renameDraft$)?.request ?? null;
});

export const openRemoteDeviceRename$ = command(
  ({ get, set }, deviceId: string) => {
    const previous = get(renameDraft$);
    const name = previous?.deviceId === deviceId ? previous.name : null;
    set(renameDraft$, { deviceId, name, open: true, request: null });
  },
);

export const updateRemoteDeviceRename$ = command(
  ({ get, set }, name: string) => {
    const draft = get(renameDraft$);
    if (draft?.open) {
      set(renameDraft$, { ...draft, name });
    }
  },
);

export const closeRemoteDeviceRename$ = command(
  ({ get, set }, keepName = false) => {
    const draft = get(renameDraft$);
    if (draft?.open) {
      set(renameDraft$, {
        ...draft,
        name: keepName ? draft.name : null,
        open: false,
      });
    }
  },
);

export const finishRemoteDeviceRenameClose$ = command(({ get, set }) => {
  const draft = get(renameDraft$);
  if (draft && !draft.open && draft.name === null) {
    set(renameDraft$, null);
  }
});

export const mountRemoteDeviceRename$ = onRef(
  command(({ get, set }, element: HTMLButtonElement, signal: AbortSignal) => {
    const id = element.dataset.deviceId;
    signal.addEventListener(
      "abort",
      () => {
        if (get(renameDraft$)?.deviceId === id) {
          set(renameDraft$, null);
        }
      },
      { once: true },
    );
  }),
);

export const remoteDevicesEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.RemoteDevices];
});

export function deviceAccessAllowed(
  device: RemoteDeviceDirectoryItem,
  time: number,
) {
  return (
    device.accessAllowed &&
    (device.accessExpiresAt === null ||
      Date.parse(device.accessExpiresAt) > time)
  );
}

export const selectedRemoteDeviceId$ = computed((get) => {
  const selected = uuid().safeParse(get(searchParams$).get("remoteDevice"));
  return selected.success ? selected.data : undefined;
});

export interface LastAddedDeviceConnection {
  readonly deviceId: string;
  readonly kind: RemoteDeviceConnectionKind;
  readonly id: string;
  readonly displayName: string;
}

const lastAddedConnection$ = state<LastAddedDeviceConnection | null>(null);

export const lastAddedDeviceConnection$ = computed((get) => {
  return get(lastAddedConnection$);
});

export const setLastAddedDeviceConnection$ = command(
  ({ set }, added: LastAddedDeviceConnection | null) => {
    set(lastAddedConnection$, added);
  },
);

const inlineRenameDraft$ = state<{
  readonly deviceId: string;
  readonly name: string;
} | null>(null);

export const inlineDeviceRenameDraft$ = computed((get) => {
  return get(inlineRenameDraft$);
});

export const updateInlineDeviceRename$ = command(
  ({ set }, deviceId: string, name: string) => {
    set(inlineRenameDraft$, { deviceId, name });
  },
);

export const closeDeviceDetails$ = command(({ get, set }) => {
  set(lastAddedConnection$, null);
  set(inlineRenameDraft$, null);
  const params = new URLSearchParams(get(searchParams$));
  params.delete("remoteDevice");
  params.delete("remoteResource");
  params.delete("connectionSearch");
  set(updateSearchParams$, params);
});

export const invalidateRemoteDeviceDirectory$ = command(({ set }) => {
  set(revision$, (current) => {
    return current + 1;
  });
});

export const subscribeRemoteDevicesChanged$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      setAblyInvalidationLoop$,
      {
        scope: "credential",
        topic: "remoteDevicesChanged",
        invalidations: [invalidateRemoteDeviceDirectory$],
      },
      signal,
    );
  },
);

export const mountRemoteDeviceDirectory$ = onRef(
  command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
    set(subscribeRemoteDevicesChanged$, signal);
    for (const [scope, topic] of [
      ["credential", phoneUseDevicesChangedEvent],
      ["user", "computerUseHostsChanged"],
    ] as const) {
      set(
        setAblyInvalidationLoop$,
        {
          scope,
          topic,
          invalidations: [invalidateRemoteDeviceDirectory$],
        },
        signal,
      );
    }
  }),
);

export const remoteDeviceDirectory$ = computed(async (get) => {
  const session = get(authenticatedSessionKey$);
  get(revision$);
  if (!session) {
    return [];
  }
  const features = await get(featureSwitches$);
  if (!features[FeatureSwitchKey.RemoteDevices]) {
    return [];
  }
  const { body } = await accept(
    get(apiClient$)(remoteDevicesContract).list(),
    [200],
  );
  return body.devices;
});

export const createRemoteDevice$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const draft = get(creation$);
    if (!draft?.name.trim()) {
      return;
    }
    await accept(
      get(apiClient$)(remoteDevicesContract).create({
        body: { id: draft.id, displayName: draft.name },
        fetchOptions: { signal },
      }),
      [200, 201],
      signal,
    );
    set(invalidateRemoteDeviceDirectory$);
    // Keep the creation form in its pending state until the detail can render.
    // The detail owns the retry if the directory read fails after a successful create.
    await Promise.allSettled([get(remoteDeviceDirectory$)]);
    signal.throwIfAborted();
    if (get(creation$)?.id === draft.id) {
      set(creation$, null);
      const params = new URLSearchParams(get(searchParams$));
      params.delete("setup");
      params.set("remoteDevice", draft.id);
      set(updateSearchParams$, params);
    }
  },
);

export const renameRemoteDevice$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const draft = get(renameDraft$);
    if (!draft?.open || draft.name === null) {
      return;
    }
    const request = accept(
      get(apiClient$)(remoteDevicesContract).rename({
        params: { deviceId: draft.deviceId },
        body: { displayName: draft.name.trim() },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      { showErrorToast: false },
    );
    const submittedDraft = { ...draft, request };
    set(renameDraft$, submittedDraft);
    await request;
    signal.throwIfAborted();
    set(invalidateRemoteDeviceDirectory$);
    if (get(renameDraft$) === submittedDraft) {
      set(closeRemoteDeviceRename$);
    }
  },
);

export const renameRemoteDeviceInline$ = command(
  async ({ get, set }, deviceId: string, name: string, signal: AbortSignal) => {
    const trimmed = name.trim();
    if (!trimmed) {
      return;
    }
    await accept(
      get(apiClient$)(remoteDevicesContract).rename({
        params: { deviceId },
        body: { displayName: trimmed },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (get(inlineRenameDraft$)?.deviceId === deviceId) {
      set(inlineRenameDraft$, null);
    }
    set(invalidateRemoteDeviceDirectory$);
  },
);

const pendingDeviceAccess$ = state<ReadonlySet<string>>(new Set());

export const deleteRemoteDevice$ = command(
  async ({ get, set }, deviceId: string, signal: AbortSignal) => {
    await accept(
      get(apiClient$)(remoteDevicesContract).delete({
        params: { deviceId },
        body: undefined,
        fetchOptions: { signal },
      }),
      [204],
      signal,
    );
    signal.throwIfAborted();
    set(invalidateRemoteDeviceDirectory$);
    if (get(selectedRemoteDeviceId$) === deviceId) {
      set(closeDeviceDetails$);
    }
  },
);

export const remoteDeviceAccessPending$ = computed((get) => {
  return get(pendingDeviceAccess$);
});

export const updateRemoteDeviceAccess$ = command(
  async (
    { get, set },
    deviceId: string,
    body: RemoteDeviceAccess,
    signal: AbortSignal,
  ) => {
    const pending = get(pendingDeviceAccess$);
    if (pending.has(deviceId)) {
      return;
    }
    set(pendingDeviceAccess$, new Set([...pending, deviceId]));
    const saving = accept(
      get(apiClient$)(remoteDevicesContract).setAccess({
        params: { deviceId },
        body,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    await saving.finally(() => {
      set(pendingDeviceAccess$, (current) => {
        const remaining = new Set(current);
        remaining.delete(deviceId);
        return remaining;
      });
    });
    signal.throwIfAborted();
    set(invalidateRemoteDeviceDirectory$);
  },
);

export const moveRemoteDeviceConnection$ = command(
  async (
    { get, set },
    connection: Pick<RemoteDeviceConnection, "id" | "kind">,
    sourceId: string,
    deviceId: string,
    signal: AbortSignal,
  ) => {
    const owner = get(authenticatedSessionKey$);
    const origin = get(searchParams$).toString();
    await accept(
      get(apiClient$)(remoteDevicesContract).moveConnection({
        params: {
          deviceId,
          connectionId: connection.id,
          kind: connection.kind,
        },
        body: undefined,
        fetchOptions: { signal },
      }),
      [204],
      signal,
    );
    signal.throwIfAborted();
    set(invalidateRemoteDeviceDirectory$);
    const params = new URLSearchParams(get(searchParams$));
    if (
      owner === get(authenticatedSessionKey$) &&
      params.toString() === origin &&
      (get(selectedRemoteDeviceId$) === sourceId ||
        params.get("remoteResource") === `${connection.kind}:${connection.id}`)
    ) {
      params.set("remoteDevice", deviceId);
      params.delete("remoteView");
      params.delete("remoteCredential");
      params.delete("remoteResource");
      params.delete("returnNetwork");
      params.delete("connectionSearch");
      set(updateSearchParams$, params);
    }
  },
);
