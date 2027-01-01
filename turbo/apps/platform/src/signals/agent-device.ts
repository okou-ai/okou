import { command, computed, state, type State } from "ccstate";
import type { AgentHost } from "@okouai/api-contracts/contracts/remote-devices";
import type { AgentCatalog } from "@okouai/core/node-tunnel/agent";
import { panelCollapsed$, panelParams } from "./chat-page/panel-location.ts";
import {
  setDeviceStreamLoop$,
  type AgentListFrame,
  type DeviceStreamLoop,
} from "./device-stream.ts";
import { folderBasename } from "./projects/project-path.ts";
import { setAblyPresenceLoop$ } from "./realtime.ts";
import { navigatePanel$, panelSearchParams$ } from "./route.ts";
import { resetSignal } from "./utils.ts";

type AgentSummary = {
  name: string;
  agent: AgentCatalog["agents"][number];
  state: string;
  folderLabel: string;
};
export type AgentSessionRow = AgentSummary & {
  deviceId: string;
  computer: string;
  key: string;
};
export type PendingAgentHost = {
  id: string;
  name: string;
  reading: "subscribing" | "offline" | "disconnected" | "verify";
};
export type AgentComputer = {
  id: string;
  name: string;
  reading: readonly AgentSessionRow[] | PendingAgentHost["reading"];
};

function sameSummary(a: AgentSummary, b: AgentSummary) {
  return (
    a.name === b.name &&
    a.agent === b.agent &&
    a.state === b.state &&
    a.folderLabel === b.folderLabel
  );
}

function sameSessionMap(
  a: ReadonlyMap<string, Session>,
  b: ReadonlyMap<string, Session>,
) {
  if (a.size !== b.size) {
    return false;
  }
  const bKeys = b.keys();
  for (const [key, value] of a) {
    const next = bKeys.next();
    if (next.done || next.value !== key || b.get(key) !== value) {
      return false;
    }
  }
  return true;
}

export function agentSessionKey(deviceId: string, name: string) {
  return deviceId + "/" + name;
}

function createSessionSignals(
  deviceId: string,
  name$: State<string>,
  initial: AgentSummary,
) {
  const data$ = state(initial);
  const key = agentSessionKey(deviceId, initial.name);
  return {
    key,
    deviceId,
    name: initial.name,
    agent$: computed((get) => {
      return get(data$).agent;
    }),
    row$: computed((get): AgentSessionRow => {
      const summary = get(data$);
      return {
        ...summary,
        deviceId,
        computer: get(name$),
        key,
      };
    }),
    selected$: computed((get) => {
      if (get(panelCollapsed$)) {
        return false;
      }
      const params = get(panelSearchParams$);
      return (
        params.get("pnl_type") === "node" &&
        params.get("pnl_tool") === "agent" &&
        params.get("pnl_deviceId") === deviceId &&
        params.get("pnl_agentSession") === initial.name
      );
    }),
    open$: command(({ get, set }) => {
      const current = get(panelSearchParams$);
      set(
        navigatePanel$,
        panelParams({
          type: "node",
          deviceId,
          threadId: current.get("pnl_threadId") ?? undefined,
          tool: "agent",
          agentSession: initial.name,
        }),
      );
    }),
    update$: command(({ set }, value: AgentSummary | string) => {
      set(data$, (previous) => {
        if (typeof value === "string") {
          return previous.state === value
            ? previous
            : { ...previous, state: value };
        }
        return sameSummary(previous, value) ? previous : value;
      });
    }),
  };
}
type Session = ReturnType<typeof createSessionSignals>;
export type AgentSessionSignals = Omit<Session, "update$">;

function createAgentSessions(deviceId: string, name$: State<string>) {
  const sessions$ = state<ReadonlyMap<string, Session>>(new Map());
  const sessionList$ = computed((get): readonly AgentSessionSignals[] => {
    return [...get(sessions$).values()];
  });
  const list$ = computed((get) => {
    return [...get(sessions$).values()].map((session) => {
      return get(session.row$);
    });
  });
  const receive$ = command(({ get, set }, frame: AgentListFrame) => {
    const current = get(sessions$);
    if (frame.type === "agentStatus") {
      const session = current.get(frame.name);
      if (session && frame.state === "ended") {
        const next = new Map(current);
        next.delete(frame.name);
        set(sessions$, next);
      } else if (session) {
        set(session.update$, frame.state);
      }
      return;
    }
    const next = new Map<string, Session>();
    for (const { name, agent, state, cwd } of frame.sessions) {
      if (state === "ended") {
        continue;
      }
      const summary = { name, agent, state, folderLabel: folderBasename(cwd) };
      const session = current.get(name);
      if (session) {
        set(session.update$, summary);
      }
      next.set(name, session ?? createSessionSignals(deviceId, name$, summary));
    }
    if (!sameSessionMap(current, next)) {
      set(sessions$, next);
    }
  });
  const clear$ = command(({ get, set }) => {
    if (get(sessions$).size > 0) {
      set(sessions$, new Map());
    }
  });
  return { items$: sessionList$, list$, receive$, clear$ };
}

