import { safeJsonParse } from "../signals/utils";
import type {
  DurableObjectNamespace,
  WebSocket,
} from "@cloudflare/workers-types";
import {
  array,
  discriminatedUnion,
  literal,
  number,
  object,
  string,
  uuid,
} from "zod";
import { now } from "./time";

declare const WebSocketPair: typeof import("@cloudflare/workers-types").WebSocketPair;

const destination = object({
  id: uuid(),
  generation: number().int().positive(),
});
const admission = discriminatedUnion("role", [
  destination.extend({ role: literal("host") }),
  object({ role: literal("viewer"), hosts: array(destination).max(128) }),
]);
const packet = object({
  to: uuid(),
  box: string().min(1).max(65_536),
}).strict();
const lifetime = 300_000;

// Only the API has this binding. A public websocket can consume a one-use
// admission, never issue one or provide an identity of its own.
export async function catalogAdmission(
  namespace: DurableObjectNamespace,
  owner: { orgId: string; userId: string },
  requestUrl: string,
  access: typeof admission._output,
) {
  const id = namespace.idFromName(JSON.stringify([owner.orgId, owner.userId]));
  const key = crypto.randomUUID();
  const response = await namespace
    .get(id)
    .fetch("https://catalog.internal/admit", {
      method: "POST",
      body: JSON.stringify({ key, access }),
    });
  if (!response.ok) {
    throw new Error("Catalog admission unavailable");
  }
  const url = new URL(
    "/api/remote-devices/agent-catalog/live/" + id.toString(),
    requestUrl,
  );
  url.protocol = url.protocol === "http:" ? "ws:" : "wss:";
  return { url: url.href, key };
}

interface Peer {
  socket: WebSocket;
  access: typeof admission._output;
}

// One object per personal directory. No storage, hibernation attachments,
// history, offline delivery or replay. An eviction requires fresh admission.
export class AgentCatalogRelay {
  private readonly pending = new Map<
    string,
    { until: number; access: Peer["access"] }
  >();
  private readonly peers = new Map<string, Peer>();

  async fetch(request: Request): Promise<Response> {
    if (request.method === "POST") {
      return await this.admit(request);
    }
    const key = request.headers.get("Sec-WebSocket-Protocol") ?? "";
    const ticket = this.pending.get(key);
    this.pending.delete(key);
    if (
      !ticket ||
      ticket.until <= now() ||
      request.headers.get("Upgrade")?.toLowerCase() !== "websocket"
    ) {
      return new Response(null, { status: 403 });
    }
    const { access } = ticket;
    const id = access.role === "host" ? access.id : crypto.randomUUID();
    const previous = this.peers.get(id);
    if (
      previous?.access.role === "host" &&
      access.role === "host" &&
      previous.access.generation > access.generation
    ) {
      return new Response(null, { status: 409 });
    }
    previous?.socket.close(1000);
    const { 0: client, 1: socket } = new WebSocketPair();
    const peer = { access, socket };
    this.peers.set(id, peer);
    socket.accept();
    const close = (renewing = false) => {
      if (this.peers.get(id) !== peer) {
        return;
      }
      this.peers.delete(id);
      for (const [other, target] of this.peers) {
        if (this.allowed(peer, target)) {
          this.send(other, { from: id, online: false, renewing });
        }
      }
    };
    const expiry = AbortSignal.timeout(lifetime);
    const expire = () => {
      // A planned host rotation invalidates its permits but not its rows.
      close(access.role === "host");
      socket.close(4001, "Lease ended");
    };
    expiry.addEventListener("abort", expire, { once: true });
    socket.addEventListener("close", () => {
      expiry.removeEventListener("abort", expire);
      close();
    });
    socket.addEventListener("error", () => {
      close();
    });
    socket.addEventListener("message", ({ data }) => {
      if (this.peers.get(id) !== peer) {
        return;
      }
      if (typeof data !== "string" || data.length > 66_000) {
        socket.close(1009);
        return;
      }
      const parsed = packet.safeParse(safeJsonParse(data));
      if (!parsed.success) {
        socket.close(1008);
        return;
      }
      const { to, box } = parsed.data;
      const destination = this.peers.get(to);
      if (destination && this.allowed(peer, destination)) {
        this.send(to, { from: id, box });
      } else if (
        access.role === "viewer" &&
        access.hosts.some((host) => {
          return host.id === to;
        })
      ) {
        // A retry for an absent computer has no host to answer it.
        this.send(id, { from: to, online: false });
      }
    });
    if (access.role === "viewer") {
      for (const host of access.hosts) {
        const node = this.peers.get(host.id);
        this.send(id, {
          from: host.id,
          online: !!node && this.allowed(node, peer),
        });
      }
    } else {
      for (const [other, target] of this.peers) {
        if (this.allowed(peer, target)) {
          this.send(other, { from: id, online: true });
        }
      }
    }
    const init = {
      status: 101,
      webSocket: client,
      headers: { "Sec-WebSocket-Protocol": key },
    };
    return new Response(null, init);
  }
  private async admit(request: Request) {
    const { key, access } = object({ key: uuid(), access: admission }).parse(
      await request.json(),
    );
    for (const [k, entry] of this.pending) {
      if (entry.until <= now()) {
        this.pending.delete(k);
      }
    }
    if (this.pending.size >= 256) {
      return new Response(null, { status: 429 });
    }
    this.pending.set(key, { access, until: now() + 30_000 });
    return new Response(null, { status: 204 });
  }
  private send(
    id: string,
    message: {
      from: string;
      box?: string;
      online?: boolean;
      renewing?: boolean;
    },
  ) {
    const ws = this.peers.get(id)?.socket;
    if (ws?.readyState === 1) {
      ws.send(JSON.stringify(message));
    }
  }
  private allowed(a: Peer, b: Peer) {
    const host = a.access.role === "host" ? a.access : b.access;
    const viewer = a.access.role === "viewer" ? a.access : b.access;
    return (
      host.role === "host" &&
      viewer.role === "viewer" &&
      viewer.hosts.some((h) => {
        return h.id === host.id && h.generation === host.generation;
      })
    );
  }
}
