import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import { openWorkspaceFeed } from "./sidebar-account-test-helpers.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { IrohNetworkStats } from "@okouai/core/node-tunnel/session";
import { ByteStreamChannel } from "@okouai/core/node-tunnel/v3/mux";
import { setPureBrowserIrohDialer$ } from "../../../signals/node-tunnel-transport.ts";
import {
  hasSidebarAgentContent$,
  liveAgentSessions$,
  pendingAgentHosts$,
  sidebarAgentSessions$,
} from "../../../signals/agent-catalog.ts";
import { agentSessionKey } from "../../../signals/agent-device.ts";

import { serveNodeFs } from "../../../__tests__/node-tunnel-fixture.ts";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { macComputer } from "./desktop-chat-test-helpers.ts";
import { completedMarkdownReply } from "./markdown-page-test-helpers.ts";
import { findEnabledButton } from "./chat-run-test-fixtures.ts";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { artifactSnapshot } from "../../../mocks/artifact-snapshot.ts";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  TestNode,
  type TestStream,
} from "@okouai/core/node-tunnel/__tests__/test-node";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { FitAddon, type ITerminalOptions } from "ghostty-web";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { mockMonotonicNow, mockNow, now } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { productIllustration } from "../../../lib/product-illustrations.ts";
import terminalStyles from "./terminal-stream-fixture.css?inline";

// The headless DOM cannot mount Ghostty's WASM canvas. Keep session
// discovery, snapshots, selection and stream framing real.
vi.mock("ghostty-web", () => {
  return {
    Ghostty: { load() {} },
    FitAddon: class {
      proposeDimensions() {
        return undefined;
      }
    },
    Terminal: class {
      loadAddon() {}
      private readonly canvas = document.createElement("canvas");
      private readonly keyboard = document.createElement("textarea");
      private url?: string;
      cols = 0;
      readonly options: ITerminalOptions;
      constructor(options: ITerminalOptions) {
        const canvas = this.canvas;
        let theme = options.theme;
        this.options = {
          get theme() {
            return theme;
          },
          set theme(value) {
            theme = value;
            canvas.style.backgroundColor = value?.background ?? "";
            canvas.style.color = value?.foreground ?? "";
          },
        };
        this.options.theme = options.theme;
        this.canvas.addEventListener("click", (event) => {
          if (
            this.url &&
            (options.linkActivation === "click" ||
              event.metaKey ||
              event.ctrlKey)
          ) {
            options.onLinkActivate?.(this.url, event);
          }
        });
      }
      open(element: HTMLElement) {
        this.keyboard.setAttribute("aria-label", "Terminal input");
        element.append(this.canvas, this.keyboard);
      }
      onData(send: (value: string) => void) {
        this.keyboard.addEventListener("input", () => {
          send(this.keyboard.value);
        });
      }
      focus() {
        this.keyboard.focus();
      }
      hasSelection() {
        return this.getSelection() !== "";
      }
      getSelection() {
        const selection = window.getSelection();
        return selection?.anchorNode &&
          this.canvas.contains(selection.anchorNode)
          ? selection.toString()
          : "";
      }
      // Simulate a hit on the OSC 8 label supplied by the test peer.
      write(data: Uint8Array) {
        const text = new TextDecoder().decode(data);
        const [url, label] = text.split("\x1b]8;;")[1]?.split("\x07") ?? [];
        if (url && label) {
          this.canvas.textContent = label;
          this.url = url;
        } else {
          this.canvas.textContent = text;
        }
      }
      reset() {
        this.canvas.textContent = "";
        this.url = undefined;
      }
      resize(cols: number, rows: number) {
        this.cols = cols;
        this.canvas.style.width = `${cols * 9}px`;
        this.canvas.style.height = `${rows * 16}px`;
      }
      clear() {}
      dispose() {}
    },
  };
});

const context = testContext();
async function quicPeer(stream: Pick<TestStream, "accept" | "body">) {
  await stream.accept();
  const body = stream.body();
  const reader = body.readable.getReader();
  const writer = body.writable.getWriter();
  return {
    finish() {
      return writer.close();
    },
    async receive() {
      const { value } = await reader.read();
      return value && Buffer.from(value);
    },
    send(payload: Uint8Array) {
      return writer.write(payload);
    },
  };
}

async function openScreen(
  stream: TestStream,
  feedback?: Buffer[],
  requests?: number[],
) {
  return serveScreen(await quicPeer(stream), feedback, requests);
}

async function serveScreen(
  { receive, send }: Awaited<ReturnType<typeof quicPeer>>,
  feedback?: Buffer[],
  requests?: number[],
) {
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
  agent?: boolean;
  agentReply?: typeof replyToAgent;
  agentForHost?: (id: string) => typeof replyToAgent;
  fs?: Parameters<typeof serveNodeFs>[1];
  onStream?: (publish: (event: unknown) => Promise<void>) => void;
  beforeAttach?: () => Promise<"snapshot" | "unavailable">;
  exitOnAttach?: boolean;
  listBeforeDetach?: boolean;
  onList?: () => void;
}
function agentCatalog(secondState: "idle" | "ended") {
  return {
    type: "agents",
    agents: ["codex", "claude"],
    sessions: [
      {
        name: "one",
        agent: "codex",
        cwd: "~/code",
        state: "blocked",
        resumable: true,
      },
      {
        name: "two",
        agent: "claude",
        cwd: "~/other",
        state: secondState,
        resumable: true,
      },
    ],
  };
}

async function replyToAgent(
  request: { type: unknown },
  publish: (event: unknown) => Promise<void>,
) {
  if (request.type === "list") {
    await publish(agentCatalog("idle"));
  } else if (
    (request.type === "attach" ||
      request.type === "start" ||
      request.type === "resume") &&
    "name" in request
  ) {
    await publish({
      type: "snapshot",
      id: crypto.randomUUID(),
      name: request.name,
      cols: 80,
      rows: 24,
    });
  }
}

async function listTerminals(
  stream: TestStream,
  peer: TerminalPeer,
  agentReply: typeof replyToAgent,
) {
  const { receive, send } = await quicPeer(stream);
  function publish(event: unknown) {
    const payload = Buffer.from(JSON.stringify(event));
    const size = Buffer.alloc(4);
    size.writeUInt32BE(payload.length);
    return send(Buffer.concat([size, payload]));
  }
  peer.onStream?.(publish);
  function snapshot(second: string) {
    return publish({
      type: "list",
      ids: peer.ids,
      titles: Object.fromEntries(
        peer.ids.map((id, i) => {
          return [id, i === 0 ? "Build" : second];
        }),
      ),
    });
  }
  for (;;) {
    const frame = await receive();
    if (!frame) {
      return;
    }
    const request: unknown = JSON.parse(frame.subarray(4).toString());
    if (!request || typeof request !== "object" || !("type" in request)) {
      throw new Error("Invalid terminal request");
    }
    if (
      request.type === "attach" &&
      (await peer.beforeAttach?.()) === "unavailable"
    ) {
      peer.requests.push(request);
      await publish({ type: "unavailable" });
      continue;
    }
    if (peer.agent) {
      peer.requests.push(request);
      await agentReply(request, publish);
      continue;
    }
    if (request.type === "list") {
      peer.onList?.();
      await snapshot("Idle");
      continue;
    }
    if (request.type === "take") {
      await publish({ type: "control", control: true });
    }
    if (request.type === "create") {
      // A request-only host confirms the shell without pushing a list.
      const id = crypto.randomUUID();
      peer.ids.push(id);
      await publish({ type: "snapshot", id, cols: 80, rows: 24 });
      await publish({ type: "control", control: true });
    }
    if (request.type === "attach" && "id" in request) {
      await publish({
        type: "snapshot",
        id: request.id,
        cols: 80,
        rows: 24,
      });
      if (peer.exitOnAttach) {
        peer.ids.shift();
        if (peer.listBeforeDetach) {
          await snapshot("Logs");
        }
        await publish({ type: "detached" });
        if (!peer.listBeforeDetach) {
          await snapshot("Logs");
        }
      } else {
        await publish({ type: "control", control: false });
        await snapshot("Logs");
      }
    }
    peer.requests.push(request);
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
    kind: "display" | "clipboard",
  ) => Promise<(() => Promise<void>) | undefined> = (stream) => {
    return openScreen(stream);
  },
  screenFeatures?: string[],
  controlId?: string,
) {
  if (!terminal) {
    mockDesktopRenderer();
  }
  const endpointId = "f".repeat(64);
  const sessionId = crypto.randomUUID();
  const grants = new Map<string, string>();
  const renewals: string[] = [];
  const ticketExp = Math.floor(now() / 1000) + 300;
  const ready = context.mocks.deferred<() => Promise<void>>();
  if (controlId) {
    mockDevice(controlId);
  }
  let requests = 0;
  context.mocks.api(
    nodeTunnelContract.connectV3,
    ({ body, query, respond }) => {
      expect(query.service).toBe("control");
      return respond(200, {
        service: "control",
        bridgeNonce: body.bridge?.nonce,
        ticket: ++requests === 1 ? "first" : "renewed",
        ticketExp: Math.floor(now() / 1000) + 300,
        target: {
          nodeId: body.deviceId,
          endpointId,
          relayUrls: ["https://wnam.relay.okou.site"],
          directAddrs: [],
        },
      });
    },
  );
  context.mocks.api(nodeTunnelContract.authorizeStream, ({ body, respond }) => {
    expect(["desktop", "agent", "terminal"]).toContain(body.operation);
    // Dashboard lists both services. Give the other service its own read-only catalog.
    if (
      body.operation !==
      (terminal?.agent ? "agent" : terminal ? "terminal" : "desktop")
    ) {
      if (body.operation === "desktop") {
        throw new Error("Unexpected desktop stream");
      }
      return respond(200, {
        id: crypto.randomUUID(),
        ticket: "preview-" + body.operation,
      });
    }
    expect(body).toMatchObject({
      operation: terminal?.agent ? "agent" : terminal ? "terminal" : "desktop",
      sessionId,
    });
    const activeId = crypto.randomUUID();
    grants.set(body.deviceId, activeId);
    return respond(200, { id: activeId, ticket: `grant-${activeId}` });
  });
  const nodes = new Set<TestNode>();
  const disconnected = new Set<TestNode>();
  context.store.set(setPureBrowserIrohDialer$, ({ target }) => {
    let screenAttached = false;
    const node = new TestNode({
      onClose(node) {
        disconnected.add(node);
      },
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
          version: 3,
          endpointId,
          nodeId: target.nodeId,
          kind: "desktop",
          nodeVersion: "1.18.0",
          streamGrants: true,
          screenFeatures,
          services: ["svc:control"],
          limits: { maxStreams: 2 },
          sessionId,
          ticketExp,
        };
      },
      async open(stream, header) {
        if (header.operation === "fs" && terminal?.fs) {
          return serveNodeFs(stream, terminal.fs);
        }
        if (
          header.operation === "terminal" &&
          header.authorization &&
          typeof header.authorization === "object" &&
          "ticket" in header.authorization &&
          typeof header.authorization.ticket === "string" &&
          header.authorization.ticket.startsWith("preview-")
        ) {
          const catalog = header.authorization.ticket === "preview-agent";
          return listTerminals(
            stream,
            { ids: [], requests: [], agent: catalog },
            replyToAgent,
          );
        }
        expect(header).toMatchObject({
          target: "svc:control",
          operation: terminal ? "terminal" : "desktop",
        });
        const activeId = grants.get(target.nodeId);
        const kind = screenAttached ? "clipboard" : "display";
        if (terminal || !screenAttached) {
          expect(header.authorization).toStrictEqual({
            ticket: `grant-${activeId}`,
          });
          screenAttached = true;
        } else {
          expect(header.authorization).toStrictEqual({ desktop: activeId });
        }
        if (terminal) {
          await listTerminals(
            stream,
            terminal,
            terminal.agentForHost?.(target.nodeId) ??
              terminal.agentReply ??
              replyToAgent,
          );
          return;
        }
        const draw = await open(stream, kind);
        if (draw && !ready.settled()) {
          ready.resolve(draw);
        }
      },
    });
    nodes.add(node);
    return Promise.resolve({ link: node });
  });
  return {
    ready: ready.promise,
    disconnected,
    renewals,
    disconnect: () => {
      for (const node of nodes) {
        node.close("Disconnected");
      }
    },
  };
}

