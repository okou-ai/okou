import type { IrohNetworkStats } from "@okouai/core/node-tunnel/session";
import { ByteStreamChannel } from "@okouai/core/node-tunnel/v3/mux";
import { setPureBrowserIrohDialer$ } from "../../../signals/node-tunnel-transport.ts";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";
import {
  createCipheriv,
  createDecipheriv,
  createECDH,
  hkdfSync,
} from "node:crypto";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  TestNode,
  type TestStream,
} from "@okouai/core/node-tunnel/__tests__/test-node";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { mockMonotonicNow, mockNow, now } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

// The headless DOM cannot mount Ghostty's WASM canvas. Keep session
// discovery, snapshots, selection and the encrypted transport real.
vi.mock("ghostty-web", () => {
  return {
    init() {},
    FitAddon: class {
      proposeDimensions() {
        return undefined;
      }
    },
    Terminal: class {
      loadAddon() {}
      open() {}
      onData() {}
      reset() {}
      resize() {}
      clear() {}
      dispose() {}
    },
  };
});

const context = testContext();
const pairingKey = Buffer.alloc(32).toString("base64url");

// A local video peer with the same framing as the Desktop node. Keep the real
// transport, cryptography, frame parsing and input in the test.
async function pairStream(
  stream: Pick<TestStream, "accept" | "body">,
  purpose: string,
) {
  await stream.accept();
  const body = stream.body();
  const reader = body.readable.getReader();
  const writer = body.writable.getWriter();
  const client = (await reader.read()).value;
  if (!client) {
    throw new Error("Missing client key");
  }
  const pair = createECDH("prime256v1");
  const host = pair.generateKeys();
  const key = Buffer.from(
    hkdfSync(
      "sha256",
      pair.computeSecret(client),
      Buffer.from(pairingKey, "base64url"),
      Buffer.concat([Buffer.from(purpose), client, host]),
      64,
    ),
  );
  await writer.write(host);
  await reader.read();
  let sequence = 0;
  function send(payload: Uint8Array) {
    const iv = Buffer.alloc(12);
    iv.writeUInt32BE(sequence++, 8);
    const cipher = createCipheriv("aes-256-gcm", key.subarray(32), iv);
    const size = Buffer.alloc(2);
    size.writeUInt16BE(payload.length + 16);
    const record = Buffer.concat([
      size,
      cipher.update(payload),
      cipher.final(),
      cipher.getAuthTag(),
    ]);
    return writer.write(record);
  }
  await send(Buffer.alloc(0));
  // The pairing confirmation consumed record zero.
  let incoming = 1;
  async function receive() {
    const { value } = await reader.read();
    if (!value) {
      return;
    }
    const iv = Buffer.alloc(12);
    iv.writeUInt32BE(incoming++, 8);
    const decipher = createDecipheriv("aes-256-gcm", key.subarray(0, 32), iv, {
      authTagLength: 16,
    });
    decipher.setAuthTag(value.subarray(-16));
    return Buffer.concat([
      decipher.update(value.subarray(2, -16)),
      decipher.final(),
    ]);
  }
  return { receive, send };
}
async function openScreen(
  stream: Pick<TestStream, "accept" | "body">,
  feedback?: Buffer[],
  requests?: number[],
) {
  const { receive, send } = await pairStream(stream, "okou-screen-v2");
  await send(Buffer.from("OKS2"));
  const flags = await receive();
  if (flags) {
    requests?.push(flags.readUInt8() >> 3);
  }
  // Exercise both split headers and multiple packets per record.
  await send(Buffer.of(0, 8, 0));
  await send(Buffer.of(8, 1, Number(Boolean(feedback))));
  await receive();
  if (feedback) {
    await send(Buffer.of(0, 0, 0, 0, 0, 1, 0, 0, 0, 4, 0, 0, 1, 101));
    for (;;) {
      const message = await receive();
      if (!message) {
        return;
      }
      feedback.push(message);
    }
  }
  return async () => {
    await send(Buffer.of(1, 0, 0, 0, 4, 0, 0, 1, 101));
    // The peer can advance its frame window after the browser confirms decode.
    await expect(receive()).resolves.toStrictEqual(Buffer.of(0));
  };
}

interface TerminalPeer {
  ids: string[];
  requests: unknown[];
  exitOnAttach?: boolean;
}
async function listTerminals(stream: TestStream, peer: TerminalPeer) {
  const { receive, send } = await pairStream(stream, "okou-terminal-v1");
  function publish(event: unknown) {
    const payload = Buffer.from(JSON.stringify(event));
    const size = Buffer.alloc(4);
    size.writeUInt32BE(payload.length);
    return send(Buffer.concat([size, payload]));
  }
  for (;;) {
    const frame = await receive();
    if (!frame) {
      return;
    }
    const request: unknown = JSON.parse(frame.subarray(4).toString());
    if (
      typeof request === "object" &&
      request &&
      "type" in request &&
      request.type === "list"
    ) {
      await publish({
        type: "list",
        ids: peer.ids,
        titles: Object.fromEntries(
          peer.ids.map((id, i) => {
            return [id, i === 0 ? "Build" : "Logs"];
          }),
        ),
      });
    } else {
      if (
        typeof request === "object" &&
        request &&
        "type" in request &&
        request.type === "attach" &&
        "id" in request
      ) {
        if (peer.exitOnAttach) {
          peer.ids.shift();
          await publish({ type: "detached" });
        } else {
          await publish({
            type: "snapshot",
            id: request.id,
            cols: 80,
            rows: 24,
          });
        }
      }
      peer.requests.push(request);
    }
  }
}
function mockDesktopRenderer() {
  context.mocks.browser.videoDecoder(["avc1.42e02a"]);
  context.mocks.browser.dedicatedWorker((message, emit) => {
    if (
      message &&
      typeof message === "object" &&
      "data" in message &&
      message.data instanceof ArrayBuffer
    ) {
      emit("ack");
      return Promise.resolve("paint");
    }
    return Promise.resolve(undefined);
  });
}

