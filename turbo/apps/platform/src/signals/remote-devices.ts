import { org$, refreshOrg$ } from "./org.ts";
import { reverify$ } from "./reverification.ts";
import {
  computerServicePolicy,
  currentServiceAction,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { delay } from "signal-timers";
import { now } from "../lib/time.ts";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import type {
  RemoteDeviceAccess,
  RemoteServicePolicy,
  RemoteServiceChange,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { command, computed, state, type Computed } from "ccstate";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import { searchParams$, updateSearchParams$ } from "./route.ts";
import { subscribeProjectSkillsRealtime$ } from "./projects/project-skills.ts";
import { onRef, setLoop, onDomEventFn } from "./utils.ts";
import { computerUseHostsContract } from "@okouai/api-contracts/client/computer-use";
import type { ComputerUseHost } from "@okouai/api-contracts/contracts/computer-use";

import {
  remoteDeviceDirectory$,
  remoteDeviceInventory$,
  directoryRevision$ as revision$,
  invalidateRemoteDeviceDirectory$,
} from "./remote-device-directory.ts";
export {
  remoteDeviceDirectory$,
  remoteDeviceInventory$,
  invalidateRemoteDeviceDirectory$,
};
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

export const closeRemoteDeviceRename$ = command(({ get, set }) => {
  const draft = get(renameDraft$);
  if (draft?.open) {
    set(renameDraft$, {
      ...draft,
      name: null,
      open: false,
    });
  }
});

export const finishRemoteDeviceRenameClose$ = command(({ get, set }) => {
  const draft = get(renameDraft$);
  if (draft && !draft.open) {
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

export function controlPolicy(services: RemoteServicePolicy[], time: number) {
  const policy = computerServicePolicy(services, "control", time);
  return policy?.partial
    ? ({ action: "partial", expiresAt: null } as const)
    : policy;
}

export function deviceAccessAllowed(
  device: RemoteDeviceDirectoryItem,
  time: number,
  service?: RemoteServicePolicy["service"],
) {
  if (device.services) {
    if (!service) {
      const policy = controlPolicy(device.services, time);
      return policy?.action === "allow";
    }
    return device.services.some((policy) => {
      return (
        service === policy.service &&
        currentServiceAction(policy, time) === "allow"
      );
    });
  }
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

export const mountInlineDeviceRename$ = onRef(
  command(({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const id = form.dataset.deviceId;
    signal.addEventListener(
      "abort",
      () => {
        if (get(inlineRenameDraft$)?.deviceId === id) {
          set(inlineRenameDraft$, null);
        }
      },
      { once: true },
    );
  }),
);

export const closeDeviceDetails$ = command(({ get, set }) => {
  set(inlineRenameDraft$, null);
  const params = new URLSearchParams(get(searchParams$));
  params.delete("remoteDevice");
  params.delete("remoteResource");
  params.delete("connectionSearch");
  if (params.get("computerUseGuide") === "remote-device") {
    params.delete("computerUseGuide");
  }
  set(updateSearchParams$, params);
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
    set(
      setAblyInvalidationLoop$,
      {
        scope: "org",
        topic: "computerAccessLimitChanged",
        invalidations: [invalidateRemoteDeviceDirectory$, refreshOrg$],
      },
      signal,
    );
  },
);

export const mountRemoteDeviceDirectory$ = onRef(
  command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
    set(subscribeRemoteDevicesChanged$, signal);
    set(subscribeProjectSkillsRealtime$, signal);
    set(
      setAblyInvalidationLoop$,
      {
        scope: "member",
        topic: "computerUseHostsChanged",
        invalidations: [invalidateRemoteDeviceDirectory$],
      },
      signal,
    );
  }),
);

// Use the unfiltered directory. Search results and computers shared with
// this member do not determine their allowance.
export const computerAllowance$ = computed(async (get) => {
  const [org, devices] = await Promise.all([
    get(org$),
    get(remoteDeviceInventory$),
  ]);
  if (org === undefined) {
    return null;
  }
  const used = devices.filter((device) => {
    return (
      !device.sharedWithMe &&
      device.connections.some((connection) => {
        return connection.kind === "desktop";
      })
    );
  }).length;
  return {
    used,
    limit: org.computerLimit,
    upgrade: org.computerUpgrade,
    admin: org.role === "admin",
  };
});

// Presence is read only while a visible surface shows computers.
const hostReaders$ = state(0);
const hostVisible$ = state(false);

export const mountRemoteHostStatus$ = onRef(
  command(({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
    const refresh = () => {
      const hidden = document.hidden || !get(hostReaders$);
      set(hostVisible$, !hidden);
    };
    set(hostReaders$, get(hostReaders$) + 1);
    signal.addEventListener(
      "abort",
      () => {
        set(hostReaders$, get(hostReaders$) - 1);
        refresh();
      },
      { once: true },
    );
    document.addEventListener("visibilitychange", onDomEventFn(refresh), {
      signal,
    });
    refresh();
  }),
);
/**
 * One host's live presence, read separately so an unreachable host only
 * affects its own row. `null` while no reader is visible, while `readable$`
 * is false, or after the host is removed. Unavailable presence rejects;
 * readers derive it from their loadable.
 */
export function createRemoteHostDetail(
  hostId: string,
  readable$: Computed<Promise<boolean>>,
): Computed<Promise<ComputerUseHost | null>> {
  return computed(async (get) => {
    if (!get(authenticatedSessionKey$) || !get(hostVisible$)) {
      return null;
    }
    get(revision$);
    // Gate inside the request so a removed connection never starts one.
    if (!(await get(readable$))) {
      return null;
    }
    const response = await accept(
      get(apiClient$)(computerUseHostsContract).get({ params: { hostId } }),
      [200, 404],
      undefined,
      // Each visible row refreshes in the background; its badge shows the gap.
      {
        expectedErrors: { 503: ["PROVIDER_UNAVAILABLE"] },
        showExpectedErrorToast: false,
      },
    );
    return response.status === 200 ? response.body : null;
  });
}

const persistDeviceName$ = command(
  ({ get }, deviceId: string, name: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    return accept(
      get(apiClient$)(remoteDevicesContract).rename({
        params: { deviceId },
        body: { displayName: name.trim() },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      { showErrorToast: false },
    );
  },
);
export const renameRemoteDevice$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const draft = get(renameDraft$);
    if (!draft?.open || draft.name === null) {
      return;
    }
    const request = set(persistDeviceName$, draft.deviceId, draft.name, signal);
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
    const submitted = get(inlineRenameDraft$);
    if (
      !submitted ||
      submitted.deviceId !== deviceId ||
      submitted.name !== name
    ) {
      return;
    }
    await set(persistDeviceName$, deviceId, trimmed, signal);
    signal.throwIfAborted();
    if (get(inlineRenameDraft$) === submitted) {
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
    const params = new URLSearchParams(get(searchParams$));
    if (
      ["node", "terminal", "desktop"].some((key) => {
        return params.get(key) === deviceId;
      })
    ) {
      for (const key of ["node", "terminal", "desktop", "sidebar", "session"]) {
        params.delete(key);
      }
      set(updateSearchParams$, params);
    }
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
    body: RemoteDeviceAccess | RemoteServiceChange,
    signal: AbortSignal,
  ) => {
    const pending = get(pendingDeviceAccess$);
    if (pending.has(deviceId)) {
      return;
    }
    if (
      "service" in body
        ? body.action === "allow" || body.action === "approve"
        : body.mode !== "denied"
    ) {
      if (
        !(await set(reverify$, signal)) ||
        get(pendingDeviceAccess$).has(deviceId)
      ) {
        return;
      }
    }
    set(
      pendingDeviceAccess$,
      new Set([...get(pendingDeviceAccess$), deviceId]),
    );
    const saving =
      "service" in body
        ? accept(
            get(apiClient$)(remoteDevicesContract).setServiceAccess({
              params: { deviceId },
              body,
              fetchOptions: { signal },
            }),
            [204],
            signal,
          )
        : accept(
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

export function createFolderAccess() {
  const pane$ = state<"actions" | "device">("actions");
  const clock$ = state(0);
  return {
    pane$: computed((get) => {
      return get(pane$);
    }),
    time$: computed((get) => {
      get(composerRemoteDeviceClock$);
      get(clock$);
      return now();
    }),
    show$: command(({ set }, pane: "actions" | "device") => {
      set(pane$, pane);
    }),
    updateAccess$: command(
      async (
        { set },
        deviceId: string,
        access: RemoteDeviceAccess,
        signal: AbortSignal,
      ) => {
        await set(updateRemoteDeviceAccess$, deviceId, access, signal);
        signal.throwIfAborted();
        set(pane$, "actions");
      },
    ),
    mount$: onRef(
      command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
        setLoop(
          () => {
            set(clock$, now());
            return false;
          },
          30_000,
          signal,
          { testIntervalMs: 30_000 },
        );
        signal.addEventListener(
          "abort",
          () => {
            set(pane$, "actions");
            set(clock$, 0);
          },
          { once: true },
        );
      }),
    ),
  };
}
