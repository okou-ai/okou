import { connectNodeTunnelV3 } from "@okouai/core/node-tunnel/v3/client";
import { createIrohWasmDialer } from "@okouai/tunnel-wasm";
import { runTerminal } from "./terminal";

type Config = {
  version: string;
  resume?: string;
  authorization: string;
  tunnel: string;
};

type Command = {
  action: string;
  value?: string;
};

declare global {
  interface Window {
    webkit: {
      messageHandlers: {
        computer: {
          postMessage(value: unknown): Promise<string>;
        };
      };
    };
    computerInput?: (command: Command) => void;
    startComputer: (config: Config) => void;
    stopComputer: () => void;
  }
}

const owner = new AbortController();
const signal = owner.signal;
const bridge = window.webkit.messageHandlers.computer;
const viewport = document.getElementById("screen")!;
let finished = false;

function stop() {
  owner.abort();
  window.computerInput = undefined;
}

function failure(phase: string) {
  if (finished) return;
  finished = true;
  stop();
  void bridge.postMessage({ phase });
}

export function show(phase: string, state?: object) {
  if (!signal.aborted) void bridge.postMessage({ phase, ...state });
}

function credential(grant: object, key: string): string {
  const value: unknown = Reflect.get(grant, key);
  if (typeof value !== "string" || !value) {
    throw new Error("Missing stream credential");
  }
  return value;
}

async function openStream(config: Config) {
  const response = JSON.parse(config.authorization);
  if (response.service !== "control" || !config.tunnel) {
    throw new Error("Missing Control credentials");
  }
  const { session } = await connectNodeTunnelV3({
    connect: response,
    client: { kind: "web", version: config.version },
    pureBrowserDialer: createIrohWasmDialer({
      wasmUrl: "data:application/wasm;base64," + config.tunnel,
    }),
    signal,
  });
  let closed = false;
  const close = () => {
    if (closed) return;
    closed = true;
    session.close();
  };
  signal.addEventListener("abort", close, { once: true });
  if (signal.aborted) close();
  signal.throwIfAborted();
  const welcome = session.welcome;
  if (
    welcome.version !== 3 ||
    welcome.services.length !== 1 ||
    welcome.services[0] !== "svc:control" ||
    !welcome.streamGrants
  ) {
    throw new Error("Unexpected control negotiation");
  }
  const grant: unknown = JSON.parse(
    await bridge.postMessage({ sessionId: welcome.sessionId }),
  );
  signal.throwIfAborted();
  if (!grant || typeof grant !== "object") {
    throw new Error("Missing stream authorization");
  }
  credential(grant, "id");
  return session.openStream("svc:terminal", {
    signal,
    authorization: { ticket: credential(grant, "ticket") },
  });
}

async function run(config: Config) {
  const stream = await openStream(config);
  signal.throwIfAborted();
  await runTerminal({
    stream,
    viewport,
    signal,
    resume: config.resume,
    disconnected: () => failure("disconnected"),
  });
}

window.startComputer = (config) => {
  void run(config).catch(() => failure("connectionFailed"));
};
window.stopComputer = stop;
window.addEventListener("pagehide", stop, { once: true });
