import { localAgentTarget } from "@okouai/api-contracts/validators/local-agent-mention";
import {
  openNodeExec,
  type NodeExecChannel,
} from "@okouai/core/node-tunnel/exec";
import {
  array,
  boolean,
  discriminatedUnion,
  int,
  literal,
  object,
  string,
  unknown,
  uuid,
  enum as zEnum,
  type infer as Infer,
} from "zod";
import type { CliTunnel } from "./tunnel";

const name = localAgentTarget.shape.name;
const agentAction = discriminatedUnion("type", [
  object({ type: literal("list") }),
  object({ type: literal("status"), name }),
  object({ type: literal("read"), name, lines: int().nonnegative() }),
  object({
    type: literal("send"),
    name,
    text: string().min(1),
    wait: boolean(),
  }),
]);
export type AgentAction = Infer<typeof agentAction>;

export const MAX_AGENT_RESPONSE_BYTES = 8 * 1024 * 1024;

// Resolve the bundled helper before reading the profile. Use the same login
// shell as the Agent panel for Core selection (HC_SESSION, HC_SOCKET, XDG).
// Save the RPC pipes on 3 and 4 so startup scripts cannot consume a request
// or mix greetings into the reply. Only the bridge restores stdin/stdout.
const connect = `set -eu
case "$(/usr/bin/uname -s)" in
  Linux)
    dir="$HOME/.local/share/okou/agent-tools"
    shell="\${SHELL:-/bin/sh}" ;;
  Darwin)
    shell="\${SHELL:-/bin/zsh}"
    node=$(/bin/ps -ww -p "$PPID" -o comm=)
    case "$node" in
      /*.app/Contents/MacOS/*|/*.app/Contents/Helpers/*) dir="\${node%/*/*}/Helpers" ;;
      *) exit 1 ;;
    esac ;;
  *) exit 1 ;;
esac
export OKOU_AGENT_CORE="$dir/herdr-core"
exec "$shell" -l -i -c 'exec "$OKOU_AGENT_CORE" connect <&3 >&4 3<&- 4>&-' 3<&0 4>&1 </dev/null >&2`;

const response = object({
  jsonrpc: literal("2.0"),
  id: int(),
  result: unknown().optional(),
  error: object({ message: string() }).optional(),
});

// Core plain mode has one newline-delimited response per request. Keep
// one request outstanding and never replay a send on a lost response.
function coreClient(channel: NodeExecChannel) {
  const reader = channel.stdout.getReader();
  let id = 0;
  return async (
    method:
      "terminal.list" | "terminal.get" | "terminal.send" | "terminal.read",
    params: object,
  ) => {
    const request = { jsonrpc: "2.0", id: ++id, method, params };
    await channel.writeStdin(Buffer.from(JSON.stringify(request) + "\n"));
    const chunks: Uint8Array[] = [];
    let size = 0;
    for (;;) {
      const { value, done } = await reader.read();
      if (done)
        throw new Error(
          "Herdr Core disconnected. Check the bundled agent tools on the device.",
        );
      size += value.byteLength;
      if (size > MAX_AGENT_RESPONSE_BYTES)
        throw new Error("Herdr Core response too large");
      chunks.push(value);
      if (!value.includes(10)) continue;
      const reply = response.parse(
        JSON.parse(Buffer.concat(chunks).toString("utf8")),
      );
      if (reply.id !== id) throw new Error("Unexpected Herdr Core response ID");
      if (reply.error) throw new Error(`${method}: ${reply.error.message}`);
      return reply.result;
    }
  };
}

const binaries = { codex: "codex", claude: "claude", antigravity: "agy" };
const agentTerminal = object({
  name,
  state: literal("live"),
  address: string().regex(/^t[1-9][0-9bcdfghjkmnpqrstvwxyz]*$/),
  keep: literal(false),
  argv: array(string()),
  labels: object({
    agent: zEnum(["codex", "claude", "antigravity"]),
    okou: string().optional(),
    kantutani: string().optional(),
  }),
  status: object({ state: string() }).nullable(),
  turn: int(),
}).refine(({ name, labels, argv }) => {
  // Terminals launched before the Core-only release keep their original labels.
  const owned =
    labels.okou === undefined
      ? labels.kantutani === name || uuid().safeParse(labels.kantutani).success
      : labels.okou === name;
  return (
    owned &&
    argv[0]?.startsWith("/") &&
    argv[0].endsWith("/" + binaries[labels.agent])
  );
});

