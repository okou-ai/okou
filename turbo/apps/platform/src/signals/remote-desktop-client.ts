import type RFB from "@novnc/novnc";
import {
  openBrowserService,
  secureDesktopStream,
  UnsupportedServiceError,
} from "@okouai/core/node-tunnel/browser";
import type {
  NodeTunnelPipeGrant,
  NodeTunnelTicket,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { monitorDesktop, type DesktopStats } from "./remote-desktop-stats.ts";

export type DesktopPhase =
  | "connecting"
  | "connectionFailed"
  | "login"
  | "password"
  | "watching"
  | "controlling"
  | "denied"
  | "offline"
  | "expired"
  | "unsupported"
  | "nativeUnavailable"
  | "unavailable"
  | "failed"
  | "disconnected";

export interface DesktopClient {
  login(username: string, password: string): void;
  control(enabled: boolean): void;
  monitor(signal: AbortSignal, publish: (stats: DesktopStats) => void): void;
}

// Websock accepts an already-open binary channel. noVNC reuses its send
// buffer as soon as send returns, so snapshot writes before awaiting crypto.
function binaryChannel(
  secure: Awaited<ReturnType<typeof secureDesktopStream>>,
  stop: () => void,
) {
  let pending = Promise.resolve();
  let queued = 0;
  const channel = {
    binaryType: "arraybuffer",
    protocol: "",
    readyState: "open",
    onopen: null,
    onmessage: null as ((event: MessageEvent<ArrayBuffer>) => void) | null,
    onclose: null as ((event: CloseEvent) => void) | null,
    onerror: null,
    close() {
      if (channel.readyState === "closed") {
        return;
      }
      channel.readyState = "closed";
      stop();
      // Match WebSocket event ordering. noVNC arms its disconnect timeout
      // after close() returns and clears it when the close event arrives.
      queueMicrotask(() => {
        channel.onclose?.(
          new CloseEvent("close", { wasClean: true, code: 1000 }),
        );
      });
    },
    send(data: Uint8Array) {
      if (channel.readyState === "closed") {
        return;
      }
      queued += data.length;
      if (queued > 1024 * 1024) {
        channel.close();
        return;
      }
      const copy = data.slice();
      pending = writeAfter(pending, copy);
    },
  };
  async function writeAfter(
    previous: Promise<void>,
    copy: Uint8Array<ArrayBuffer>,
  ) {
    await previous;
    if (channel.readyState === "open") {
      const [result] = await Promise.allSettled([secure.write(copy)]);
      if (result.status === "rejected") {
        channel.close();
      }
    }
    queued -= copy.length;
  }
  return channel;
}

export async function runDesktopClient(
  options: {
    readonly authorization: NodeTunnelTicket;
    readonly grant: NodeTunnelPipeGrant;
    readonly pairingKey: string;
    readonly screen?: "native" | undefined;
  },
  version: string,
  element: HTMLElement,
  signal: AbortSignal,
  update: (phase: DesktopPhase, client?: DesktopClient) => void,
) {
  let failure: DesktopPhase = "connectionFailed";
  const resources: { close?: () => void; viewer?: RFB } = {};
  // noVNC retains the supplied object. Release its credential references as
  // soon as authentication completes or the connection closes.
  const credentials = { username: "", password: "" };
  function clearCredentials() {
    credentials.username = "";
    credentials.password = "";
  }
  async function run() {
    const { default: RemoteFramebuffer } = await import("@novnc/novnc");
    signal.throwIfAborted();
    const native = options.screen === "native";
    const { session, stream } = await openBrowserService({
      ...options,
      version,
      target: native ? "svc:screen" : "svc:vnc",
      signal,
    });
    const close = () => {
      session.close();
    };
    resources.close = close;
    signal.addEventListener("abort", close, { once: true });
    signal.throwIfAborted();
    failure = native ? "nativeUnavailable" : "unavailable";
    const secure = await secureDesktopStream(
      stream,
      options.pairingKey,
      native ? "okou-screen-v1" : "okou-vnc-v1",
    );
    signal.throwIfAborted();
    const channel = binaryChannel(secure, close);
    // @types/novnc describes the complete RTC API, Websock uses only the
    // binary channel properties above.
    const viewer = new RemoteFramebuffer(element, channel as RTCDataChannel, {
      shared: true,
    });
    resources.viewer = viewer;
    const embedded = element.dataset.embedded === "true";
    if (embedded) {
      viewer.background = "transparent";
    }
    viewer.scaleViewport = true;
    viewer.showDotCursor = true;
    viewer.viewOnly = true;
    viewer.focusOnClick = false;
    const client: DesktopClient = {
      monitor(owner, publish) {
        monitorDesktop(element, session, secure, owner, publish);
      },
      login(username, password) {
        update("connecting");
        credentials.username = username;
        credentials.password = password;
        viewer.sendCredentials(credentials);
      },
      control(enabled) {
        viewer.viewOnly = !enabled;
        viewer.focusOnClick = enabled;
        if (enabled) {
          viewer.focus();
        } else {
          viewer.blur();
        }
        update(enabled ? "controlling" : "watching", client);
      },
    };
    viewer.addEventListener("credentialsrequired", (event) => {
      update(
        event.detail.types.includes("username") ? "login" : "password",
        client,
      );
    });
    viewer.addEventListener("securityfailure", () => {
      failure = "failed";
    });
    viewer.addEventListener("connect", () => {
      clearCredentials();
      failure = "disconnected";
      if (embedded) {
        update("watching", client);
        return;
      }
      // Enable input after authentication. Focus stays in the chat until the
      // user clicks the desktop, so connecting cannot redirect ongoing typing.
      viewer.viewOnly = false;
      viewer.focusOnClick = true;
      update("controlling", client);
    });
    viewer.addEventListener("disconnect", close);
    while (!signal.aborted && channel.readyState === "open") {
      const data = await secure.receive();
      if (signal.aborted || !data.byteLength) {
        break;
      }
      channel.onmessage?.(new MessageEvent("message", { data }));
    }
  }
  const [outcome] = await Promise.allSettled([run()]);
  clearCredentials();
  if (resources.close) {
    signal.removeEventListener("abort", resources.close);
    resources.close();
  }
  resources.viewer?.disconnect();
  if (!signal.aborted) {
    update(
      outcome.status === "rejected" &&
        outcome.reason instanceof UnsupportedServiceError
        ? "unsupported"
        : failure,
    );
  }
}
