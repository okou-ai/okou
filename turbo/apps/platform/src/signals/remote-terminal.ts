import { Terminal, FitAddon, init } from "ghostty-web";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { openBrowserService } from "@okouai/core/node-tunnel/browser";
import {
  terminalChannel,
  type TerminalAction,
} from "@okouai/core/node-tunnel/terminal";
import { command, computed, state } from "ccstate";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { searchParams$ } from "./route.ts";
import { onRef, resetSignal } from "./utils.ts";

export const terminalEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.WebTerminal];
});
export const terminalConnection$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("terminal")).data;
});

interface View {
  phase: "connecting" | "ready" | "disconnected" | "unavailable" | "denied";
  ids: string[];
  id?: string;
  control: boolean;
}
function initial(): View {
  return { phase: "connecting", ids: [], control: false };
}
const view$ = state<View>(initial());
export const terminalView$ = computed((get) => {
  return get(view$);
});
const client$ = state<{ send: (action: TerminalAction) => void } | null>(null);
export const terminalAction$ = command(({ get }, action: TerminalAction) => {
  get(client$)?.send(action);
});
const attempt$ = state(0);
export const terminalAttempt$ = computed((get) => {
  return get(attempt$);
});
export const reconnectTerminal$ = command(({ set }) => {
  return set(attempt$, (n) => {
    return n + 1;
  });
});

const resetView$ = resetSignal();
export const mountTerminal$ = onRef(
  command(
    async ({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
      const connectionId = element.dataset.connectionId;
      if (!connectionId) {
        return;
      }
      const resume = element.dataset.resume;
      signal.addEventListener(
        "abort",
        () => {
          set(client$, null);
          set(view$, initial());
        },
        { once: true },
      );
      set(view$, initial());
      set(client$, null);
      const issue = get(apiClient$)(nodeTunnelContract);
      const update = (change: Partial<View>) => {
        if (!signal.aborted) {
          set(view$, (current) => {
            return { ...current, ...change };
          });
        }
      };
      async function connect(connectionId: string) {
        const response = await accept(
          issue.openTerminal({
            body: { connectionId },
            fetchOptions: { signal },
          }),
          [200, 400, 403, 404, 409, 503],
          signal,
          { showErrorToast: false },
        );
        signal.throwIfAborted();
        if (response.status !== 200) {
          update({
            phase:
              response.status === 403 || response.status === 404
                ? "denied"
                : "disconnected",
          });
          return;
        }
        await init();
        signal.throwIfAborted();
        const { session, stream } = await openBrowserService({
          ...response.body,
          target: "svc:terminal",
          version: __OKOU_APP_VERSION__,
          signal,
        });
        const close = () => {
          return session.close();
        };
        signal.addEventListener("abort", close, { once: true });
        const term = new Terminal({ fontSize: 14, cursorBlink: true });
        const owner = set(resetView$, signal);
        owner.addEventListener(
          "abort",
          () => {
            term.dispose();
          },
          { once: true },
        );
        const [outcome] = await Promise.allSettled([
          runView(
            {
              term,
              element,
              update,
              close,
              resume,
              ready: (send) => {
                set(client$, { send });
              },
            },
            terminalChannel(stream, response.body.pairingKey),
            owner,
          ),
        ]);
        signal.throwIfAborted();
        set(resetView$);
        signal.removeEventListener("abort", close);
        close();
        if (outcome.status === "rejected") {
          throw outcome.reason;
        }
      }
      const [result] = await Promise.allSettled([connect(connectionId)]);
      signal.throwIfAborted();
      set(client$, null);
      if (result.status === "rejected") {
        update({ phase: "disconnected", control: false });
      }
    },
  ),
);

type Channel = Awaited<ReturnType<typeof terminalChannel>>;
type Request = Parameters<Channel["send"]>[0];

function serialWriter(
  channel: Channel,
  signal: AbortSignal,
  close: () => void,
) {
  let tail = Promise.resolve();
  let queued = 0;
  let stopped = false;
  async function write(
    previous: Promise<void>,
    request: Request,
    cost: number,
  ) {
    await previous;
    if (signal.aborted || stopped) {
      return;
    }
    const [outcome] = await Promise.allSettled([channel.send(request)]);
    queued -= cost;
    if (outcome.status === "rejected") {
      stopped = true;
      close();
    }
  }
  return (request: Request) => {
    const cost = request.type === "input" ? request.data.length : 1;
    queued += cost;
    if (queued > 262_144) {
      stopped = true;
      close();
      return;
    }
    tail = write(tail, request, cost);
  };
}

async function runView(
  {
    term,
    element,
    update,
    close,
    resume,
    ready,
  }: {
    term: Terminal;
    element: HTMLDivElement;
    update: (change: Partial<View>) => void;
    close: () => void;
    resume: string | undefined;
    ready: (send: (action: TerminalAction) => void) => void;
  },
  handshake: Promise<Channel>,
  signal: AbortSignal,
) {
  const channel = await handshake;
  signal.throwIfAborted();
  const send = serialWriter(channel, signal, close);
  const fit = new FitAddon();
  term.loadAddon(fit);
  term.open(element);
  let id: string | undefined;
  let control = false;
  function resize() {
    const size = fit.proposeDimensions();
    if (size && id && control) {
      send({ type: "resize", id, cols: size.cols, rows: size.rows });
    }
  }
  window.addEventListener("resize", resize, { signal });
  term.onData((data) => {
    if (!control || !id) {
      return;
    }
    let part = "";
    for (const char of data) {
      part += char;
      if (part.length >= 8192) {
        send({ type: "input", id, data: part });
        part = "";
      }
    }
    if (part) {
      send({ type: "input", id, data: part });
    }
  });
  ready(send);
  send({ type: "list" });
  if (resume) {
    send({ type: "attach", id: resume });
  }
  while (!signal.aborted) {
    const message = await channel.receive();
    signal.throwIfAborted();
    switch (message.type) {
      case "list": {
        update({ ids: message.ids, phase: "ready" });
        break;
      }
      case "snapshot": {
        control = false;
        id = message.id;
        term.reset();
        term.resize(message.cols, message.rows);
        term.clear();
        update({ id, control, phase: "ready" });
        send({ type: "list" });
        break;
      }
      case "control": {
        control = message.control;
        update({ control });
        if (control) {
          resize();
          term.focus();
        }
        break;
      }
      case "size": {
        term.resize(message.cols, message.rows);
        break;
      }
      case "output": {
        term.write(
          Uint8Array.from(atob(message.data), (char) => {
            return char.charCodeAt(0);
          }),
        );
        break;
      }
      case "detached": {
        id = undefined;
        control = false;
        // Ghostty can reuse cells from the previous screen after a resize and reset.
        term.reset();
        term.clear();
        update({ id, control });
        send({ type: "list" });
        break;
      }
      case "ended": {
        send({ type: "list" });
        break;
      }
      case "unavailable": {
        update({ phase: "unavailable" });
        break;
      }
    }
  }
}
