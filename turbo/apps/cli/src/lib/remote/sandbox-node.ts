import { createPublicKey, randomUUID, verify } from "node:crypto";
import { once } from "node:events";
import { createConnection } from "node:net";
import { setTimeout as delay } from "node:timers/promises";
import { array, literal, number, object, string } from "zod";
import type { SandboxOffer } from "@okouai/api-contracts/contracts/node-tunnel";
import { buildRelayHostUrl } from "@okouai/core/node-tunnel/index";
import {
  serveNode,
  type NodeRegistration,
  type NodeService,
} from "@okouai/core/node-tunnel/host";
import { RelayLink, type TunnelLink } from "@okouai/core/node-tunnel/links";
import { offerSandbox, releaseSandbox } from "../api/domains/node-tunnel";
import { contextService } from "./agent-context";
import { bridge } from "./tunnel-forward";

declare const __CLI_VERSION__: string;

const headerSchema = object({
  alg: literal("EdDSA"),
  typ: literal("okou-node-ticket"),
  kid: string(),
});
const claimsSchema = object({
  iss: literal("okou-api"),
  aud: string(),
  sub: string(),
  scope: array(string()).length(1),
  exp: number().int(),
  iat: number().int(),
  jti: string(),
}).strict();

function decode(segment: string): unknown {
  return JSON.parse(Buffer.from(segment, "base64url").toString("utf8"));
}

function registration(
  offer: SandboxOffer,
  services: ReadonlyMap<string, NodeService>,
  offerNodeContext: boolean,
): NodeRegistration {
  const nodeId = offerNodeContext
    ? `context:${offer.runId}:${offer.nodeId}:${offer.grant.pipeId}`
    : "sandbox:" + offer.runId + ":" + offer.nodeId;
  const keys = new Map(
    offer.keys.map(({ kid, publicKey }) => {
      return [
        kid,
        createPublicKey({
          key: { kty: "OKP", crv: "Ed25519", x: publicKey },
          format: "jwk",
        }),
      ];
    }),
  );
  return {
    kind: "sandbox",
    nodeId,
    version: __CLI_VERSION__,
    services,
    authorize(ticket) {
      const [head, body, signature, extra] = ticket.split(".");
      if (!head || !body || !signature || extra !== undefined) return null;
      try {
        const key = keys.get(headerSchema.parse(decode(head)).kid);
        if (
          !key ||
          !verify(
            null,
            Buffer.from(head + "." + body),
            key,
            Buffer.from(signature, "base64url"),
          )
        )
          return null;
        const claims = claimsSchema.parse(decode(body));
        const target = claims.scope[0];
        if (
          !target ||
          claims.aud !== nodeId ||
          claims.sub !== offer.grant.sub ||
          claims.iat > Math.floor(Date.now() / 1000) + 30 ||
          claims.exp <= claims.iat
        )
          return null;
        return { target, expires: claims.exp };
      } catch {
        return null;
      }
    },
  };
}

function loopback(port: number, log: (message: string) => void): NodeService {
  return async (signal) => {
    const socket = createConnection({
      host: "127.0.0.1",
      port,
      allowHalfOpen: true,
      signal,
    });
    socket.on("error", () => {
      return socket.destroy();
    });
    await once(socket, "connect", { signal });
    socket.pause();
    return {
      serve(stream) {
        socket.on("error", () => {
          return stream.reset("internal", "Local service closed");
        });
        bridge(socket, stream, log);
      },
      close() {
        socket.destroy();
      },
    };
  };
}

export interface SandboxPublication {
  readonly context?: { home: string; thread: string };
  readonly ports: readonly number[];
  readonly agentPort?: number;
  readonly log: (message: string) => void;
  readonly ready: (runId: string, targets: readonly string[]) => void;
}

/** Publish one waiting relay at a time. Paired sessions live independently.
 * A failed renewal tears down all streams, even if the guest is later reused.
 */
export async function publishSandbox(
  options: SandboxPublication,
  parent: AbortSignal,
) {
  const services = new Map<string, NodeService>();
  for (const port of options.ports)
    services.set("tcp://127.0.0.1:" + port, loopback(port, options.log));
  if (options.agentPort !== undefined)
    services.set("svc:agent", loopback(options.agentPort, options.log));
  if (options.context) {
    if (services.size)
      throw new Error("Context requires an isolated publisher");
    services.set(
      "svc:agent",
      contextService(options.context.home, options.context.thread),
    );
  }
  if (!services.size)
    throw new Error(
      "Specify --port or --agent-port to publish a local service.",
    );
  const targets = options.context
    ? ["svc:agent:context"]
    : [...services.keys()];
  const instance = randomUUID();
  const sessions = new Set<TunnelLink>();
  const expired = new AbortController();
  const signal = AbortSignal.any([parent, expired.signal]);
  const close = () => {
    for (const session of sessions) session.close("Sandbox publisher stopped");
  };
  signal.addEventListener("abort", close, { once: true });
  let previous: string | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let deadline = 0;
  try {
    while (!signal.aborted) {
      const started = Date.now();
      const offer = await offerSandbox(instance, targets, previous);
      const first = previous === undefined;
      previous = offer.grant.pipeId;
      if (signal.aborted) break;
      if (deadline && Date.now() >= deadline)
        throw new Error("Sandbox lease expired");
      deadline = started + offer.leaseSeconds * 1000;
      clearTimeout(timer);
      timer = setTimeout(() => {
        return expired.abort();
      }, deadline - Date.now());
      // A client can claim the current offer just before its replacement.
      // Leave the old socket waiting through the rest of its original lease.
      const remaining = Math.max(1, deadline - Date.now());
      const waiting = AbortSignal.any([signal, AbortSignal.timeout(remaining)]);
      const pending = RelayLink.open(buildRelayHostUrl(offer.grant), waiting, {
        role: "host",
        onConnected() {
          if (first) options.ready(offer.runId, targets);
        },
        pairTimeoutMs: offer.leaseSeconds * 1000,
      }).then(
        (session) => {
          if (waiting.aborted || sessions.size >= 8) {
            session.close("Sandbox session unavailable");
            return;
          }
          sessions.add(session);
          const forget = () => {
            sessions.delete(session);
          };
          void session.closed.then(forget, forget);
          serveNode(session, registration(offer, services, !!options.context));
        },
        (error: unknown) => {
          if (!waiting.aborted) throw error;
        },
      );
      await Promise.race([
        pending,
        delay(Math.max(1, remaining - 20000), undefined, { ref: false }),
      ]);
    }
    if (expired.signal.aborted) throw new Error("Sandbox lease expired");
  } finally {
    clearTimeout(timer);
    expired.abort();
    signal.removeEventListener("abort", close);
    if (previous) await releaseSandbox(instance);
  }
}
