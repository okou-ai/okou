import { command, computed, state, type State } from "ccstate";
import type { AgentHost } from "@okouai/api-contracts/contracts/remote-devices";
import type { AgentCatalog } from "@okouai/core/node-tunnel/agent";
import {
  setDeviceStreamLoop$,
  type AgentListFrame,
  type DeviceStreamLoop,
} from "./device-stream.ts";
import { folderBasename } from "./projects/project-path.ts";
import { setAblyPresenceLoop$ } from "./realtime.ts";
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
export type AgentComputer = {
  id: string;
  name: string;
  reading:
    | readonly AgentSessionRow[]
    | "subscribing"
    | "offline"
    | "disconnected"
    | "verify";
};

function createSessionSignals(
  deviceId: string,
  name$: State<string>,
  initial: AgentSummary,
) {
  const data$ = state(initial);
  return {
    row$: computed((get): AgentSessionRow => {
      const summary = get(data$);
      return {
        ...summary,
        deviceId,
        computer: get(name$),
        key: deviceId + "/" + summary.name,
      };
    }),
    update$: command(({ set }, value: AgentSummary | string) => {
      set(data$, (previous) => {
        return typeof value === "string"
          ? { ...previous, state: value }
          : value;
      });
    }),
  };
}
type Session = ReturnType<typeof createSessionSignals>;

function createAgentSessions(deviceId: string, name$: State<string>) {
  const sessions$ = state<ReadonlyMap<string, Session>>(new Map());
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
    set(sessions$, next);
  });
  const clear$ = command(({ set }) => {
    set(sessions$, new Map());
  });
  return { list$, receive$, clear$ };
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
      // Older API snapshots omit presence. Retain their direct list read
      // until the next directory snapshot supplies a target.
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
  return { matches, host$, setup$, reconcile$, verified$, cleanup$ };
}
export type AgentDeviceSignals = ReturnType<typeof createAgentDeviceSignals>;
