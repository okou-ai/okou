import type { NodeTunnelSession } from "./session";

type Dial = (signal: AbortSignal) => Promise<NodeTunnelSession>;

/**
 * Race complete, authenticated sessions. Once a stream starts, its carrier
 * owns it through EOF or failure. Retrying here could execute a command twice.
 */
export async function raceTunnels(
  relay: Dial,
  direct: Dial,
  signal: AbortSignal,
): Promise<NodeTunnelSession> {
  const pending = new AbortController();
  const dialing = AbortSignal.any([signal, pending.signal]);
  const links = new Map<"relay" | "direct", NodeTunnelSession>();
  let finish!: (reason: string) => void;
  const closed = new Promise<string>((resolve) => {
    finish = resolve;
  });
  const close = (reason = "closed") => {
    pending.abort();
    for (const link of links.values()) link.close(reason);
    links.clear();
    finish(reason);
  };
  const open = async (kind: "relay" | "direct", dial: Dial) => {
    const link = await dial(dialing);
    if (dialing.aborted) {
      link.close();
      dialing.throwIfAborted();
    }
    links.set(kind, link);
    const remove = (reason: string) => {
      links.delete(kind);
      if (!links.size) close(reason);
    };
    void link.closed.then(remove, () => {
      remove("Tunnel failed");
    });
    return link;
  };
  const pipe = open("relay", relay);
  const rtc = open("direct", direct);
  const first = await Promise.any([pipe, rtc]).catch(() => {
    // Preserve the existing relay / wake error when neither path works.
    return pipe;
  });
  const active = () => {
    return links.get("direct") ?? links.get("relay") ?? first;
  };
  return {
    get welcome() {
      return active().welcome;
    },
    closed,
    openStream(target, options) {
      return active().openStream(target, options);
    },
    ping() {
      return active().ping();
    },
    async reauth(ticket) {
      // A late handshake must never replace a renewed session with an old ticket.
      pending.abort();
      // A transport failure must not invalidate a successful renewal on
      // the other carrier. Never select a link that kept the old ticket.
      const results = await Promise.allSettled(
        Array.from(links, async ([kind, link]) => {
          try {
            await link.reauth(ticket);
          } catch (error) {
            links.delete(kind);
            link.close("Ticket renewal failed");
            throw error;
          }
        }),
      );
      if (links.size === 0) {
        const failure = results.find((result) => {
          return result.status === "rejected";
        });
        throw failure?.reason ?? new Error("Tunnel closed during renewal");
      }
    },
    close,
  };
}
