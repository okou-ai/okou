import type { InteractiveAccess } from "@okouai/core/node-tunnel/browser";
import type { NodeTunnelStream } from "@okouai/core/node-tunnel/session";
import { connectNodeTunnelV3 } from "@okouai/core/node-tunnel/v3/client";
import { createIrohWasmDialer } from "@okouai/tunnel-wasm";
import { runDesktopClient } from "../../../turbo/apps/platform/src/signals/remote-desktop-client";
import { desktopControls } from "./desktop";
import { runTerminal } from "./terminal";

type Config = {
  mode: "desktop" | "terminal";
  version: string;
  watching: boolean;
  resume?: string;
  authorization: string;
  tunnel: string;
};

export type Command = {
  action: string;
  value?: string;
  x?: number;
  y?: number;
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
    welcome.services[0] !== "svc:control"
  ) {
    throw new Error("Unexpected control negotiation");
  }
  const streamGrants = welcome.streamGrants === true;
  const grant: unknown = JSON.parse(
    await bridge.postMessage({ sessionId: welcome.sessionId, streamGrants }),
  );
  signal.throwIfAborted();
  if (!grant || typeof grant !== "object") {
    throw new Error("Missing stream authorization");
  }
  const target = config.mode === "terminal" ? "svc:terminal" : "svc:screen";
  let access: InteractiveAccess;
  let stream: NodeTunnelStream;
  if (streamGrants) {
    access = { kind: "quic", id: credential(grant, "id") };
    stream = await session.openStream(target, {
      signal,
      authorization: { ticket: credential(grant, "ticket") },
    });
  } else {
    access = { kind: "paired", key: credential(grant, "pairingKey") };
    stream = await session.openStream(target, {
      signal,
      pairId: credential(grant, "pairId"),
    });
  }
  return {
    session,
    stream,
    access,
    close,
    // The viewer owns a single stream. A side stream cannot silently obtain
    // a new ticket or extend the authorization of this document.
    async ensureFresh() {
      signal.throwIfAborted();
      if (closed || welcome.ticketExp * 1000 <= Date.now()) {
        throw new Error("Control session expired");
      }
    },
  };
}

async function run(config: Config) {
  const opened = await openStream(config);
  signal.throwIfAborted();
  if (config.mode === "desktop") {
    await runDesktopClient(
      { ...opened, watching: config.watching, resolution: 1080 },
      viewport,
      { lifetime: signal, stop },
      (phase, client) => {
        if (!client) {
          failure(phase);
          return;
        }
        const controlling = phase === "controlling";
        window.computerInput = desktopControls(
          viewport,
          client,
          controlling,
          signal,
        );
        show(phase);
      },
    );
    return;
  }
  await runTerminal({
    stream: opened.stream,
    access: opened.access,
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
