import { secureDesktopStream } from "@okouai/core/node-tunnel/browser";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import { onDomEventFn } from "../../signals/utils.ts";

type Bytes = Uint8Array<ArrayBuffer>;
type Channel = Awaited<ReturnType<typeof secureDesktopStream>>;
export type ClipboardNotice =
  | { kind: "busy"; progress: number }
  | { kind: "failed" | "tooLarge" }
  | { kind: "download"; name: string; act: () => Promise<void> }
  | { kind: "copy" | "paste"; act: () => Promise<void> | void };

interface Options {
  session: NodeTunnelSession;
  pairingKey: string;
  canvas: HTMLCanvasElement;
  input: {
    clipboard(enabled: boolean): void;
    holdPaste(): void;
    finishPaste(modifier?: number): void;
  };
  publish: (notice: ClipboardNotice | null) => void;
}

const textLimit = 1 << 20;
const imageLimit = 16 << 20;
const fileLimit = 64 << 20;
const block = 48 * 1024;

function header(kind: number, size: number) {
  const data = new Uint8Array(5);
  data[0] = kind;
  new DataView(data.buffer).setUint32(1, size);
  return data;
}

async function digest(kind: number, bytes: Bytes) {
  const hash = await crypto.subtle.digest("SHA-256", bytes);
  return String.fromCharCode(kind, ...new Uint8Array(hash));
}

function filename(name: string) {
  return name.replaceAll(/[/:\\]/gu, "_").replace(/^\.+/u, "_");
}

async function localContent() {
  // Focus must never prompt for permission or select a local file.
  const permission = await navigator.permissions.query({
    name: "clipboard-read" as PermissionName,
  });
  if (permission.state !== "granted") {
    return;
  }
  const [item] = await navigator.clipboard.read();
  if (item?.types.includes("image/png")) {
    return item.getType("image/png");
  }
  if (item?.types.includes("text/plain")) {
    return (await item.getType("text/plain")).text();
  }
  return undefined;
}

async function writeLocal(kind: number, bytes: Bytes) {
  if (kind === 1) {
    await navigator.clipboard.writeText(
      new TextDecoder("utf-8", { fatal: true }).decode(bytes),
    );
  } else {
    const blob = new Blob([bytes], { type: "image/png" });
    await navigator.clipboard.write([new ClipboardItem({ "image/png": blob })]);
  }
}

function save(name: string, parts: Bytes[]) {
  const link = document.createElement("a");
  link.download = name;
  link.href = URL.createObjectURL(new Blob(parts));
  link.click();
  URL.revokeObjectURL(link.href);
}

async function prepareItem(value: string | Blob, file?: string) {
  const kind = file !== undefined ? 5 : typeof value === "string" ? 1 : 2;
  const name =
    file !== undefined
      ? new TextEncoder().encode(filename(file))
      : new Uint8Array();
  const limit = kind === 5 ? fileLimit : kind === 2 ? imageLimit : textLimit;
  if (
    (typeof value === "string" ? value.length : value.size) > limit ||
    name.length > 255 ||
    (file !== undefined && !name.length)
  ) {
    return undefined;
  }
  const data =
    typeof value === "string"
      ? new TextEncoder().encode(value)
      : new Uint8Array(await value.arrayBuffer());
  if (data.length > limit) {
    return undefined;
  }
  return { kind, name, data };
}

interface Upload {
  paste: boolean;
  hash?: string;
}

// One outstanding request per direction. Only the helper's commit reply
// releases Paste, never a socket write or a timeout.
class Transfer {
  private enabled = false;
  private modifier = 0xff_eb;
  private queued?: { value: string | Blob; file?: string };
  private stopped = false;
  private known?: string;
  private manualCopy = false;
  private stamp?: Bytes;
  private upload?: Upload;
  private download?: { name: string; size: number };
  private revision = 0;
  constructor(
    private options: Options,
    private channel: Channel,
    private signal: AbortSignal,
  ) {}