function arrangeDesktop(
  terminal?: TerminalPeer,
  open: (
    stream: TestStream,
  ) => Promise<(() => Promise<void>) | undefined> = openScreen,
  screenFeatures?: string[],
  controlId?: string,
) {
  if (!terminal) {
    mockDesktopRenderer();
  }
  const nodeId = controlId ?? crypto.randomUUID();
  const sessionId = crypto.randomUUID();
  const pairId = crypto.randomUUID();
  const renewals: string[] = [];
  let paired = false;
  const ticketExp = Math.floor(now() / 1000) + 300;
  const ready = context.mocks.deferred<() => Promise<void>>();
  const grant = {
    mode: "tunnel" as const,
    pipeId: "A".repeat(43),
    sub: "org:test",
    port: 1,
    exp: ticketExp,
    clientSig: "B".repeat(43),
    relayUrl: "wss://pipe.okou.test",
  };
  function mockDesktopControl(connectionId: string) {
    mockDevice(connectionId, undefined, true);
    context.mocks.api(
      nodeTunnelContract.createTicket,
      ({ body, query, respond }) => {
        expect(body.connectionId).toBe(connectionId);
        expect(query.service).toBe("control");
        return respond(200, {
          ticket: query.wake ? "first" : "renewed",
          ticketExp: Math.floor(now() / 1000) + 300,
          service: "control",
          nodeId,
          localPort: null,
          ...(query.wake ? { grant } : {}),
        });
      },
    );
    context.mocks.api(nodeTunnelContract.pairStream, ({ body, respond }) => {
      expect(body).toStrictEqual({
        connectionId,
        operation: "desktop",
        sessionId,
      });
      return respond(200, { pairId, pairingKey });
    });
  }
  if (controlId) {
    mockDesktopControl(controlId);
  }
  context.mocks.api(
    terminal ? nodeTunnelContract.openTerminal : nodeTunnelContract.openDesktop,
    ({ respond }) => {
      return respond(200, {
        authorization: {
          ticket: "test-ticket",
          ticketExp,
          nodeId,
          localPort: null,
        },
        ...(terminal ? {} : { screen: "native" as const }),
        pairingKey,
        grant,
      });
    },
  );
  const nodes = new Map<number, TestNode>();
  let pipeUrl = "";
  const sockets = context.mocks.browser.webSocket(
    () => {
      return null;
    },
    {
      onConnecting(url, socket) {
        pipeUrl = url;
        queueMicrotask(() => {
          socket.open();
          socket.receive(JSON.stringify({ type: "paired" }));
        });
      },
      onBinary(bytes, _url, peer) {
        queueMicrotask(() => {
          let node = nodes.get(peer.id);
          if (!node) {
            node = new TestNode(
              (chunk) => {
                peer.receiveBinary(chunk);
              },
              {
                control(request) {
                  if (request.type === "reauth") {
                    renewals.push(String(request.ticket));
                    return {
                      type: "reauthOk",
                      ticketExp: Math.floor(now() / 1000) + 300,
                    };
                  }
                  return {
                    type: "welcome",
                    version: 2,
                    nodeId,
                    kind: "desktop",
                    nodeVersion: "1.18.0",
                    screenFeatures,
                    services: [
                      controlId
                        ? "svc:control"
                        : terminal
                          ? "svc:terminal"
                          : "svc:screen",
                    ],
                    limits: { maxStreams: 2 },
                    sessionId,
                    ticketExp,
                  };
                },
                async open(stream, header) {
                  if (controlId) {
                    expect(header).toMatchObject({
                      target: "svc:control",
                      operation: "desktop",
                    });
                    expect(header.pairId).toBe(paired ? undefined : pairId);
                    paired = true;
                  }
                  if (terminal) {
                    await listTerminals(stream, terminal);
                    return;
                  }
                  const draw = await open(stream);
                  if (draw && !ready.settled()) {
                    ready.resolve(draw);
                  }
                },
              },
            );
            nodes.set(peer.id, node);
          }
          node.onData(bytes);
        });
      },
    },
  );
  return {
    ready: ready.promise,
    renewals,
    disconnect: () => {
      sockets.disconnect(pipeUrl, { code: 1006, wasClean: false });
    },
  };
}

test("a paired desktop keeps the browser cursor visible and takes keyboard focus only on explicit control", async () => {
  context.mocks.browser.secureContext();
  const { ready } = arrangeDesktop();
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  const control = await screen.findByLabelText("Remote input");
  await (
    await ready
  )();
  const display = screen.getByRole("application");
  expect(display).toHaveStyle({ cursor: "default" });
  expect(display).not.toHaveFocus();
  click(control);
  expect(control).toHaveAttribute("aria-pressed", "false");
  click(control);
  expect(display).toHaveFocus();
  click(control);
  expect(display).not.toHaveFocus();
});

test("changing the capture limit pairs a new desktop without taking control", async () => {
  const requests: number[] = [];
  context.mocks.browser.secureContext();
  arrangeDesktop(undefined, (stream) => {
    return openScreen(stream, undefined, requests);
  });
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  click(await screen.findByLabelText("Remote input"));
  const old = screen.getByRole("application");
  click(screen.getByLabelText("Capture resolution"));
  const choices = within(await screen.findByRole("menu"));
  expect(choices.getByText("Automatic")).toBeChecked();
  click(choices.getByText("1440p"));
  await waitFor(() => {
    expect(screen.getByRole("application")).not.toBe(old);
  });
  expect(requests).toStrictEqual([0, 2]);
  expect(screen.getByLabelText("Remote input")).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  expect(screen.getByLabelText("Capture resolution")).toHaveTextContent(
    "1440p",
  );
});