// Presence lives as long as the device is in the directory. The stream
// lives only for the current online interval.
export function createAgentDeviceSignals({
  id,
  displayName,
  presence,
}: AgentHost) {
  const name$ = state(displayName);
  const lifetime$ = resetSignal();
  const stream$ = state<DeviceStreamLoop | undefined>(undefined);
  const availability$ = state<
    "subscribing" | "offline" | "online" | "disconnected"
  >("subscribing");
  const sessions = createAgentSessions(id, name$);
  const host$ = computed((get): AgentComputer => {
    const name = get(name$);
    const availability = get(availability$);
    if (availability !== "online") {
      return { id, name, reading: availability };
    }
    const stream = get(stream$);
    const phase = stream ? get(stream.phase$) : "subscribing";
    return {
      id,
      name,
      reading: phase === "live" ? get(sessions.list$) : phase,
    };
  });
  const pending$ = computed((get): PendingAgentHost | null => {
    const name = get(name$);
    const availability = get(availability$);
    if (availability !== "online") {
      return { id, name, reading: availability };
    }
    const stream = get(stream$);
    const phase = stream ? get(stream.phase$) : "subscribing";
    return phase === "live" ? null : { id, name, reading: phase };
  });
  const sessions$ = computed((get): readonly AgentSessionSignals[] => {
    if (get(availability$) !== "online") {
      return [];
    }
    const stream = get(stream$);
    return stream && get(stream.phase$) === "live" ? get(sessions.items$) : [];
  });

  const onPresence$ = command(
    ({ get, set }, online: boolean | undefined, signal: AbortSignal) => {
      signal.throwIfAborted();
      const stream = get(stream$);
      if (!online) {
        if (stream) {
          set(stream.suspend$);
          set(sessions.clear$);
        }
        set(availability$, online === false ? "offline" : "disconnected");
        return;
      }
      if (stream) {
        set(stream.ensure$);
      } else {
        const subscription = set(
          setDeviceStreamLoop$,
          { deviceId: id, topic: "agentList", loopCommand$: sessions.receive$ },
          signal,
        );
        set(stream$, subscription);
      }
      set(availability$, "online");
    },
  );
  const setup$ = command(({ set }, parent: AbortSignal) => {
    const signal = set(lifetime$, parent);
    set(availability$, "subscribing");
    if (presence) {
      set(
        setAblyPresenceLoop$,
        { ...presence, loopCommand$: onPresence$ },
        signal,
      );
    } else {
      // Rollout fallback (surface: new web/app -> old API): older API snapshots
      // omit presence (`undefined`). Remove after API versions omitting presence
      // are no longer serving or retained for production rollback.
      set(onPresence$, presence === undefined, signal);
    }
  });
  const reconcile$ = command(
    ({ get, set }, name: string, parent: AbortSignal) => {
      set(name$, name);
      const stream = get(stream$);
      if (get(availability$) === "disconnected") {
        set(stream$, undefined);
        set(setup$, parent);
      } else if (stream && get(availability$) === "online") {
        set(stream.ensure$);
      }
    },
  );
  const verified$ = command(({ get, set }) => {
    const stream = get(stream$);
    if (
      stream &&
      get(availability$) === "online" &&
      get(stream.phase$) === "verify"
    ) {
      set(stream.ensure$, true);
    }
  });
  const cleanup$ = command(({ set }) => {
    set(lifetime$);
    set(stream$, undefined);
    set(sessions.clear$);
  });
  function matches(target: AgentHost["presence"]) {
    if (!presence || !target) {
      return presence === target;
    }
    return (
      presence.channelName === target.channelName &&
      presence.clientId === target.clientId
    );
  }
  return {
    matches,
    host$,
    pending$,
    sessions$,
    setup$,
    reconcile$,
    verified$,
    cleanup$,
  };
}
export type AgentDeviceSignals = ReturnType<typeof createAgentDeviceSignals>;