  private get active() {
    return !this.stopped && !this.signal.aborted;
  }
  private get focused() {
    return (
      this.options.canvas === document.activeElement && document.hasFocus()
    );
  }
  private get busy() {
    return Boolean(this.download || this.upload);
  }
  private status(notice: ClipboardNotice | null) {
    if (this.active) {
      this.manualCopy = notice?.kind === "copy";
      this.options.publish(notice);
    }
  }
  private progress(done: number, total: number) {
    this.status({
      kind: "busy",
      progress: Math.floor((100 * done) / Math.max(1, total)),
    });
  }
  private paste() {
    this.options.input.finishPaste(
      this.active && this.enabled && this.focused ? this.modifier : undefined,
    );
  }
  private async copy(kind: number, data: Bytes) {
    const rev = this.revision;
    const [result] = await Promise.allSettled([writeLocal(kind, data)]);
    if (!this.active || rev !== this.revision) {
      return;
    }
    if (result.status === "rejected") {
      this.status({
        kind: "copy",
        act: async () => {
          if (this.active && rev === this.revision) {
            await this.copy(kind, data);
          }
        },
      });
    } else {
      this.status(null);
    }
  }
  private async write(kind: number, data: Bytes, name: Bytes) {
    const total = data.length + name.length;
    await this.channel.write(header(kind, total));
    if (name.length) {
      await this.channel.write(name);
    }
    for (let pos = 0; pos < data.length; pos += block) {
      if (!this.active) {
        return;
      }
      const chunk = data.subarray(pos, pos + block);
      await this.channel.write(chunk);
      if (total > block && this.upload) {
        this.progress(pos + chunk.length + name.length, total);
      }
    }
  }
  private async uploadItem(value: string | Blob, file?: string) {
    const payload = await prepareItem(value, file);
    if (!this.active || !this.enabled || !this.upload) {
      return;
    }
    if (!payload) {
      this.options.input.finishPaste();
      this.upload = undefined;
      this.queued = undefined;
      this.status({ kind: "tooLarge" });
      return;
    }
    const { kind, data, name } = payload;
    const hash = kind === 5 ? undefined : await digest(kind, data);
    if (!this.active || !this.enabled || !this.upload) {
      return;
    }
    this.upload.hash = hash;
    if (hash && this.known === hash) {
      if (!this.upload.paste) {
        this.upload = undefined;
        await this.sendQueued();
        return;
      }
      // The host clipboard can change before the next poll. Validate the
      // last committed generation before reusing an already sent item.
      if (this.stamp) {
        await this.channel.write(
          Uint8Array.of(...header(13, 4), ...this.stamp),
        );
        return;
      }
    }
    this.known = undefined;
    if (data.length > block || this.upload.paste) {
      this.progress(0, data.length);
    }
    await this.write(
      kind,
      data,
      file === undefined ? name : Uint8Array.of(name.length, ...name),
    );
  }