test("capture preferences survive tab changes only until the computer sidebar closes", async () => {
  const requests: number[] = [];
  mockDevice(crypto.randomUUID());
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop(undefined, (stream) => {
    return openScreen(stream, undefined, requests);
  });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
  });
  click(await findFastControl("link", "Desktop"));
  click(await screen.findByLabelText("Capture resolution"));
  click(within(await screen.findByRole("menu")).getByText("4K"));
  await waitFor(() => {
    expect(screen.getByLabelText("Capture resolution")).toHaveTextContent("4K");
  });
  click(await findFastControl("tab", "Dashboard"));
  click(await findFastControl("tab", "Desktop"));
  expect(screen.getByLabelText("Capture resolution")).toHaveTextContent("4K");
  const sidebar = screen.getByRole("region", { name: "Build Mac" });
  click(await findFastControl("button", "Disconnect", sidebar));
  await waitFor(() => {
    expect(sidebar).not.toBeInTheDocument();
  });
  click(await findFastControl("link", "Desktop"));
  await expect(
    screen.findByLabelText("Capture resolution"),
  ).resolves.toHaveTextContent("Automatic");
  expect(requests).toStrictEqual([0, 3, 0]);
});

test("a failed manual resolution can reconnect automatically without taking control", async () => {
  context.mocks.browser.secureContext();
  const requests: number[] = [];
  arrangeDesktop(undefined, async (stream) => {
    if (requests.length !== 1) {
      return openScreen(stream, undefined, requests);
    }
    const peer = await pairStream(stream, "okou-screen-v2");
    await peer.send(Buffer.from("OKS2"));
    await expect(peer.receive()).resolves.toStrictEqual(Buffer.of(25));
    requests.push(3);
    stream.reset();
    return undefined;
  });
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  click(await screen.findByLabelText("Remote input"));
  click(screen.getByLabelText("Capture resolution"));
  click(within(await screen.findByRole("menu")).getByText("4K"));
  click(await findFastControl("button", "Reconnect with automatic resolution"));
  await expect(screen.findByLabelText("Remote input")).resolves.toHaveAttribute(
    "aria-pressed",
    "false",
  );
  expect(requests).toStrictEqual([0, 3, 0]);
});

test("a Mac receives frame acknowledgments and restores its pointer when control ends", async () => {
  context.mocks.browser.secureContext();
  context.mocks.browser.canvasRendering();
  const feedback: Buffer[] = [];
  arrangeDesktop(undefined, (stream) => {
    return openScreen(stream, feedback);
  });
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  const control = await screen.findByLabelText("Remote input");
  await waitFor(() => {
    expect(feedback).toContainEqual(Buffer.of(1, 1));
    expect(
      feedback.filter((packet) => {
        return packet.equals(Buffer.of(0));
      }),
    ).toHaveLength(2);
  });
  const display = screen.getByRole("application");
  fireEvent.keyDown(display, { code: "ShiftLeft", key: "Shift" });
  click(control);
  fireEvent.keyDown(display, { code: "KeyX", key: "x" });
  await waitFor(() => {
    expect(feedback).toContainEqual(Buffer.of(1, 0));
    expect(
      feedback.filter((packet) => {
        return packet[0] === 2;
      }),
    ).toStrictEqual([
      Buffer.of(2, 1, 0, 0, 255, 225),
      Buffer.of(2, 0, 0, 0, 255, 225),
    ]);
  });
});

async function inputPeer(features: string[]) {
  context.mocks.browser.secureContext();
  context.mocks.browser.canvasRendering();
  const feedback: Buffer[] = [];
  arrangeDesktop(
    undefined,
    (stream) => {
      return openScreen(stream, feedback);
    },
    features,
  );
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  const display = await screen.findByRole("application");
  vi.spyOn(display, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 8, 8),
  );
  await waitFor(() => {
    expect(feedback).toHaveLength(3);
  });
  feedback.length = 0;
  return { display, feedback };
}

test("queued motion keeps the newest point on each side of clicks and keys", async () => {
  const { display, feedback } = await inputPeer([]);
  Object.defineProperty(display, "setPointerCapture", {
    value: vi.fn<(id: number) => void>(),
    configurable: true,
  });
  const options = {
    isPrimary: true,
    pointerId: 1,
    pointerType: "mouse",
    clientY: 2,
  };
  for (const clientX of [1, 2, 3]) {
    fireEvent.pointerMove(display, { ...options, clientX, buttons: 0 });
  }
  fireEvent.pointerDown(display, { ...options, clientX: 3, buttons: 1 });
  for (const clientX of [4, 5]) {
    fireEvent.pointerMove(display, { ...options, clientX, buttons: 1 });
  }
  fireEvent.keyDown(display, { code: "KeyA", key: "a" });
  fireEvent.pointerMove(display, { ...options, clientX: 6, buttons: 1 });
  fireEvent.pointerUp(display, { ...options, clientX: 7, buttons: 0 });
  fireEvent.keyUp(display, { code: "KeyA", key: "a" });
  await waitFor(() => {
    expect(feedback).toStrictEqual([
      Buffer.of(3, 0, 0, 1, 0, 2),
      Buffer.of(3, 0, 0, 3, 0, 2),
      Buffer.of(3, 1, 0, 3, 0, 2),
      Buffer.of(3, 1, 0, 5, 0, 2),
      Buffer.of(2, 1, 0, 0, 0, 97),
      Buffer.of(3, 1, 0, 6, 0, 2),
      Buffer.of(3, 0, 0, 7, 0, 2),
      Buffer.of(2, 0, 0, 0, 0, 97),
    ]);
  });
});

// Happy DOM lacks WheelEvent. Retain MouseEvent's client coordinates.
function scrollAt(display: HTMLElement, options: WheelEventInit) {
  const event = new MouseEvent("wheel", {
    bubbles: true,
    cancelable: true,
    ...options,
  });
  Object.defineProperties(event, {
    deltaX: { value: options.deltaX ?? 0 },
    deltaY: { value: options.deltaY ?? 0 },
    deltaMode: { value: options.deltaMode ?? 0 },
  });
  fireEvent(display, event);
}

