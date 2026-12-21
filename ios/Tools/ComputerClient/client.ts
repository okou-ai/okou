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
  // WebKit exposes this since Safari 18.2, including the entire iOS target.
  interface Uint8Array {
    toBase64(): string;
  }

  interface Window {
    webkit: {
      messageHandlers: {
        computer: {
          postMessage(value: unknown): Promise<string>;
        };
      };
    };
    computerInput?: (command: Command) => void | Promise<string>;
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
  const target = config.mode === "terminal" ? "svc:terminal" : "svc:screen";
  const grantId = credential(grant, "id");
  const stream = await session.openStream(target, {
    signal,
    authorization: { ticket: credential(grant, "ticket") },
  });
  return {
    session,
    stream,
    grantId,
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
    let published: Promise<string>;
    await runDesktopClient(
      {
        ...opened,
        watching: config.watching,
        resolution: 1080,
        nativeVideo: {
          // All supported iPhones decode both AVC and HEVC via VideoToolbox.
          // WebCodecs availability in the isolated document is irrelevant.
          codecs: 3,
          async decode(data, codec, key) {
            // Send compressed access units, never raw pixels. Await the native
            // decoder before reading another frame from the existing stream.
            await bridge.postMessage({
              video: new Uint8Array(data).toBase64(),
              codec,
              key,
            });
          },
        },
      },
      viewport,
      { lifetime: signal, stop },
      (phase, client) => {
        if (!client) {
          failure(phase);
          return;
        }
        const controlling = phase === "controlling";
        const input = desktopControls(viewport, client, controlling, signal);
        published = bridge.postMessage({ phase });
        window.computerInput = (command) => {
          // control(false) synchronously publishes the new phase here.
          // Wait for Swift to acknowledge that phase before starting PiP.
          input(command);
          return command.action === "watch" ? published : undefined;
        };
      },
    );
    return;
  }
  await runTerminal({
    stream: opened.stream,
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
