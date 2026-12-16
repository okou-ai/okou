import type { NodeTunnelSession } from "./session";

interface Control {
  readonly session: NodeTunnelSession;
  readonly direct: boolean;
  readonly ticket: string;
  readonly ticketExp: number;
}
interface Entry {
  readonly owner: AbortController;
  users: number;
  ready: Promise<Control>;
  active?: Control;
  refreshing?: boolean;
}

// A caller owns a stream, never the dial. The last lease cancels even an
// unfinished ICE negotiation. Late completions cannot evict a replacement.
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
  async function connect(id: string, entry: Entry, opening: Promise<Control>) {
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
  return {
    close() {
      for (const [id, entry] of entries) {
        drop(id, entry);
      }
    },
    async acquire(
      id: string,
      signal: AbortSignal,
      open: (owner: AbortSignal, existing?: Control) => Promise<Control>,
    ) {
      signal.throwIfAborted();
      let current = entries.get(id);
      if (!current) {
        const owner = new AbortController();
        current = { owner, users: 0, ready: open(owner.signal) };
        entries.set(id, current);
        current.ready = connect(id, current, current.ready);
      } else if (
        !current.refreshing &&
        current.active &&
        current.active.ticketExp * 1000 - now() <= 30_000
      ) {
        const active = current.active;
        current.refreshing = true;
        current.ready = connect(
          id,
          current,
          open(current.owner.signal, active),
        );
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
      const [ready] = await Promise.allSettled([entry.ready]);
      if (ready.status === "rejected") {
        release();
        throw ready.reason;
      }
      signal.throwIfAborted();
      entry.owner.signal.throwIfAborted();
      return { ...ready.value, release };
    },
  };
}