test("an authorized desktop keeps the browser cursor visible and takes keyboard focus only on explicit control", async () => {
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

test("the remote input toggle shows the current mode and advertises the opposite action", async () => {
  context.mocks.browser.secureContext();
  arrangeDesktop();
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  const user = userEvent.setup();
  const input = await screen.findByLabelText("Remote input");
  expect(input).toHaveTextContent("In control");
  await user.hover(input);
  await expect(screen.findByRole("tooltip")).resolves.toHaveTextContent(
    "Stop control",
  );
  await user.unhover(input);
  click(input);
  expect(input).toHaveTextContent("View only");
  await user.hover(input);
  await expect(screen.findByRole("tooltip")).resolves.toHaveTextContent(
    "Take control",
  );
  click(input);
  expect(input).toHaveTextContent("In control");
});

async function switchingDesktop(
  shared: boolean,
  renderer?: Parameters<typeof context.mocks.browser.dedicatedWorker>[0],
  privacy = false,
  reopened?: (peer: Awaited<ReturnType<typeof quicPeer>>) => void,
  handoff?: (peer: Awaited<ReturnType<typeof quicPeer>>) => Promise<void>,
) {
  context.mocks.browser.secureContext();
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, shared);
  const connection =
    context.mocks.deferred<Awaited<ReturnType<typeof quicPeer>>>();
  const { disconnect } = arrangeDesktop(
    undefined,
    async (stream, kind) => {
      const peer = await quicPeer(stream);
      if (kind === "clipboard") {
        return undefined;
      }
      if (!connection.settled()) {
        connection.resolve(peer);
      } else {
        reopened?.(peer);
      }
      return undefined;
    },
    [
      "displaySwitch",
      ...(renderer ? ["videoFeedback"] : []),
      ...(privacy ? ["privacyScreen"] : []),
      ...(handoff ? ["desktopHandoff"] : []),
    ],
  );
  if (renderer) {
    context.mocks.browser.dedicatedWorker(renderer);
  }
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${deviceId}`,
  });
  const peer = await connection.promise;
  const { send, receive } = peer;
  await send(Buffer.from("OKS2"));
  const flags = handoff ? Buffer.of(169, 4) : Buffer.of(renderer ? 105 : 41);
  await expect(receive()).resolves.toStrictEqual(flags);
  await handoff?.(peer);
  await send(Buffer.of(0, 8, 0, 8, 1, 0));
  await expect(receive()).resolves.toStrictEqual(Buffer.alloc(4));
  async function catalog(
    epoch: number,
    selection: number,
    active: number,
    two: boolean,
  ) {
    const primary = [0, 0, 0, 1, 0, 8, 0, 8, 1];
    const other = [0, 0, 0, 2, 0, 16, 0, 8, 0];
    await send(
      Buffer.of(
        4,
        0,
        0,
        0,
        two ? 34 : 25,
        0,
        0,
        0,
        epoch,
        0,
        0,
        0,
        selection,
        0,
        0,
        0,
        active,
        0,
        active * 8,
        0,
        active ? 8 : 0,
        ...primary,
        ...(two ? other : []),
      ),
    );
  }
  async function ready(epoch: number) {
    await expect(receive()).resolves.toStrictEqual(
      Buffer.of(6, 0, 0, 0, epoch),
    );
  }
  async function paint() {
    await send(Buffer.of(1, 0, 0, 0, 4, 0, 0, 1, 101));
    await expect(receive()).resolves.toStrictEqual(Buffer.of(0));
  }
  async function draw(epoch: number) {
    await ready(epoch);
    await paint();
  }
  return { receive, send, catalog, ready, paint, draw, disconnect };
}

async function controlledCanvas() {
  const display = await screen.findByRole("application");
  await waitFor(() => {
    expect(display).toHaveAttribute("tabindex", "0");
  });
  mockPointerTarget(display);
  return display;
}

function mockPointerTarget(display: HTMLElement) {
  vi.spyOn(display, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 8, 8),
  );
  Object.defineProperty(display, "setPointerCapture", {
    value: vi.fn<(id: number) => void>(),
    configurable: true,
  });
}

test("a stalled decoder reselects once and resumes the same canvas with a fresh key frame", async () => {
  const sizes: number[] = [];
  let resumes = 0;
  const { receive, send, catalog, draw } = await switchingDesktop(
    false,
    (message, emit) => {
      if (message && typeof message === "object") {
        if ("resume" in message) {
          resumes += 1;
        }
        if ("data" in message && message.data instanceof ArrayBuffer) {
          sizes.push(message.data.byteLength);
          if (sizes.length === 3) {
            emit("recover");
            emit("recover");
            emit("ack");
            return Promise.resolve(undefined);
          }
          emit("ack");
          return Promise.resolve("paint");
        }
      }
      return Promise.resolve(undefined);
    },
  );
  await catalog(1, 0, 1, true);
  await draw(1);
  const canvas = await controlledCanvas();
  // The worker receives only the access unit. Its ACK carries receive time.
  await send(
    Buffer.concat([
      Buffer.of(5, 0, 0, 112, 4, 0, 0, 32, 0),
      Buffer.alloc(28 * 1024),
    ]),
  );
  const timing = await receive();
  expect(timing).toHaveLength(5);
  expect(timing?.[0]).toBe(7);
  await send(Buffer.of(2, 0, 0, 0, 1, 42));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(4, 0, 0, 0, 1));
  expect(canvas).toHaveAttribute("tabindex", "-1");
  await send(Buffer.of(2, 0, 0, 0, 1, 43));
  await catalog(2, 1, 1, true);
  await draw(2);
  await expect(controlledCanvas()).resolves.toBe(canvas);
  expect(resumes).toBe(1);
  expect(sizes).toStrictEqual([4, 8192, 1, 4]);
});

test("the latest display stays selected and waits for paint before accepting input", async () => {
  const { receive, send, catalog, ready, paint, draw } =
    await switchingDesktop(false);
  await catalog(1, 0, 1, true);
  await draw(1);
  await controlledCanvas();

  const picker = () => {
    click(screen.getByLabelText("Capture resolution"));
    return screen.findByRole("menu");
  };
  click(within(await picker()).getByText("Display 2"));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(4, 0, 0, 0, 2));
  click(within(await picker()).getByText("Display 2"));
  click(within(await picker()).getByText("Display 1"));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(4, 0, 0, 0, 1));

  // A final in-flight delta belongs to the retired decoder.
  await send(Buffer.of(2, 0, 0, 0, 1, 43));
  await catalog(2, 1, 2, true);
  // A probe on the same stream confirms that the intermediate reply was processed.
  await send(Buffer.alloc(5));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(0));
  const menu = await picker();
  const first = queryAllByRoleFast("menuitemradio", menu).find((row) => {
    return row.textContent.includes("Display 1");
  });
  expect(first).toBeChecked();
  fireEvent.keyDown(menu, { key: "Escape" });
  await catalog(3, 2, 1, true);
  await ready(3);
  const canvas = await screen.findByRole("application");
  expect(screen.getByText("Connecting to the desktop…")).toBeVisible();
  expect(canvas).not.toHaveAttribute("tabindex", "0");
  mockPointerTarget(canvas);
  fireEvent.pointerDown(canvas, {
    isPrimary: true,
    pointerId: 1,
    pointerType: "mouse",
    buttons: 1,
    clientX: 2,
    clientY: 3,
  });
  // The next packet must be the picture ACK, without a preceding pointer command.
  await paint();
  await expect(controlledCanvas()).resolves.toBe(canvas);
  expect(screen.queryByText("Connecting to the desktop…")).toBeNull();
});

test("moving a display releases held input and ignores the old drag and key repeats", async () => {
  const { receive, catalog, draw } = await switchingDesktop(false);
  await catalog(1, 0, 1, true);
  await draw(1);
  const first = await controlledCanvas();
  const pointer = {
    isPrimary: true,
    pointerId: 1,
    pointerType: "mouse",
    clientX: 2,
    clientY: 3,
  };
  const key = { code: "KeyX", key: "x" };
  fireEvent.pointerDown(first, { ...pointer, buttons: 1 });
  fireEvent.keyDown(first, key);
  await expect(receive()).resolves.toStrictEqual(Buffer.of(3, 1, 0, 2, 0, 3));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(2, 1, 0, 0, 0, 120));

  // The host changed the mapping while the physical button and key stayed down.
  await catalog(2, 0, 1, true);
  await expect(receive()).resolves.toStrictEqual(Buffer.of(2, 0, 0, 0, 0, 120));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(3, 0, 0, 2, 0, 3));
  await draw(2);
  const next = await controlledCanvas();
  expect(next).not.toBe(first);
  fireEvent.pointerMove(next, { ...pointer, clientX: 4, buttons: 1 });
  fireEvent.keyDown(next, { ...key, repeat: true });
  fireEvent.pointerUp(next, { ...pointer, clientX: 4, buttons: 0 });
  fireEvent.keyUp(next, key);

  // Only a fresh press may reach the replacement capture.
  fireEvent.pointerDown(next, { ...pointer, clientX: 6, buttons: 1 });
  fireEvent.pointerUp(next, { ...pointer, clientX: 6, buttons: 0 });
  fireEvent.keyDown(next, key);
  fireEvent.keyDown(next, { ...key, repeat: true });
  fireEvent.keyUp(next, key);
  await expect(receive()).resolves.toStrictEqual(Buffer.of(3, 1, 0, 6, 0, 3));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(3, 0, 0, 6, 0, 3));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(2, 1, 0, 0, 0, 120));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(2, 1, 0, 0, 0, 120));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(2, 0, 0, 0, 0, 120));
});

test.each([false, true])(
  "a desktop can hotplug, switch and recover without restoring control or reconnecting (shared %s)",
  async (shared) => {
    const { receive, catalog, draw } = await switchingDesktop(shared);
    click(await screen.findByLabelText("Remote input"));
    await catalog(1, 0, 1, false);
    await draw(1);
    const initial = await screen.findByRole("application");
    click(screen.getByLabelText("Capture resolution"));
    const choices = within(await screen.findByRole("menu"));
    expect(choices.queryByText("Displays")).toBeNull();
    expect(choices.queryByText("Privacy screen")).toBeNull();
    await catalog(1, 0, 1, true);
    click(await choices.findByText("Display 2"));
    await expect(receive()).resolves.toStrictEqual(Buffer.of(4, 0, 0, 0, 2));
    expect(initial).not.toBeInTheDocument();
    await catalog(2, 1, 2, true);
    await draw(2);
    await expect(screen.findByRole("application")).resolves.toHaveAttribute(
      "width",
      "16",
    );
    // Ask for the previous display, then change our mind before it arrives.
    // Only the latest mapping may receive READY, even when returning to display 2.
    click(screen.getByLabelText("Capture resolution"));
    click(await screen.findByText("Display 1"));
    await expect(receive()).resolves.toStrictEqual(Buffer.of(4, 0, 0, 0, 1));
    click(screen.getByLabelText("Capture resolution"));
    click(await screen.findByText("Display 2"));
    await expect(receive()).resolves.toStrictEqual(Buffer.of(4, 0, 0, 0, 2));
    await catalog(3, 2, 1, true);
    await catalog(4, 3, 2, true);
    await draw(4);
    await catalog(5, 3, 0, false);
    await expect(
      screen.findByText("Display disconnected. Choose another display."),
    ).resolves.toBeVisible();
    expect(screen.queryByRole("application")).toBeNull();
    click(screen.getByLabelText("Capture resolution"));
    click(await screen.findByText("Display 1"));
    await expect(receive()).resolves.toStrictEqual(Buffer.of(4, 0, 0, 0, 1));
    await catalog(6, 4, 1, false);
    await draw(6);
    await expect(screen.findByRole("application")).resolves.toHaveAttribute(
      "width",
      "8",
    );
    expect(screen.getByLabelText("Remote input")).toHaveAttribute(
      "aria-pressed",
      "false",
    );
  },
);

test("a handoff inherits the live cover and retires the surface when another viewer takes over", async () => {
  const { send, catalog, draw } = await switchingDesktop(
    false,
    undefined,
    true,
    undefined,
    async ({ send: offer, receive }) => {
      await offer(Buffer.of(2));
      const prompt = within(await screen.findByRole("alertdialog"));
      expect(prompt.getByText(/iPhone/)).toBeInTheDocument();
      expect(screen.queryByRole("application")).toBeNull();
      click(prompt.getByText("Take over"));
      await expect(receive()).resolves.toStrictEqual(Buffer.of(1));
      await offer(Buffer.of(4));
    },
  );
  await catalog(3, 0, 1, false);
  await draw(3);
  await controlledCanvas();
  expect(screen.getByLabelText("Privacy screen on")).toBeInTheDocument();
  await send(Buffer.of(7, 0, 0, 0, 1, 3));
  await expect(
    screen.findByText("iPad took control of this desktop."),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByRole("application")).toBeNull();
});

test("a Mac confirms the cover after restarting video and keeps it through a live quality change", async () => {
  const { receive, send, catalog, ready, draw, paint } = await switchingDesktop(
    false,
    undefined,
    true,
  );
  await catalog(1, 0, 1, false);
  await draw(1);
  await controlledCanvas();
  click(screen.getByLabelText("Capture resolution"));
  const menu = within(await screen.findByRole("menu"));
  const toggle = menu.getByText("Privacy screen");
  expect(toggle).not.toBeChecked();
  const black = menu.getByText("Black screen");
  click(within(black).getByAltText(""));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(8, 4));
  expect(toggle).not.toBeChecked();
  expect(menu.getByText("Waiting for the remote Mac…")).toBeInTheDocument();
  await catalog(2, 0, 1, false);
  await ready(2);
  await send(Buffer.of(6, 0, 0, 0, 2, 4, 0));
  await paint();
  await waitFor(() => {
    expect(toggle).toBeChecked();
    expect(black).toBeChecked();
  });
  expect(screen.getByLabelText("Privacy screen on")).toBeInTheDocument();
  click(menu.getByText("1440p"));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(9, 2));
  await catalog(3, 1, 1, false);
  await draw(3);
  const input = screen.getByLabelText("Remote input");
  expect(input).toHaveAttribute("aria-pressed", "false");
  expect(input).toHaveTextContent("View only");
  const resolution = screen.getByLabelText("Capture resolution");
  expect(resolution).toHaveTextContent("1440p");
  click(resolution);
  const next = within(await screen.findByRole("menu"));
  expect(next.getByText("Black screen")).toBeChecked();
  click(next.getByText("Privacy screen"));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(8, 0));
  await send(Buffer.of(6, 0, 0, 0, 2, 0, 0));
  await waitFor(() => {
    expect(screen.queryByLabelText("Privacy screen on")).toBeNull();
  });
});

test("unavailable and local lock outcomes follow the actual cover on a shared Mac", async () => {
  const { receive, send, catalog, draw } = await switchingDesktop(
    true,
    undefined,
    true,
  );
  await catalog(1, 0, 1, true);
  await draw(1);
  await controlledCanvas();
  click(screen.getByLabelText("Capture resolution"));
  const menu = within(await screen.findByRole("menu"));
  const toggle = menu.getByText("Privacy screen");
  click(toggle);
  await expect(receive()).resolves.toStrictEqual(Buffer.of(8, 1));
  await send(Buffer.of(6, 0, 0, 0, 2, 0, 1));
  await expect(
    menu.findByText("Couldn’t change Privacy screen on the remote Mac."),
  ).resolves.toBeInTheDocument();
  expect(toggle).not.toBeChecked();
  click(menu.getByText("In the cloud"));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(8, 2));
  await send(Buffer.of(6, 0, 0, 0, 2, 2, 0, 6, 0, 0, 0, 2, 2, 3));
  await expect(
    menu.findByText(
      "Couldn’t lock the remote Mac. Privacy screen is still on.",
    ),
  ).resolves.toBeInTheDocument();
  expect(toggle).toBeChecked();
  await send(Buffer.of(6, 0, 0, 0, 2, 0, 2));
  await expect(
    menu.findByText(
      "The remote Mac was locked locally. Privacy screen is off.",
    ),
  ).resolves.toBeInTheDocument();
  expect(toggle).not.toBeChecked();
  expect(screen.getByLabelText("Remote input")).toHaveAttribute(
    "aria-pressed",
    "false",
  );
});

test("the compact menu restores only the confirmed cover and waits for the next Mac session", async () => {
  const reopened =
    context.mocks.deferred<Awaited<ReturnType<typeof quicPeer>>>();
  const { send, receive, catalog, draw, disconnect } = await switchingDesktop(
    false,
    undefined,
    true,
    (peer) => {
      reopened.resolve(peer);
    },
  );
  await catalog(1, 0, 1, false);
  await draw(1);
  await controlledCanvas();
  click(await findFastControl("button", "Desktop options"));
  click(await findFastControl("menuitem", "Privacy screen"));
  const peek = await screen.findByText("No peeking");
  click(within(peek).getByAltText(""));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(8, 3));
  await send(Buffer.of(6, 0, 0, 0, 2, 3, 0));
  await expect(
    screen.findByLabelText("Privacy screen on"),
  ).resolves.toBeInTheDocument();
  click(screen.getByText("Black screen"));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(8, 4));
  disconnect();
  click(await screen.findByText("Reconnect"));
  const peer = await reopened.promise;
  await peer.send(Buffer.from("OKS2"));
  await expect(peer.receive()).resolves.toStrictEqual(Buffer.of(41));
  await peer.send(Buffer.of(0, 8, 0, 8, 1, 0));
  await expect(peer.receive()).resolves.toStrictEqual(Buffer.alloc(4));
  await expect(peer.receive()).resolves.toStrictEqual(Buffer.of(8, 3));
  expect(screen.queryByLabelText("Privacy screen on")).toBeNull();
});

test("changing the capture limit opens a new desktop without taking control", async () => {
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
  const menu = await screen.findByRole("menu");
  const choices = within(menu);
  expect(queryAllByRoleFast("menuitemradio", menu)).toHaveLength(3);
  expect(choices.getByText("1080p")).toBeChecked();
  click(choices.getByText("1440p"));
  await waitFor(() => {
    expect(screen.getByRole("application")).not.toBe(old);
  });
  expect(requests).toStrictEqual([1, 2]);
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
  });
  click(await findFastControl("link", "Desktop"));
  async function openResolutions() {
    await screen.findByLabelText("Remote input");
    click(await findFastControl("button", "Desktop options"));
    click(await findFastControl("menuitem", "Capture resolution"));
  }
  await openResolutions();
  click(await screen.findByText("4K"));
  await waitFor(() => {
    expect(requests).toStrictEqual([1, 3]);
  });
  click(await findFastControl("button", "Build Mac"));
  click(await findFastControl("button", "Desktop"));
  await openResolutions();
  await expect(screen.findByText("4K")).resolves.toBeChecked();
  const user = userEvent.setup();
  await user.keyboard("{Escape}{Escape}");
  const sidebar = screen.getByRole("region", { name: "Build Mac" });
  click(await findFastControl("button", "Close", sidebar));
  await waitFor(() => {
    expect(sidebar).not.toBeInTheDocument();
  });
  click(await findFastControl("link", "Desktop"));
  await openResolutions();
  await expect(screen.findByText("1080p")).resolves.toBeChecked();
  expect(requests).toStrictEqual([1, 3, 1]);
});

test("a failed higher resolution can reconnect at 1080p without taking control", async () => {
  context.mocks.browser.secureContext();
  const requests: number[] = [];
  arrangeDesktop(undefined, async (stream) => {
    if (requests.length !== 1) {
      return openScreen(stream, undefined, requests);
    }
    const peer = await quicPeer(stream);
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
  click(await findFastControl("button", "Reconnect at 1080p"));
  await expect(screen.findByLabelText("Remote input")).resolves.toHaveAttribute(
    "aria-pressed",
    "false",
  );
  expect(requests).toStrictEqual([1, 3, 1]);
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
  mockPointerTarget(display);
  await waitFor(() => {
    expect(feedback).toHaveLength(3);
  });
  feedback.length = 0;
  return { display, feedback };
}

test("queued motion keeps the newest point on each side of clicks and keys", async () => {
  const { display, feedback } = await inputPeer([]);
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

test("a failed HEVC probe still negotiates an H.264 desktop", async () => {
  context.mocks.browser.secureContext();
  const { ready } = arrangeDesktop();
  vi.spyOn(VideoDecoder, "isConfigSupported")
    .mockResolvedValueOnce({ supported: true })
    .mockRejectedValueOnce(new TypeError("Unsupported HEVC profile"));
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  await (
    await ready
  )();
  expect(screen.getByRole("application")).toBeInTheDocument();
});

test("a cancelled codec probe closes the session without sending an offer", async () => {
  context.mocks.browser.secureContext();
  const offer = vi.fn<(flags: Buffer) => void>();
  const { disconnected } = arrangeDesktop(undefined, async (stream) => {
    const { send, receive } = await quicPeer(stream);
    await send(Buffer.from("OKS2"));
    const flags = await receive();
    if (flags) {
      offer(flags);
      stream.reset();
    }
    return undefined;
  });
  vi.spyOn(VideoDecoder, "isConfigSupported")
    .mockResolvedValueOnce({ supported: true })
    .mockRejectedValueOnce(new DOMException("Cancelled", "AbortError"));
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });
  await findFastControl("button", "Reconnect");
  expect(disconnected.size).toBe(1);
  expect(offer).not.toHaveBeenCalled();
});

test("a host selecting an unoffered codec leaves the desktop disconnected", async () => {
  context.mocks.browser.secureContext();
  arrangeDesktop(undefined, async (stream) => {
    const { receive, send } = await quicPeer(stream);
    await send(Buffer.from("OKS2"));
    await expect(receive()).resolves.toStrictEqual(Buffer.of(9));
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
    await quicPeer(stream);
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
  mockDevice(nodeId);
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(200, {
      service: "control",
      ticket: "iroh-ticket",
      ticketExp,
      target: {
        nodeId,
        endpointId,
        relayUrls: [
          "https://192.0.2.41",
          "https://node.example.org",
          "https://eeur.relay.okou.site",
          "https://edge.example.org",
          "https://path.example.org",
        ],
        relayRegions: {
          "192.0.2.41": "cn-beijing",
          "node.example.org": "apac",
          "eeur.relay.okou.site": "us-cn2",
          "edge.example.org": "eeur",
          "path.example.org": "future-region",
        },
        directAddrs: [],
      },
    });
  });
  context.mocks.api(nodeTunnelContract.authorizeStream, ({ respond }) => {
    return respond(200, { id: crypto.randomUUID(), ticket: "desktop-ticket" });
  });
  const control = quicChannelPair();
  const video = quicChannelPair();
  let streams = 0;
  let network: IrohNetworkStats = {
    direct: false,
    homeRelay: "192.0.2.41",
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
      nodeVersion: "1.33.3",
      streamGrants: true,
      services: ["svc:control"],
      limits: { maxStreams: 128 },
      sessionId: crypto.randomUUID(),
      ticketExp,
      endpointId,
      transportPath: "relay",
    });
    expect((await video.peer.readHeader()).authorization).toStrictEqual({
      ticket: "desktop-ticket",
    });
    await serveScreen(
      await quicPeer({
        accept: () => {
          return video.peer.sendHeader({ type: "opened" });
        },
        body: () => {
          return video.peer.body();
        },
      }),
    );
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
  expect(panel.getByText("Beijing")).toAppearBefore(panel.getByText("Relay"));
  expect(panel.queryByText("192.0.2.41")).not.toBeInTheDocument();
  await control.peer.sendHeader({
    type: "homeRelay",
    host: "node.example.org",
  });
  network = {
    direct: false,
    homeRelay: undefined,
    pathRelay: "edge.example.org",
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
    homeRelay: "eeur.relay.okou.site",
    pathRelay: "node.example.org",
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
    homeRelay: "node.example.org",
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
  expect(panel.getByText("QUIC")).toBeInTheDocument();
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

async function openMacChatPanel(panel: "desktop" | "terminal") {
  macComputer();
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  const inputs: Buffer[] = [];
  if (panel === "desktop") {
    context.mocks.browser.canvasRendering();
    arrangeDesktop(undefined, (stream) => {
      return openScreen(stream, inputs);
    });
  } else {
    arrangeDesktop({ ids: [crypto.randomUUID()], requests: [] });
  }
  const user = userEvent.setup({ delay: null });
  const clipboard = context.mocks.browser.clipboardWriteText();
  const chat = completedMarkdownReply(context, "Build notes");
  await setupPage({
    context,
    path: `${chat}?pnl_type=node&pnl_tool=${panel}&pnl_deviceId=${deviceId}`,
  });
  const label = panel === "desktop" ? "Open Remote Desktop" : "Open Terminal";
  click(await findFastControl("button", label));
  return { user, clipboard, inputs };
}

test("the remote desktop receives the full Command-L sequence until focus returns to chat", async () => {
  const { user, clipboard, inputs } = await openMacChatPanel("desktop");
  const display = await controlledCanvas();
  display.focus();
  await user.keyboard("{Meta>}l{/Meta}");
  await waitFor(() => {
    expect(keyPackets(inputs)).toStrictEqual([
      Buffer.of(2, 1, 0, 0, 255, 235),
      Buffer.of(2, 1, 0, 0, 0, 108),
      Buffer.of(2, 0, 0, 0, 0, 108),
      Buffer.of(2, 0, 0, 0, 255, 235),
    ]);
  });
  expect(clipboard.writes).toHaveLength(0);
  await user.click(await findComposerEditor());
  await user.keyboard("{Meta>}l{/Meta}");
  expect(clipboard.writes).toStrictEqual([location.href]);
});

test("the embedded terminal keeps Command-L until focus returns to chat", async () => {
  const { user, clipboard } = await openMacChatPanel("terminal");
  const input = await screen.findByLabelText("Terminal input");
  input.focus();
  expect(
    fireEvent.keyDown(input, { key: "l", code: "KeyL", metaKey: true }),
  ).toBeTruthy();
  expect(clipboard.writes).toHaveLength(0);
  await user.click(await findComposerEditor());
  await user.keyboard("{Meta>}l{/Meta}");
  expect(clipboard.writes).toStrictEqual([location.href]);
});

test("opening the active desktop from the folder again preserves watch-only mode", async () => {
  const deviceId = crypto.randomUUID();
  const local = { ...project("Build"), deviceId, path: "/Users/dev/build" };
  const thread = chatListThread(903, "Build site", { projectId: local.id });
  mockChatLifecycle(context, { threadId: thread.id });
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await projectEditor(context, [local], {
    threads: [thread],
    path: `/chats/${thread.id}`,
  });
  click(await findFastControl("button", /Build Mac.*build/));
  click(
    await findFastControl(
      "button",
      "Desktop",
      await screen.findByRole("dialog"),
    ),
  );
  click(await screen.findByLabelText("Remote input"));
  expect(screen.getByLabelText("Remote input")).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  click(await findFastControl("button", /Build Mac.*build/));
  click(
    await findFastControl(
      "button",
      "Desktop",
      await screen.findByRole("dialog"),
    ),
  );
  await expect(screen.findByLabelText("Remote input")).resolves.toHaveAttribute(
    "aria-pressed",
    "false",
  );
});

async function chooseDeviceTool(label: string, item: string) {
  click(await findFastControl("button", label));
  click(await findFastControl("menuitem", item));
}

function mockDevice(
  deviceId: string,
  shared = false,
  agent = false,
  second?: string,
  discovery?: Promise<void>,
) {
  const ids = second ? [deviceId, second] : [deviceId];
  const devices = ids.map((id) => {
    const displayName = id === deviceId ? "Build Mac" : "Desk";
    return {
      id,
      displayName,
      ownerAccess: true,
      sharedWithMe: shared,
      serviceSessions: true,
      supportsTunnelV3: true,
      accessAllowed: false,
      accessExpiresAt: null,
      services: [
        {
          service: "exec" as const,
          action: "ask" as const,
          expiresAt: null,
        },
      ],
      connections: [
        {
          id,
          kind: "desktop" as const,
          supportsRemoteDesktop: true,
          supportsTerminal: true,
          supportsAgent: agent,
          displayName,
          lastSeenAt: null,
        },
      ],
    };
  });
  mockDeviceDirectory(context, async () => {
    await discovery;
    return { devices };
  });
  return devices[0];
}

test("shared computers stay in stable numeric name order even after opening a desktop", async () => {
  const devices = ["dev-11", "dev-2", "dev-3", "dev-4"].map((displayName) => {
    const id = crypto.randomUUID();
    return {
      id,
      displayName,
      sharedWithMe: true,
      ownerAccess: true,
      serviceSessions: true,
      supportsTunnelV3: true,
      accessAllowed: false,
      accessExpiresAt: null,
      lastAccessedAt:
        displayName === "dev-4"
          ? "2026-12-23T12:00:00.000Z"
          : displayName === "dev-3"
            ? "2026-12-22T12:00:00.000Z"
            : undefined,
      connections: [
        {
          id,
          kind: "standalone" as const,
          supportsRemoteDesktop: displayName === "dev-2",
          displayName,
          lastSeenAt: null,
        },
      ],
    };
  });
  mockDeviceDirectory(context, () => {
    return { devices };
  });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await setupPage({ context, path: "/computers" });
  click(await findFastControl("tab", /Shared with me/));
  const names = () => {
    const group = screen.getByRole("tabpanel", {
      name: /Shared with me/,
    });
    return within(group)
      .getAllByText(/^dev-\d+$/)
      .map((element) => {
        return element.textContent;
      });
  };
  const desktop = await findFastControl("link", "Desktop");
  expect(names()).toStrictEqual(["dev-2", "dev-3", "dev-4", "dev-11"]);
  click(desktop);
  await screen.findByLabelText("Remote input");
  expect(names()).toStrictEqual(["dev-2", "dev-3", "dev-4", "dev-11"]);
});

test("refreshing an owner's grants preserves the view-only desktop", async () => {
  const device = mockDevice(crypto.randomUUID());
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  click(await findFastControl("link", "Desktop"));
  const input = await screen.findByLabelText("Remote input");
  click(input);
  await waitFor(() => {
    expect(input).toHaveAttribute("aria-pressed", "false");
  });
  device.accessAllowed = true;
  device.displayName = "Renamed Mac";
  context.mocks.ably.trigger("remoteDevicesChanged");
  const panel = await screen.findByRole("region", { name: device.displayName });
  const control = await within(panel).findByLabelText("Remote input");
  expect(control).toHaveAttribute("aria-pressed", "false");
});

test("folding a desktop releases input and restores the same viewer in view-only mode", async () => {
  mockDevice(crypto.randomUUID());
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  click(await findFastControl("link", "Desktop"));
  const input = await screen.findByLabelText("Remote input");
  expect(input).toHaveAttribute("aria-pressed", "true");
  const key = { key: "B", code: "KeyB", shiftKey: true, ctrlKey: true };
  fireEvent.keyDown(document, key);
  await waitFor(() => {
    expect(input).not.toBeVisible();
    expect(input).toHaveAttribute("aria-pressed", "false");
  });
  fireEvent.keyDown(document, key);
  await waitFor(() => {
    expect(input).toBeVisible();
    expect(input).toHaveAttribute("aria-pressed", "false");
  });
});

test("the desktop toolbar folds and restores the panel in view-only mode without a separate close button", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await setupPage({
    context,
    path: `/?pnl_type=node&pnl_tool=desktop&pnl_deviceId=${deviceId}`,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  expect(within(panel).queryByLabelText("Remote input")).toBeNull();
  click(await findFastControl("button", "Open Remote Desktop", panel));
  const input = await within(panel).findByLabelText("Remote input");
  expect(input).toHaveAttribute("aria-pressed", "true");
  click(await findFastControl("button", "Toggle right panel"));
  await waitFor(() => {
    expect(panel).not.toBeVisible();
  });
  const reopen = await findFastControl("button", "Toggle right panel");
  expect(reopen).toHaveAttribute("aria-pressed", "false");
  click(reopen);
  await waitFor(() => {
    expect(panel).toBeVisible();
  });
  expect(within(panel).getByLabelText("Remote input")).toHaveTextContent(
    "View only",
  );
  expect(queryFastControl("button", "Close", panel)).toBeNull();
});

test("switching away from the desktop shortcut releases control without discarding the desktop", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  click(await findFastControl("link", "Desktop"));
  const input = await screen.findByLabelText("Remote input");
  expect(input).toHaveAttribute("aria-pressed", "true");
  const warning = "Anyone with access to this computer can see this desktop.";
  const notice = screen.getByText(warning);
  expect(input).toHaveTextContent("In control");
  expect(notice).toBeVisible();
  click(await findFastControl("button", "Dismiss"));
  await waitFor(() => {
    expect(notice).not.toBeVisible();
  });
  click(await findFastControl("button", "Desktop options"));
  const remoteInput = await screen.findByText("Remote input");
  expect(remoteInput).toBeChecked();
  const stats = await findFastControl("menuitem", "Connection stats");
  expect(stats).toHaveAttribute("aria-expanded", "false");
  click(stats);
  await expect(screen.findByText("Round trip")).resolves.toBeVisible();
  expect(screen.getByText("Download · 60 s")).toBeInTheDocument();
  expect(screen.getByText("Received")).toBeInTheDocument();
  click(remoteInput);
  expect(input).toHaveTextContent("View only");
  click(input);
  expect(input).toHaveAttribute("aria-pressed", "true");
  const display = screen.getByRole("region", { name: "Desktop" });
  click(await findFastControl("button", "Build Mac"));
  await waitFor(() => {
    expect(display.closest("[inert]")).not.toBeNull();
  });
  click(await findFastControl("button", "Desktop"));
  const restored = await screen.findByLabelText("Remote input");
  expect(restored).toHaveAttribute("aria-pressed", "false");
  expect(restored).toHaveTextContent("View only");
  const viewer = screen.getByRole("region", { name: "Desktop" });
  expect(within(viewer).queryByText(warning)).not.toBeInTheDocument();
  const panel = screen.getByRole("region", { name: "Build Mac" });
  click(await findFastControl("button", "Enter fullscreen", panel));
  click(await findFastControl("button", "Disconnect", panel));
  await waitFor(() => {
    expect(viewer).not.toBeInTheDocument();
  });
  expect(panel).toBeInTheDocument();
  expect(new URLSearchParams(location.search).get("pnl_type")).toBe("node");
});

test("New terminal during an attachment opens exactly one new shell", async () => {
  const deviceId = crypto.randomUUID();
  const first = crypto.randomUUID();
  const ids = [first];
  const requests: unknown[] = [];
  const attaching = context.mocks.deferred<void>();
  const snapshot = context.mocks.deferred<"snapshot">();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  arrangeDesktop({
    ids,
    requests,
    beforeAttach() {
      attaching.resolve();
      return snapshot.promise;
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=${deviceId}`,
  });
  await attaching.promise;
  await chooseDeviceTool("New", "New terminal");
  snapshot.resolve("snapshot");
  await waitFor(() => {
    expect(requests).toStrictEqual([
      { type: "attach", id: first },
      { type: "create" },
    ]);
    expect(ids).toHaveLength(2);
    expect(new URLSearchParams(location.search).get("pnl_sessionId")).toBe(
      ids[1],
    );
  });
});

