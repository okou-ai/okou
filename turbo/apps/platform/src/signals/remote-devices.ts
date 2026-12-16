import { org$, refreshOrg$ } from "./org.ts";
import { reverify$ } from "./reverification.ts";
import {
  readDirectoryItem,
  remoteServiceGroup,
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
import { phoneUseDevicesChangedEvent } from "@okouai/api-contracts/validators/phone-use";
import { command, computed, state } from "ccstate";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import { searchParams$, updateSearchParams$ } from "./route.ts";
import { invalidateNodeTunnels$ } from "./node-tunnel-transport.ts";
import { subscribeProjectSkillsRealtime$ } from "./projects/project-skills.ts";
import { onRef, setLoop, onDomEventFn } from "./utils.ts";
import { computerUseHostsContract } from "@okouai/api-contracts/client/computer-use";

const revision$ = state(0);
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

export function currentServiceAction(
  policy: RemoteServicePolicy,
  time: number,
) {
  return policy.expiresAt && Date.parse(policy.expiresAt) <= time
    ? "ask"
    : policy.action;
}

// A legacy subset grant cannot stand in for the whole control group.
export function controlPolicy(services: RemoteServicePolicy[], time: number) {
  const control = services.filter((item) => {
    return remoteServiceGroup(item.service) === "control";
  });
  if (!control.length) {
    return undefined;
  }
  const active = control.filter((item) => {
    return currentServiceAction(item, time) === "allow";
  });
  if (active.length && active.length < control.length) {
    return { action: "partial", expiresAt: null } as const;
  }
  if (!active.length) {
    const denied = control.some((item) => {
      return currentServiceAction(item, time) === "deny";
    });
    return { action: denied ? "deny" : "ask", expiresAt: null } as const;
  }
  const expiresAt = active.reduce<string | null>((earliest, item) => {
    return item.expiresAt &&
      (!earliest || Date.parse(item.expiresAt) < Date.parse(earliest))
      ? item.expiresAt
      : earliest;
  }, null);
  return { action: "allow", expiresAt } as const;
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

export const closeDeviceDetails$ = command(({ get, set }) => {
  set(inlineRenameDraft$, null);
  const params = new URLSearchParams(get(searchParams$));
  params.delete("remoteDevice");
  params.delete("remoteResource");
  params.delete("connectionSearch");
  if (params.get("computerUseGuide") === "remote-device") {
    params.delete("computerUseGuide");
    params.delete("computerUseStep");
  }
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
        scope: "credential",
        topic: phoneUseDevicesChangedEvent,
        invalidations: [invalidateRemoteDeviceDirectory$],
      },
      signal,
    );
    set(
      setAblyInvalidationLoop$,
      {
        scope: "user",
        topic: "computerUseHostsChanged",
        invalidations: [
          invalidateRemoteDeviceDirectory$,
          invalidateNodeTunnels$,
        ],
      },
      signal,
    );
  }),
);

export const remoteDeviceDirectory$ = computed(async (get) => {
  const session = get(authenticatedSessionKey$);
  get(revision$);
  if (!session) {
    return [];
  }
  const { body } = await accept(
    get(apiClient$)(remoteDevicesContract).list(),
    [200],
  );
  return body.devices.map(readDirectoryItem);
});

// Use the unfiltered directory. Search results, phone connections and
// computers shared with this member do not determine their allowance.
export const computerAllowance$ = computed(async (get) => {
  const [org, devices] = await Promise.all([
    get(org$),
    get(remoteDeviceDirectory$),
  ]);
  if (org?.computerLimit === undefined) {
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

// Share a single presence read across simultaneous directory and chat pickers.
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
export const remoteHostStatus$ = computed(async (get) => {
  if (!get(authenticatedSessionKey$) || !get(hostVisible$)) {
    return null;
  }
  get(revision$);
  const response = await accept(
    get(apiClient$)(computerUseHostsContract).list(),
    [200, 503],
  );
  if (response.status === 503) {
    return null;
  }
  return new Map(
    response.body.hosts.map((host) => {
      return [host.id, host] as const;
    }),
  );
});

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
      await set(reverify$, signal);
      if (get(pendingDeviceAccess$).has(deviceId)) {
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
