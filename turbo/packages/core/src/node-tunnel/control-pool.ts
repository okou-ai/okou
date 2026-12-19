import type { NodeTunnelSession } from "./session";

export interface ControlSession {
  readonly session: NodeTunnelSession;
  readonly ticket: string;
  readonly ticketExp: number;
}
type Open = (
  owner: AbortSignal,
  existing?: ControlSession,
) => Promise<ControlSession>;
interface Entry {
  readonly owner: AbortController;
  users: number;
  ready: Promise<ControlSession>;
  active?: ControlSession;
  refreshing?: boolean;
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
    entry.active?.session.close();
  }
  async function connect(
    id: string,
    entry: Entry,
    opening: Promise<ControlSession>,
  ) {
    const [result] = await Promise.allSettled([opening]);
    if (result.status === "rejected") {
      drop(id, entry);
      throw result.reason;
    }
    const control = result.value;
    if (entry.owner.signal.aborted) {
      control.session.close();
      entry.owner.signal.throwIfAborted();
    }
    if (!entry.active) {
      const closed = () => {
        drop(id, entry);
      };
      control.session.closed.then(closed, closed);
    }
    entry.active = control;
    entry.refreshing = false;
    return control;
  }
  function refresh(id: string, entry: Entry, open: Open) {
    if (
      !entry.refreshing &&
      entry.active &&
      entry.active.ticketExp * 1000 - now() <= 30_000
    ) {
      const active = entry.active;
      entry.refreshing = true;
      entry.ready = connect(id, entry, open(entry.owner.signal, active));
    }
    return entry.ready;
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
        current = { owner, users: 0, ready: open(owner.signal) };
        entries.set(id, current);
        current.ready = connect(id, current, current.ready);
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
        ...ready.value,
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
  };
}