test("Mac pop-out opens the requested shell even before its snapshot arrives", async () => {
  const deviceId = crypto.randomUUID();
  const { open, update } = macComputer();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const ids = [crypto.randomUUID(), crypto.randomUUID()];
  const requests: unknown[] = [];
  const switching = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  arrangeDesktop({
    ids,
    requests,
    beforeAttach: vi
      .fn<NonNullable<TerminalPeer["beforeAttach"]>>()
      .mockResolvedValueOnce("snapshot")
      .mockImplementationOnce(async () => {
        switching.resolve();
        await release.promise;
        return "snapshot";
      }),
  });
  await setupPage({ context, path: "/computers" });
  click(await findFastControl("link", "Terminal"));
  click(await findFastControl("button", "Build"));
  click(await findFastControl("menuitem", "Logs"));
  await switching.promise;
  // Older Macs cannot target a specific shell. Do not open a generic one.
  expect(queryFastControl("button", "Open in a new window")).toBeNull();
  update({ supportsTerminalSession: true });
  click(await findFastControl("button", "Open in a new window"));
  expect(open).toHaveBeenCalledExactlyOnceWith("terminal", deviceId, ids[1]);
  release.resolve();
  await waitFor(() => {
    expect(requests.at(-1)).toStrictEqual({ type: "attach", id: ids[1] });
  });
  open.mockClear();
  const input = await screen.findByLabelText("Terminal input");
  const before = location.href;
  click(await findFastControl("button", "Enter fullscreen"));
  fireEvent.keyDown(input, { key: "Escape" });
  await findFastControl("button", "Enter fullscreen");
  click(await findFastControl("button", "Open in a new window"));
  expect(open).toHaveBeenCalledExactlyOnceWith("terminal", deviceId, ids[1]);
  expect(location.href).toBe(before);
  expect(screen.getByLabelText("Terminal input")).toBe(input);
  expect(requests.at(-1)).toStrictEqual({ type: "attach", id: ids[1] });
});

test.each(["Mac", "Web"])(
  "%s restores the selected terminal on an immediate round trip through another panel tab",
  async (platform) => {
    const deviceId = crypto.randomUUID();
    const ids = [crypto.randomUUID(), crypto.randomUUID()];
    const requests: unknown[] = [];
    if (platform === "Mac") {
      macComputer({ supportsTerminalSession: true });
    }
    mockDevice(deviceId);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    context.mocks.browser.matchMedia((query) => {
      return query.includes("min-width");
    });
    arrangeDesktop({ ids, requests });
    const path = completedMarkdownReply(context, "The build is waiting.");
    await setupPage({
      context,
      path:
        path +
        "?sb_type=devices&pnl_type=node&pnl_tool=terminal&pnl_deviceId=" +
        deviceId,
      featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
    });
    const panel = await screen.findByTestId("chat-thread-sidebar-pane");
    await findFastControl(
      "button",
      platform === "Mac" ? "Open Terminal" : "Build",
    );
    click(await findFastControl("button", "More actions"));
    click(await screen.findByText("Automations"));
    const device = await findFastControl("tab", "Build Mac", panel);
    await waitFor(() => {
      expect(device).toHaveAttribute("aria-selected", "false");
    });
    click(device);
    if (platform === "Mac") {
      click(await findFastControl("button", "Open Terminal"));
    }
    await screen.findByLabelText("Terminal input");
    await chooseDeviceTool("Build", "Logs");
    await findFastControl("button", "Logs");
    expect(requests.at(-1)).toStrictEqual({ type: "attach", id: ids[1] });
    const before = requests.length;

    const other = queryAllByRoleFast("tab", panel).find((row) => {
      return row.getAttribute("aria-selected") === "false";
    });
    if (!other) {
      throw new Error("Missing second panel tab");
    }
    click(other);
    await waitFor(() => {
      expect(other).toHaveAttribute("aria-selected", "true");
    });
    expect(screen.queryByLabelText("Terminal input")).toBeNull();
    click(await findFastControl("tab", "Build Mac", panel));
    await screen.findByLabelText("Terminal input");
    await findFastControl("button", "Logs");
    expect(new URLSearchParams(location.search).get("pnl_sessionId")).toBe(
      ids[1],
    );
    expect(requests.slice(before)).toStrictEqual([
      { type: "attach", id: ids[1] },
    ]);
  },
);

test("A Mac panel URL restores its selected shell read-only and opens a window only on click", async () => {
  const deviceId = crypto.randomUUID();
  const session = crypto.randomUUID();
  const { open } = macComputer({ supportsTerminalSession: true });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [crypto.randomUUID(), session], requests });
  const gate = context.mocks.deferred<void>();
  mockDevice(deviceId, false, false, undefined, gate.promise);
  try {
    await setupPage({
      context,
      path:
        "/?pnl_type=node&pnl_tool=terminal&pnl_deviceId=" +
        deviceId +
        "&pnl_sessionId=" +
        session,
    });
    expect(queryFastControl("button", "Open in a new window")).toBeNull();
    gate.resolve();
    await findFastControl("button", "Logs");
    expect(requests).toStrictEqual([{ type: "attach", id: session }]);
    expect(open).not.toHaveBeenCalled();
    const popout = await findFastControl("button", "Open in a new window");
    click(popout);
    expect(open).toHaveBeenCalledExactlyOnceWith("terminal", deviceId, session);
  } finally {
    if (!gate.settled()) {
      gate.resolve();
    }
  }
});

test("the first Mac snapshot resumes the selected terminal after panel setup", async () => {
  const deviceId = crypto.randomUUID();
  const ids = [crypto.randomUUID(), crypto.randomUUID()];
  const requests: unknown[] = [];
  const { update } = macComputer({ supportsTerminalSession: true }, "manual");
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  arrangeDesktop({ ids, requests });
  await setupPage({
    context,
    path:
      "/?pnl_type=node&pnl_tool=terminal&pnl_deviceId=" +
      deviceId +
      "&pnl_sessionId=" +
      ids[1],
  });
  await screen.findByRole("region", { name: "Build Mac" });
  expect(requests).toStrictEqual([]);
  update({});
  await findFastControl("button", "Logs");
  expect(requests).toStrictEqual([{ type: "attach", id: ids[1] }]);
});

test("late discovery cannot start the previous panel's terminal", async () => {
  const first = crypto.randomUUID();
  const second = crypto.randomUUID();
  const ids = [crypto.randomUUID(), crypto.randomUUID()];
  const requests: unknown[] = [];
  const discovery = context.mocks.deferred<void>();
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  mockDevice(first, false, false, second, discovery.promise);
  arrangeDesktop({ ids, requests });
  function path(deviceId: string, session: string) {
    return (
      "/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=" +
      deviceId +
      "&pnl_sessionId=" +
      session
    );
  }
  try {
    await setupPage({ context, path: path(first, ids[0]) });
    navigatePanel(path(second, ids[1]));
  } finally {
    discovery.resolve();
  }
  await findFastControl("button", "Logs");
  expect(new URLSearchParams(location.search).get("pnl_deviceId")).toBe(second);
  expect(requests).toStrictEqual([{ type: "attach", id: ids[1] }]);
});