  private async sendQueued() {
    const next = this.queued;
    this.queued = undefined;
    if (next && this.focused) {
      await this.send(next.value, true, next.file);
    }
  }
  private async send(value: string | Blob, paste: boolean, file?: string) {
    if (!this.active || !this.enabled || !value) {
      return;
    }
    if (this.busy) {
      // A focus sync may still be committing when the user presses Paste.
      if (paste && this.upload && !this.queued) {
        this.queued = { value, file };
        this.options.input.holdPaste();
      }
      return;
    }
    if (paste) {
      this.options.input.holdPaste();
    }
    this.revision++;
    this.upload = { paste };
    const [result] = await Promise.allSettled([this.uploadItem(value, file)]);
    if (this.active && result.status === "rejected") {
      this.upload = undefined;
      this.queued = undefined;
      this.options.input.finishPaste();
      this.status({ kind: "failed" });
    }
  }
  private async focus() {
    if (!this.enabled || !this.focused || this.busy || this.manualCopy) {
      return;
    }
    const rev = this.revision;
    const [result] = await Promise.allSettled([localContent()]);
    if (
      this.focused &&
      rev === this.revision &&
      result.status === "fulfilled" &&
      result.value
    ) {
      await this.send(result.value, false);
    }
  }
  listen() {
    const { canvas } = this.options;
    const { signal } = this;
    canvas.addEventListener(
      "paste",
      onDomEventFn(async (event: ClipboardEvent) => {
        if (!this.enabled || !this.active || !event.clipboardData) {
          return;
        }
        event.preventDefault();
        event.stopPropagation();
        const file = event.clipboardData.files[0];
        if (file) {
          const image = file.type === "image/png" && file.name === "image.png";
          await this.send(file, true, image ? undefined : file.name);
        } else {
          await this.send(event.clipboardData.getData("text/plain"), true);
        }
      }),
      { signal },
    );
    canvas.addEventListener(
      "dragover",
      (event) => {
        if (
          this.active &&
          this.enabled &&
          event.dataTransfer?.types.includes("Files")
        ) {
          event.preventDefault();
        }
      },
      { signal },
    );
    canvas.addEventListener(
      "drop",
      onDomEventFn(async (event: DragEvent) => {
        if (!this.active || !this.enabled || !event.dataTransfer) {
          return;
        }
        event.preventDefault();
        event.stopPropagation();
        const file = event.dataTransfer.files[0];
        if (file) {
          await this.send(file, false, file.name);
        }
      }),
      { signal },
    );
    window.addEventListener(
      "focus",
      onDomEventFn(async () => {
        if (this.active) {
          await this.focus();
        }
      }),
      { signal },
    );
    canvas.addEventListener(
      "blur",
      () => {
        this.queued = undefined;
      },
      { signal },
    );
  }
  private offer(data: Bytes) {
    const name = filename(
      new TextDecoder("utf-8", { fatal: true }).decode(data.subarray(8)),
    );
    const size = new DataView(data.buffer).getUint32(4);
    if (!name || size > fileLimit) {
      throw new Error("Invalid clipboard file");
    }
    const rev = this.revision;
    this.status({
      kind: "download",
      name,
      act: async () => {
        if (!this.active || this.busy || this.revision !== rev) {
          return;
        }
        this.download = { name, size };
        this.progress(0, size);
        const [result] = await Promise.allSettled([
          this.channel.write(
            Uint8Array.of(...header(4, 4), ...data.subarray(0, 4)),
          ),
        ]);
        if (result.status === "rejected") {
          this.download = undefined;
          this.status({ kind: "failed" });
        }
      },
    });
  }
  private async file(size: number) {
    const item = this.download;
    if (!item || size !== item.size) {
      throw new Error("Unexpected clipboard download");
    }
    const parts: Bytes[] = [];
    for (let pos = 0; pos < size; pos += block) {
      const part = await this.channel.read(Math.min(size - pos, block));
      parts.push(part);
      this.progress(pos + part.length, size);
    }
    if (this.active) {
      save(item.name, parts);
    }
    this.download = undefined;
    this.status(null);
  }
  private async acknowledge(stamp?: Bytes) {
    const ok = Boolean(stamp);
    this.stamp = stamp;
    const sent = this.upload;
    this.upload = undefined;
    this.download = undefined;
    this.known = ok ? sent?.hash : undefined;
    this.status(ok ? null : { kind: "failed" });
    if (!stamp || !sent) {
      this.queued = undefined;
      this.options.input.finishPaste();
      return;
    }
    if (sent.paste) {
      this.paste();
    } else if (!sent.hash) {
      const rev = this.revision;
      this.status({
        kind: "paste",
        act: async () => {
          if (!this.active || this.busy || this.revision !== rev) {
            return;
          }
          this.options.canvas.focus();
          this.options.input.holdPaste();
          this.upload = { paste: true };
          this.progress(0, 1);
          const [result] = await Promise.allSettled([
            this.channel.write(Uint8Array.of(...header(13, 4), ...stamp)),
          ]);
          if (this.active && result.status === "rejected") {
            await this.acknowledge();
          }
        },
      });
    }
    await this.sendQueued();
  }
  async receive() {
    while (this.active) {
      const frame = new DataView((await this.channel.read(5)).buffer);
      const kind = frame.getUint8(0);
      const size = frame.getUint32(1);
      if (!this.active) {
        return;
      }
      if (kind === 6 && size === 4) {
        const stamp = await this.channel.read(4);
        if (this.active) {
          await this.acknowledge(stamp);
        }
        continue;
      }
      if (size === 0 && kind !== 5) {
        if (kind === 12) {
          return;
        }
        if (kind === 10 && this.busy) {
          throw new Error("Clipboard locked during transfer");
        }
        if (kind === 7) {
          await this.acknowledge();
        } else {
          this.control(kind);
        }
        continue;
      }
      await this.payload(kind, size);
    }
  }
  private control(kind: number) {
    this.stamp = undefined;
    if (kind === 9 || kind === 10 || kind === 11) {
      this.modifier = kind === 11 ? 0xff_e3 : 0xff_eb;
      this.enabled = kind !== 10;
      if (!this.enabled) {
        this.upload = undefined;
        this.queued = undefined;
        this.download = undefined;
      }
      this.options.input.clipboard(this.enabled);
      this.revision++;
      this.known = undefined;
      this.status(null);
    } else if (kind === 8) {
      this.known = undefined;
      this.revision++;
      if (!this.busy) {
        this.status(null);
      }
    } else {
      throw new Error("Invalid clipboard command");
    }
  }
  private async payload(kind: number, size: number) {
    if (!this.enabled) {
      throw new Error("Inactive clipboard");
    } else if (kind === 5) {
      await this.file(size);
    } else if (kind === 3 && size > 8 && size <= 263) {
      const data = await this.channel.read(size);
      if (!this.busy) {
        this.offer(data);
      }
    } else if (
      size > 0 &&
      ((kind === 1 && size <= textLimit) || (kind === 2 && size <= imageLimit))
    ) {
      const data = await this.channel.read(size);
      if (!this.busy && this.active && this.focused) {
        const rev = this.revision;
        const hash = await digest(kind, data);
        if (
          this.active &&
          this.focused &&
          rev === this.revision &&
          this.known !== hash
        ) {
          this.known = hash;
          await this.copy(kind, data);
        }
      }
    } else {
      throw new Error("Invalid clipboard packet");
    }
  }
  stop() {
    this.stopped = true;
    this.options.input.clipboard(false);
  }
}

async function connect(options: Options, signal: AbortSignal) {
  const { session, pairingKey } = options;
  const stream = await session.openStream("svc:screen", { signal });
  const channel = await secureDesktopStream(
    stream,
    pairingKey,
    "okou-clipboard-v1",
  );
  signal.throwIfAborted();
  const transfer = new Transfer(options, channel, signal);
  transfer.listen();
  const [result] = await Promise.allSettled([transfer.receive()]);
  if (!signal.aborted) {
    transfer.stop();
    stream.reset("closed", "Clipboard ended");
    if (result.status === "rejected") {
      throw result.reason;
    }
  }
}
export async function runClipboard(options: Options, signal: AbortSignal) {
  signal.addEventListener(
    "abort",
    () => {
      options.input.clipboard(false);
    },
    { once: true },
  );
  const [result] = await Promise.allSettled([connect(options, signal)]);
  if (!signal.aborted && result.status === "rejected") {
    options.publish({ kind: "failed" });
  }
}