test("pixel scrolling preserves fractional motion, signed distances and order", async () => {
  const { display, feedback } = await inputPeer(["pixelScroll"]);
  scrollAt(display, { deltaY: 2, clientX: 1 });
  scrollAt(display, { deltaY: 0.5, deltaX: -1, clientX: 2 });
  scrollAt(display, { deltaY: 1.5, deltaX: -2, clientX: 3 });
  fireEvent.keyDown(display, { code: "KeyA", key: "a" });
  scrollAt(display, { deltaMode: 1, deltaY: -1, clientX: 4 });
  await waitFor(() => {
    expect(feedback).toStrictEqual([
      Buffer.of(5, 0, 1, 0, 0, 0, 0, 0, 2),
      Buffer.of(5, 0, 3, 0, 0, 255, 253, 0, 2),
      Buffer.of(2, 1, 0, 0, 0, 97),
      Buffer.of(5, 0, 4, 0, 0, 0, 0, 255, 240),
    ]);
  });
});

test("Linux receives discrete wheel press and release", async () => {
  const { display, feedback } = await inputPeer([]);
  scrollAt(display, { deltaY: 3, clientX: 2, clientY: 6 });
  await waitFor(() => {
    expect(feedback).toStrictEqual([
      Buffer.of(3, 16, 0, 2, 0, 6),
      Buffer.of(3, 0, 0, 2, 0, 6),
    ]);
  });
});

test("a host selecting an unoffered codec leaves the desktop disconnected", async () => {
  context.mocks.browser.secureContext();
  arrangeDesktop(undefined, async (stream) => {
    const { receive, send } = await pairStream(stream, "okou-screen-v2");
    await send(Buffer.from("OKS2"));
    await expect(receive()).resolves.toStrictEqual(Buffer.of(1));
    await send(Buffer.of(0, 8, 0, 8, 2, 0));
    return undefined;
  });
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  const desktop = await screen.findByRole("region", { name: "Desktop" });
  await expect(
    findFastControl("button", "Reconnect", desktop),
  ).resolves.toBeInTheDocument();
});

test("a failed native session offers reconnection", async () => {
  context.mocks.browser.secureContext();
  context.mocks.browser.canvasRendering();
  arrangeDesktop(undefined, async (stream) => {
    await pairStream(stream, "okou-screen-v2");
    stream.reset();
    return undefined;
  });
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });

  const desktop = await screen.findByRole("region", { name: "Desktop" });
  await expect(
    findFastControl("button", "Reconnect", desktop),
  ).resolves.toBeInTheDocument();
});

function quicChannelPair() {
  const controllers: TransformStreamDefaultController<Uint8Array>[] = [];
  function pipe() {
    return new TransformStream<Uint8Array, Uint8Array>({
      start(controller) {
        controllers.push(controller);
      },
    });
  }
  const toPeer = pipe();
  const toClient = pipe();
  const abort = () => {
    for (const controller of controllers) {
      controller.terminate();
    }
  };
  return {
    client: new ByteStreamChannel({
      readable: toClient.readable,
      writable: toPeer.writable,
      abort,
      onClose() {},
    }),
    peer: new ByteStreamChannel({
      readable: toPeer.readable,
      writable: toClient.writable,
      abort,
      onClose() {},
    }),
    abort,
  };
}

test("desktop stats follow the selected QUIC path and each endpoint's home relay independently", async () => {
  let elapsed = 0;
  mockMonotonicNow(() => {
    return elapsed;
  }, context.signal);
  context.mocks.browser.secureContext();
  const nodeId = crypto.randomUUID();
  const endpointId = "b".repeat(64);
  const ticketExp = Math.floor(now() / 1000) + 300;
  mockDesktopRenderer();
  mockDevice(nodeId, undefined, true, true);
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(200, {
      service: "control",
      ticket: "iroh-ticket",
      ticketExp,
      target: {
        nodeId,
        endpointId,
        relayUrls: ["https://candidate.example.org"],
        directAddrs: [],
      },
    });
  });
  context.mocks.api(nodeTunnelContract.pairStream, ({ respond }) => {
    return respond(200, { pairId: crypto.randomUUID(), pairingKey });
  });
  const control = quicChannelPair();
  const video = quicChannelPair();
  let streams = 0;
  let network: IrohNetworkStats = {
    direct: false,
    homeRelay: "browser.example.org",
    pathRelay: "path.example.org",
    rttMs: 26.8,
  };
  const closed = context.mocks.deferred<string>();
  context.store.set(setPureBrowserIrohDialer$, () => {
    return Promise.resolve({
      link: {
        networkStats: () => {
          return network;
        },
        closed: closed.promise,
        close() {
          video.abort();
          control.abort();
          closed.resolve("closed");
        },
        get streamCount() {
          return streams;
        },
        open() {
          return Promise.resolve(
            streams++ === 0 ? control.client : video.client,
          );
        },
      },
    });
  });
  const serve = async () => {
    const hello = await control.peer.readHeader();
    expect(hello.watchRelay).toBeTruthy();
    await control.peer.sendHeader({
      type: "welcome",
      version: 3,
      nodeId,
      kind: "desktop",
      nodeVersion: "1.31.0",
      services: ["svc:control"],
      limits: { maxStreams: 128 },
      sessionId: crypto.randomUUID(),
      ticketExp,
      endpointId,
      transportPath: "relay",
    });
    await video.peer.readHeader();
    await openScreen({
      accept: () => {
        return video.peer.sendHeader({ type: "opened" });
      },
      body: () => {
        return video.peer.body();
      },
    });
  };
  await Promise.all([
    serve(),
    setupPage({
      context,
      path: `/connectors?scope=remote-control&desktop=${nodeId}`,
    }),
  ]);
  const stats = await screen.findByLabelText("Connection stats");
  await within(stats).findByText("27 ms");
  click(stats);
  const panel = within(
    await screen.findByRole("dialog", { name: "Connection stats" }),
  );
  expect(panel.getByText("QUIC")).toBeInTheDocument();
  expect(panel.getByText("browser.example.org")).toAppearBefore(
    panel.getByText("path.example.org"),
  );
  await control.peer.sendHeader({
    type: "homeRelay",
    host: "apac.relay.okou.site",
  });
  network = {
    direct: false,
    homeRelay: undefined,
    pathRelay: "eeur.relay.okou.site",
    rttMs: 51,
  };
  elapsed = 1000;
  await panel.findByText("51 ms");
  expect(panel.getByText("Browser")).toAppearBefore(
    panel.getByText("Asia Pacific"),
  );
  expect(panel.getByText("Asia Pacific")).toAppearBefore(
    panel.getByText("Eastern Europe"),
  );
  expect(panel.getByText("Eastern Europe")).toAppearBefore(
    panel.getByText("Computer"),
  );
  network = {
    ...network,
    homeRelay: "us-cn2.relay.okou.site",
    pathRelay: "apac.relay.okou.site",
    rttMs: 44,
  };
  elapsed = 2000;
  await panel.findByText("44 ms");
  expect(panel.getByText("US CN2")).toAppearBefore(
    panel.getByText("Asia Pacific"),
  );
  expect(panel.queryByText("Eastern Europe")).not.toBeInTheDocument();
  network = {
    ...network,
    homeRelay: "apac.relay.okou.site",
    rttMs: 31,
  };
  elapsed = 3000;
  await panel.findByText("31 ms");
  expect(panel.getByText("Asia Pacific")).toBeInTheDocument();
  expect(panel.queryByText("US CN2")).not.toBeInTheDocument();
  await control.peer.sendHeader({ type: "homeRelay", host: null });
  network = {
    direct: false,
    homeRelay: undefined,
    pathRelay: undefined,
    rttMs: undefined,
  };
  elapsed = 4000;
  await waitFor(() => {
    expect(panel.getByText("Round trip").nextElementSibling).toHaveTextContent(
      "—",
    );
  });
  expect(panel.queryByText("Asia Pacific")).not.toBeInTheDocument();
  network = {
    direct: true,
    homeRelay: undefined,
    pathRelay: undefined,
    rttMs: 4,
  };
  elapsed = 5000;
  await panel.findByText("Direct");
  expect(panel.getByText("4 ms")).toBeInTheDocument();
});