test("a directory rename preserves the live shell and withdrawing Terminal releases it", async () => {
  const id = crypto.randomUUID();
  const shell = crypto.randomUUID();
  const requests: unknown[] = [];
  const connection = {
    id,
    kind: "desktop" as const,
    supportsTerminal: true,
    displayName: "Build Mac",
    lastSeenAt: null,
  };
  const device = {
    id,
    displayName: "Build Mac",
    ownerAccess: true,
    serviceSessions: true,
    supportsTunnelV3: true,
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [connection],
  };
  mockDeviceDirectory(context, () => {
    return { devices: [device] };
  });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
  const { disconnected } = arrangeDesktop({
    ids: [shell],
    requests,
    onStream: stream.resolve,
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_deviceId=${id}&pnl_tool=terminal&pnl_sessionId=${shell}`,
  });
  await screen.findByLabelText("Terminal input");
  const publish = await stream.promise;
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("remoteDevicesChanged"),
    ).toBeTruthy();
  });
  device.displayName = "Renamed Mac";
  context.mocks.ably.trigger("remoteDevicesChanged");
  const panel = await screen.findByRole("region", { name: "Renamed Mac" });
  await publish({ type: "output", data: btoa("Build complete") });
  await within(panel).findByText("Build complete");
  expect(disconnected.size).toBe(0);
  connection.supportsTerminal = false;
  context.mocks.ably.trigger("remoteDevicesChanged");
  await findFastControl("button", "Dashboard", panel);
  await waitFor(() => {
    expect(disconnected.size).toBe(1);
  });
  expect(within(panel).queryByLabelText("Terminal input")).toBeNull();
  expect(requests).toStrictEqual([{ type: "attach", id: shell }]);
});

test("Mac Terminal needs a fresh click after viewer access is withdrawn and restored", async () => {
  const deviceId = crypto.randomUUID();
  const { update } = macComputer();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const id = crypto.randomUUID();
  arrangeDesktop({ ids: [id], requests });
  await setupPage({ context, path: "/computers" });
  click(await findFastControl("link", "Terminal"));
  await screen.findByLabelText("Terminal input");
  update({ computersAvailable: false });
  await screen.findByText(
    "This configuration is unavailable or you no longer have access.",
  );
  update({ computersAvailable: true });
  await findFastControl("button", "Open Terminal");
  expect(screen.queryByLabelText("Terminal input")).toBeNull();
  expect(requests).toStrictEqual([{ type: "attach", id }]);
});

test("Mac Desktop only connects again on request when access returns", async () => {
  const { open, update } = macComputer();
  mockDevice(crypto.randomUUID());
  context.mocks.browser.secureContext();
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await setupPage({ context, path: "/computers" });
  click(await findFastControl("link", /Build Mac/));
  click(await findFastControl("button", "New desktop"));
  await screen.findByLabelText("Remote input");
  expect(open).not.toHaveBeenCalled();
  update({ computersAvailable: false });
  await screen.findByText(
    "This configuration is unavailable or you no longer have access.",
  );
  update({ computersAvailable: true });
  await findFastControl("button", "Open Remote Desktop");
  expect(screen.queryByLabelText("Remote input")).toBeNull();
});

test("choosing a workspace preserves the open shell and sets the next terminal's folder", async () => {
  const deviceId = crypto.randomUUID();
  const local = { ...project("Docs"), deviceId, path: "/Users/dev/docs" };
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const id = crypto.randomUUID();
  arrangeDesktop({
    ids: [id],
    requests,
    fs({ path }) {
      if (path === "/v1/fs/git/status") {
        return {
          status: 200,
          body: { branch: "docs-edit", oid: "abcd1234", files: [] },
        };
      }
      return { status: 404, body: {} };
    },
  });
  await projectEditor(context, [local], {
    path: `/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=${deviceId}`,
  });
  await screen.findByLabelText("Terminal input");
  await findFastControl("button", "Build");
  await chooseDeviceTool("Build", "Projects");
  click(await findFastControl("button", /Docs.*docs/u));
  await screen.findByText("docs-edit");
  expect(screen.getByLabelText("Terminal input")).toBeInTheDocument();
  await chooseDeviceTool("New", "New terminal");
  await waitFor(() => {
    expect(requests).toContainEqual({ type: "create", cwd: local.path });
  });
});

test.each(["project", "chat", "Mac chat"])(
  "new terminals from the %s composer start in the bound folder",
  async (entry) => {
    if (entry === "Mac chat") {
      macComputer();
    }
    const deviceId = crypto.randomUUID();
    const local = {
      ...project("Build"),
      deviceId,
      path: "/Users/dev/my site",
    };
    const thread = chatListThread(904, "Edit site", { projectId: local.id });
    mockChatLifecycle(context, { threadId: thread.id });
    mockDevice(deviceId);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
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
      await chooseDeviceTool("New", "New terminal");
    } else {
      click(await menu.findByText("Terminal"));
      click(await findFastControl("button", "New terminal"));
    }
    await waitFor(() => {
      expect(requests).toStrictEqual([{ type: "create", cwd: local.path }]);
      const params = new URLSearchParams(location.search);
      expect(params.get("pnl_tool")).toBe("terminal");
      expect(params.get("pnl_deviceId")).toBe(deviceId);
      expect(params.get("pnl_projectId")).toBe(local.id);
    });
  },
);

function liveAgent(name: string, folder: string, state = "working") {
  return {
    name,
    agent: "codex",
    state,
    cwd: "/projects/" + folder,
    resumable: true,
  };
}

function agentComputers(
  first:
    ReturnType<typeof liveAgent>[] | Promise<ReturnType<typeof liveAgent>[]>,
  second?: ReturnType<typeof liveAgent>[],
  respond: typeof replyToAgent = replyToAgent,
) {
  const id = crypto.randomUUID();
  const other = second ? crypto.randomUUID() : undefined;
  const connections: string[] = other ? [id, other] : [id];
  const requests: unknown[] = [];
  const subscriptions = new Map<string, (event: unknown) => Promise<void>>();
  mockDevice(id, false, true, other);
  context.mocks.browser.visibilityState("visible");
  let active = connections;
  let displayName = "Build Mac";
  let sequence = 0;
  const clientId = "test-user-123";
  const targets = new Map(
    connections.map((deviceId) => {
      const channelName = `computer-use-host:${clientId}:org:${deviceId}:first`;
      context.mocks.ably.setPresenceMembers(channelName, [clientId]);
      return [deviceId, { channelName, clientId }];
    }),
  );
  context.mocks.api(remoteDevicesContract.agentHosts, ({ query, respond }) => {
    const reset = query.since === undefined;
    return respond(200, {
      reset,
      throughSeq: sequence,
      more: false,
      upserts: active.map((deviceId) => {
        return {
          id: deviceId,
          displayName: deviceId === id ? displayName : "Desk",
          presence: targets.get(deviceId),
        };
      }),
      deletes: reset
        ? []
        : connections.filter((deviceId) => {
            return !active.includes(deviceId);
          }),
    });
  });
  const { disconnect } = arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    agentForHost(host) {
      return async (request, publish) => {
        if (request.type === "list") {
          if (!subscriptions.has(host)) {
            subscriptions.set(host, publish);
          }
          await publish({
            type: "agents",
            agents: ["codex", "claude"],
            sessions: host === id ? await first : second,
          });
        } else {
          await respond(request, publish);
        }
      };
    },
  });
  return {
    id,
    other,
    requests,
    disconnect,
    clientId,
    channel: targets.get(id)!.channelName,
    rename(name: string) {
      displayName = name;
      context.mocks.ably.trigger("computerUseHostsChanged");
    },
    changeTarget(channelName: string, member: string) {
      targets.set(id, { channelName, clientId: member });
      context.mocks.ably.trigger("computerUseHostsChanged");
    },
    setActive(ids: string[]) {
      active = ids;
      sequence++;
      context.mocks.ably.trigger("localAgentHostsChanged");
    },
    status(name: string, state: string) {
      return subscriptions.get(id)!({ type: "agentStatus", name, state });
    },
  };
}

test("Devices opens the Agent panel on a computer without a live session", async () => {
  const id = crypto.randomUUID();
  mockDevice(id, false, true);
  arrangeDesktop({ ids: [], requests: [], agent: true });
  await setupPage({ context, path: "/computers" });
  click(await findFastControl("button", "Agent sessions · Build Mac"));
  click(await findFastControl("menuitem", "Open in side panel"));
  click(await findFastControl("button", /one.*Needs input/));
  await findFastControl("button", "one");
  expect(new URLSearchParams(location.search).get("pnl_agentSession")).toBe(
    "one",
  );
});

test("the device menu opens the selected Agent session", async () => {
  const session = liveAgent("two", "docs", "blocked");
  const { requests } = agentComputers([session]);
  await setupPage({
    context,
    path: "/computers",
  });
  click(await findFastControl("button", "Agent sessions · Build Mac"));
  click(await findFastControl("menuitem", /two.*Needs input/));
  await findFastControl("button", /two/);
  expect(new URLSearchParams(location.search).get("pnl_agentSession")).toBe(
    session.name,
  );
  expect(requests).toContainEqual({
    type: "attach",
    name: "two",
  });
});

test("Home keeps search focused during live status updates and omits ended sessions", async () => {
  const hosts = agentComputers([
    liveAgent("one", "web"),
    liveAgent("old", "api", "ended"),
  ]);
  await setupPage({ context, path: "/" });
  await findFastControl("button", /one.*Working/);
  const list = screen.getByRole("region", { name: "Agent sessions" });
  expect(list).not.toHaveTextContent("Build Mac");
  expect(list).not.toHaveTextContent("old");
  click(await findFastControl("button", "View all", list));
  await fill(await screen.findByRole("searchbox"), "one");
  await hosts.status("one", "blocked");
  await findFastControl("button", /one.*Needs input/);
  expect(screen.getByRole("searchbox")).toHaveFocus();
  expect(screen.getByRole("searchbox")).toHaveValue("one");
});

test("a named Agent keeps its device menu in the editor and message after the session ends", async () => {
  const pending = context.mocks.deferred<void>();
  context.mocks.api(artifactSyncContract.read, async ({ respond }) => {
    await pending.promise;
    return respond(200, artifactSnapshot([]));
  });
  const sent = context.mocks.deferred<{
    prompt: string;
    userMessage?: UserMessageDocument;
  }>();
  mockChatLifecycle(context, {
    onSendRequest(body) {
      sent.resolve(body);
    },
  });
  const session = liveAgent("private-build", "private-folder");
  const { id, setActive, status } = agentComputers(
    [session],
    [liveAgent("private-build", "private-folder")],
  );
  await setupPage({ context, path: "/" });
  const editor = await findComposerEditor();
  await fill(editor, "Check @agent");
  const agentOption = await screen.findByRole("option", {
    name: /private-build.*Agent session · Codex · Build Mac/,
  });
  expect(agentOption.querySelector("img")).toBeInTheDocument();
  const agentMeta = within(agentOption).getByTitle(
    "Agent session · Codex · Build Mac",
  );
  expect(within(agentMeta).getByText("Build Mac")).toBeInTheDocument();
  await fill(editor, "Check @session");
  await screen.findByRole("option", {
    name: /private-build.*Agent session · Codex · Desk/,
  });
  await fill(editor, "Check @PrIvAtE");
  await screen.findByRole("option", { name: /private-build.*Desk/ });
  await screen.findByRole("option", { name: /private-build.*Build Mac/ });
  await fill(editor, "Check @CoDeX");
  await screen.findByRole("option", { name: /private-build.*Desk/ });
  setActive([id]);
  await waitFor(() => {
    expect(
      screen.queryByRole("option", { name: /private-build.*Desk/ }),
    ).toBeNull();
  });
  await screen.findByRole("option", { name: /private-build.*Build Mac/ });
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Enter}");
  await waitFor(() => {
    expect(editor).toHaveTextContent(/Check @private-build.*Build Mac/);
  });
  const chip = await findFastControl(
    "button",
    /@private-build.*Build Mac/,
    editor,
  );
  expect(chip.querySelector("img")).toBeInTheDocument();
  const liveSession = context.store
    .get(liveAgentSessions$)
    .get(agentSessionKey(id, session.name))!;
  const liveMapChanges = vi.fn<() => void>();
  const agentChanges = vi.fn<() => void>();
  const chipMutations = vi.fn<MutationCallback>();
  const observer = new MutationObserver(chipMutations);
  observer.observe(chip, {
    attributes: true,
    characterData: true,
    childList: true,
    subtree: true,
  });
  const stopWatching = [
    context.store.watch(liveAgentSessions$, liveMapChanges),
    context.store.watch(liveSession.agent$, agentChanges),
  ];
  {
    using _cleanup = {
      [Symbol.dispose]() {
        observer.disconnect();
        for (const stop of stopWatching) {
          stop();
        }
      },
    };
    await status(session.name, "blocked");
    await waitFor(() => {
      expect(context.store.get(liveSession.row$).state).toBe("blocked");
    });
    expect(liveMapChanges).not.toHaveBeenCalled();
    expect(agentChanges).not.toHaveBeenCalled();
    expect(chipMutations).not.toHaveBeenCalled();
  }
  await user.click(chip);
  const openSession = await findFastControl("button", /Open agent session/);
  expect(openSession).toHaveTextContent("Needs input");
  await screen.findByText("Remove reference");
  await user.click(openSession);
  await waitFor(() => {
    const params = new URLSearchParams(location.search);
    expect(params.get("pnl_type")).toBe("node");
    expect(params.get("pnl_tool")).toBe("agent");
    expect(params.get("pnl_deviceId")).toBe(id);
    expect(params.get("pnl_agentSession")).toBe(session.name);
  });
  setActive([]);
  pending.resolve();
  click(await findEnabledButton("Send"));
  const body = await sent.promise;
  expect(body.userMessage?.parts).toContainEqual({
    type: "agent_session",
    deviceId: id,
    name: session.name,
  });
  expect(body.prompt).toContain("Check @private-build");
  expect(JSON.stringify(body)).not.toMatch(/private-folder|Build Mac/);
  await waitFor(() => {
    expect(location.pathname).toMatch(/^\/chats\//);
  });
  const messageChip = await findFastControl(
    "button",
    /@private-build.*Build Mac/,
  );
  expect(messageChip.querySelector("img")).toBeNull();
  click(messageChip);
  const menu = within(await screen.findByRole("dialog"));
  await expect(menu.findByText("Agent sessions")).resolves.toBeInTheDocument();
  await expect(menu.findByText("Agent access")).resolves.toBeInTheDocument();
  expect(menu.queryByText("Remove reference")).toBeNull();
});

test("localized Agent session mentions match space-free queries like @Agent会话", async () => {
  // Give the session label a spaced CJK translation without depending on locale files.
  context.mocks.http.get("*/locales/zh-Hans/common.json", () => {
    return HttpResponse.json({
      localAgent: { session: "Agent 会话" },
    });
  });
  context.mocks.browser.cookie("__Secure-okou-locale=v1.zh-Hans");
  agentComputers([liveAgent("private-build", "private-folder")]);
  await setupPage({ context, path: "/", locale: "zh-Hans" });
  await waitFor(() => {
    expect(document.documentElement).toHaveAttribute("lang", "zh-Hans");
  });
  const editor = await findComposerEditor();
  await fill(editor, "查看 @Agent会话");
  const option = await screen.findByRole("option", {
    name: /private-build.*Agent 会话 · Codex · Build Mac/,
  });
  expect(
    within(option).getByTitle("Agent 会话 · Codex · Build Mac"),
  ).toBeInTheDocument();
});

test("home merges computers, updates status and opens only the selected Agent session", async () => {
  const selectedSession = liveAgent("two", "docs", "blocked");
  const {
    id: deviceId,
    requests,
    setActive,
    status,
  } = agentComputers(
    [liveAgent("one", "web"), selectedSession],
    [liveAgent("two", "docs", "error")],
  );
  await setupPage({ context, path: "/" });
  await findFastControl("button", /two.*Build Mac.*Needs input/);
  await findFastControl("button", /two.*Desk/);
  const catalog = screen.getByRole("region", { name: "Agent sessions" });
  expect(within(catalog).getAllByText("two")).toHaveLength(2);
  expect(catalog).toHaveTextContent(/two.*two.*one/);
  click(await findFastControl("button", "View all", catalog));
  await findFastControl("button", "Explore features", catalog);
  expect(queryFastControl("button", "More options", catalog)).toBeNull();
  await status("two", "working");
  const selected = await findFastControl("button", /two.*Build Mac.*Working/);
  expect(requests).toStrictEqual([{ type: "list" }, { type: "list" }]);
  click(selected);
  await findFastControl("button", /two/);
  expect(requests).toContainEqual({
    type: "attach",
    name: "two",
  });
  const panel = new URLSearchParams(location.search);
  expect(panel.get("pnl_deviceId")).toBe(deviceId);
  expect(panel.get("pnl_agentSession")).toBe(selectedSession.name);
  await expect(
    findFastControl("link", "Open in a new window"),
  ).resolves.toHaveAttribute(
    "href",
    `/connectors?scope=remote-control&localAgent=${deviceId}&session=two`,
  );
  click(await findFastControl("button", /one.*Working/, catalog));
  await findFastControl("button", /one/);
  act(() => {
    window.history.back();
  });
  await findFastControl("button", /two/);
  setActive([deviceId]);
  await status("two", "done");
  await findFastControl("button", /two.*Ready/);
  await waitFor(() => {
    expect(queryFastControl("button", /two.*Desk/, catalog)).toBeNull();
  });
});

test("Home discovers the first and last Agent sessions without listing all devices", async () => {
  const { id, setActive } = agentComputers([liveAgent("one", "web")]);
  setActive([]);
  let directoryReads = 0;
  let syncReads = 0;
  let sharedReads = 0;
  let computerChecks = 0;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    directoryReads++;
    return respond(200, { devices: [] });
  });
  mockDeviceDirectory(context, () => {
    syncReads++;
    return { devices: [] };
  });
  context.mocks.api(remoteDevicesContract.shared, ({ respond }) => {
    sharedReads++;
    return respond(200, { devices: [] });
  });
  context.mocks.api(
    remoteDevicesContract.hasPersonalComputer,
    ({ respond }) => {
      computerChecks++;
      return respond(200, { hasComputer: true });
    },
  );
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: true,
    },
  });
  await findFastControl("button", "Choose a folder");
  click(await findFastControl("button", "Device"));
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("localAgentHostsChanged"),
    ).toBeTruthy();
  });
  const initialChecks = computerChecks;
  expect(syncReads).toBe(1);
  setActive([id]);
  const row = await findFastControl("button", "one");
  setActive([]);
  await waitFor(() => {
    expect(row).not.toBeInTheDocument();
  });
  expect(computerChecks).toBe(initialChecks);
  expect(directoryReads).toBe(0);
  expect(syncReads).toBe(1);
  expect(sharedReads).toBe(1);
});

test("A computer's tab follows its agent while another item is open", async () => {
  const session = liveAgent("home", "docs", "blocked");
  const { id, status } = agentComputers([session, liveAgent("okou", "okou")]);
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const path = completedMarkdownReply(context, "The build is waiting.");
  await setupPage({
    context,
    path:
      path + "?sb_type=devices&pnl_type=node&pnl_tool=agent&pnl_deviceId=" + id,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  const panel = await screen.findByTestId("chat-thread-sidebar-pane");
  click(await findFastControl("button", "More actions"));
  click(await screen.findByText("Automations"));
  const tab = await findFastControl("tab", "Build Mac", panel);
  expect(tab).toHaveAttribute("aria-selected", "false");
  await waitFor(() => {
    expect(tab).toHaveAccessibleDescription("Needs input");
  });
  await status(session.name, "working");
  await waitFor(() => {
    expect(tab).toHaveAccessibleDescription("Working");
  });
});

test("Escape leaves full screen while focus stays on the panel's corner button", async () => {
  const session = liveAgent("home", "docs");
  const { id } = agentComputers([session]);
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const path = completedMarkdownReply(context, "The build is waiting.");
  await setupPage({
    context,
    path: path + "?pnl_type=node&pnl_deviceId=" + id,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  const user = userEvent.setup();
  const panel = await screen.findByTestId("chat-thread-sidebar-pane");
  const leaveWithEscape = async () => {
    await user.click(
      await findFastControl("button", "Enter fullscreen", panel),
    );
    await expect(
      findFastControl("button", "Exit fullscreen", panel),
    ).resolves.toHaveFocus();
    await user.keyboard("{Escape}");
    await findFastControl("button", "Enter fullscreen", panel);
  };
  await leaveWithEscape();
  click(await findFastControl("button", "More actions"));
  click(await screen.findByText("Open browser"));
  await findFastControl("tab", "Cloud browser", panel);
  await leaveWithEscape();
});

async function openAgentSidebar(host?: string) {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  context.mocks.browser.visibilityState("visible");
  await setupPage({
    context,
    path: "/",
    host,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  click(await findFastControl("button", "Device"));
}

test("only the returning computer restarts its Agent list and removal releases Presence", async () => {
  const { id, other, channel, clientId, requests, setActive } = agentComputers(
    [liveAgent("atlas", "web")],
    [liveAgent("desk", "docs")],
  );
  const ably = context.mocks.ably;
  ably.setPresenceMembers(channel, ["another-client"]);
  await openAgentSidebar();
  const desk = await findFastControl("button", "desk");
  await screen.findByText("Offline");
  expect(requests).toStrictEqual([{ type: "list" }]);
  ably.setPresenceMembers(channel, [clientId, clientId]);
  const atlas = await findFastControl("button", "atlas");
  ably.setPresenceMembers(channel, [clientId]);
  setActive([id, other!]);
  ably.setPresenceMembers(channel, []);
  await screen.findByText("Offline");
  expect(atlas).not.toBeInTheDocument();
  expect(ably.presenceListeners(channel)).toBe(1);
  expect(requests).toHaveLength(2);
  ably.setPresenceMembers(channel, [clientId], false);
  await act(() => {
    ably.triggerChannelGap(channel);
  });
  expect(screen.getByText("Offline")).toBeVisible();
  ably.setPresenceMembers(channel, [clientId]);
  await findFastControl("button", "atlas");
  expect(requests).toHaveLength(3);
  setActive([other!]);
  await waitFor(() => {
    expect(ably.presenceListeners(channel)).toBe(0);
  });
  expect(queryFastControl("button", "atlas")).toBeNull();
  expect(desk).toBeInTheDocument();
});

test("an endpoint replacement follows only the new standalone Presence channel", async () => {
  const { id, channel, changeTarget, requests, clientId } = agentComputers([
    liveAgent("atlas", "web"),
  ]);
  const node = `computer-use-node:${id}:replacement`;
  await openAgentSidebar();
  await findFastControl("button", "atlas");
  changeTarget(node, id);
  await screen.findByText("Offline");
  expect(context.mocks.ably.presenceListeners(channel)).toBe(0);
  expect(context.mocks.ably.presenceListeners(node)).toBe(1);
  context.mocks.ably.setPresenceMembers(channel, [clientId]);
  context.mocks.ably.setPresenceMembers(node, [id]);
  await findFastControl("button", "atlas");
  expect(requests).toHaveLength(2);
});

test("renaming a computer keeps its live sessions and hiding the page releases them", async () => {
  const { channel, requests, rename, status } = agentComputers([
    liveAgent("atlas", "web"),
    liveAgent("worker", "jobs"),
  ]);
  await openAgentSidebar();
  const row = await findFastControl("button", "atlas");
  rename("Travel Mac");
  await waitFor(() => {
    expect(row).toHaveAccessibleDescription("Working · Travel Mac · web");
  });
  await status("worker", "ended");
  await waitFor(() => {
    expect(queryFastControl("button", "worker")).toBeNull();
  });
  expect(requests).toStrictEqual([{ type: "list" }]);
  const visibility = context.mocks.browser.visibilityState("visible");
  visibility.changeTo("hidden");
  await waitFor(() => {
    expect(context.mocks.ably.presenceListeners(channel)).toBe(0);
    expect(row).not.toBeInTheDocument();
  });
  visibility.changeTo("visible");
  await findFastControl("button", "atlas");
  expect(context.mocks.ably.presenceListeners(channel)).toBe(1);
  expect(requests).toHaveLength(2);
});

test("a single Agent status change updates only that AgentRow without re-rendering AgentRows or sibling rows", async () => {
  const { status } = agentComputers([
    liveAgent("atlas", "web", "working"),
    liveAgent("worker", "jobs", "working"),
  ]);
  await openAgentSidebar();
  const atlasButton = await findFastControl("button", "atlas");
  const workerButton = await findFastControl("button", "worker");
  expect(atlasButton).toHaveAccessibleDescription("Working · Build Mac · web");
  expect(workerButton).toHaveAccessibleDescription(
    "Working · Build Mac · jobs",
  );

  const sessions = context.store.get(sidebarAgentSessions$);
  const atlas = sessions.find((item) => {
    return item.name === "atlas";
  })!;
  const worker = sessions.find((item) => {
    return item.name === "worker";
  })!;

  const listChanges = vi.fn<() => void>();
  const pendingChanges = vi.fn<() => void>();
  const contentChanges = vi.fn<() => void>();
  const atlasChanges = vi.fn<() => void>();
  const workerChanges = vi.fn<() => void>();
  const stopWatching = [
    context.store.watch(sidebarAgentSessions$, listChanges),
    context.store.watch(pendingAgentHosts$, pendingChanges),
    context.store.watch(hasSidebarAgentContent$, contentChanges),
    context.store.watch(atlas.row$, atlasChanges),
    context.store.watch(worker.row$, workerChanges),
  ];
  const workerMutations = vi.fn<MutationCallback>();
  const observer = new MutationObserver(workerMutations);
  observer.observe(workerButton, {
    attributes: true,
    characterData: true,
    childList: true,
    subtree: true,
  });
  using _cleanup = {
    [Symbol.dispose]() {
      observer.disconnect();
      for (const stop of stopWatching) {
        stop();
      }
    },
  };

  await status("atlas", "done");
  await waitFor(() => {
    expect(atlasButton).toHaveAccessibleDescription("Ready · Build Mac · web");
  });
  expect(atlasChanges).toHaveBeenCalledTimes(1);
  expect(listChanges).not.toHaveBeenCalled();
  expect(pendingChanges).not.toHaveBeenCalled();
  expect(contentChanges).not.toHaveBeenCalled();
  expect(workerChanges).not.toHaveBeenCalled();
  expect(workerMutations).not.toHaveBeenCalled();

  await status("atlas", "done");
  expect(atlasChanges).toHaveBeenCalledTimes(1);
});

test("the Agent sidebar follows the first list and later status on the same subscription", async () => {
  const list = context.mocks.deferred<ReturnType<typeof liveAgent>[]>();
  const { status, requests } = agentComputers(list.promise);
  await openAgentSidebar();
  const pending = await screen.findByRole("status", { busy: true });
  expect(pending).toHaveTextContent("Build Mac");
  list.resolve([liveAgent("atlas", "web", "done")]);
  const row = await findFastControl("button", "atlas");
  expect(row).toHaveAccessibleDescription("Ready · Build Mac · web");
  await status("atlas", "working");
  await waitFor(() => {
    expect(row).toHaveAccessibleDescription("Working · Build Mac · web");
  });
  expect(requests).toStrictEqual([{ type: "list" }]);
});

test("the Agent sidebar is one line until a session exists and keeps its size while the tab reads it again", async () => {
  const { id, setActive } = agentComputers([liveAgent("atlas", "web")]);
  setActive([]);
  await openAgentSidebar();
  await screen.findByText("No agent sessions");
  const resize = { name: "Resize agent sessions" };
  expect(screen.queryByRole("separator", resize)).toBeNull();
  setActive([id]);
  await findFastControl("button", "atlas");
  expect(screen.getByRole("separator", resize)).toBeInTheDocument();
  const visibility = context.mocks.browser.visibilityState("visible");
  visibility.changeTo("hidden");
  await waitFor(() => {
    expect(queryFastControl("button", "atlas")).toBeNull();
  });
  expect(screen.getByRole("separator", resize)).toBeInTheDocument();
  expect(screen.queryByText("No agent sessions")).toBeNull();
});

test("the Agent menu opens the correct computer for identically named sessions", async () => {
  const { other } = agentComputers(
    [liveAgent("build", "api")],
    [liveAgent("build", "web", "done")],
  );
  await openAgentSidebar();
  click(await findFastControl("button", "More options for build · Desk"));
  const menu = await screen.findByRole("menu");
  expect(menu).toHaveTextContent("Desk");
  expect(menu).toHaveTextContent("web");
  expect(menu).toHaveTextContent("Ready");
  const terminal = await findFastControl("menuitem", "Terminal", menu);
  expect(queryFastControl("menuitem", "Desktop", menu)).toBeInTheDocument();
  click(terminal);
  await waitFor(() => {
    const params = new URLSearchParams(location.search);
    expect(params.get("pnl_tool")).toBe("terminal");
    expect(params.get("pnl_deviceId")).toBe(other);
  });
});

test("the Agent menu respects the native Mac's local viewer permissions", async () => {
  const { id } = agentComputers([liveAgent("build", "api")]);
  macComputer({ deviceId: id, supportsLocalTerminal: true });
  await openAgentSidebar();
  click(await findFastControl("button", "More options for build · Build Mac"));
  const menu = await screen.findByRole("menu");
  await findFastControl("menuitem", "Terminal", menu);
  expect(queryFastControl("menuitem", "Desktop", menu)).toBeNull();
});

test("the Agent list treats a bridge dial timeout as disconnected and reports a rejected ticket on retry", async () => {
  const { id, setActive } = agentComputers([]);
  const { reports } = context.mocks.sentry();
  initSentry();
  let reason = "dial_timeout";
  const bridge = context.mocks.browser.webSocket((data, url) => {
    const request: unknown = JSON.parse(data);
    if (request && typeof request === "object" && "challenge" in request) {
      return JSON.stringify({
        hostId: id,
        nonce: crypto.randomUUID(),
        signature: "a".repeat(86),
      });
    }
    bridge.disconnect(url, { code: 4000, reason, wasClean: true });
    return null;
  });

  await openAgentSidebar("app.okou.ai");
  await screen.findByText("Not synced");
  expect(reports).toHaveLength(0);

  reason = "ticket_invalid";
  setActive([id]);
  await waitFor(() => {
    expect(reports).toMatchObject([
      { type: "exception", error: { code: "ticket_invalid" } },
    ]);
  });
});

test("a fresh host update restores a disconnected Agent list", async () => {
  const { id, setActive, disconnect } = agentComputers([
    liveAgent("build", "api"),
  ]);
  await openAgentSidebar();
  await findFastControl("button", "build");
  disconnect();
  await screen.findByText("Not synced");
  setActive([id]);
  await expect(findFastControl("button", "build")).resolves.toBeEnabled();
});

test("Agent sidebar installs on the selected computer and opens only the confirmed session name", async () => {
  const computer = crypto.randomUUID();
  mockDevice(computer, false, true);
  const session = liveAgent("atlas", "atlas", "idle");
  const launched = context.mocks.deferred<void>();
  const requests: unknown[] = [];
  let installed = false;
  let running = false;
  arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    async agentReply(request, publish) {
      function list() {
        return publish({
          type: "agents",
          agents: installed ? ["codex"] : [],
          canInstall: true,
          sessions: running ? [session] : [],
        });
      }
      if (request.type === "list") {
        await list();
      } else if (request.type === "install") {
        installed = true;
        await publish({
          type: "installResult",
          success: true,
          agents: ["codex"],
        });
      } else if (request.type === "start") {
        await launched.promise;
        running = true;
        await replyToAgent(request, publish);
        await list();
      } else {
        await replyToAgent(request, publish);
      }
    },
  });
  await openAgentSidebar();
  const editor = await findComposerEditor();
  await fill(editor, "Keep this draft");
  click(await findFastControl("button", "New agent session"));
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  await expect(
    within(dialog).findByRole("combobox", { name: "Computer" }),
  ).resolves.toHaveTextContent("Build Mac");
  click(await findFastControl("button", "Install Codex", dialog));
  const folder = await within(dialog).findByLabelText("Working folder");
  await fill(folder, "/projects/atlas");
  click(await findFastControl("button", "Start session", dialog));
  await waitFor(() => {
    expect(requests).toContainEqual({
      type: "start",
      agent: "codex",
      name: "atlas",
      cwd: "/projects/atlas",
    });
  });
  expect(new URLSearchParams(location.search).has("pnl_deviceId")).toBeFalsy();
  launched.resolve();
  await screen.findByLabelText("Terminal input");
  expect(new URLSearchParams(location.search).get("pnl_deviceId")).toBe(
    computer,
  );
  expect(new URLSearchParams(location.search).get("pnl_agentSession")).toBe(
    session.name,
  );
  expect(requests).toContainEqual({
    type: "attach",
    name: "atlas",
  });
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Keep this draft",
  );
});

test("Agent sidebar keeps the form when the confirmed name is missing from the catalog and waits for a fresh confirmation on retry", async () => {
  mockDevice(crypto.randomUUID(), false, true);
  const other = liveAgent("docs", "docs", "idle");
  arrangeDesktop({
    ids: [],
    requests: [],
    agent: true,
    async agentReply(request, publish) {
      const catalog = { type: "agents", agents: ["codex"] };
      if (request.type === "list") {
        await publish({ ...catalog, sessions: [] });
      } else if (request.type === "start" && "name" in request) {
        if (request.name === "atlas") {
          await replyToAgent(request, publish);
          await publish({
            ...catalog,
            sessions: [],
          });
          return;
        }
        // Another client claimed this name before the host processed our start.
        await publish({ ...catalog, sessions: [other] });
        await publish({ type: "unavailable" });
        await publish({ ...catalog, sessions: [other] });
      }
    },
  });
  await openAgentSidebar();
  const search = await screen.findByPlaceholderText("Search agent sessions");
  await fill(search, "notes");
  click(await findFastControl("button", "New agent session"));
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  const folder = await within(dialog).findByLabelText("Working folder");
  const start = await findFastControl("button", "Start session", dialog);
  await fill(folder, "/projects/atlas");
  click(start);
  await within(dialog).findByRole("alert");
  expect(folder).toHaveValue("/projects/atlas");
  expect(start).toBeEnabled();
  await fill(folder, "/projects/docs");
  click(start);
  await within(dialog).findByRole("alert");
  expect(folder).toHaveValue("/projects/docs");
  expect(search).toHaveValue("notes");
  expect(new URLSearchParams(location.search).has("pnl_deviceId")).toBeFalsy();
});

test("Agent sidebar isolates folders across computers and keeps a rejected launch editable", async () => {
  const id = crypto.randomUUID();
  const other = crypto.randomUUID();
  mockDevice(id, false, true, other);
  arrangeDesktop({
    ids: [],
    requests: [],
    agent: true,
    agentForHost(host) {
      return async (request, publish) => {
        if (request.type === "start") {
          await publish({ type: "unavailable" });
        }
        await publish({
          type: "agents",
          agents: [host === id ? "codex" : "claude"],
          sessions: [],
        });
      };
    },
  });
  await openAgentSidebar();
  click(await findFastControl("button", "New agent session"));
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  await fill(
    await within(dialog).findByLabelText("Working folder"),
    "/private/one",
  );
  const computer = await within(dialog).findByRole("combobox", {
    name: "Computer",
  });
  expect(computer).toHaveTextContent("Build Mac");
  click(computer);
  click(await screen.findByRole("option", { name: /Desk/ }));
  const folder = await within(dialog).findByLabelText("Working folder");
  expect(folder).toHaveValue("");
  expect(
    within(dialog).getByRole("radio", { name: /Claude Code/ }),
  ).toBeChecked();
  const start = await findFastControl("button", "Start session", dialog);
  expect(start).toBeDisabled();
  await fill(folder, "/projects/two");
  click(start);
  await within(dialog).findByRole("alert");
  expect(folder).toHaveValue("/projects/two");
  expect(start).toBeEnabled();
  click(await findFastControl("button", "Cancel", dialog));
  await findFastControl("button", "New agent session");
  expect(new URLSearchParams(location.search).get("sb_type")).toBe("devices");
});

test("Agent sidebar excludes ended sessions from session search", async () => {
  const id = crypto.randomUUID();
  mockDevice(id, false, true);
  const past = { ...liveAgent("auth-check", "atlas"), state: "ended" as const };
  arrangeDesktop({
    ids: [],
    requests: [],
    agent: true,
    async agentReply(_request, publish) {
      await publish({
        type: "agents",
        agents: ["codex"],
        sessions: [past, { ...past, name: "no-record", resumable: false }],
      });
    },
  });
  await openAgentSidebar();
  const search = await screen.findByPlaceholderText("Search agent sessions");
  await fill(search, "auth-check");
  await expect(
    screen.findByText("No matching agent sessions"),
  ).resolves.toBeInTheDocument();
});

test("Agent switches between filtered live sessions and retires only the device that lost its last session", async () => {
  const first = liveAgent("one", "private-source");
  const last = liveAgent("two", "private-source");
  const { requests, other, setActive, status } = agentComputers(
    [first, liveAgent("Skipped", "elsewhere"), last],
    [liveAgent("Review", "docs")],
  );
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  click(await findFastControl("button", "Device"));
  const tab = await findFastControl("button", "Device");
  expect(tab).toHaveAttribute("aria-keyshortcuts", "Alt+2");
  const search = await screen.findByPlaceholderText("Search agent sessions");
  await findFastControl("button", "Review");
  await fill(search, "private-source");
  expect(location.search).not.toContain("private-source");
  expect(queryFastControl("button", "Skipped")).toBeNull();
  const row = await findFastControl("button", "one");
  click(row);
  await waitFor(() => {
    expect(requests).toContainEqual({
      type: "attach",
      name: "one",
    });
  });
  const panel = await screen.findByTestId("chat-thread-sidebar-pane");
  await findFastControl("button", "one", panel);
  expect(row).toHaveAttribute("aria-current", "true");
  fireEvent.keyDown(document, {
    key: "ArrowDown",
    ctrlKey: true,
    shiftKey: true,
  });
  await waitFor(() => {
    expect(new URLSearchParams(location.search).get("pnl_agentSession")).toBe(
      last.name,
    );
  });
  fireEvent.keyDown(document, {
    key: "ArrowUp",
    ctrlKey: true,
    shiftKey: true,
  });
  await waitFor(() => {
    expect(new URLSearchParams(location.search).get("pnl_agentSession")).toBe(
      first.name,
    );
  });
  await status("one", "blocked");
  await waitFor(() => {
    expect(row).toHaveAccessibleDescription(
      "Needs input · Build Mac · private-source",
    );
  });
  await fill(search, "");
  setActive([other!]);
  await waitFor(() => {
    expect(row).not.toBeInTheDocument();
  });
  await findFastControl("button", "Review");
});

test("opening home-2 on the dashboard then in the sidebar keeps the same viewer", async () => {
  let active: string | undefined;
  const { id } = agentComputers(
    [liveAgent("home-2", "project", "done")],
    undefined,
    async (request, publish) => {
      if (request.type === "attach") {
        const id = crypto.randomUUID();
        active ??= id;
        await publish({
          type: "snapshot",
          id,
          name: "home-2",
          cols: 80,
          rows: 24,
        });
        await publish({
          type: "output",
          data: btoa(id === active ? "Build running" : "New screen"),
        });
      } else if (
        request.type === "input" &&
        "id" in request &&
        request.id === active &&
        "data" in request &&
        request.data === "status"
      ) {
        await publish({ type: "output", data: btoa("Build completed") });
      }
    },
  );
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage({
    context,
    path: `/?sb_type=devices&pnl_type=node&pnl_deviceId=${id}`,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  const panel = await screen.findByTestId("chat-thread-sidebar-pane");
  const row = await findFastControl("button", "home-2");
  click(await findFastControl("button", /home-2.*Ready/, panel));
  await within(panel).findByText("Build running");
  expect(row).toHaveAttribute("aria-current", "true");
  click(row);
  await findFastControl("button", "home-2", panel);
  expect(within(panel).getByText("Build running")).toBeInTheDocument();
  fireEvent.input(within(panel).getByLabelText("Terminal input"), {
    target: { value: "status" },
  });
  await within(panel).findByText("Build completed");
});

test("a missing session never selects another live name", async () => {
  const { id, requests, setActive } = agentComputers([liveAgent("one", "web")]);
  setActive([]);
  await setupPage({
    context,
    path: `/?pnl_type=node&pnl_tool=agent&pnl_deviceId=${id}&pnl_agentSession=missing`,
  });
  await screen.findByText(/Couldn.t open this agent session/);
  expect(requests).toStrictEqual([{ type: "list" }]);
});

test("the Agent sidebar waits for verification before subscribing to an active computer", async () => {
  const { requests } = agentComputers([liveAgent("one", "web")]);
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  context.mocks.api(nodeTunnelContract.authorizeStream, ({ respond }) => {
    return respond(403, {
      error: {
        code: "REVERIFICATION_REQUIRED",
        message: "Verify your identity to continue",
      },
    });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  click(await findFastControl("button", "Device"));
  await findFastControl("button", /Build Mac.*Verify identity/);
  expect(requests).toStrictEqual([]);
});

test.each(["pnl_deviceId", "pnl_connectionId"])(
  "an Agent link resolves by name and %s without a directory subscription",
  async (key) => {
    const session = liveAgent("two", "docs");
    const { id, requests, setActive } = agentComputers([session]);
    setActive([]);
    await setupPage({
      context,
      path: `/?pnl_type=node&pnl_tool=agent&${key}=${id}&pnl_agentSession=two`,
    });
    await findFastControl("button", /two/);
    expect(requests).toContainEqual({
      type: "attach",
      name: "two",
    });
  },
);

test.each([
  ["terminal", "terminal"],
  ["agent", "localAgent"],
  ["desktop", "desktop"],
] as const)(
  "%s window and layout actions wait for device discovery",
  async (type, key) => {
    const id = crypto.randomUUID();
    const gate = context.mocks.deferred<void>();
    context.mocks.browser.matchMedia((query) => {
      return query.includes("min-width");
    });
    mockDevice(id, false, true, undefined, gate.promise);
    try {
      await setupPage({
        context,
        path: "/?pnl_type=node&pnl_tool=" + type + "&pnl_deviceId=" + id,
        featureSwitches: {
          [FeatureSwitchKey.WorkspaceMode]: true,
        },
      });
      const popout = "Open in a new window";
      expect(queryFastControl("link", popout)).toBeNull();
      expect(queryFastControl("button", "Enter fullscreen")).toBeNull();
      gate.resolve();
      await expect(findFastControl("link", popout)).resolves.toHaveAttribute(
        "href",
        "/connectors?scope=remote-control&" + key + "=" + id,
      );
      expect(queryFastControl("button", "Close")).toBeNull();
      click(await findFastControl("button", "Enter fullscreen"));
      const exit = await findFastControl("button", "Exit fullscreen");
      fireEvent.keyDown(exit, { key: "Escape" });
      click(await findFastControl("button", "Toggle right panel"));
      expect(location.search).toContain("pnl_collapsed=1");
    } finally {
      if (!gate.settled()) {
        gate.resolve();
      }
    }
  },
);
test("Agent deep links stay on the dashboard without host capability", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, false);
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [], requests, agent: true });
  await setupPage({
    context,
    path: `/computers?scope=remote-control&pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}`,
  });
  await findFastControl("button", "Dashboard");
  expect(queryFastControl("tab", "Agent")).toBeNull();
  expect(queryFastControl("button", /Agent sessions/)).toBeNull();
  expect(requests).toStrictEqual([]);
});

test("Mac opens the selected Agent in a native window and detaches the panel", async () => {
  const deviceId = crypto.randomUUID();
  const { open, update } = macComputer({
    deviceId,
    supportsLocalTerminal: true,
  });
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [], requests, agent: true });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}&pnl_agentSession=two`,
  });
  await findFastControl("button", /two/);
  const panel = screen.getByRole("region", { name: "Build Mac" });
  await expect(
    findFastControl("link", "Open in a new window", panel),
  ).resolves.toHaveAttribute(
    "href",
    `/connectors?scope=remote-control&localAgent=${deviceId}&session=two`,
  );
  update({ supportsAgentViewer: true });
  click(await findFastControl("button", "Open in a new window", panel));
  expect(open).toHaveBeenCalledExactlyOnceWith("agent", deviceId, "two");
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(requests).toStrictEqual([
    { type: "list" },
    { type: "attach", name: "two" },
  ]);
});

