import { openBrowserService } from "@okouai/core/node-tunnel/browser";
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
  tunnel?: string;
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

async function pair(config: Config) {
  const response = JSON.parse(config.authorization);
  if (!config.tunnel) return response;
  const { session } = await connectNodeTunnelV3({
    connect: response,
    client: { kind: "web", version: config.version },
    pureBrowserDialer: createIrohWasmDialer({
      wasmUrl: "data:application/gzip;base64," + config.tunnel,
    }),
    signal,
  });
  const close = () => session.close();
  signal.addEventListener("abort", close, { once: true });
  if (signal.aborted) close();
  signal.throwIfAborted();
  const welcome = session.welcome;
  if (welcome.services.length !== 1 || welcome.services[0] !== "svc:control") {
    throw new Error("Unexpected control negotiation");
  }
  const grant = JSON.parse(
    await bridge.postMessage({ pair: welcome.sessionId }),
  );
  signal.throwIfAborted();
  const target = config.mode === "terminal" ? "svc:terminal" : "svc:screen";
  const stream = await session.openStream(target, {
    signal,
    pairId: grant.pairId,
  });
  return {
    pairingKey: grant.pairingKey,
    paired: {
      session,
      stream,
      close,
      direct: welcome.transportPath === "direct",
    },
  };
}

async function run(config: Config) {
  const ticket = await pair(config);
  signal.throwIfAborted();
  if (config.mode === "desktop") {
    await runDesktopClient(
      { ...ticket, watching: config.watching, resolution: 1080 },
      config.version,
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
  const opened =
    ticket.paired ??
    (await openBrowserService({
      ...ticket,
      target: "svc:terminal",
      signal,
      version: config.version,
    }));
  if (signal.aborted) opened.session.close();
  signal.throwIfAborted();
  signal.addEventListener("abort", () => opened.session.close(), {
    once: true,
  });
  await runTerminal({
    stream: opened.stream,
    pairingKey: ticket.pairingKey,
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