test("an authorized desktop starts with input enabled and measures only fresh screen updates", async () => {
  let elapsed = 0;
  mockMonotonicNow(() => {
    return elapsed;
  }, context.signal);
  context.mocks.browser.secureContext();
  const visibility = context.mocks.browser.visibilityState("visible");
  const { ready, disconnect } = arrangeDesktop();
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });

  const control = await within(
    await screen.findByRole("region", { name: "Desktop" }),
  ).findByLabelText("Remote input");
  expect(control).toHaveAttribute("aria-pressed", "true");
  click(control);
  expect(control).toHaveAttribute("aria-pressed", "false");
  const stats = screen.getByLabelText("Connection stats");
  click(stats);
  const panel = within(
    await screen.findByRole("dialog", { name: "Connection stats" }),
  );
  expect(
    panel.getByRole("heading", { name: "Connection stats" }),
  ).toBeInTheDocument();
  const draw = await ready;
  await draw();
  elapsed = 1000;
  await panel.findByText("1 FPS");
  expect(panel.getByText(/^[0-9]+ ms$/u)).toBeInTheDocument();
  expect(panel.getByText("8 × 8 · H.264")).toBeInTheDocument();
  expect(panel.getByText("Relay")).toBeInTheDocument();
  expect(panel.getByText("72 bps")).toBeInTheDocument();
  expect(panel.getByText("19 B")).toBeInTheDocument();
  elapsed = 2000;
  await panel.findByText("0 FPS");
  visibility.changeTo("hidden");
  await waitFor(() => {
    expect(panel.queryByText("0 FPS")).toBeNull();
  });
  elapsed = 12_000;
  visibility.changeTo("visible");
  expect(panel.getByText("19 B")).toBeInTheDocument();
  elapsed = 13_000;
  await panel.findByText("0 FPS");
  click(panel.getByLabelText("Close"));
  expect(control).toHaveAttribute("aria-pressed", "false");
  disconnect();
  click(await screen.findByText("Reconnect"));
  const reconnected = await screen.findByLabelText("Remote input");
  expect(reconnected).toHaveAttribute("aria-pressed", "true");
});

test("opening the active desktop from the folder again preserves watch-only mode", async () => {
  const connectionId = crypto.randomUUID();
  const local = { ...project("Build"), connectionId, path: "/Users/dev/build" };
  const thread = chatListThread(903, "Build site", { projectId: local.id });
  mockChatLifecycle(context, { threadId: thread.id });
  mockDevice(connectionId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await projectEditor(context, [local], {
    threads: [thread],
    path: `/chats/${thread.id}`,
  });
  click(await findFastControl("button", "build"));
  click(await screen.findByText("Desktop"));
  click(await screen.findByLabelText("Remote input"));
  expect(screen.getByLabelText("Remote input")).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  click(await findFastControl("button", "build"));
  click(await screen.findByText("Desktop"));
  await expect(screen.findByLabelText("Remote input")).resolves.toHaveAttribute(
    "aria-pressed",
    "false",
  );
});

function mockDevice(
  connectionId: string,
  desktopUpdateRequired?: true,
  serviceSessions = false,
  supportsTunnelV3 = false,
) {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: connectionId,
          displayName: "Build Mac",
          ownerAccess: true,
          desktopUpdateRequired,
          serviceSessions,
          supportsTunnelV3,
          tunnelV3Enabled: supportsTunnelV3,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: connectionId,
              kind: "desktop",
              supportsRemoteDesktop: !desktopUpdateRequired,
              supportsTerminal: true,
              displayName: "Build Mac",
              lastSeenAt: null,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
}

test("the dashboard explains how to restore desktop on an outdated host", async () => {
  mockDevice(crypto.randomUUID(), true);
  arrangeDesktop();
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
  });
  click(await findFastControl("link", /Build Mac/));
  await expect(
    screen.findByText(
      "Update Okou Node or Okou Desktop on this computer to use remote desktop.",
    ),
  ).resolves.toBeInTheDocument();
});