test("the terminal menu keeps the dashboard's live agent sessions", async () => {
  mockDevice(crypto.randomUUID(), false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  arrangeDesktop({ ids: [crypto.randomUUID()], requests: [] });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  click(await findFastControl("link", /Build Mac/));
  await findFastControl("button", /one.*Needs input/);
  click(await findFastControl("button", "Terminal"));
  click(await findFastControl("button", "Build"));
  const session = await findFastControl("menuitem", /^one/);
  expect(session).toHaveTextContent("Needs input");
});

test("the dashboard lists agents without attaching and the breadcrumb switches the active session", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [], requests, agent: true });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  click(await findFastControl("link", /Build Mac/));
  const row = await findFastControl("button", /one.*Needs input/);
  expect(requests).toStrictEqual([{ type: "list" }]);
  click(row);
  const active = await findFastControl("button", "one");
  expect(screen.queryByText("Take control")).toBeNull();
  expect(requests).toContainEqual({ type: "attach", name: "one" });
  click(active);
  const current = await findFastControl("menuitem", /one/);
  expect(current).toHaveAttribute("title", "Codex · ~/code");
  expect(current).toHaveTextContent("Needs input");
  click(await findFastControl("menuitem", /two/));
  await findFastControl("button", /two/);
  expect(requests).toStrictEqual([
    { type: "list" },
    { type: "attach", name: "one" },
    { type: "attach", name: "two" },
  ]);
  expect(new URLSearchParams(location.search).get("pnl_agentSession")).toBe(
    "two",
  );
  click(await findFastControl("button", "Build Mac"));
  click(await findFastControl("button", /two.*Idle/));
  await findFastControl("button", /two/);
  expect(requests.at(-1)).toStrictEqual({ type: "attach", name: "two" });
  const panel = screen.getByRole("region", { name: "Build Mac" });
  await expect(
    findFastControl("link", "Open in a new window", panel),
  ).resolves.toHaveAttribute(
    "href",
    `/connectors?scope=remote-control&localAgent=${deviceId}&session=two`,
  );
  click(await findFastControl("button", "Enter fullscreen", panel));
  const before = location.href;
  const exit = await findFastControl("button", "Exit fullscreen", panel);
  fireEvent.keyDown(exit, { key: "Escape" });
  click(await findFastControl("button", "Enter fullscreen", panel));
  expect(location.href).toBe(before);
  expect(requests.at(-1)).toStrictEqual({ type: "attach", name: "two" });
  click(await findFastControl("button", "New", panel));
  const create = await findFastControl("menuitem", "New agent session");
  expect(document.fullscreenElement).toBeFalsy();
  click(create);
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  fireEvent.change(within(dialog).getByLabelText(/Session name/), {
    target: { value: "bug-fix" },
  });
  click(within(dialog).getByText("Start session"));
  await waitFor(() => {
    expect(requests).toContainEqual({
      type: "start",
      agent: "codex",
      name: "bug-fix",
      cwd: "~",
    });
  });
});

test("a new session browses the current computer and uses the selected folder name when blank", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const homePath = "/Users/dev";
  const workspace = homePath + "/workspace";
  const repo = { name: "okou", path: workspace + "/okou" };
  const local = { ...project("Build"), deviceId, path: workspace };
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [local],
      latestEventId: null,
      latestSeqId: 0,
    });
  });
  arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    fs({ path, query }) {
      const cwd = query.get("path");
      if (path !== "/v1/fs/list" || (cwd !== workspace && cwd !== repo.path)) {
        throw new Error("Unexpected folder request");
      }
      return {
        status: 200,
        body: {
          path: cwd,
          homePath,
          parentPath: cwd === workspace ? homePath : workspace,
          directories: cwd === workspace ? [repo] : [],
          truncated: false,
        },
      };
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}&pnl_projectId=${local.id}`,
  });
  await findFastControl("button", /one/);
  const panel = screen.getByRole("region", { name: "Build Mac" });
  click(await findFastControl("button", "Enter fullscreen", panel));
  await chooseDeviceTool("New", "New agent session");
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  const name = within(dialog).getByLabelText(/Session name/);
  const folder = within(dialog).getByLabelText("Working folder");
  expect(folder).toHaveValue(workspace);
  expect(name).toHaveAttribute("placeholder", "workspace");
  click(await findFastControl("button", "Select folder", dialog));
  const picker = await screen.findByRole("dialog", { name: "Select folder" });
  click(await findFastControl("button", "okou", picker));
  click(await findFastControl("button", "Select “okou”", picker));
  expect(folder).toHaveValue(repo.path);
  expect(name).toHaveValue("");
  expect(name).toHaveAttribute("placeholder", "okou");
  click(await findFastControl("button", "Select folder", dialog));
  const reopened = await screen.findByRole("dialog", { name: "Select folder" });
  click(await findFastControl("button", "workspace", reopened));
  await findFastControl("button", "okou", reopened);
  click(await findFastControl("button", "Cancel", reopened));
  expect(folder).toHaveValue(repo.path);
  click(within(dialog).getByText("Start session"));
  click(await findFastControl("button", "Exit fullscreen", panel));
  await findFastControl("button", /okou/);
  expect(requests).toContainEqual({
    type: "start",
    agent: "codex",
    name: "okou",
    cwd: repo.path,
  });
});

test("a blank session name skips ended and live names on the device", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
  arrangeDesktop({
    ids: [],
    requests: [],
    agent: true,
    onStream: stream.resolve,
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}`,
  });
  await chooseDeviceTool("New", "New agent session");
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  const name = within(dialog).getByLabelText(/Session name/);
  const folder = within(dialog).getByLabelText("Working folder");
  const publish = await stream.promise;
  const catalog = agentCatalog("idle");
  const home = {
    name: "home",
    agent: "codex",
    cwd: "~",
    state: "ended",
    resumable: true,
  };
  const longName = "a".repeat(32);
  catalog.sessions.push(
    home,
    { ...home, name: "home-2", agent: "claude", state: "idle" },
    { ...home, name: longName, cwd: `~/${longName}` },
  );
  await publish(catalog);
  await waitFor(() => {
    expect(name).toHaveAttribute("placeholder", "home-3");
  });
  await fill(folder, `~/${longName}`);
  expect(name).toHaveAttribute("placeholder", `${"a".repeat(30)}-2`);
  await fill(folder, "~");
  click(within(dialog).getByText("Start session"));
  await findFastControl("button", "home-3");
});

test("installing an agent preselects it and leaves authentication to the session", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const install = context.mocks.deferred<void>();
  arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        await publish({
          type: "agents",
          canInstall: true,
          agents: [],
          sessions: [
            {
              name: "home",
              agent: "codex",
              cwd: "~",
              state: "ended",
              resumable: true,
            },
          ],
        });
      } else if (request.type === "install") {
        await install.promise;
        await publish({
          type: "installResult",
          success: true,
          agents: ["codex", "claude"],
        });
      } else {
        await replyToAgent(request, publish);
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?localAgent=${deviceId}`,
  });
  const installClaude = await findFastControl("button", "Install Claude Code");
  click(installClaude);
  await expect(screen.findByText("Installing…")).resolves.toBeInTheDocument();
  expect(installClaude).toHaveAttribute("aria-busy", "true");
  install.resolve();
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  expect(
    within(dialog).getByRole("radio", { name: /Claude Code/ }),
  ).toBeChecked();
  click(within(dialog).getByText("Start session"));
  await screen.findByLabelText("Terminal input");
  expect(requests).toStrictEqual([
    { type: "list" },
    { type: "install", agent: "claude" },
    { type: "start", agent: "claude", name: "home-2", cwd: "~" },
  ]);
});

test("a failed installation can be retried or discovered after installing outside Okou", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  let installed = false;
  arrangeDesktop({
    ids: [],
    requests: [],
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        await publish({
          type: "agents",
          canInstall: true,
          agents: installed ? ["antigravity"] : [],
          sessions: [],
        });
      } else if (request.type === "install") {
        await publish({ type: "installResult", success: false, agents: [] });
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}`,
  });
  const installAgent = await findFastControl("button", "Install Antigravity");
  click(installAgent);
  await expect(
    screen.findByText("Installation failed"),
  ).resolves.toBeInTheDocument();
  await expect(findFastControl("button", "Retry")).resolves.toBeEnabled();
  installed = true;
  const check = await findFastControl("button", "Check again");
  click(check);
  const create = await findFastControl("button", "New agent session");
  click(create);
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  expect(
    within(dialog).getByRole("radio", { name: /Antigravity/ }),
  ).toBeChecked();
});

test("Check again disappears when the last missing agent is discovered", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const agents = ["codex", "claude"];
  arrangeDesktop({
    ids: [],
    requests: [],
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        await publish({
          type: "agents",
          canInstall: true,
          agents,
          sessions: [],
        });
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}`,
  });
  const check = await findFastControl("button", "Check again");
  agents.push("antigravity");
  click(check);
  await waitFor(() => {
    expect(screen.getAllByText("New agent session")).toHaveLength(3);
  });
  expect(queryFastControl("button", "Check again")).toBeNull();
});

test("rechecking agents requires a new choice if the selected CLI disappears", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const refresh = context.mocks.deferred<void>();
  const requests: unknown[] = [];
  let rechecking = false;
  arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        if (rechecking) {
          await refresh.promise;
        }
        await publish({
          type: "agents",
          canInstall: true,
          agents: rechecking ? ["codex"] : ["claude"],
          sessions: [],
        });
      } else {
        await replyToAgent(request, publish);
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}`,
  });
  const check = await findFastControl("button", "Check again");
  rechecking = true;
  click(check);
  const create = await findFastControl("button", "New agent session");
  click(create);
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  const claude = within(dialog).getByRole("radio", { name: /Claude Code/ });
  const start = within(dialog).getByText("Start session");
  expect(claude).toBeChecked();
  refresh.resolve();
  await waitFor(() => {
    expect(start).toBeDisabled();
  });
  const codex = within(dialog).getByRole("radio", { name: /Codex/ });
  click(codex);
  expect(codex).toBeChecked();
  expect(start).toBeEnabled();
  click(start);
  await screen.findByLabelText("Terminal input");
  expect(requests).toContainEqual({
    type: "start",
    name: "home",
    agent: "codex",
    cwd: "~",
  });
});

