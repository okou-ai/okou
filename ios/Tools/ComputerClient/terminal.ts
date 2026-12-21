import { init, Terminal, FitAddon } from "ghostty-web";
import { terminalChannel } from "@okouai/core/node-tunnel/terminal";
import type { NodeTunnelStream } from "@okouai/core/node-tunnel/session";
import { show } from "./client";

interface Options {
  stream: NodeTunnelStream;
  signal: AbortSignal;
  viewport: HTMLElement;
  disconnected: () => void;
  resume?: string;
}

export async function runTerminal(options: Options) {
  const { stream, signal, viewport, disconnected, resume } = options;
  const channel = terminalChannel(stream);
  await init();
  signal.throwIfAborted();
  const terminal = new Terminal({
    fontSize: 13,
    cursorBlink: true,
    theme: { background: "#101113" },
  });
  const fit = new FitAddon();
  terminal.loadAddon(fit);
  terminal.open(viewport);
  let current: string | undefined;
  let ids: string[] = [];
  let titles: Record<string, string> | undefined;
  let control = false;
  let first = true;
  let pending = Promise.resolve();
  let queued = 0;
  let waitingForList = false;
  let watching = false;
  let interval: ReturnType<typeof setInterval> | undefined;
  function send(request: Parameters<typeof channel.send>[0]) {
    if (signal.aborted) return;
    const cost = request.type === "input" ? request.data.length : 1;
    queued += cost;
    if (queued > 262144) {
      disconnected();
      return;
    }
    pending = pending
      .then(async () => {
        if (!signal.aborted) await channel.send(request);
        queued -= cost;
      })
      .catch(disconnected);
  }

  function list() {
    if (watching || waitingForList) return;
    waitingForList = true;
    send({ type: "list", watch: true });
  }
  function publish() {
    show("ready", {
      ids,
      titles: titles ?? {},
      current: current ?? "",
      control,
    });
  }
  function resize() {
    const size = fit.proposeDimensions();
    if (!control || !current || !size) return;
    const cols = Math.max(2, Math.min(400, size.cols));
    const rows = Math.max(2, Math.min(160, size.rows));
    if (cols !== terminal.cols || rows !== terminal.rows) {
      send({ type: "resize", id: current, cols, rows });
    }
  }
  function type(data: string) {
    if (!current || !control) return;
    let part = "";
    for (const character of data) {
      part += character;
      if (part.length >= 8192) {
        send({ type: "input", id: current, data: part });
        part = "";
      }
    }
    if (part) send({ type: "input", id: current, data: part });
  }
  terminal.onData(type);
  window.addEventListener("resize", resize, { signal });
  signal.addEventListener(
    "abort",
    () => {
      clearInterval(interval);
      terminal.dispose();
    },
    { once: true },
  );
  window.computerInput = ({ action, value }) => {
    if (signal.aborted) return;
    if (action === "text" && value) type(value);
    if (
      action === "create" ||
      (action === "attach" && value && ids.includes(value))
    ) {
      control = false;
      publish();
      if (action === "create") send({ type: "create" });
      else if (value) send({ type: "attach", id: value });
    } else if (
      (action === "take" || action === "end") &&
      current &&
      current === value
    ) {
      send({ type: action, id: current });
    }
  };
  list();
  while (!signal.aborted) {
    const message = await channel.receive();
    signal.throwIfAborted();
    switch (message.type) {
      case "list": {
        waitingForList = false;
        ids = [
          ...ids.filter((id) => message.ids.includes(id)),
          ...message.ids.filter((id) => !ids.includes(id)),
        ];
        titles = message.titles;
        if (first) {
          first = false;
          watching = message.watch === true;
          // Remove once the minimum Node and Desktop versions both support watch.
          if (!watching) interval = setInterval(list, 3000);
          if (resume && ids.includes(resume))
            send({ type: "attach", id: resume });
          else if (!ids.length) send({ type: "create" });
          else if (ids.length === 1) send({ type: "attach", id: ids[0]! });
        }
        break;
      }
      case "snapshot":
        control = false;
        current = message.id;
        terminal.reset();
        terminal.resize(message.cols, message.rows);
        terminal.clear();
        list();
        break;
      case "control":
        control = message.control;
        resize();
        break;
      case "size":
        terminal.resize(message.cols, message.rows);
        continue;
      case "output":
        terminal.write(
          Uint8Array.from(atob(message.data), (ch) => ch.charCodeAt(0)),
        );
        continue;
      case "detached":
        current = undefined;
        control = false;
        terminal.reset();
        terminal.clear();
        list();
        break;
      case "ended":
        list();
        break;
      case "unavailable":
        show("unavailable");
        list();
        continue;
    }
    publish();
  }
}
