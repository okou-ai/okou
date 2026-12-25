import { NodeTunnelError, type NodeTunnelSession } from "./session";

type Open = (
  owner: AbortSignal,
  existing?: NodeTunnelSession,
) => Promise<NodeTunnelSession>;
interface Entry {
  readonly owner: AbortController;
  users: number;
  pending?: Promise<NodeTunnelSession>;
  active?: NodeTunnelSession;
}

// A caller owns a stream, never the dial. The last lease cancels even an
// unfinished QUIC handshake. Late completions cannot evict a replacement.
export function createControlPool(now: () => number) {
  const entries = new Map<string, Entry>();
  function drop(id: string, entry: Entry) {
    if (entries.get(id) !== entry) {
      return;
    }
    entries.delete(id);
    entry.owner.abort();
    entry.active?.close();
  }
  function refresh(id: string, entry: Entry, open: Open) {
    if (entry.pending) return entry.pending;
    if (
      entry.active &&
      entry.active.welcome.ticketExp * 1000 - now() > 30_000
    ) {
      return Promise.resolve(entry.active);
    }
    // A failed renewal rejects this operation. Other leases still own their
    // admitted streams, and the next operation must get fresh authorization.
    entry.pending = open(entry.owner.signal, entry.active)
      .then((session) => {
        if (entry.owner.signal.aborted) {
          session.close();
          entry.owner.signal.throwIfAborted();
        }
        if (!entry.active) {
          entry.active = session;
          const closed = () => {
            drop(id, entry);
          };
          session.closed.then(closed, closed);
        }
        return session;
      })
      .finally(() => {
        entry.pending = undefined;
      });
    return entry.pending;
  }
  return {
    close() {
      for (const [id, entry] of entries) {
        drop(id, entry);
      }
    },
    async acquire(id: string, signal: AbortSignal, open: Open) {
      signal.throwIfAborted();
      let current = entries.get(id);
      if (!current) {
        const owner = new AbortController();
        current = { owner, users: 0 };
        entries.set(id, current);
      }
      const entry = current;
      entry.users++;
      let released = false;
      function release() {
        if (released) {
          return;
        }
        released = true;
        signal.removeEventListener("abort", release);
        if (--entry.users === 0) {
          drop(id, entry);
        }
      }
      signal.addEventListener("abort", release, { once: true });
      const [ready] = await Promise.allSettled([refresh(id, entry, open)]);
      if (ready.status === "rejected") {
        release();
        throw ready.reason;
      }
      signal.throwIfAborted();
      entry.owner.signal.throwIfAborted();
      return {
        signal: entry.owner.signal,
        session: ready.value,
        release,
        // A long-running desktop may open a new clipboard stream after
        // its original admission ticket expires. Never redial for a side stream.
        async ensureFresh() {
          if (released) throw new Error("Control lease released");
          await refresh(id, entry, open);
          entry.owner.signal.throwIfAborted();
          signal.throwIfAborted();
        },
      };
    },
    async tryAcquire(id: string, signal: AbortSignal, open: Open) {
      try {
        const lease = await this.acquire(id, signal, open);
        return { kind: "ok" as const, lease };
      } catch (error) {
        signal.throwIfAborted();
        if (error instanceof NodeTunnelError) {
          return { kind: "error" as const, error };
        }
        throw error;
      }
    },
  };
}