test("device panel Local agents shows coding agents alongside ended sessions and installs inline from a locked New session dialog", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const agents: string[] = ["claude"];
  const ended = {
    name: "home",
    agent: "claude",
    cwd: "~",
    state: "ended",
    resumable: true,
  };
  arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        await publish({
          type: "agents",
          canInstall: true,
          agents,
          sessions: [ended],
        });
      } else if (
        request.type === "install" &&
        "agent" in request &&
        typeof request.agent === "string"
      ) {
        agents.push(request.agent);
        await publish({
          type: "installResult",
          success: true,
          agents,
        });
      } else {
        await replyToAgent(request, publish);
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_deviceId=${deviceId}`,
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await findFastControl("button", "New agent session", panel);
  click(await findFastControl("button", "View all", panel));
  await within(panel).findByText("Ended agent sessions (1)");
  await findFastControl("button", "Install Codex", panel);
  await chooseDeviceTool("New", "New agent session");
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  expect(
    within(dialog).queryByRole("combobox", { name: "Computer" }),
  ).toBeNull();
  expect(within(dialog).getByText("Build Mac")).toBeInTheDocument();
  const folder = within(dialog).getByLabelText("Working folder");
  await fill(folder, "/projects/demo");
  click(await findFastControl("button", "Install Codex", dialog));
  await waitFor(() => {
    expect(within(dialog).getByRole("radio", { name: /Codex/ })).toBeChecked();
  });
  expect(folder).toHaveValue("/projects/demo");
  click(await findFastControl("button", "Start session", dialog));
  await screen.findByLabelText("Terminal input");
  expect(requests).toContainEqual({
    type: "start",
    agent: "codex",
    name: "demo",
    cwd: "/projects/demo",
  });
});

test.each([true, false])(
  "duplicate agent session name shows illustration, reason, and reopens launcher with draft preserved (explicit reason %s)",
  async (explicitReason) => {
    const deviceId = crypto.randomUUID();
    mockDevice(deviceId, false, true);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const requests: unknown[] = [];
    const endedBook = {
      name: "book",
      agent: "codex" as const,
      cwd: "/Users/pw/book",
      state: "ended" as const,
      resumable: true,
    };
    const { disconnected } = arrangeDesktop({
      ids: [],
      requests,
      agent: true,
      async agentReply(request, publish) {
        if (request.type === "list") {
          await publish({
            type: "agents",
            canInstall: true,
            agents: ["codex", "claude"],
            sessions: [endedBook],
          });
          return;
        }
        if (request.type === "start" && "name" in request) {
          if (request.name === "book") {
            await publish(
              explicitReason
                ? { type: "unavailable", reason: "alreadyExists" }
                : { type: "unavailable" },
            );
            await publish({
              type: "agents",
              canInstall: true,
              agents: ["codex", "claude"],
              sessions: [endedBook],
            });
            return;
          }
          await replyToAgent(request, publish);
          await publish({
            type: "agents",
            canInstall: true,
            agents: ["codex", "claude"],
            sessions: [
              endedBook,
              {
                name: String(request.name),
                agent: "claude",
                cwd: "/Users/pw/book",
                state: "idle",
                resumable: true,
              },
            ],
          });
        }
      },
    });
    await setupPage({
      context,
      path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}`,
    });
    const panel = await screen.findByRole("region", { name: "Build Mac" });
    await within(panel).findByText("Ended agent sessions (1)");
    click(await findFastControl("button", "New agent session", panel));
    const dialog = await screen.findByRole("dialog", {
      name: "New agent session",
    });
    click(within(dialog).getByRole("radio", { name: /Claude Code/ }));
    await fill(
      within(dialog).getByLabelText("Working folder"),
      "/Users/pw/book",
    );
    const nameInput = within(dialog).getByLabelText(/^Session name/);
    expect(nameInput).toHaveAttribute("placeholder", "book-2");
    await fill(nameInput, "book");
    click(await findFastControl("button", "Start session", dialog));

    await within(panel).findByText(
      "A session named “book” already exists on this computer.",
    );
    expect(panel.querySelector("img")).toHaveAttribute(
      "src",
      productIllustration("agent-session-unavailable", "light").src,
    );
    expect(queryFastControl("button", "Reconnect", panel)).toBeNull();
    click(await findFastControl("button", "Choose another name", panel));

    const reopened = await screen.findByRole("dialog", {
      name: "New agent session",
    });
    expect(
      within(reopened).getByRole("radio", { name: /Claude Code/ }),
    ).toBeChecked();
    expect(within(reopened).getByLabelText("Working folder")).toHaveValue(
      "/Users/pw/book",
    );
    const reopenedName = within(reopened).getByLabelText(/^Session name/);
    expect(reopenedName).toHaveValue("");
    expect(reopenedName).toHaveAttribute("placeholder", "book-2");
    expect(reopenedName).toHaveFocus();
    click(await findFastControl("button", "Start session", reopened));
    await screen.findByLabelText("Terminal input");
    expect(disconnected.size).toBe(0);
    expect(requests).toContainEqual({
      type: "start",
      agent: "claude",
      name: "book-2",
      cwd: "/Users/pw/book",
    });
  },
);

test("generic launch failure does not misreport alreadyExists when refreshed catalog includes the name", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        await publish({
          type: "agents",
          canInstall: true,
          agents: ["codex"],
          sessions: [],
        });
        return;
      }
      if (request.type === "start" && "name" in request) {
        await publish({ type: "unavailable" });
        await publish({
          type: "agents",
          canInstall: true,
          agents: ["codex"],
          sessions: [
            {
              name: String(request.name),
              agent: "codex",
              cwd: "/Users/pw/work",
              state: "ended",
              resumable: true,
            },
          ],
        });
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}`,
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  click(await findFastControl("button", "New agent session", panel));
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  await fill(within(dialog).getByLabelText("Working folder"), "/Users/pw/work");
  await fill(within(dialog).getByLabelText(/^Session name/), "sea-cdx-home");
  click(await findFastControl("button", "Start session", dialog));

  await within(panel).findByText(
    "Couldn’t open the agent session. Check the computer, session name and folder.",
  );
  expect(
    within(panel).queryByText(
      "A session named “sea-cdx-home” already exists on this computer.",
    ),
  ).toBeNull();
  const editButton = await findFastControl("button", "Edit session", panel);
  expect(editButton).toBeInTheDocument();
});

test("unavailable agent session Back to Agent sessions returns to list without reconnecting stream", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const { disconnected, disconnect } = arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        await publish({
          type: "agents",
          canInstall: true,
          agents: ["codex"],
          sessions: [
            {
              name: "book",
              agent: "codex",
              cwd: "/Users/pw/book",
              state: "ended",
              resumable: true,
            },
          ],
        });
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}&pnl_agentSession=missing`,
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await within(panel).findByText(
    "Couldn’t open this agent session. Check its status in Agent sessions before trying again.",
  );
  expect(panel.querySelector("img")).toHaveAttribute(
    "src",
    productIllustration("agent-session-unavailable", "light").src,
  );
  click(await findFastControl("button", "Back to Agent sessions", panel));
  await within(panel).findByText("Ended agent sessions (1)");
  expect(disconnected.size).toBe(0);
  expect(requests).toStrictEqual([{ type: "list" }]);

  disconnect();
  await findFastControl("button", "Reconnect", panel);
  expect(panel.querySelector("img")).toHaveAttribute(
    "src",
    productIllustration("device-offline", "light").src,
  );
});

test("device panel with zero installed CLIs and ended sessions shows Set up agent on Dashboard and keeps New session enabled", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const ended = {
    name: "home",
    agent: "codex",
    cwd: "~",
    state: "ended",
    resumable: true,
  };
  arrangeDesktop({
    ids: [],
    requests: [],
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        await publish({
          type: "agents",
          canInstall: true,
          agents: [],
          sessions: [ended],
        });
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_deviceId=${deviceId}`,
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await within(panel).findByText("No coding agents installed");
  click(await findFastControl("button", "Set up agent", panel));
  await within(panel).findByText("Ended agent sessions (1)");
  await findFastControl("button", "Install Codex", panel);
  await chooseDeviceTool("New", "New agent session");
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  await expect(
    findFastControl("button", "Start session", dialog),
  ).resolves.toBeDisabled();
  await findFastControl("button", "Install Claude Code", dialog);
  expect(
    within(dialog).getByText("Install a coding agent to get started"),
  ).toBeInTheDocument();
});

test("Agent sidebar New session with zero computers shows product highlights and Connect device CTA", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  click(await findFastControl("button", "Device"));
  click(await findFastControl("button", "New agent session"));
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  await within(dialog).findByText("Run coding agents on your computer");
  expect(within(dialog).getByText("One MCP, 6,000+ apps")).toBeInTheDocument();
  expect(dialog.querySelector("img")).toHaveAttribute(
    "src",
    productIllustration("agent-no-computer", "light").src,
  );
  click(await findFastControl("button", "Connect device", dialog));
  await screen.findByRole("dialog", { name: "Connect device" });
});

test("Agent sidebar New session preselects the computer open in the device panel", async () => {
  const first = crypto.randomUUID();
  const second = crypto.randomUUID();
  mockDevice(first, false, true, second);
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  arrangeDesktop({
    ids: [],
    requests: [],
    agent: true,
    agentForHost() {
      return async (_request, publish) => {
        await publish({
          type: "agents",
          canInstall: true,
          agents: ["claude"],
          sessions: [],
        });
      };
    },
  });
  await setupPage({
    context,
    path: `/?pnl_type=node&pnl_deviceId=${second}`,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  click(await findFastControl("button", "Device"));
  click(await findFastControl("button", "New agent session"));
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  await expect(
    within(dialog).findByRole("combobox", { name: "Computer" }),
  ).resolves.toHaveTextContent("Desk");
});

test("older nodes can rediscover a manual installation without sending install requests", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const agents: string[] = [];
  arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    async agentReply(request, publish) {
      if (request.type === "list") {
        await publish({ type: "agents", agents, sessions: [] });
      } else {
        await replyToAgent(request, publish);
      }
    },
  });
  await setupPage({
    context,
    path: `/computers?localAgent=${deviceId}`,
  });
  const check = await findFastControl("button", "Check again");
  expect(queryFastControl("button", "Install Codex")).toBeNull();
  agents.push("codex");
  click(check);
  const create = await screen.findByText("New agent session");
  click(create);
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  click(within(dialog).getByText("Start session"));
  await screen.findByLabelText("Terminal input");
  expect(requests).toStrictEqual([
    { type: "list" },
    { type: "list" },
    { type: "start", agent: "codex", name: "home", cwd: "~" },
  ]);
});

test("the standalone session name follows the working folder until the user supplies one", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [], requests, agent: true });
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&localAgent=${deviceId}`,
  });
  click(await findFastControl("button", "New agent session"));
  const dialog = await screen.findByRole("dialog", {
    name: "New agent session",
  });
  const name = within(dialog).getByLabelText(/Session name/);
  const folder = within(dialog).getByLabelText("Working folder");
  expect(name).toHaveAttribute("placeholder", "home");
  await fill(folder, "~/My Project/");
  expect(name).toHaveAttribute("placeholder", "my-project");
  await fill(folder, "~/t1");
  expect(name).toHaveAttribute("placeholder", "session-t1");
  await fill(folder, "~/t1b");
  expect(name).toHaveAttribute("placeholder", "session-t1b");
  await fill(folder, "~/t3po");
  expect(name).toHaveAttribute("placeholder", "t3po");
  await fill(name, "review");
  await fill(folder, "~/review-branch");
  expect(name).toHaveValue("review");
  click(within(dialog).getByText("Start session"));
  await waitFor(() => {
    expect(requests).toContainEqual({
      type: "start",
      agent: "codex",
      name: "review",
      cwd: "~/review-branch",
    });
  });
});

test("an expired Agent link does not attach the keyboard to a different live session", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [], requests, agent: true });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}&pnl_agentSession=missing`,
  });
  await screen.findByText(/Couldn.t open this agent session/);
  expect(requests).toStrictEqual([{ type: "list" }]);
  click(await findFastControl("button", "Agent sessions"));
  click(await findFastControl("menuitem", /two/));
  await findFastControl("button", /two/);
  navigatePanel(
    `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}&pnl_agentSession=missing`,
  );
  await screen.findByText(/Couldn.t open this agent session/);
  expect(requests).toStrictEqual([
    { type: "list" },
    { type: "attach", name: "two" },
  ]);
});

function navigatePanel(path: string) {
  act(() => {
    window.history.pushState(null, "", path);
    window.dispatchEvent(new PopStateEvent("popstate"));
  });
}

test("an unnamed Agent link disarms the old keyboard until the user selects a session", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const release = context.mocks.deferred<void>();
  arrangeDesktop({
    ids: [],
    requests,
    agent: true,
    beforeAttach: vi
      .fn<NonNullable<TerminalPeer["beforeAttach"]>>()
      .mockResolvedValueOnce("snapshot")
      .mockImplementationOnce(async () => {
        await release.promise;
        return "snapshot";
      }),
  });
  const path = `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}`;
  await setupPage({
    context,
    path: path + "&pnl_agentSession=two",
  });
  await findFastControl("button", /two/);
  const keyboard = screen.getByLabelText("Terminal input");
  navigatePanel(path);
  fireEvent.input(keyboard, { target: { value: "stale" } });
  expect(
    new URLSearchParams(location.search).has("pnl_agentSession"),
  ).toBeFalsy();
  click(await findFastControl("button", /one.*Needs input/));
  release.resolve();
  await findFastControl("button", "one");
  expect(new URLSearchParams(location.search).get("pnl_agentSession")).toBe(
    "one",
  );
  const current = screen.getByLabelText("Terminal input");
  await waitFor(() => {
    expect(current).toHaveFocus();
  });
  fireEvent.input(current, { target: { value: "fresh" } });
  await waitFor(() => {
    expect(requests).toContainEqual(
      expect.objectContaining({ type: "input", data: "fresh" }),
    );
  });
  expect(requests).toStrictEqual([
    { type: "list" },
    { type: "attach", name: "two" },
    { type: "attach", name: "one" },
    { type: "input", id: expect.any(String), data: "fresh" },
  ]);
});

test("a session that becomes live can be opened from the Agent menu at the same URL", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [], requests, agent: true, onStream: stream.resolve });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}&pnl_agentSession=branch`,
  });
  await screen.findByText(/Couldn.t open this agent session/);
  const publish = await stream.promise;
  await publish({
    type: "agentSessions",
    sessions: Array.from({ length: 300 }, (_, i) => {
      return {
        name: "past-" + i,
        agent: "claude",
        cwd: "~/code",
        state: "ended",
        resumable: true,
      };
    }),
  });
  await publish({
    type: "agents",
    agents: ["claude"],
    sessions: [
      {
        name: "branch",
        agent: "claude",
        state: "idle",
        cwd: "~/live",
        resumable: true,
      },
    ],
  });
  click(await findFastControl("button", "Ended agent sessions"));
  await screen.findByText("300");
  click(await findFastControl("button", "Agent sessions"));
  click(await findFastControl("menuitem", /branch/));
  await findFastControl("button", /branch/);
  expect(requests).toStrictEqual([
    { type: "list" },
    { type: "attach", name: "branch" },
  ]);
});

test("terminal navigation can select a valid shell after an unavailable one", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const ids = [crypto.randomUUID(), crypto.randomUUID()];
  const missing = crypto.randomUUID();
  const requests: unknown[] = [];
  arrangeDesktop({
    ids,
    requests,
    beforeAttach: vi
      .fn<NonNullable<TerminalPeer["beforeAttach"]>>()
      .mockResolvedValue("snapshot")
      .mockResolvedValueOnce("unavailable"),
  });
  const path = `/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=${deviceId}&pnl_sessionId=`;
  await setupPage({ context, path: path + missing });
  await screen.findByText(/Cannot open this terminal/);
  navigatePanel(path + ids[1]);
  await findFastControl("button", "Logs");
  expect(requests).toStrictEqual([
    { type: "attach", id: missing },
    { type: "attach", id: ids[1] },
  ]);
});

test.each([
  ["agent", "snapshot"],
  ["terminal", "snapshot"],
  ["agent", "unavailable"],
  ["terminal", "unavailable"],
] as const)(
  "a late %s %s cannot replace a newer history selection",
  async (tab, reply) => {
    const deviceId = crypto.randomUUID();
    const agent = tab === "agent";
    mockDevice(deviceId, false, agent);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const first = agent ? "one" : crypto.randomUUID();
    const next = agent ? "two" : crypto.randomUUID();
    const key = agent ? "pnl_agentSession" : "pnl_sessionId";
    const path = (value: string) => {
      return `/computers?pnl_type=node&pnl_tool=${tab}&pnl_deviceId=${deviceId}&${key}=${value}`;
    };
    const attaching = context.mocks.deferred<void>();
    const release = context.mocks.deferred<void>();
    const requests: unknown[] = [];
    arrangeDesktop({
      ids: [first, next],
      requests,
      agent,
      beforeAttach: vi
        .fn<NonNullable<TerminalPeer["beforeAttach"]>>()
        .mockResolvedValue("snapshot")
        .mockImplementationOnce(async () => {
          attaching.resolve();
          await release.promise;
          return reply;
        }),
    });
    await setupPage({
      context,
      path: path(first),
    });
    await attaching.promise;
    navigatePanel(path(next));
    release.resolve();
    await expect(
      findFastControl("button", agent ? "two" : "Logs"),
    ).resolves.toHaveAttribute("aria-haspopup", "menu");
    expect(new URLSearchParams(location.search).get(key)).toBe(next);
    expect(requests).toStrictEqual(
      agent
        ? [
            { type: "list" },
            { type: "attach", name: first },
            { type: "attach", name: next },
          ]
        : [
            { type: "attach", id: first },
            { type: "attach", id: next },
          ],
    );
  },
);

test.each(["catalog", "detach"] as const)(
  "exiting an agent offers a new session when %s arrives first",
  async (first) => {
    const deviceId = crypto.randomUUID();
    mockDevice(deviceId, false, true);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
    arrangeDesktop({
      ids: [],
      requests: [],
      agent: true,
      onStream: stream.resolve,
      async agentReply(request, publish) {
        if (request.type === "list") {
          await publish(agentCatalog("idle"));
          return;
        }
        await replyToAgent(request, publish);
      },
    });
    await setupPage({
      context,
      path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}&pnl_agentSession=two`,
    });
    await findFastControl("button", /two/);
    const publish = await stream.promise;
    const catalog = agentCatalog("ended");
    const detach = { type: "detached" };
    await publish(first === "catalog" ? catalog : detach);
    await publish(first === "catalog" ? detach : catalog);
    await findFastControl("button", /one.*Needs input/);
    await chooseDeviceTool("New", "New agent session");
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText(/Session name/), {
      target: { value: "next" },
    });
    click(within(dialog).getByText("Start session"));
    await findFastControl("button", "next");
    expect(new URLSearchParams(location.search).get("pnl_agentSession")).toBe(
      "next",
    );
  },
);

test("a shared agent detaches while its end confirmation is open", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, true);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [], requests, agent: true, onStream: stream.resolve });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=agent&pnl_deviceId=${deviceId}&pnl_agentSession=two`,
  });
  const active = await findFastControl("button", /two/);
  const publish = await stream.promise;
  click(active);
  const current = await findFastControl("menuitem", /two/);
  expect(current).toHaveTextContent("Idle");
  await publish({ type: "agentStatus", name: "two", state: "blocked" });
  await within(current).findByText("Needs input");
  click(await findFastControl("button", "End agent session"));
  const dialog = await screen.findByRole("dialog");
  expect(dialog).toHaveTextContent("End two");
  await publish({ type: "detached" });
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  await screen.findByText(/Couldn.t open this agent session/);
  expect(
    new URLSearchParams(location.search).has("pnl_agentSession"),
  ).toBeFalsy();
  expect(requests).toStrictEqual([
    { type: "list" },
    { type: "attach", name: "two" },
  ]);
});

function installTerminalStyles() {
  const sheet = document.createElement("style");
  // happy-dom has no native window controls or CSS max() evaluator.
  sheet.textContent = terminalStyles
    .replaceAll(/max\(1rem,\s*env\(titlebar-area-x,[^)]+\)\)/gu, "86px")
    .replaceAll(/env\(titlebar-area-height,[^)]+\)/gu, "46px")
    .replaceAll(/env\(safe-area-inset-\w+,[^)]+\)/gu, "0px");
  document.head.append(sheet);
  context.signal.addEventListener(
    "abort",
    () => {
      sheet.remove();
    },
    { once: true },
  );
}