test("switching away from the desktop shortcut releases control without discarding the desktop", async () => {
  const connectionId = crypto.randomUUID();
  mockDevice(connectionId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
  });
  click(await findFastControl("link", "Desktop"));
  const input = await screen.findByLabelText("Remote input");
  expect(input).toHaveAttribute("aria-pressed", "true");
  const notice = screen.getByText(
    "Anyone with access to this computer can see this desktop.",
  );
  expect(screen.getByText("In control")).toBeVisible();
  click(await findFastControl("button", "Desktop options"));
  const remoteInput = await screen.findByText("Remote input");
  expect(remoteInput).toBeChecked();
  const stats = await findFastControl("menuitem", "Connection stats");
  expect(stats).toHaveAttribute("aria-expanded", "false");
  click(stats);
  await expect(screen.findByText("Round trip")).resolves.toBeVisible();
  click(remoteInput);
  expect(screen.getByText("View only")).toBeVisible();
  expect(notice).toBeVisible();
  click(input);
  expect(input).toHaveAttribute("aria-pressed", "true");
  click(await findFastControl("tab", "Dashboard"));
  await waitFor(() => {
    expect(input).toHaveAttribute("aria-pressed", "false");
  });
  click(await findFastControl("tab", "Desktop"));
  await expect(screen.findByLabelText("Remote input")).resolves.toBe(input);
});

test.each(["project", "chat"])(
  "new terminals from the %s composer start in the bound folder",
  async (entry) => {
    const connectionId = crypto.randomUUID();
    const local = {
      ...project("Build"),
      connectionId,
      path: "/Users/dev/my site",
    };
    const thread = chatListThread(904, "Edit site", { projectId: local.id });
    mockChatLifecycle(context, { threadId: thread.id });
    mockDevice(connectionId);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
      return respond(200, {
        enabled: [FeatureSwitchKey.Computers],
      });
    });
    const requests: unknown[] = [];
    arrangeDesktop({ ids: [], requests });
    await projectEditor(context, [local], {
      threads: [thread],
      path:
        entry === "project" ? "/projects/" + local.id : "/chats/" + thread.id,
    });
    click(await findFastControl("button", /Build Mac.*site/));
    const menu = within(await screen.findByRole("dialog"));
    if (entry === "project") {
      click(await menu.findByText("Build Mac"));
      click(await findFastControl("button", "Terminal"));
    } else {
      click(await menu.findByText("Terminal"));
    }
    await waitFor(() => {
      expect(requests).toStrictEqual([{ type: "create", cwd: local.path }]);
    });
  },
);

test.each([true, false])(
  "the terminal tab opens a shell on demand and keeps the selected session across tabs (existing shells: %s)",
  async (existing) => {
    const connectionId = crypto.randomUUID();
    mockDevice(connectionId);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const ids = existing ? [crypto.randomUUID(), crypto.randomUUID()] : [];
    const requests: unknown[] = [];
    arrangeDesktop({ ids, requests });
    await setupPage({
      context,
      path: "/connectors?scope=remote-control",
      featureSwitches: {
        [FeatureSwitchKey.Computers]: true,
      },
    });
    await expect(findFastControl("link", "Terminal")).resolves.toHaveAttribute(
      "href",
      "/computers?scope=remote-control&terminal=" + connectionId + "&sidebar=1",
    );
    click(await findFastControl("link", /Build Mac/));
    const label = existing ? "Build" : "Terminal";
    const tab = await findFastControl("tab", label);
    expect(tab).not.toHaveAttribute("aria-haspopup");
    expect(requests).toStrictEqual([]);
    click(tab);
    await waitFor(() => {
      expect(requests).toStrictEqual([
        existing ? { type: "attach", id: ids[0] } : { type: "create" },
      ]);
    });
    if (!existing) {
      return;
    }
    click(await findFastControl("tab", label));
    click(await findFastControl("menuitem", "Logs"));
    await waitFor(() => {
      expect(requests.at(-1)).toStrictEqual({ type: "attach", id: ids[1] });
    });
    await expect(findFastControl("tab", "Logs")).resolves.toHaveAttribute(
      "aria-selected",
      "true",
    );
    click(await findFastControl("tab", "Dashboard"));
    click(await findFastControl("tab", "Logs"));
    click(await findFastControl("tab", "Logs"));
    click(await findFastControl("menuitem", "New terminal"));
    await waitFor(() => {
      expect(requests).toStrictEqual([
        { type: "attach", id: ids[0] },
        { type: "attach", id: ids[1] },
        { type: "create" },
      ]);
    });
  },
);

test("when shells exit the sidebar follows the remaining session then returns to the dashboard without starting a shell", async () => {
  const connectionId = crypto.randomUUID();
  mockDevice(connectionId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const first = crypto.randomUUID(),
    second = crypto.randomUUID();
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [first, second], requests, exitOnAttach: true });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
    featureSwitches: {
      [FeatureSwitchKey.Computers]: true,
    },
  });
  click(await findFastControl("link", /Build Mac/));
  click(await findFastControl("tab", "Build"));
  await waitFor(() => {
    expect(requests).toStrictEqual([
      { type: "attach", id: first },
      { type: "attach", id: second },
    ]);
  });
  await waitFor(() => {
    expect(queryFastControl("tab", "Dashboard")).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
});

function clipPacket(kind: number, body = Buffer.alloc(0)) {
  const frame = Buffer.alloc(5);
  frame[0] = kind;
  frame.writeUInt32BE(body.length, 1);
  return Buffer.concat([frame, body]);
}