function describe(terminal: Infer<typeof agentTerminal>) {
  return {
    name: terminal.name,
    agent: terminal.labels.agent,
    status: terminal.status?.state ?? null,
    turn: terminal.turn,
  };
}

const screen = object({ text: string(), complete: boolean() });
const sent = object({
  turn: int(),
  started: boolean().nullish(),
  wait: object({
    terminal: string(),
    ended: boolean(),
    reason: string(),
    status: string().nullish(),
    turn: int(),
  }).nullish(),
});

function ready(state: string | null | undefined) {
  return state === "idle" || state === "done";
}

function completedTurn({ turn, wait }: Infer<typeof sent>) {
  return (
    wait?.ended &&
    wait.reason === "status" &&
    wait.turn === turn + 1 &&
    ready(wait.status)
  );
}

async function perform(
  call: ReturnType<typeof coreClient>,
  action: AgentAction,
) {
  if (action.type === "list") {
    const catalog = object({ terminals: array(unknown()) }).parse(
      await call("terminal.list", {}),
    );
    return catalog.terminals.flatMap((row) => {
      const agent = agentTerminal.safeParse(row);
      return agent.success ? [describe(agent.data)] : [];
    });
  }
  const { name } = action;
  const lookup = async () => {
    const agent = agentTerminal.safeParse(
      await call("terminal.get", { terminal: name }),
    );
    if (!agent.success || agent.data.name !== name) {
      throw new Error(`No matching live agent session named ${name}.`);
    }
    return agent.data;
  };
  const initial = await lookup();
  if (action.type === "status") return describe(initial);

  // Names can be reused. Pin every operation on this connection to the
  // original local terminal address, including the read after a send.
  const terminal = initial.address;
  const verify = async () => {
    const current = await lookup();
    if (
      current.address !== terminal ||
      current.labels.agent !== initial.labels.agent
    ) {
      throw new Error("Agent session changed during the request.");
    }
    return describe(current);
  };
  const read = async (lines: number) => {
    return screen.parse(await call("terminal.read", { terminal, lines }));
  };
  if (action.type === "read") {
    const snapshot = await read(action.lines);
    return { ...(await verify()), ...snapshot };
  }

  const state = initial.status?.state;
  if (!ready(state)) {
    throw new Error(
      `Agent session ${name} is ${state ?? "not ready"}. Inspect it before sending.`,
    );
  }
  const result = sent.parse(
    await call("terminal.send", {
      terminal,
      text: action.text,
      wait: action.wait,
      // Core 0.1.23 only supports conditional sends from idle or working.
      ...(state === "idle" ? { if: "idle" } : {}),
    }),
  );
  const wait = result.wait;
  if (action.wait && wait?.terminal !== terminal)
    throw new Error("Missing or mismatched turn result.");
  const snapshot = completedTurn(result) ? await read(0) : undefined;
  const current = await verify();
  return {
    ...current,
    sent: true,
    started: result.started ?? null,
    ...(wait && {
      wait: {
        ended: wait.ended,
        reason: wait.reason,
        status: wait.status,
        turn: wait.turn,
      },
    }),
    ...(snapshot &&
      wait?.turn === current.turn &&
      ready(current.status) && {
        screen: snapshot.text,
        complete: snapshot.complete,
      }),
  };
}

export async function runAgentAction(
  tunnel: CliTunnel,
  request: AgentAction,
  signal: AbortSignal,
) {
  const action = agentAction.parse(request);
  const channel = await openNodeExec(tunnel.session, {
    argv: ["/bin/sh", "-c", connect],
    ...(tunnel.managed ? {} : { reason: `Agent session ${action.type}` }),
    ...tunnel.thread,
    signal,
  });
  try {
    await channel.stderr.cancel();
    const result = await perform(coreClient(channel), action);
    await channel.closeStdin();
    const exit = await channel.exit;
    if (exit.code !== 0) throw new Error("Herdr Core connection failed.");
    return result;
  } finally {
    channel.cancel();
  }
}
