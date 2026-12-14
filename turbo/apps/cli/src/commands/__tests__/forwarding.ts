import { randomUUID } from "node:crypto";
import { EventEmitter, once } from "node:events";
import { createConnection, createServer, Server } from "node:net";
import { http, HttpResponse } from "msw";
import { expect, vi } from "vitest";
import type { testContext } from "../../test/cli-context";
import { capturedRunToken } from "../../test/fixtures/captured-run-token";

type Context = ReturnType<typeof testContext>;
export const tickets = "https://api.okou.ai/api/node-tunnel/tickets";
const loopback = "127.0.0.1";

export function desktop(cli: Context, resources?: "allow" | "deny") {
  const id = randomUUID();
  const device = {
    id,
    displayName: "Studio",
    services: resources ? [] : undefined,
    resourcePolicy: resources
      ? { action: resources, expiresAt: null }
      : undefined,
    accessAllowed: true,
    accessExpiresAt: null,
    connections: [
      {
        id,
        kind: "desktop",
        displayName: "Studio desktop",
        lastSeenAt: null,
        sshDependencyIds: [],
      },
    ],
  };
  vi.stubEnv("OKOU_TOKEN", capturedRunToken(["computer-use:shell:write"]));
  cli.use(
    http.get("https://api.okou.ai/api/run/remote-devices/directory", () => {
      return HttpResponse.json({
        chatThreadId: randomUUID(),
        devices: [device],
      });
    }),
  );
  return id;
}

export function pipe(id: string, localPort: number, remotePort?: number) {
  return [
    "remote",
    "pipe",
    String(localPort),
    "--reason",
    "Preview service",
    "--connection-id",
    id,
    ...(remotePort === undefined ? [] : ["--remote-port", String(remotePort)]),
  ];
}

export async function listen(server: Server) {
  server.listen(0, loopback);
  await once(server, "listening");
  const address = server.address();
  if (!address || typeof address === "string")
    throw new Error("Expected a TCP listener");
  return address.port;
}

export async function exchange(port: number) {
  await using socket = createConnection(port, loopback);
  socket.end("request and EOF");
  const chunks: Buffer[] = [];
  for await (const chunk of socket) chunks.push(Buffer.from(chunk));
  return Buffer.concat(chunks).toString();
}

// The CLI accepts only concrete ports. Reserve a real loopback socket and
// hand the live handle to the command's server via Node's listen(handle).
// Never close a probe and hope the port stays free. Busy-port cases use
// ordinary listen(port, host) without this socket activation fixture.
export async function forward(
  cli: Context,
  id: string,
  remotePort: number | undefined,
  disconnect: () => void,
  remoteHost?: string,
) {
  await using reservation = createServer();
  const port = await listen(reservation);
  const bind = Server.prototype.listen;
  using _activation = vi
    .spyOn(Server.prototype, "listen")
    .mockImplementationOnce(function (
      this: Server,
      requested: unknown,
      ...args: unknown[]
    ) {
      if (requested !== port || args[0] !== loopback)
        throw new Error("Unexpected forwarding address");
      return Reflect.apply(bind, this, [reservation, ...args.slice(1)]);
    });
  const args = pipe(id, port, remotePort);
  if (remoteHost) args.push("--remote-host", remoteHost);
  const output = new EventEmitter();
  const started = once(output, "forwarding");
  const command = cli.runCli(args, (line) => {
    if (line.includes("forwarding ")) output.emit("forwarding", line);
  });
  const first = await Promise.race([command, started]);
  if (!Array.isArray(first))
    throw new Error("Forward failed to start: " + first.stderr);
  // Closing the peer ends the command after a reply or a failed client exchange.
  const [finished, reply] = await Promise.all([
    command,
    exchange(port).finally(disconnect),
  ]);
  expect(first[0]).toContain(`forwarding ${loopback}:${port} -> computer `);
  expect(reply).toBe("request and EOF");
  expect(finished.code, finished.stderr).toBe(0);
  return { port, ...finished };
}

export function relayGrant(relayUrl: string) {
  return http.post("https://api.okou.ai/api/node-tunnel/pipes", () => {
    return HttpResponse.json({
      mode: "tunnel",
      pipeId: "A".repeat(43),
      sub: "org_test:user_test",
      port: 1,
      exp: Math.floor(Date.now() / 1000) + 300,
      clientSig: "C".repeat(43),
      relayUrl,
    });
  });
}