type ClipboardPeer = Awaited<ReturnType<typeof pairStream>>;
async function desktopWithClipboard(
  onReopen?: (peer: ClipboardPeer) => void,
  controlId?: string,
) {
  context.mocks.browser.secureContext();
  const side = context.mocks.deferred<ClipboardPeer>();
  const inputs: Buffer[] = [];
  let primary = true;
  const { renewals } = arrangeDesktop(
    undefined,
    async (stream) => {
      if (primary) {
        primary = false;
        return openScreen(stream, inputs);
      }
      const peer = await pairStream(stream, "okou-clipboard-v1");
      await peer.send(clipPacket(9));
      if (side.settled()) {
        onReopen?.(peer);
      } else {
        side.resolve(peer);
      }
      return undefined;
    },
    undefined,
    controlId,
  );
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${controlId ?? crypto.randomUUID()}`,
  });
  const display = await screen.findByRole("application");
  display.focus();
  const peer = await side.promise;
  return { display, inputs, renewals, ...peer };
}

test("desktop paste sends UTF-8 on a separate paired stream and presses V only after the host commits", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  const { display, inputs, send, receive } = await desktopWithClipboard();
  await send(clipPacket(1, Buffer.from("from the Mac")));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual(["from the Mac"]);
  });
  const local = "中文\nsecond line";
  const bytes = Buffer.from(local);
  expect(
    fireEvent.keyDown(display, { code: "KeyV", key: "v", metaKey: true }),
  ).toBeTruthy();
  fireEvent.paste(display, {
    clipboardData: {
      files: [],
      getData: () => {
        return local;
      },
    },
  });
  await expect(receive()).resolves.toStrictEqual(
    Buffer.from([1, 0, 0, 0, bytes.length]),
  );
  await expect(receive()).resolves.toStrictEqual(bytes);
  expect(
    inputs.filter((b) => {
      return b[0] === 2;
    }),
  ).toStrictEqual([]);
  await send(clipPacket(6, Buffer.of(0, 0, 0, 42)));
  await waitFor(() => {
    expect(
      inputs.filter((b) => {
        return b[0] === 2;
      }),
    ).toStrictEqual([
      Buffer.of(2, 1, 0, 0, 255, 235),
      Buffer.of(2, 1, 0, 0, 0, 118),
      Buffer.of(2, 0, 0, 0, 0, 118),
      Buffer.of(2, 0, 0, 0, 255, 235),
    ]);
  });
  fireEvent.paste(display, {
    clipboardData: {
      files: [],
      getData: () => {
        return local;
      },
    },
  });
  await expect(receive()).resolves.toStrictEqual(
    Buffer.of(13, 0, 0, 0, 4, 0, 0, 0, 42),
  );
  await send(clipPacket(6, Buffer.of(0, 0, 0, 42)));
  await waitFor(() => {
    expect(
      inputs.filter((b) => {
        return b[0] === 2;
      }),
    ).toHaveLength(8);
  });
  fireEvent.paste(display, {
    clipboardData: {
      files: [],
      getData: () => {
        return "new";
      },
    },
  });
  await expect(receive()).resolves.toStrictEqual(Buffer.of(1, 0, 0, 0, 3));
  await expect(receive()).resolves.toStrictEqual(Buffer.from("new"));
  await send(clipPacket(7));
  await expect(
    screen.findByText("Clipboard transfer failed"),
  ).resolves.toBeInTheDocument();
  expect(
    inputs.filter((b) => {
      return b[0] === 2;
    }),
  ).toHaveLength(8);
});

test("desktop only fetches the offered file on request and clears the offer in view-only mode", async () => {
  const browser = context.mocks.browser.blobDownload();
  const { send, receive } = await desktopWithClipboard();
  const offer = clipPacket(
    3,
    Buffer.concat([
      Buffer.of(0, 0, 0, 12, 0, 0, 0, 4),
      Buffer.from("notes.txt"),
    ]),
  );
  await send(offer);
  await expect(screen.findByText("notes.txt")).resolves.toBeInTheDocument();
  expect(browser.downloads).toHaveLength(0);
  click(screen.getByText("Download"));
  await expect(receive()).resolves.toStrictEqual(
    Buffer.of(4, 0, 0, 0, 4, 0, 0, 0, 12),
  );
  await send(clipPacket(5, Buffer.from("test")));
  await waitFor(() => {
    expect(browser.downloads[0]?.filename).toBe("notes.txt");
  });
  await expect(browser.downloads[0]?.blob?.text()).resolves.toBe("test");
  await send(offer);
  await expect(screen.findByText("notes.txt")).resolves.toBeInTheDocument();
  click(screen.getByLabelText("Remote input"));
  expect(screen.queryByText("notes.txt")).not.toBeInTheDocument();
});

test.each([false, true])(
  "reconnecting the clipboard preserves the desktop and renews expired shared tickets (shared %s)",
  async (shared) => {
    const reopened = context.mocks.deferred<ClipboardPeer>();
    const { display, send, renewals } = await desktopWithClipboard(
      reopened.resolve,
      shared ? crypto.randomUUID() : undefined,
    );
    if (shared) {
      mockNow(now() + 310_000, context.signal);
    }
    await send(clipPacket(99));
    const notice = await screen.findByText("Clipboard disconnected");
    click(await findFastControl("button", "Reconnect"));
    const next = await reopened.promise;
    await next.send(
      clipPacket(3, Buffer.concat([Buffer.alloc(8), Buffer.from("ready.txt")])),
    );
    await screen.findByText("ready.txt");
    expect(notice).not.toBeInTheDocument();
    expect(renewals).toStrictEqual(shared ? ["renewed"] : []);
    expect(screen.getByRole("application")).toBe(display);
  },
);

test("cancelling an unacknowledged paste replaces only the clipboard stream", async () => {
  const reopened = context.mocks.deferred<ClipboardPeer>();
  const { display, inputs, send, receive } = await desktopWithClipboard(
    reopened.resolve,
  );
  const offer = clipPacket(
    3,
    Buffer.concat([Buffer.alloc(8), Buffer.from("ready.txt")]),
  );
  await send(offer);
  await screen.findByText("ready.txt");
  expect(screen.queryByText(/Transferring/)).not.toBeInTheDocument();
  fireEvent.paste(display, {
    clipboardData: {
      files: [],
      getData: () => {
        return "abc";
      },
    },
  });
  await expect(receive()).resolves.toStrictEqual(Buffer.of(1, 0, 0, 0, 3));
  await expect(receive()).resolves.toStrictEqual(Buffer.from("abc"));
  // Sending all bytes does not complete the operation until the host replies.
  await screen.findByText(/Transferring/);
  click(screen.getByText("Cancel"));
  const next = await reopened.promise;
  await next.send(offer);
  await screen.findByText("ready.txt");
  const activeDisplay = screen.getByRole("application");
  activeDisplay.focus();
  fireEvent.keyDown(activeDisplay, { code: "KeyX", key: "x" });
  fireEvent.keyUp(activeDisplay, { code: "KeyX", key: "x" });
  await waitFor(() => {
    expect(inputs).toContainEqual(Buffer.of(2, 1, 0, 0, 0, 120));
    expect(inputs).toContainEqual(Buffer.of(2, 0, 0, 0, 0, 120));
  });
  expect(screen.queryByText(/Transferring/)).not.toBeInTheDocument();
  expect(
    screen.queryByText("Clipboard transfer failed"),
  ).not.toBeInTheDocument();
  expect(
    inputs.some((b) => {
      return b[0] === 2 && b[5] === 118;
    }),
  ).toBeFalsy();
  click(screen.getByText("Download"));
  await expect(next.receive()).resolves.toStrictEqual(
    clipPacket(4, Buffer.alloc(4)),
  );
  await next.send(clipPacket(7));
  await screen.findByText("Clipboard transfer failed");
  expect(screen.queryByText(/Transferring/)).not.toBeInTheDocument();
});

test("the desktop reports an oversized paste locally and accepts the next paste", async () => {
  const { display, send, receive } = await desktopWithClipboard();
  await send(
    clipPacket(3, Buffer.concat([Buffer.alloc(8), Buffer.from("ready.txt")])),
  );
  await screen.findByText("ready.txt");
  function paste(text: string) {
    fireEvent.paste(display, {
      clipboardData: {
        files: [],
        getData: () => {
          return text;
        },
      },
    });
  }
  paste("字".repeat(350_000));
  await screen.findByText("Clipboard item too large");
  paste("ok");
  await expect(receive()).resolves.toStrictEqual(Buffer.of(1, 0, 0, 0, 2));
  await expect(receive()).resolves.toStrictEqual(Buffer.from("ok"));
  await screen.findByText(/Transferring/);
  await send(clipPacket(6, Buffer.of(0, 0, 0, 1)));
  await waitFor(() => {
    expect(screen.queryByText(/Transferring/)).not.toBeInTheDocument();
  });
  expect(
    screen.queryByText("Clipboard item too large"),
  ).not.toBeInTheDocument();
});

test("a screenshot travels both ways and later typing stays behind the X11 paste", async () => {
  const rich = context.mocks.browser.clipboardWrite();
  const { display, inputs, send, receive } = await desktopWithClipboard();
  const png = Buffer.from(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
    "base64",
  );
  await send(clipPacket(11));
  await send(clipPacket(2, png));
  await waitFor(() => {
    expect(rich.writes).toHaveLength(1);
  });
  const image = await rich.writes[0]?.[0]?.getType("image/png");
  expect(image?.size).toBe(png.length);
  await send(clipPacket(8));
  await send(
    clipPacket(3, Buffer.concat([Buffer.alloc(8), Buffer.from("ready.png")])),
  );
  await screen.findByText("ready.png");
  fireEvent.paste(display, {
    clipboardData: {
      files: [new File([png], "image.png", { type: "image/png" })],
    },
  });
  fireEvent.keyDown(display, { code: "KeyA", key: "a" });
  fireEvent.keyUp(display, { code: "KeyA", key: "a" });
  await expect(receive()).resolves.toStrictEqual(
    Buffer.of(2, 0, 0, 0, png.length),
  );
  await expect(receive()).resolves.toStrictEqual(png);
  const keys = () => {
    return inputs
      .filter((b) => {
        return b[0] === 2;
      })
      .map((b) => {
        return b.readUInt32BE(2);
      });
  };
  expect(keys()).toStrictEqual([]);
  await send(clipPacket(6, Buffer.of(0, 0, 0, 42)));
  await waitFor(() => {
    expect(keys()).toStrictEqual([0xff_e3, 118, 118, 0xff_e3, 97, 97]);
  });
});

test("desktop drop stages one named file and paste requires confirmation", async () => {
  const { display, inputs, send, receive } = await desktopWithClipboard();
  await send(
    clipPacket(3, Buffer.concat([Buffer.alloc(8), Buffer.from("old.txt")])),
  );
  await screen.findByText("old.txt");
  fireEvent.drop(display, {
    dataTransfer: { files: [new File(["abc"], "note.txt")] },
  });
  await expect(receive()).resolves.toStrictEqual(Buffer.of(5, 0, 0, 0, 12));
  await expect(receive()).resolves.toStrictEqual(Buffer.from("\x08note.txt"));
  await expect(receive()).resolves.toStrictEqual(Buffer.from("abc"));
  await send(clipPacket(6, Buffer.of(0, 0, 0, 42)));
  const paste = await screen.findByText("Paste on remote");
  expect(
    inputs.some((b) => {
      return b[0] === 2;
    }),
  ).toBeFalsy();
  click(paste);
  await expect(receive()).resolves.toStrictEqual(
    clipPacket(13, Buffer.of(0, 0, 0, 42)),
  );
  await send(clipPacket(6, Buffer.of(0, 0, 0, 42)));
  await waitFor(() => {
    expect(
      inputs.some((b) => {
        return b[0] === 2 && b[5] === 118;
      }),
    ).toBeTruthy();
  });
});
