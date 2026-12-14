import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import userEvent from "@testing-library/user-event";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";
import { createCipheriv, createECDH, hkdfSync } from "node:crypto";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  TestNode,
  type TestStream,
} from "@okouai/core/node-tunnel/__tests__/test-node";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { mockMonotonicNow, now } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { waitForAnimationFrame } from "../../../signals/utils.ts";

const context = testContext();
const pairingKey = Buffer.alloc(32).toString("base64url");

// A local VNC peer with the same framing as the Desktop node. Keep the real
// transport, cryptography, browser RFB decoder and display queue in the test.
async function openScreen(stream: TestStream) {
  await stream.accept();
  const reader = stream.body().readable.getReader();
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
      Buffer.concat([Buffer.from("okou-vnc-v1"), client, host]),
      64,
    ),
  ).subarray(32);
  stream.send(host);
  await reader.read();
  let sequence = 0;
  function send(payload: Uint8Array) {
    const iv = Buffer.alloc(12);
    iv.writeUInt32BE(sequence++, 8);
    const cipher = createCipheriv("aes-256-gcm", key, iv);
    const size = Buffer.alloc(2);
    size.writeUInt16BE(payload.length + 16);
    stream.send(
      Buffer.concat([
        size,
        cipher.update(payload),
        cipher.final(),
        cipher.getAuthTag(),
      ]),
    );
  }
  send(Buffer.alloc(0));
  // RFB 3.8, security type None, ServerInit, 8 x 8 true colour.
  send(Buffer.from("RFB 003.008\n"));
  await reader.read();
  send(Uint8Array.of(1, 1));
  await reader.read();
  send(Buffer.alloc(4));
  await reader.read();
  send(
    Buffer.from("000800082018000100ff00ff00ff1008000000000000000141", "hex"),
  );
  return () => {
    // A single solid RRE rectangle, 24 bytes including the update header.
    send(
      Buffer.from("000000010000000000080008000000020000000011223300", "hex"),
    );
  };
}

function arrangeDesktop() {
  const nodeId = crypto.randomUUID();
  const ticketExp = Math.floor(now() / 1000) + 300;
  const ready = context.mocks.deferred<() => void>();
  context.mocks.api(nodeTunnelContract.openDesktop, ({ respond }) => {
    return respond(200, {
      authorization: {
        ticket: "test-ticket",
        ticketExp,
        nodeId,
        localPort: 43_127,
      },
      pairingKey,
      grant: {
        mode: "tunnel",
        pipeId: "A".repeat(43),
        sub: "org:test",
        port: 1,
        exp: ticketExp,
        clientSig: "B".repeat(43),
        relayUrl: "wss://pipe.okou.test",
      },
    });
  });
  const nodes = new Map<number, TestNode>();
  const sockets = context.mocks.browser.webSocket(
    () => {
      return null;
    },
    {
      onBinary(bytes, _url, peer) {
        queueMicrotask(() => {
          let node = nodes.get(peer.id);
          if (!node) {
            node = new TestNode(
              (chunk) => {
                peer.receiveBinary(chunk);
              },
              {
                control() {
                  return {
                    type: "welcome",
                    version: 2,
                    nodeId,
                    kind: "desktop",
                    nodeVersion: "1.9.0",
                    services: ["svc:vnc"],
                    limits: { maxStreams: 1 },
                    sessionId: "desktop",
                    ticketExp,
                  };
                },
                async open(stream) {
                  const draw = await openScreen(stream);
                  if (!ready.settled()) {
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
  return { ready: ready.promise, sockets };
}

test("an authorized desktop starts with input enabled and measures only fresh screen updates", async () => {
  let elapsed = 0;
  mockMonotonicNow(() => {
    return elapsed;
  }, context.signal);
  context.mocks.browser.secureContext();
  const visibility = context.mocks.browser.visibilityState("visible");
  const canvas = context.mocks.browser.canvasRendering();
  const { ready, sockets } = arrangeDesktop();
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&desktop=${crypto.randomUUID()}`,
  });

  const control = await within(
    await screen.findByRole("region", { name: "Remote desktop" }),
  ).findByLabelText("Remote input");
  expect(control).toHaveAttribute("aria-pressed", "true");
  click(control);
  expect(control).toHaveAttribute("aria-pressed", "false");
  const stats = screen.getByLabelText("Connection stats");
  click(stats);
  const panel = within(
    await screen.findByRole("dialog", { name: "Connection stats" }),
  );
  const draw = await ready;
  const before = canvas.imageDraws.length;
  draw();
  await waitFor(() => {
    expect(canvas.imageDraws.length).toBeGreaterThan(before);
  });
  await waitForAnimationFrame(context.signal);
  elapsed = 1000;
  await panel.findByText("1 FPS");
  expect(panel.getByText(/^[0-9]+ ms$/u)).toBeInTheDocument();
  expect(panel.getByText("192 bps")).toBeInTheDocument();
  expect(panel.getByText("67 B")).toBeInTheDocument();
  elapsed = 2000;
  await panel.findByText("0 FPS");
  expect(panel.getByText("No recent screen changes")).toBeInTheDocument();
  visibility.changeTo("hidden");
  await waitFor(() => {
    expect(panel.queryByText("0 FPS")).toBeNull();
  });
  elapsed = 12_000;
  visibility.changeTo("visible");
  expect(panel.getByText("67 B")).toBeInTheDocument();
  elapsed = 13_000;
  await panel.findByText("0 FPS");
  click(panel.getByLabelText("Close"));
  expect(control).toHaveAttribute("aria-pressed", "false");
  sockets.disconnect("ws://127.0.0.1:43127/v2/tunnel", {
    code: 1006,
    wasClean: false,
  });
  click(await screen.findByText("Reconnect"));
  const reconnected = await screen.findByLabelText("Remote input");
  expect(reconnected).toHaveAttribute("aria-pressed", "true");
});

test("opening the active desktop from the folder again preserves watch-only mode", async () => {
  const user = userEvent.setup();
  const connectionId = crypto.randomUUID();
  const local = { ...project("Build"), connectionId, path: "/Users/dev/build" };
  const thread = chatListThread(903, "Build site", { projectId: local.id });
  mockChatLifecycle(context, { threadId: thread.id });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: connectionId,
          displayName: "Build Mac",
          ownerAccess: true,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: connectionId,
              kind: "desktop",
              supportsRemoteDesktop: true,
              displayName: "Build Mac",
              lastSeenAt: null,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  context.mocks.browser.secureContext();
  context.mocks.browser.visibilityState("visible");
  context.mocks.browser.canvasRendering();
  arrangeDesktop();
  await projectEditor(context, [local], {
    threads: [thread],
    path: `/chats/${thread.id}`,
  });
  const folder = await findFastControl("button", "build");
  await user.click(folder);
  await user.click(await screen.findByText("VNC"));
  await user.click(await screen.findByLabelText("Remote input"));
  expect(screen.getByLabelText("Remote input")).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  await user.click(folder);
  await user.click(await screen.findByText("VNC"));
  await expect(screen.findByLabelText("Remote input")).resolves.toHaveAttribute(
    "aria-pressed",
    "false",
  );
});
