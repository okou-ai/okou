import { DurableObject } from "cloudflare:workers";

// Rendezvous relay for `okou pipe`: a sandbox (client) and a user's computer
// (host) each dial out to the same unguessable pipe ID, and this Worker pairs
// exactly one socket per role and forwards binary messages verbatim. It does
// not authenticate either side: the pipe ID is a 256-bit secret that travels
// only through the authorized Desktop Shell channel, and the host enforces
// what a stream may access. Flow control is end to end between the peers.

interface Env {
  readonly PIPE_RENDEZVOUS: DurableObjectNamespace<PipeRendezvous>;
}

type Role = "client" | "host";

// base64url without padding of 32 random bytes.
const PIPE_PATH = /^\/v1\/pipes\/([A-Za-z0-9_-]{43})$/;

// The host is woken through Desktop Shell after the client connects; allow
// for queueing, Desktop claim latency, and Node startup on the host.
const PAIR_TIMEOUT_MS = 90_000;
// A Run lasts at most two hours; close forgotten pipes after that.
const MAX_PIPE_LIFETIME_MS = 3 * 60 * 60 * 1000;

const PAIRED_MESSAGE = JSON.stringify({ type: "paired" });

function parseRole(value: string | null): Role | null {
  return value === "client" || value === "host" ? value : null;
}

function peerRole(role: Role): Role {
  return role === "client" ? "host" : "client";
}

// Close codes received from a peer may be reserved (1005/1006/1015) and
// cannot be sent; map them to a sendable code.
function forwardableCloseCode(code: number): number {
  if (code === 1000 || (code >= 3000 && code <= 4999)) return code;
  return 1011;
}

export class PipeRendezvous extends DurableObject<Env> {
  override async fetch(request: Request): Promise<Response> {
    const role = parseRole(new URL(request.url).searchParams.get("role"));
    if (!role) {
      return new Response("Invalid role", { status: 400 });
    }
    if (this.ctx.getWebSockets(role).length > 0) {
      return new Response("Pipe role already connected", { status: 409 });
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair) as [WebSocket, WebSocket];
    this.ctx.acceptWebSocket(server, [role]);

    const peers = this.ctx.getWebSockets(peerRole(role));
    if (peers.length > 0) {
      await this.ctx.storage.setAlarm(Date.now() + MAX_PIPE_LIFETIME_MS);
      server.send(PAIRED_MESSAGE);
      for (const peer of peers) peer.send(PAIRED_MESSAGE);
    } else {
      await this.ctx.storage.setAlarm(Date.now() + PAIR_TIMEOUT_MS);
    }

    return new Response(null, { status: 101, webSocket: client });
  }

  override webSocketMessage(
    ws: WebSocket,
    message: string | ArrayBuffer,
  ): void {
    const role = parseRole(this.ctx.getTags(ws)[0] ?? null);
    const peer = role ? this.ctx.getWebSockets(peerRole(role))[0] : undefined;
    if (!peer) {
      // Peers must wait for the paired message before sending.
      ws.close(1008, "Pipe peer is not connected");
      return;
    }
    peer.send(message);
  }

  override async webSocketClose(
    _ws: WebSocket,
    code: number,
    reason: string,
  ): Promise<void> {
    await this.shutdown(forwardableCloseCode(code), reason || "Peer closed");
  }

  override async webSocketError(): Promise<void> {
    await this.shutdown(1011, "Peer transport error");
  }

  override async alarm(): Promise<void> {
    await this.shutdown(4408, "Pipe expired");
  }

  private async shutdown(code: number, reason: string): Promise<void> {
    for (const ws of this.ctx.getWebSockets()) {
      try {
        ws.close(code, reason.slice(0, 120));
      } catch {
        // Already closing; nothing else owns this socket.
      }
    }
    await this.ctx.storage.deleteAlarm();
    await this.ctx.storage.deleteAll();
  }
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (url.pathname === "/healthz") {
      return new Response("ok");
    }
    const match = PIPE_PATH.exec(url.pathname);
    if (!match?.[1]) {
      return new Response("Not found", { status: 404 });
    }
    if (
      request.method !== "GET" ||
      request.headers.get("Upgrade")?.toLowerCase() !== "websocket"
    ) {
      return new Response("WebSocket upgrade required", { status: 426 });
    }
    if (!parseRole(url.searchParams.get("role"))) {
      return new Response("Invalid role", { status: 400 });
    }
    const stub = env.PIPE_RENDEZVOUS.get(
      env.PIPE_RENDEZVOUS.idFromName(match[1]),
    );
    return stub.fetch(request);
  },
} satisfies ExportedHandler<Env>;
