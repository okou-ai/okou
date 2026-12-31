import {
  array,
  boolean,
  object,
  optional,
  string,
  uuid,
  enum as zEnum,
  type infer as Infer,
} from "zod/mini";
import { framedChannel, type TerminalInput } from "./terminal";
import { parseTerminalEvent } from "./terminal-event";
import type { NodeTunnelStream } from "./session";

export const localAgent = zEnum(["codex", "claude", "antigravity"]);
const session = object({
  instanceId: optional(uuid()),
  name: string(),
  agent: localAgent,
  cwd: string(),
  state: string(),
  resumable: boolean(),
});
const page = object({ sessions: array(session) });
const catalog = object({
  agents: array(localAgent),
  canInstall: optional(boolean()),
  ...page.shape,
});
const installResult = object({ agents: array(localAgent), success: boolean() });
const status = object({ name: string(), state: string() });
const envelope = object({ type: string() });
const named = object({ name: string() });
export type AgentCatalog = Infer<typeof catalog>;
export type AgentAction =
  | { type: "install"; agent: Infer<typeof localAgent> }
  | { type: "list" }
  | { type: "attach"; name: string; instanceId?: string }
  | {
      type: "start";
      agent: Infer<typeof localAgent>;
      name: string;
      cwd: string;
    }
  | { type: "resume" | "stop"; name: string };

function parseAgentEvent(data: unknown) {
  const { type } = envelope.parse(data);
  if (type === "agentSessions") {
    return { type, ...page.parse(data) } as const;
  }
  if (type === "agentStatus") {
    return { type, ...status.parse(data) } as const;
  }
  if (type === "agents") {
    return { type, ...catalog.parse(data) } as const;
  }
  if (type === "installResult") {
    return { type, ...installResult.parse(data) } as const;
  }
  if (type === "stopped") {
    return { type } as const;
  }
  const frame = parseTerminalEvent(data);
  switch (frame.type) {
    case "snapshot":
      return { ...frame, ...named.parse(data) };
    case "detached":
    case "output":
    case "unavailable":
    case "size":
      return frame;
    default:
      throw new Error("Unexpected agent event");
  }
}

export function agentChannel(stream: NodeTunnelStream) {
  const channel = framedChannel<
    AgentAction | TerminalInput,
    ReturnType<typeof parseAgentEvent>
  >(stream, parseAgentEvent);
  return {
    send: channel.send,
    async receive() {
      const start = channel.received;
      const first = await channel.receive();
      if (first.type !== "agentSessions") {
        return first;
      }
      // The host accepts up to 4 MiB of helper output. Allow room for the
      // projected fields and envelopes while bounding incomplete transfers.
      const sessions = first.sessions;
      for (;;) {
        const frame = await channel.receive();
        if (channel.received - start > 8 * 1024 * 1024) {
          throw new Error("Oversized agent catalog");
        }
        if (frame.type !== "agentSessions" && frame.type !== "agents") {
          throw new Error("Incomplete agent catalog");
        }
        sessions.push(...frame.sessions);
        if (frame.type === "agents") {
          return { ...frame, sessions };
        }
      }
    },
  };
}