test("the fullscreen computer panel clears the Mac window controls until restored", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  macComputer();
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_deviceId=${deviceId}`,
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  const expand = await findFastControl("button", "Enter fullscreen", panel);
  const topOffset = () => {
    return getComputedStyle(panel).paddingTop || "0px";
  };
  const headerLeftInset = () => {
    const header = panel.querySelector<HTMLElement>(
      '[data-slot="panel-header"]',
    );
    expect(header).not.toBeNull();
    return getComputedStyle(header!).paddingLeft || "0px";
  };
  installTerminalStyles();
  document.documentElement.dataset.macTitlebar = "";
  try {
    expect(topOffset()).toBe("0px");
    expect(panel).not.toHaveAttribute("data-panel-fullscreen");
    click(expand);
    const restore = await findFastControl("button", "Exit fullscreen", panel);
    expect(panel).toHaveAttribute("data-panel-fullscreen");
    expect(topOffset()).toBe("0px");
    expect(headerLeftInset()).toBe("86px");
    click(restore);
    await findFastControl("button", "Enter fullscreen", panel);
    expect(panel).not.toHaveAttribute("data-panel-fullscreen");
    expect(topOffset()).toBe("0px");
  } finally {
    delete document.documentElement.dataset.macTitlebar;
  }
});

test.each([
  [
    "agent",
    "light",
    "deep-lagoon",
    { backgroundColor: "#f4fbf9", color: "#183b37" },
  ],
  [
    "terminal",
    "dark",
    "cotton-sky",
    { backgroundColor: "#252331", color: "#e1dcf3" },
  ],
] as const)(
  "the %s panel centers the unscaled %s %s canvas on matching margins",
  async (tab, theme, colorTheme, { backgroundColor, color }) => {
    context.mocks.data.userPreferences({ theme, colorTheme });
    const deviceId = crypto.randomUUID();
    const agent = tab === "agent";
    mockDevice(deviceId, false, agent);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    arrangeDesktop({ ids: [crypto.randomUUID()], requests: [], agent });
    await setupPage({
      context,
      path: `/computers?pnl_type=node&pnl_tool=${tab}&pnl_deviceId=${deviceId}${agent ? "&pnl_agentSession=one" : ""}`,
    });
    const keyboard = await screen.findByLabelText("Terminal input");
    const surface = keyboard.parentElement!;
    const canvas = surface.querySelector("canvas")!;
    installTerminalStyles();

    expect(surface).toHaveStyle({
      display: "flex",
      backgroundColor,
      paddingBlock: "8px",
    });
    expect(canvas).toHaveStyle({
      backgroundColor,
      color,
      margin: "auto",
      flex: "none",
    });
  },
);

test.each(["terminal", "agent"])(
  "the open %s keeps its output and accepts input after palette and system appearance changes",
  async (tab) => {
    const media = context.mocks.browser.matchMedia(false);
    context.mocks.data.userPreferences({
      theme: "system",
      colorTheme: "default",
    });
    const deviceId = crypto.randomUUID();
    const agent = tab === "agent";
    mockDevice(deviceId, false, agent);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
    const requests: unknown[] = [];
    arrangeDesktop({
      ids: [crypto.randomUUID()],
      requests,
      agent,
      onStream: stream.resolve,
    });
    await setupPage({
      context,
      path: `/computers?pnl_type=node&pnl_tool=${tab}&pnl_deviceId=${deviceId}&settings=preference${agent ? "&pnl_agentSession=one" : ""}`,
    });
    await screen.findByLabelText("Terminal input");
    const publish = await stream.promise;
    await publish({ type: "output", data: btoa("working tree clean") });
    await expect(screen.findByText("working tree clean")).resolves.toHaveStyle({
      backgroundColor: "#fcfaf7",
    });
    const settings = await screen.findByRole("dialog", { name: "Settings" });
    click(await findFastControl("button", "Golden hour", settings));
    await waitFor(() => {
      expect(screen.getByText("working tree clean")).toHaveStyle({
        backgroundColor: "#fbf1d7",
        color: "#3c3836",
      });
    });
    click(await findFastControl("button", "Close", settings));
    await waitFor(() => {
      expect(settings).not.toBeInTheDocument();
    });
    media.setMatches((query) => {
      return query === "(prefers-color-scheme: dark)";
    });
    expect(screen.getByText("working tree clean")).toHaveStyle({
      backgroundColor: "#292521",
      color: "#ebdbb2",
    });
    const keyboard = screen.getByLabelText("Terminal input");
    expect(keyboard.parentElement).toHaveStyle({ backgroundColor: "#292521" });
    keyboard.focus();
    fireEvent.input(keyboard, { target: { value: "pwd" } });
    await waitFor(() => {
      expect(requests).toContainEqual(
        expect.objectContaining({ type: "input", data: "pwd" }),
      );
    });
  },
);

test("a reattached terminal copies all selected URL rows without hard line breaks", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  const clipboard = context.mocks.browser.clipboardWriteText();
  const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
  arrangeDesktop({
    ids: [crypto.randomUUID()],
    requests: [],
    onStream: stream.resolve,
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=${deviceId}`,
  });
  await screen.findByLabelText("Terminal input");
  const publish = await stream.promise;
  const rows = [
    "https://login.example.test/auth?state=".padEnd(80, "a"),
    "b".repeat(80),
    "end",
  ];
  await publish({ type: "output", data: btoa(rows.join("\n")) });
  const printed = await screen.findByText(rows.join(" "));
  window.getSelection()?.selectAllChildren(printed);
  fireEvent.keyDown(screen.getByLabelText("Terminal input"), {
    key: "c",
    metaKey: true,
  });
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([rows.join("")]);
  });
});

test.each(["agent", "terminal"])(
  "the %s panel opens HTTP links directly and rejects unsafe terminal links",
  async (tab) => {
    const deviceId = crypto.randomUUID();
    const agent = tab === "agent";
    mockDevice(deviceId, false, agent);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const opened = context.mocks.browser.open();
    const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
    arrangeDesktop({
      ids: [crypto.randomUUID()],
      requests: [],
      agent,
      onStream: stream.resolve,
    });
    await setupPage({
      context,
      path: `/computers?pnl_type=node&pnl_tool=${tab}&pnl_deviceId=${deviceId}${agent ? "&pnl_agentSession=one" : ""}`,
    });
    await screen.findByLabelText("Terminal input");
    const publish = await stream.promise;
    const url =
      "https://login.example.test/auth?redirect_uri=https%3A%2F%2Fexample.test&state=" +
      "abc_".repeat(90);
    await publish({
      type: "output",
      data: btoa(`\x1b]8;;${url}\x07Click here to authenticate\x1b]8;;\x07`),
    });
    const label = await screen.findByText("Click here to authenticate");
    click(label);
    expect(
      screen.queryByRole("dialog", { name: "login.example.test" }),
    ).toBeNull();
    await publish({
      type: "output",
      data: btoa(`\x1b]8;;javascript:void(0)\x07Unsafe link\x1b]8;;\x07`),
    });
    const unsafe = await screen.findByText("Unsafe link");
    click(unsafe);
    fireEvent.click(unsafe, { metaKey: true });
    expect(opened.calls).toMatchObject([
      { url, target: "_blank", features: "noopener,noreferrer" },
    ]);
  },
);

test.each(["agent", "terminal"])(
  "reconnecting the %s panel resumes the selected session until access is withdrawn",
  async (tab) => {
    const deviceId = crypto.randomUUID();
    const agent = tab === "agent";
    const device = mockDevice(deviceId, false, agent);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const id = crypto.randomUUID();
    const requests: unknown[] = [];
    const { disconnect, disconnected } = arrangeDesktop({
      ids: [crypto.randomUUID(), id],
      requests,
      agent,
    });
    const selection = agent ? "pnl_agentSession=two" : "pnl_sessionId=" + id;
    await setupPage({
      context,
      path: `/computers?pnl_type=node&pnl_tool=${tab}&pnl_deviceId=${deviceId}&${selection}`,
    });
    const title = agent ? "two" : "Logs";
    await findFastControl("button", title);
    disconnect();
    click(await findFastControl("button", "Reconnect"));
    await findFastControl("button", title);
    const attach = agent
      ? [{ type: "list" }, { type: "attach", name: "two" }]
      : [{ type: "attach", id }];
    device.connections[0].supportsRemoteDesktop = false;
    device.displayName = "Renamed Mac";
    context.mocks.ably.trigger("remoteDevicesChanged");
    const panel = await screen.findByRole("region", {
      name: device.displayName,
    });
    await findFastControl("button", title, panel);
    expect(requests).toStrictEqual([...attach, ...attach]);
    expect(disconnected.size).toBe(1);
    device.connections[0].supportsTerminal = false;
    context.mocks.ably.trigger("remoteDevicesChanged");
    await findFastControl("button", "Dashboard");
    await waitFor(() => {
      expect(disconnected.size).toBe(2);
    });
    expect(screen.queryByLabelText("Terminal input")).toBeNull();
  },
);

test("the focused terminal takes control on first input and loses focus when another viewer takes over", async () => {
  const deviceId = crypto.randomUUID();
  const id = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [id], requests, onStream: stream.resolve });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=${deviceId}`,
  });
  const keyboard = await screen.findByLabelText("Terminal input");
  const publish = await stream.promise;
  await waitFor(() => {
    expect(keyboard).toHaveFocus();
  });
  expect(requests).toStrictEqual([{ type: "attach", id }]);
  fireEvent.input(keyboard, { target: { value: "first" } });
  await waitFor(() => {
    expect(requests.at(-1)).toStrictEqual({ type: "input", id, data: "first" });
  });
  await publish({ type: "control", control: false });
  // Returning from an alternate screen can refresh the same shell.
  await publish({ type: "snapshot", id, cols: 80, rows: 24 });
  await publish({ type: "control", control: false });
  await publish({ type: "list", ids: [id], titles: { [id]: "Shared" } });
  await findFastControl("button", "Shared");
  expect(requests).toStrictEqual([
    { type: "attach", id },
    { type: "take", id },
    { type: "input", id, data: "first" },
  ]);
  expect(keyboard).not.toHaveFocus();
  fireEvent.input(keyboard, { target: { value: "stale" } });
  keyboard.focus();
  fireEvent.input(keyboard, { target: { value: "a" } });
  fireEvent.input(keyboard, { target: { value: "b" } });
  await waitFor(() => {
    expect(requests.slice(3)).toStrictEqual([
      { type: "take", id },
      { type: "input", id, data: "a" },
      { type: "input", id, data: "b" },
    ]);
  });
});

test.each(["terminal", "agent"])(
  "the standalone %s header switches sessions and reconnects to the selection",
  async (kind) => {
    const deviceId = crypto.randomUUID();
    const agent = kind === "agent";
    mockDevice(deviceId, false, agent);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const ids = agent
      ? ["one", "two"]
      : [crypto.randomUUID(), crypto.randomUUID()];
    const requests: unknown[] = [];
    const { disconnect } = arrangeDesktop({ ids, requests, agent });
    const query = agent ? "localAgent" : "terminal";
    await setupPage({
      context,
      path: `/connectors?scope=remote-control&${query}=${deviceId}&session=${ids[1]}`,
    });
    const region = await screen.findByRole("region", {
      name: agent ? "Agent sessions" : "Terminal",
    });
    const header = (await within(region).findByText("Build Mac")).closest(
      "header",
    )!;
    const first = agent ? "one" : "Build";
    const second = agent ? "two" : "Logs";
    await expect(
      findFastControl("button", second, header),
    ).resolves.toHaveAttribute("aria-pressed", "true");
    const original = location.href;
    const sessionRequests = [...requests];
    click(await findFastControl("button", "Enter fullscreen", header));
    expect(location.href).toBe(original);
    expect(queryFastControl("link", "Open in a new window", header)).toBeNull();
    click(await findFastControl("button", "Exit fullscreen", header));
    expect(requests).toStrictEqual(sessionRequests);
    expect(location.href).toBe(original);
    expect(
      queryFastControl(
        "button",
        agent ? "New agent session" : "New terminal",
        header,
      ),
    ).toBeInTheDocument();
    click(await findFastControl("button", first, header));
    await waitFor(() => {
      expect(queryFastControl("button", first, header)).toHaveAttribute(
        "aria-pressed",
        "true",
      );
      expect(new URLSearchParams(location.search).get("session")).toBe(ids[0]);
    });
    disconnect();
    click(await findFastControl("button", "Reconnect"));
    await findFastControl("button", second, header);
    expect(requests).toStrictEqual(
      agent
        ? [
            { type: "list" },
            { type: "attach", name: "two" },
            { type: "attach", name: "one" },
            { type: "list" },
            { type: "attach", name: "one" },
          ]
        : [ids[1], ids[0], ids[0]].flatMap((id) => {
            return [
              { type: "attach", id },
              { type: "take", id },
            ];
          }),
    );
    // Navigation consumes a different amount of space after the mobile
    // breakpoint commits. Never send the intermediate, taller grid.
    await waitFor(() => {
      expect(within(region).getByLabelText("Terminal input")).toHaveFocus();
    });
    const beforeResize = requests.length;
    const fit = vi
      .spyOn(FitAddon.prototype, "proposeDimensions")
      .mockReturnValue({ cols: 46, rows: 54 });
    fireEvent.resize(window);
    fit.mockReturnValue({ cols: 46, rows: 46 });
    await waitFor(() => {
      expect(requests.slice(beforeResize)).toStrictEqual([
        { type: "resize", id: expect.any(String), cols: 46, rows: 46 },
      ]);
    });
    click(await findFastControl("button", "Disconnect", header));
    await waitFor(() => {
      expect(region).not.toBeInTheDocument();
    });
    expect(location.search).toBe("?scope=remote-control");
  },
);

test("the standalone Agent requires host capability", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId, false, false);
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [], requests, agent: true });
  await setupPage({
    context,
    path: `/computers?localAgent=${deviceId}`,
  });
  await screen.findByText("Access denied.");
  expect(requests).toStrictEqual([]);
});

test.each(["Terminal", "Agent", "Desktop"])(
  "opening %s stays on the same device",
  async (tab) => {
    const deviceId = crypto.randomUUID();
    mockDevice(deviceId, false, true);
    context.mocks.browser.matchMedia((query) => {
      return query.includes("min-width");
    });
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    context.mocks.browser.canvasRendering();
    arrangeDesktop(
      tab === "Desktop"
        ? undefined
        : { ids: [], requests: [], agent: tab === "Agent" },
    );
    await setupPage({
      context,
      path: `/?pnl_type=node&pnl_deviceId=${deviceId}`,
      featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
    });
    await chooseDeviceTool(
      tab === "Agent" ? "Dashboard" : "New",
      tab === "Agent"
        ? "Agent sessions"
        : tab === "Desktop"
          ? "New desktop"
          : "New terminal",
    );
    const params = new URLSearchParams(location.search);
    expect(params.get("pnl_type")).toBe("node");
    expect(params.get("pnl_tool")).toBe(tab.toLowerCase());
    expect(params.get("pnl_deviceId")).toBe(deviceId);
  },
);

test("quick switches between an Agent session and another computer’s dashboard follow each click", async () => {
  const mac = crypto.randomUUID();
  const desk = crypto.randomUUID();
  mockDevice(mac, false, true, desk);
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  arrangeDesktop({ ids: [], requests: [], agent: true });
  await setupPage({
    context,
    path: `/?sb_type=devices&pnl_type=node&pnl_tool=agent&pnl_deviceId=${mac}&pnl_agentSession=two`,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  await findFastControl("button", /two/);
  click(await findFastControl("button", "Desk"));
  await findFastControl("button", "Dashboard");
  expect(
    new URLSearchParams(location.search).has("pnl_agentSession"),
  ).toBeFalsy();
  const back = await findFastControl("button", "Build Mac");
  click(back);
  click(await findFastControl("button", "Desk"));
  await screen.findByRole("region", { name: "Desk" });
  expect(new URLSearchParams(location.search).get("pnl_deviceId")).toBe(desk);
  click(await findFastControl("button", "Build Mac"));
  await screen.findByRole("region", { name: "Build Mac" });
  expect(new URLSearchParams(location.search).get("pnl_deviceId")).toBe(mac);
  expect(queryFastControl("tab", "Desk")).toBeNull();
  expect(queryFastControl("tab", "Build Mac")).toBeNull();
});

test("the terminal keeps its selected shell across pages and new chats", async () => {
  const deviceId = crypto.randomUUID();
  const shell = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  arrangeDesktop({ ids: [shell], requests: [] });
  await setupPage({
    context,
    path: "/computers?scope=remote-control",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  click(await findFastControl("button", "Build Mac"));
  click(await findFastControl("button", "Terminal"));
  const input = await screen.findByLabelText("Terminal input");
  input.focus();
  expect(
    fireEvent.keyDown(input, { key: "{", ctrlKey: true, shiftKey: true }),
  ).toBeTruthy();
  await waitFor(() => {
    expect(new URLSearchParams(location.search).get("pnl_sessionId")).toBe(
      shell,
    );
  });
  click(await findFastControl("button", "Okou"));
  await openWorkspaceFeed();
  expect(screen.getByLabelText("Terminal input")).toBeEnabled();
  expect(new URLSearchParams(location.search).get("pnl_sessionId")).toBe(shell);
  const query = location.search;
  fireEvent.keyDown(document, {
    key: "O",
    code: "KeyO",
    ctrlKey: true,
    shiftKey: true,
  });
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/" + query);
  });
  expect(screen.getByLabelText("Terminal input")).toBeInTheDocument();
  await openWorkspaceFeed();
  expect(location.search).toBe(query);
  expect(screen.getByLabelText("Terminal input")).toBeEnabled();
});

test("a folded terminal starts only on first reveal and keeps its shell across folds", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const id = crypto.randomUUID();
  arrangeDesktop({ ids: [id], requests });
  await setupPage({
    context,
    path: `/computers?scope=remote-control&pnl_type=node&pnl_tool=terminal&pnl_deviceId=${deviceId}&pnl_collapsed=1`,
  });
  const pane = await screen.findByTestId("chat-thread-sidebar-pane");
  await within(pane).findByText("Build Mac");
  expect(pane).not.toBeVisible();
  expect(pane.querySelector("[data-embedded]")).toBeNull();
  expect(requests).toStrictEqual([]);
  const key = { key: "B", code: "KeyB", shiftKey: true, ctrlKey: true };
  fireEvent.keyDown(document, key);
  const selected = await findFastControl("button", "Build");
  expect(requests).toStrictEqual([{ type: "attach", id }]);
  fireEvent.keyDown(document, key);
  await waitFor(() => {
    expect(pane).not.toBeVisible();
  });
  fireEvent.keyDown(document, key);
  await waitFor(() => {
    expect(selected).toBeVisible();
  });
  expect(requests).toStrictEqual([{ type: "attach", id }]);
});

test("returning to a retained shell fits the space that changed while its tab was hidden", async () => {
  const deviceId = crypto.randomUUID();
  const id = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [id], requests, onStream: stream.resolve });
  const large = { cols: 168, rows: 55 };
  const small = { cols: 86, rows: 53 };
  const fit = vi
    .spyOn(FitAddon.prototype, "proposeDimensions")
    .mockReturnValue(large);
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=${deviceId}`,
  });
  const keyboard = await screen.findByLabelText("Terminal input");
  installTerminalStyles();
  const viewport = keyboard.closest("[data-embedded]")!.parentElement!;
  const scrollbar = () => {
    return getComputedStyle(viewport).getPropertyValue("scrollbar-width");
  };
  const publish = await stream.promise;
  keyboard.focus();
  fireEvent.input(keyboard, { target: { value: "a" } });
  await waitFor(() => {
    expect(requests.at(-1)).toStrictEqual({ type: "resize", id, ...large });
  });
  expect(scrollbar()).toBe("none");
  await publish({ type: "size", ...large });
  click(await findFastControl("button", "Build Mac"));
  await waitFor(() => {
    expect(keyboard.closest("[inert]")).not.toBeNull();
  });
  // The preview clips the original 168 x 55 grid at its native cell size.
  expect(viewport).toHaveStyle({ overflow: "clip" });
  expect(viewport.querySelector("canvas")).toHaveStyle({
    width: "1512px",
    height: "880px",
  });
  fit.mockReturnValue(undefined);
  fireEvent.resize(window);
  fit.mockReturnValue(small);
  click(await findFastControl("button", "Terminal"));
  await waitFor(() => {
    expect(keyboard).toBeVisible();
    expect(requests).toStrictEqual([
      { type: "attach", id },
      { type: "take", id },
      { type: "input", id, data: "a" },
      { type: "resize", id, ...large },
      { type: "resize", id, ...small },
    ]);
  });
  await publish({ type: "size", ...small });
  // At the split breakpoint, the panel starts at zero width on window resize.
  fit.mockReturnValue(undefined);
  fireEvent.resize(window);
  const split = { cols: 83, rows: 63 };
  fit.mockReturnValue(split);
  const panel = keyboard.closest('[data-sidebar-layout-owner="panel"]')!;
  const end = new Event("transitionend", { bubbles: true });
  Object.defineProperty(end, "propertyName", { value: "flex-basis" });
  fireEvent(panel, end);
  await waitFor(() => {
    expect(requests.at(-1)).toStrictEqual({ type: "resize", id, ...split });
  });
  await publish({ type: "control", control: false });
  await waitFor(() => {
    expect(scrollbar()).not.toBe("none");
  });
  expect(viewport).toHaveStyle({ overflow: "auto" });
});

test("A cold Dashboard waits for the shell snapshot and refreshes without replacing its preview", async () => {
  const id = crypto.randomUUID(),
    shell = crypto.randomUUID();
  mockDevice(id);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const waiting = context.mocks.deferred<void>();
  const snapshot = context.mocks.deferred<"snapshot">();
  const requests: unknown[] = [];
  const stream = context.mocks.deferred<(event: unknown) => Promise<void>>();
  arrangeDesktop({
    ids: [shell],
    requests,
    onStream: stream.resolve,
    beforeAttach: () => {
      waiting.resolve();
      return snapshot.promise;
    },
  });
  await setupPage({
    context,
    path: "/computers?pnl_type=node&pnl_deviceId=" + id,
  });
  await waiting.promise;
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  const skeleton = within(panel).getByRole("status", { name: "Dashboard" });
  expect(queryFastControl("button", "Dashboard", panel)).toBeNull();
  expect(requests).toStrictEqual([]);
  snapshot.resolve("snapshot");
  const title = await findFastControl("button", "Dashboard", panel);
  expect(skeleton).not.toBeInTheDocument();
  const input = await within(panel).findByLabelText("Terminal input");
  const publish = await stream.promise;
  await publish({ type: "control", control: true });
  fireEvent.input(input, { target: { value: "no input in preview" } });
  fireEvent.resize(window);
  await publish({ type: "list", ids: [shell], titles: { [shell]: "Updated" } });
  const preview = await findFastControl("button", "Terminal", panel);
  await within(preview).findByText("Updated");
  click(title);
  await findFastControl("menuitem", "Updated");
  expect(within(panel).getByLabelText("Terminal input")).toBe(input);
  expect(requests).toStrictEqual([{ type: "attach", id: shell }]);
});

test("a legacy link with conflicting device IDs cannot start a viewer", async () => {
  const mac = crypto.randomUUID(),
    desk = crypto.randomUUID();
  mockDevice(mac, false, false, desk);
  const requests: unknown[] = [];
  arrangeDesktop({ ids: [crypto.randomUUID()], requests });
  await setupPage({
    context,
    path:
      "/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=" +
      mac +
      "&pnl_connectionId=" +
      desk,
  });
  await findFastControl("link", /Build Mac/);
  expect(screen.getByTestId("chat-thread-sidebar-pane")).toHaveAttribute(
    "aria-hidden",
    "true",
  );
  expect(screen.queryByLabelText("Terminal input")).toBeNull();
  expect(requests).toStrictEqual([]);
});

