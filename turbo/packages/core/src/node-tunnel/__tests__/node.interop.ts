import { startGuest } from "./guest-node";
import { createConnection, createServer } from "node:net";
import { localChannel } from "../local-channel";
import { once } from "node:events";
import { object, string, array } from "zod";
import { dialGuestIrohV3, dialProcessIrohV3 } from "../v3/local";

import { spawn } from "node:child_process";
import { createPrivateKey, randomBytes, randomUUID, sign } from "node:crypto";
import {
  existsSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";

import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";
import { expect, it, onTestFinished } from "vitest";

import { openNodeExec } from "../exec";

const repoRoot = fileURLToPath(new URL("../../../../../../", import.meta.url));
const binary = join(repoRoot, "crates/target/debug/okou-node");
const ticketFixture = join(repoRoot, "fixtures/node-tunnel/tickets.json");
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const SEED = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60";
const privateKey = createPrivateKey({
  key: Buffer.concat([
    Buffer.from("302e020100300506032b657004220420", "hex"),
    Buffer.from(SEED, "hex"),
  ]),
  format: "der",
  type: "pkcs8",
});
const client = { kind: "cli", version: "interop" } as const;

/** Whether `pid` runs; a killed child lingering as a zombie does not count. */
function processRuns(pid: number): boolean {
  if (process.platform === "linux") {
    const status = `/proc/${pid}/status`;
    return (
      existsSync(status) && !/^State:\s+Z/m.test(readFileSync(status, "utf8"))
    );
  }
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

function ticket(
  overrides: Record<string, unknown> = {},
  key = privateKey,
): string {
  const now = Math.floor(Date.now() / 1000);
  const b64 = (value: unknown) => {
    return Buffer.from(JSON.stringify(value)).toString("base64url");
  };
  const input = `${b64({ alg: "EdDSA", typ: "okou-node-ticket", kid: "test" })}.${b64(
    {
      iss: "okou-api",
      aud: NODE_ID,
      sub: "org_1:user_1",
      scope: ["svc:control"],
      operations: ["meta", "fs", "exec"],
      iat: now,
      exp: now + 300,
      jti: randomUUID(),
      ...overrides,
    },
  )}`;
  return `${input}.${sign(null, Buffer.from(input), key).toString("base64url")}`;
}
async function readAll(stream: ReadableStream<Uint8Array>): Promise<string> {
  return new Response(stream).text();
}

if (!existsSync(binary)) {
  throw new Error(
    `okou-node binary not found at ${binary}; build it with cargo build -p okou-node or run from crates/`,
  );
}

it.each(["guest", "process"])(
  "carries a large native QUIC command through the %s socket and cancels another stream",
  async (mode) => {
    const host = spawn(binary, [
      "iroh",
      "serve",
      "--node-id",
      NODE_ID,
      "--ticket-keys",
      ticketFixture,
      "--bind-addr",
      "127.0.0.1:0",
    ]);
    const exit = once(host, "exit");
    onTestFinished(async () => {
      host.stdin.end();
      await exit;
    });
    const lines = createInterface({ input: host.stdout });
    const [ready] = await once(lines, "line");
    const target = object({
      endpointId: string(),
      relayUrls: array(string()),
      directAddrs: array(string()),
    }).parse(JSON.parse(string().parse(ready)));
    const runId = randomUUID();
    if (mode === "guest") {
      await startGuest(runId);
    }
    const dial =
      mode === "guest" ? dialGuestIrohV3(runId) : dialProcessIrohV3(binary);
    const signed = ticket({ eid: target.endpointId });
    const session = await dial({
      target,
      ticket: signed,
      expectedNodeId: NODE_ID,
      client,
      signal: AbortSignal.timeout(10000),
    });
    onTestFinished(() => {
      session.close();
    });
    expect(session.welcome).toMatchObject({
      version: 3,
      kind: "standalone",
      endpointId: target.endpointId,
    });
    const stalled = await openNodeExec(session, {
      argv: ["sh", "-c", "echo $$; exec sleep 60"],
    });
    const reader = stalled.stdout.getReader();
    const pid = Number(
      new TextDecoder().decode((await reader.read()).value).trim(),
    );
    expect(processRuns(pid)).toBe(true);
    // Fill stdin while the child is not reading. A sibling must still work,
    // and cancelling this stream must bypass its blocked data socket.
    const upload = stalled.writeStdin(new Uint8Array(32 * 1024 * 1024));
    const interrupted = expect(upload).rejects.toThrow();
    const command = await openNodeExec(session, {
      argv: ["wc", "-c"],
    });
    await command.writeStdin(new Uint8Array(4 * 1024 * 1024));
    stalled.cancel();
    await expect
      .poll(
        () => {
          return processRuns(pid);
        },
        { timeout: 5000 },
      )
      .toBe(false);
    await interrupted;
    await command.closeStdin();
    expect((await readAll(command.stdout)).trim()).toBe("4194304");
    expect((await command.exit).code).toBe(0);

    // Exercise the reverse direction with records larger than a socket read.
    const dir = mkdtempSync(join(tmpdir(), "quic-download-"));
    onTestFinished(() => {
      return rmSync(dir, { recursive: true, force: true });
    });
    const file = join(dir, "source");
    const source = randomBytes(32 * 1024 * 1024);
    writeFileSync(file, source);
    const download = await openNodeExec(session, {
      argv: ["cat", file],
    });
    await download.closeStdin();
    const data = await new Response(download.stdout).arrayBuffer();
    expect(source.equals(new Uint8Array(data))).toBe(true);
    expect((await download.exit).code).toBe(0);
  },
);

it("admits concurrent first dials through the relay before the Guest has published addresses", async () => {
  const relay = spawn(binary, ["iroh", "relay"]);
  const exit = once(relay, "exit");
  onTestFinished(async () => {
    relay.stdin.end();
    await exit;
  });
  const [ready] = await once(createInterface({ input: relay.stdout }), "line");
  const { relayUrl } = object({ relayUrl: string() }).parse(
    JSON.parse(string().parse(ready)),
  );
  const runId = randomUUID();
  const host = await startGuest(runId, relayUrl);
  await expect
    .poll(() => {
      return host.epoch;
    })
    .toBeDefined();
  const [endpointId] = host.endpoints;
  if (!endpointId) throw new Error("Guest did not register");
  expect(host.state).toBeUndefined();
  const dial = async () => {
    host.requestRelay();
    const session = await dialProcessIrohV3(binary)({
      target: { endpointId, relayUrls: [relayUrl], directAddrs: [] },
      ticket: ticket(
        {
          aud: host.threadId,
          runId,
          sub: "org:user",
          eid: endpointId,
          scope: ["svc:network"],
          operations: ["tcp"],
          exp: Math.floor(Date.now() / 1000) + 55,
        },
        host.privateKey,
      ),
      expectedNodeId: host.threadId,
      client,
      signal: AbortSignal.timeout(10000),
    });
    onTestFinished(() => {
      session.close();
    });
    expect(session.welcome.endpointId).toBe(endpointId);
  };
  await Promise.all([dial(), dial()]);
  await expect
    .poll(() => {
      return host.state?.relayUrls;
    })
    .toEqual([relayUrl]);
});

it("reuses a Guest QUIC network session for a later Sandbox publication", async () => {
  const source = randomUUID();
  const runId = randomUUID();
  await startGuest(source);
  const host = await startGuest(runId);
  await expect
    .poll(() => {
      return host.epoch;
    })
    .toBeDefined();
  host.requestRelay();
  await expect
    .poll(
      () => {
        return host.state?.directAddrs.length;
      },
      { timeout: 10000 },
    )
    .toBeGreaterThan(0);
  expect(host.state?.relayStatus).toStrictEqual({ connectedIndex: null });
  const target = host.state;
  if (!target) throw new Error("Guest did not publish transport hints");
  const grant = () => {
    return ticket(
      {
        aud: host.threadId,
        runId,
        sub: "org:user",
        eid: target.endpointId,
        scope: ["svc:network"],
        operations: ["tcp"],
        exp: Math.floor(Date.now() / 1000) + 55,
      },
      host.privateKey,
    );
  };
  const listener = async (message: string) => {
    const server = createServer((socket) => {
      socket.end(message);
    });
    server.listen(0, "127.0.0.1");
    await once(server, "listening");
    onTestFinished(() => {
      server.close();
    });
    const address = server.address();
    if (!address || typeof address === "string")
      throw new Error("Expected TCP address");
    return address.port;
  };
  const publish = async (port: number) => {
    const socket = createConnection("/tmp/okou-node-" + runId + ".sock");
    onTestFinished(() => {
      socket.destroy();
    });
    const channel = localChannel(socket);
    await channel.sendHeader({ ports: [port], context: false });
    expect(await channel.readHeader()).toMatchObject({
      runId,
      threadId: host.threadId,
    });
  };
  const first = await listener("first");
  const second = await listener("second");
  await publish(first);
  const session = await dialGuestIrohV3(source)({
    target: {
      endpointId: target.endpointId,
      directAddrs: target.directAddrs,
      relayUrls: [],
    },
    ticket: grant(),
    expectedNodeId: host.threadId,
    client,
    signal: AbortSignal.timeout(10000),
  });
  onTestFinished(() => {
    session.close();
  });
  const read = async (port: number) => {
    const stream = await session.openStream("tcp://127.0.0.1:" + port);
    await stream.writable.close();
    return readAll(stream.readable);
  };
  expect(await read(first)).toBe("first");
  await expect(read(second)).rejects.toThrow();
  await publish(second);
  expect(await read(second)).toBe("second");
  await session.reauth(grant());
  expect(await read(first)).toBe("first");
});
