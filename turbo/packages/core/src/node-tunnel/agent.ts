import {
  array,
  boolean,
  object,
  string,
  enum as zEnum,
  type infer as Infer,
} from "zod/mini";
import { framedChannel, type TerminalInput } from "./terminal";
import { parseTerminalEvent } from "./terminal-event";
import type { NodeTunnelStream } from "./session";

export const localAgent = zEnum(["codex", "claude", "antigravity"]);
const session = object({
  name: string(),
  agent: localAgent,
  cwd: string(),
  state: string(),
  resumable: boolean(),
});
const catalog = object({ agents: array(localAgent), sessions: array(session) });
const envelope = object({ type: string() });
const named = object({ name: string() });
export type AgentCatalog = Infer<typeof catalog>;
export type AgentAction =
  | { type: "list" }
  | {
      type: "start";
      agent: Infer<typeof localAgent>;
      name: string;
      cwd: string;
    }
  | { type: "resume" | "stop" | "attach"; name: string };

function parseAgentEvent(data: unknown) {
  const { type } = envelope.parse(data);
  if (type === "agents") {
    return { type, ...catalog.parse(data) } as const;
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
  return framedChannel<
    AgentAction | TerminalInput,
    ReturnType<typeof parseAgentEvent>
  >(stream, parseAgentEvent);
}