test("An empty dashboard creates exactly one shell when requested", async () => {
  const id = crypto.randomUUID();
  mockDevice(id);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const requests: unknown[] = [];
  const ids: string[] = [];
  arrangeDesktop({ ids, requests });
  await setupPage({
    context,
    path: "/computers?pnl_type=node&pnl_deviceId=" + id,
  });
  await findFastControl("button", "Dashboard");
  const create = await findFastControl("button", "New terminal");
  expect(create).toHaveTextContent("Terminal");
  expect(requests).toStrictEqual([]);
  click(create);
  const keyboard = await screen.findByLabelText("Terminal input");
  await waitFor(() => {
    expect(keyboard).toHaveFocus();
  });
  fireEvent.input(keyboard, { target: { value: "a" } });
  await waitFor(() => {
    expect(requests).toStrictEqual([
      { type: "create" },
      { type: "input", id: ids[0], data: "a" },
    ]);
  });
});
test("The dashboard previews shells read-only and remembers the selected shell", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  const ids = [crypto.randomUUID(), crypto.randomUUID()];
  const requests: unknown[] = [];
  arrangeDesktop({ ids, requests });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  const link = await findFastControl("link", "Terminal");
  const url = new URL(link.getAttribute("href")!, location.origin);
  expect(url.searchParams.get("pnl_deviceId")).toBe(deviceId);
  expect(url.searchParams.get("pnl_tool")).toBe("terminal");
  click(await findFastControl("link", /Build Mac/));
  await findFastControl("button", "Dashboard");
  expect(requests).toStrictEqual([{ type: "attach", id: ids[0] }]);
  expect(new URLSearchParams(location.search).has("pnl_sessionId")).toBeFalsy();
  const keyboard = screen.getByLabelText("Terminal input");
  fireEvent.input(keyboard, { target: { value: "preview" } });
  click(await findFastControl("button", "Terminal"));
  await findFastControl("button", "Build");
  const panel = screen.getByRole("region", { name: "Build Mac" });
  click(await findFastControl("button", "Enter fullscreen", panel));
  await chooseDeviceTool("Build", "Logs");
  await findFastControl("button", "Logs");
  click(await findFastControl("button", "Exit fullscreen", panel));
  expect(new URLSearchParams(location.search).get("pnl_sessionId")).toBe(
    ids[1],
  );
  const target = await findFastControl("link", "Open in a new window");
  expect(target).toHaveAttribute(
    "href",
    "/connectors?scope=remote-control&terminal=" +
      deviceId +
      "&session=" +
      ids[1],
  );
  expect(target).toHaveAttribute("target", "_blank");
  click(await findFastControl("button", "Build Mac"));
  expect(new URLSearchParams(location.search).get("pnl_type")).toBe("node");
  expect(new URLSearchParams(location.search).get("pnl_deviceId")).toBe(
    deviceId,
  );
  const preview = await findFastControl("button", "Terminal");
  expect(preview).toHaveTextContent("Logs");
  click(preview);
  await findFastControl("button", "Logs");
  expect(screen.getByLabelText("Terminal input")).toBe(keyboard);
  click(await findFastControl("button", "New"));
  click(await findFastControl("menuitem", "New terminal"));
  await waitFor(() => {
    expect(requests).toStrictEqual([
      { type: "attach", id: ids[0] },
      { type: "attach", id: ids[1] },
      { type: "create" },
    ]);
  });
});

test("The dashboard desktop preview fills the card with cover framing and restores proportional sizing when expanded", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_deviceId=${deviceId}`,
  });
  installTerminalStyles();
  click(await findFastControl("button", "New desktop"));
  const display = await controlledCanvas();
  expect(display).not.toHaveStyle({ objectFit: "cover" });

  click(await findFastControl("button", "Build Mac"));
  const preview = await findFastControl("button", "Desktop");
  const frame = display.closest("[inert]")!;
  expect(frame).not.toBeNull();
  expect(getComputedStyle(frame).paddingTop || "0px").toBe("0px");
  expect(display).toHaveStyle({
    width: "100%",
    height: "100%",
    aspectRatio: "auto",
    objectFit: "cover",
  });
  expect(display.closest("section")).toHaveStyle({
    backgroundColor: "transparent",
  });

  click(preview);
  const control = await screen.findByLabelText("Remote input");
  expect(display.closest("[inert]")).toBeNull();
  click(control);
  await waitFor(() => {
    expect(control).toHaveAttribute("aria-pressed", "true");
  });
  expect(screen.getByRole("application")).toBe(display);
  expect(display).not.toHaveStyle({ objectFit: "cover" });
});

test.each([true, false])(
  "when shells exit the sidebar follows the remaining session then returns to the dashboard without starting a shell (list before detach: %s)",
  async (listBeforeDetach) => {
    const deviceId = crypto.randomUUID();
    mockDevice(deviceId);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const first = crypto.randomUUID(),
      second = crypto.randomUUID();
    const requests: unknown[] = [];
    let listRequests = 0;
    arrangeDesktop({
      onList: () => {
        listRequests++;
      },
      ids: [first, second],
      requests,
      exitOnAttach: true,
      listBeforeDetach,
    });
    await setupPage({
      context,
      path: "/connectors?scope=remote-control",
    });
    click(await findFastControl("link", "Terminal"));
    await waitFor(() => {
      expect(requests).toStrictEqual([
        { type: "attach", id: first },
        { type: "attach", id: second },
      ]);
    });
    await findFastControl("button", "Dashboard");
    await findFastControl("button", "New terminal");
    expect(new URLSearchParams(location.search).has("pnl_tool")).toBeFalsy();
    expect(listRequests).toBe(listBeforeDetach ? 1 : 3);
    expect(
      new URLSearchParams(location.search).has("pnl_sessionId"),
    ).toBeFalsy();
  },
);

function clipPacket(kind: number, body = Buffer.alloc(0)) {
  const frame = Buffer.alloc(5);
  frame[0] = kind;
  frame.writeUInt32BE(body.length, 1);
  return Buffer.concat([frame, body]);
}

test("the desktop visibility warning and a clipboard file offer can be dismissed independently", async () => {
  const deviceId = crypto.randomUUID();
  mockDevice(deviceId);
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop(undefined, async (stream, kind) => {
    if (kind === "display") {
      return openScreen(stream, []);
    }
    const peer = await quicPeer(stream);
    await peer.send(clipPacket(9));
    await peer.send(
      clipPacket(3, Buffer.concat([Buffer.alloc(8), Buffer.from("notes.txt")])),
    );
    return undefined;
  });
  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=desktop&pnl_deviceId=${deviceId}`,
  });
  click(await findFastControl("button", "Open Remote Desktop"));
  const viewer = await screen.findByRole("region", { name: "Desktop" });
  const desktop = within(viewer);
  await desktop.findByText("notes.txt");
  click(await findFastControl("button", "Dismiss", viewer));
  await waitFor(() => {
    expect(queryFastControl("button", "Dismiss", viewer)).toBeNull();
  });
  expect(queryFastControl("button", "Download", viewer)).toBeEnabled();
  click(await findFastControl("button", "Close", viewer));
  await waitFor(() => {
    expect(desktop.queryByText("notes.txt")).not.toBeInTheDocument();
  });
  expect(desktop.getByRole("application")).toBeInTheDocument();
});

type ClipboardPeer = Awaited<ReturnType<typeof quicPeer>>;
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
      const peer = await quicPeer(stream);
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

test("a denied clipboard write can be retried with a user gesture on the same desktop", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  vi.mocked(navigator.clipboard.writeText).mockRejectedValueOnce(
    new DOMException("Gesture required", "NotAllowedError"),
  );
  const { display, send } = await desktopWithClipboard();
  await send(clipPacket(1, Buffer.from("from the Mac")));
  const retry = await screen.findByText("Copy from remote");
  expect(clipboard.writes).toStrictEqual([]);
  click(retry);
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual(["from the Mac"]);
    expect(retry).not.toBeInTheDocument();
  });
  expect(screen.getByRole("application")).toBe(display);
});

test("desktop paste sends UTF-8 on the active desktop clipboard stream and presses V only after the host commits", async () => {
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

function pasteText(display: HTMLElement, text: string) {
  fireEvent.paste(display, {
    clipboardData: {
      files: [],
      getData: () => {
        return text;
      },
    },
  });
}

function pressReturn(display: HTMLElement) {
  const enter = { code: "Enter", key: "Enter" };
  fireEvent.keyDown(display, enter);
  fireEvent.keyUp(display, enter);
}

function keyPackets(inputs: Buffer[]) {
  return inputs.filter((packet) => {
    return packet[0] === 2;
  });
}

test.each(["rejection", "click", "overflow"])(
  "a desktop paste interrupted by %s releases Command and drops the queued Return",
  async (interruption) => {
    const { display, inputs, send, receive } = await desktopWithClipboard();
    await send(
      clipPacket(3, Buffer.concat([Buffer.alloc(8), Buffer.from("ready.txt")])),
    );
    await screen.findByText("ready.txt");
    const command = { code: "MetaLeft", key: "Meta" };
    fireEvent.keyDown(display, command);
    pasteText(display, "new");
    fireEvent.keyUp(display, command);
    pressReturn(display);
    if (interruption === "overflow") {
      for (let i = 0; i < 70; i++) {
        fireEvent.keyDown(display, { code: "KeyA", key: "a" });
        fireEvent.keyUp(display, { code: "KeyA", key: "a" });
      }
      pressReturn(display);
    }
    await expect(receive()).resolves.toStrictEqual(Buffer.of(1, 0, 0, 0, 3));
    await expect(receive()).resolves.toStrictEqual(Buffer.from("new"));
    await screen.findByText(/Transferring/);

    if (interruption === "click") {
      mockPointerTarget(display);
      const pointer = {
        isPrimary: true,
        pointerId: 1,
        pointerType: "mouse",
        clientX: 2,
        clientY: 3,
      };
      fireEvent.pointerDown(display, { ...pointer, buttons: 1 });
      fireEvent.pointerUp(display, { ...pointer, buttons: 0 });
      await send(clipPacket(6, Buffer.of(0, 0, 0, 42)));
    } else {
      await send(clipPacket(7));
      await screen.findByText("Clipboard transfer failed");
    }
    await waitFor(() => {
      expect(screen.queryByText(/Transferring/)).not.toBeInTheDocument();
    });

    // A fresh key pair marks the end of all earlier input on the screen stream.
    fireEvent.keyDown(display, { code: "KeyX", key: "x" });
    fireEvent.keyUp(display, { code: "KeyX", key: "x" });
    await waitFor(() => {
      expect(keyPackets(inputs)).toStrictEqual([
        Buffer.of(2, 1, 0, 0, 255, 235),
        Buffer.of(2, 0, 0, 0, 255, 235),
        Buffer.of(2, 1, 0, 0, 0, 120),
        Buffer.of(2, 0, 0, 0, 0, 120),
      ]);
    });
  },
);

test("each desktop paste holds its own Return until the host commits it", async () => {
  const { display, inputs, send, receive } = await desktopWithClipboard();
  await send(
    clipPacket(3, Buffer.concat([Buffer.alloc(8), Buffer.from("ready.txt")])),
  );
  await screen.findByText("ready.txt");
  pasteText(display, "first");
  pressReturn(display);
  pasteText(display, "second");
  pressReturn(display);
  await expect(receive()).resolves.toStrictEqual(Buffer.of(1, 0, 0, 0, 5));
  await expect(receive()).resolves.toStrictEqual(Buffer.from("first"));
  await send(clipPacket(6, Buffer.of(0, 0, 0, 42)));
  await expect(receive()).resolves.toStrictEqual(Buffer.of(1, 0, 0, 0, 6));
  await expect(receive()).resolves.toStrictEqual(Buffer.from("second"));
  await send(clipPacket(7));
  await screen.findByText("Clipboard transfer failed");
  fireEvent.keyDown(display, { code: "KeyX", key: "x" });
  fireEvent.keyUp(display, { code: "KeyX", key: "x" });
  await waitFor(() => {
    expect(keyPackets(inputs)).toStrictEqual([
      Buffer.of(2, 1, 0, 0, 255, 235),
      Buffer.of(2, 1, 0, 0, 0, 118),
      Buffer.of(2, 0, 0, 0, 0, 118),
      Buffer.of(2, 0, 0, 0, 255, 235),
      Buffer.of(2, 1, 0, 0, 255, 13),
      Buffer.of(2, 0, 0, 0, 255, 13),
      Buffer.of(2, 1, 0, 0, 0, 120),
      Buffer.of(2, 0, 0, 0, 0, 120),
    ]);
  });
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
      mockNow(now() + 16 * 60_000, context.signal);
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

test("An authenticated desktop stays connected across a token refresh", async () => {
  context.mocks.browser.secureContext();
  const { ready, disconnected } = arrangeDesktop();
  const user = { id: "desktop-owner", fullName: "Desktop owner" };
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
    auth: { user, session: { id: "desktop-session", token: "original" } },
  });
  await (
    await ready
  )();
  await screen.findByRole("application");
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(user, { id: "desktop-session", token: "renewed" });
    clerk.stateChanged();
  });
  expect(disconnected.size).toBe(0);
  expect(screen.getByRole("application")).toBeInTheDocument();
});

test.each(["Interactive stream closed", "Invalid desktop packet"])(
  "a live frame reader reports %s once and reconnects to a fresh desktop",
  async (message) => {
    const sentry = context.mocks.sentry();
    initSentry();
    context.mocks.browser.secureContext();
    const first =
      context.mocks.deferred<Awaited<ReturnType<typeof quicPeer>>>();
    const reopened = context.mocks.deferred<() => Promise<void>>();
    const { ready, disconnected } = arrangeDesktop(
      undefined,
      async (stream, kind) => {
        if (kind === "clipboard") {
          return;
        }
        const peer = await quicPeer(stream);
        const draw = await serveScreen(peer);
        if (!first.settled()) {
          first.resolve(peer);
        } else if (draw) {
          reopened.resolve(draw);
        }
        return draw;
      },
    );
    await setupPage({
      context,
      path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
    });
    await (
      await ready
    )();
    const desktop = await screen.findByRole("application");
    const peer = await first.promise;
    if (message === "Interactive stream closed") {
      await peer.finish();
    } else {
      await peer.send(Buffer.of(255, 0, 0, 0, 0));
    }
    const reconnect = await screen.findByText("Reconnect");
    expect(disconnected.size).toBe(1);
    expect(desktop).not.toBeInTheDocument();
    expect(sentry.reports).toMatchObject([
      { type: "exception", error: { message } },
    ]);
    click(reconnect);
    await (
      await reopened.promise
    )();
    await expect(screen.findByRole("application")).resolves.toBeInTheDocument();
    expect(disconnected.size).toBe(1);
    expect(sentry.reports).toHaveLength(1);
  },
);

test("panel desktop recovers in view-only watching mode when Presence returns online", async () => {
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  const id = crypto.randomUUID();
  const clientId = "test-user-123";
  const channelName = `computer-use-host:${clientId}:org:${id}:desktop-recover`;
  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id,
          displayName: "Build Mac",
          ownerAccess: true,
          serviceSessions: true,
          supportsTunnelV3: true,
          accessAllowed: false,
          accessExpiresAt: null,
          services: [
            { service: "exec", action: "ask", expiresAt: null },
            { service: "desktop", action: "allow", expiresAt: null },
          ],
          connections: [
            {
              id,
              kind: "desktop",
              supportsRemoteDesktop: true,
              supportsTerminal: true,
              supportsAgent: false,
              displayName: "Build Mac",
              lastSeenAt: "2026-03-20T12:00:00.000Z",
              presence: { channelName, clientId },
            },
          ],
        },
      ],
    };
  });
  let opens = 0;
  const second = context.mocks.deferred<() => Promise<void>>();
  const { ready } = arrangeDesktop(undefined, async (stream, kind) => {
    if (kind === "clipboard") {
      return;
    }
    opens++;
    const peer = await quicPeer(stream);
    const draw = await serveScreen(peer);
    if (opens === 2 && draw) {
      second.resolve(draw);
    }
    return draw;
  });

  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=desktop&pnl_deviceId=${id}`,
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  click(await findFastControl("button", "Open Remote Desktop", panel));
  await (
    await ready
  )();
  const control = await within(panel).findByLabelText("Remote input");
  expect(control).toHaveAttribute("aria-pressed", "true");
  expect(opens).toBe(1);

  context.mocks.ably.setPresenceMembers(channelName, []);
  await within(panel).findByText(/offline/i);

  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  await (
    await second.promise
  )();
  const recoveredControl = await within(panel).findByLabelText("Remote input");
  expect(recoveredControl).toHaveAttribute("aria-pressed", "false");
  expect(opens).toBe(2);
});

test("panel terminal recovers automatically when Presence returns online", async () => {
  context.mocks.browser.visibilityState("visible");
  const id = crypto.randomUUID();
  const shellId = crypto.randomUUID();
  const clientId = "test-user-123";
  const channelName = `computer-use-host:${clientId}:org:${id}:term-recover`;
  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id,
          displayName: "Build Mac",
          ownerAccess: true,
          serviceSessions: true,
          supportsTunnelV3: true,
          accessAllowed: false,
          accessExpiresAt: null,
          services: [{ service: "exec", action: "allow", expiresAt: null }],
          connections: [
            {
              id,
              kind: "desktop",
              supportsRemoteDesktop: false,
              supportsTerminal: true,
              supportsAgent: false,
              displayName: "Build Mac",
              lastSeenAt: "2026-03-20T12:00:00.000Z",
              presence: { channelName, clientId },
            },
          ],
        },
      ],
    };
  });
  const requests: unknown[] = [];
  arrangeDesktop({
    ids: [shellId],
    requests,
  });

  await setupPage({
    context,
    path: `/computers?pnl_type=node&pnl_tool=terminal&pnl_deviceId=${id}&pnl_sessionId=${shellId}`,
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await waitFor(() => {
    expect(
      requests.filter((request) => {
        return (
          typeof request === "object" &&
          request !== null &&
          "type" in request &&
          request.type === "attach"
        );
      }),
    ).toHaveLength(1);
  });

  context.mocks.ably.setPresenceMembers(channelName, []);
  await within(panel).findByText(/offline/i);

  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  await waitFor(() => {
    expect(
      requests.filter((request) => {
        return (
          typeof request === "object" &&
          request !== null &&
          "type" in request &&
          request.type === "attach"
        );
      }),
    ).toHaveLength(2);
  });
});

test.each([
  {
    label: "desktop",
    buildPath: (deviceId: string) => {
      return `/computers/${deviceId}/desktop`;
    },
    expectedParams: (deviceId: string) => {
      return {
        pnl_type: "node",
        pnl_deviceId: deviceId,
        pnl_tool: "desktop",
      };
    },
    verify: async (panel: HTMLElement) => {
      await findFastControl("button", "Open Remote Desktop", panel);
    },
  },
  {
    label: "terminal session",
    buildPath: (deviceId: string, shellId: string) => {
      return `/computers/${deviceId}/terminal?session=${shellId}`;
    },
    expectedParams: (deviceId: string, shellId: string) => {
      return {
        pnl_type: "node",
        pnl_deviceId: deviceId,
        pnl_tool: "terminal",
        pnl_sessionId: shellId,
      };
    },
    verify: async (
      _panel: HTMLElement,
      requests: readonly unknown[],
      shellId: string,
    ) => {
      await waitFor(() => {
        expect(requests).toContainEqual({ type: "attach", id: shellId });
      });
    },
  },
  {
    label: "agent session",
    buildPath: (deviceId: string) => {
      return `/computers/${deviceId}/agent-sessions?session=two`;
    },
    expectedParams: (deviceId: string) => {
      return {
        pnl_type: "node",
        pnl_deviceId: deviceId,
        pnl_tool: "agent",
        pnl_agentSession: "two",
      };
    },
    verify: async () => {
      await findFastControl("button", /two/);
    },
  },
  {
    label: "dashboard",
    buildPath: (deviceId: string) => {
      return `/computers/${deviceId}`;
    },
    expectedParams: (deviceId: string) => {
      return {
        pnl_type: "node",
        pnl_deviceId: deviceId,
      };
    },
    verify: () => {
      expect(new URLSearchParams(location.search).get("pnl_tool")).toBeNull();
    },
  },
])(
  "durable computer deep link redirects %s into the matching device panel",
  async ({ label, buildPath, expectedParams, verify }) => {
    const deviceId = crypto.randomUUID();
    const shellId = crypto.randomUUID();
    mockDevice(deviceId, false, true);
    context.mocks.browser.secureContext();
    context.mocks.browser.visibilityState("visible");
    const requests: unknown[] = [];
    arrangeDesktop({
      ids: [shellId],
      requests,
      agent: label === "agent session",
    });

    await setupPage({
      context,
      path: buildPath(deviceId, shellId),
    });
    const panel = await screen.findByRole("region", { name: "Build Mac" });
    expect(location.pathname).toBe("/");
    expect(
      Object.fromEntries(new URLSearchParams(location.search)),
    ).toMatchObject({
      ...expectedParams(deviceId, shellId),
      pnl_fullscreen: "1",
    });
    await findFastControl("button", "Exit fullscreen", panel);
    await verify(panel, requests, shellId);
  },
);

test("invalid durable computer deep links render not found without opening a panel", async () => {
  await setupPage({
    context,
    path: "/computers/not-a-uuid/desktop",
  });
  await screen.findByRole("heading", { level: 1 });
  expect(location.pathname).toBe("/computers/not-a-uuid/desktop");
  expect(screen.queryByRole("region", { name: "Build Mac" })).toBeNull();
});
