import { interactiveChannel } from "@okouai/core/node-tunnel/browser";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import {
  createDeferredPromise,
  type DeferredPromise,
  detach,
  Reason,
  onDomEventFn,
  throwIfAbort,
} from "../../signals/utils.ts";

type Bytes = Uint8Array<ArrayBuffer>;
type Channel = ReturnType<typeof interactiveChannel>;
export type ClipboardAction =
  { kind: "download"; name: string } | { kind: "copy" | "paste" };
export class ClipboardSizeError extends Error {}
type Result = ClipboardAction | null;
export type ClipboardOperation = Result | Promise<Result>;
export interface ClipboardControls {
  confirm(action: ClipboardAction): Promise<void>;
  dismiss(): void;
}
export interface ClipboardEvents {
  publish(operation: ClipboardOperation): void;
  progress(percent: number): void;
  ready(controls: ClipboardControls | undefined): void;
}

type CommitPaste = (modifier: number) => void;

interface Options extends ClipboardEvents {
  session: NodeTunnelSession;
  ensureFresh?: (() => Promise<void>) | undefined;
  grantId: string;
  canvas: HTMLCanvasElement;
  input: {
    clipboard(enabled: boolean): void;
    holdPaste(): CommitPaste;
    cancelPaste(): void;
  };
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

async function localContent(signal: AbortSignal) {
  // Focus must never prompt for permission or select a local file.
  const permission = await navigator.permissions?.query({
    name: "clipboard-read" as PermissionName,
  });
  signal.throwIfAborted();
  if (permission?.state !== "granted" || !navigator.clipboard?.read) {
    return;
  }
  const [item] = await navigator.clipboard.read();
  signal.throwIfAborted();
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
  paste: CommitPaste | undefined;
  hash?: string;
}

// One outstanding request per direction. Only the helper's commit reply
// releases Paste, never a socket write or a timeout.
class Transfer {
  private enabled = false;
  private modifier = 0xff_eb;
  private queued?: { value: string | Blob; file?: string; paste: CommitPaste };
  private stopped = false;
  private known?: string;
  private request?: DeferredPromise<Result>;
  private action?: { value: ClipboardAction; run: () => Promise<void> };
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
    return this.request !== undefined;
  }
  // Socket writes only enqueue bytes. The request ends at the host's
  // acknowledgement or when the complete download has been saved.
  private async begin(write: () => Promise<void>) {
    this.action = undefined;
    const receipt = createDeferredPromise<Result>(
      { rejection: "owner" },
      this.signal,
    );
    this.request = receipt;
    const exchange = async () => {
      await write();
      return receipt.promise;
    };
    // The caller and the loadable share the complete operation, including
    // preparation and write failures. The reader stays free to deliver the reply.
    const operation = exchange();
    this.options.publish(operation);
    await operation.finally(() => {
      this.signal.throwIfAborted();
      if (this.request === receipt && !receipt.settled()) {
        // A failed write leaves no reply to wait for. Retire just its receipt.
        this.fail(new Error("Clipboard request not sent"));
      }
    });
    await this.sendQueued();
  }
  private complete(value: Result, run?: () => Promise<void>) {
    if (!this.active) {
      return;
    }
    this.action = value && run ? { value, run } : undefined;
    if (this.request) {
      this.request.resolve(value);
      this.request = undefined;
    } else {
      this.options.publish(value);
    }
  }
  private fail(reason: unknown) {
    this.request?.reject(reason);
    this.request = undefined;
    this.upload = undefined;
    this.queued = undefined;
    this.download = undefined;
    this.options.input.cancelPaste();
  }
  async confirm(action: ClipboardAction) {
    if (this.active && this.action?.value === action) {
      await this.action.run();
    }
  }
  dismiss() {
    this.action = undefined;
  }
  private progress(done: number, total: number) {
    if (this.active) {
      this.options.progress(Math.floor((100 * done) / Math.max(1, total)));
    }
  }
  private async copy(kind: number, data: Bytes) {
    const rev = this.revision;
    // A browser may require a user gesture. Keep the remote stream alive
    // and offer an explicit copy for this revision only.
    const [result] = await Promise.allSettled([writeLocal(kind, data)]);
    this.signal.throwIfAborted();
    if (result.status === "rejected") {
      throwIfAbort(result.reason);
    }
    if (!this.active || rev !== this.revision) {
      return;
    }
    if (result.status === "rejected") {
      this.complete({ kind: "copy" }, async () => {
        if (this.active && rev === this.revision) {
          await this.copy(kind, data);
        }
      });
    } else {
      this.complete(null);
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
      throw new ClipboardSizeError("Clipboard item exceeds transfer limits");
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
        this.complete(null);
        return;
      }
      // The host clipboard can change before the next poll. Validate the
      // last committed generation before reusing an already sent item.
      if (this.stamp) {
        await this.requestItem(13, this.stamp);
        return;
      }
    }
    this.known = undefined;
    await this.write(
      kind,
      data,
      file === undefined ? name : Uint8Array.of(name.length, ...name),
    );
  }

  private async sendQueued() {
    const next = this.queued;
    this.queued = undefined;
    if (next && this.active && this.enabled && this.focused) {
      await this.startUpload(next.value, next.paste, next.file);
    }
  }
  private async send(value: string | Blob, paste: boolean, file?: string) {
    if (!this.active || !this.enabled || !value) {
      return;
    }
    if (this.busy) {
      // A focus sync may still be committing when the user presses Paste.
      if (paste && this.upload && !this.queued) {
        this.queued = { value, file, paste: this.options.input.holdPaste() };
      }
      return;
    }
    await this.startUpload(
      value,
      paste ? this.options.input.holdPaste() : undefined,
      file,
    );
  }
  private async startUpload(
    value: string | Blob,
    paste: CommitPaste | undefined,
    file?: string,
  ) {
    this.revision++;
    this.upload = { paste };
    await this.begin(() => {
      return this.uploadItem(value, file);
    });
  }
  private async focus() {
    if (
      !this.enabled ||
      !this.focused ||
      this.busy ||
      this.action?.value.kind === "copy"
    ) {
      return;
    }
    const rev = this.revision;
    const value = await localContent(this.signal);
    this.signal.throwIfAborted();
    if (value && this.active && this.focused && rev === this.revision) {
      await this.send(value, false);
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
    this.complete({ kind: "download", name }, async () => {
      if (!this.active || this.busy || this.revision !== rev) {
        return;
      }
      this.download = { name, size };
      await this.begin(() => {
        return this.requestItem(4, data.subarray(0, 4));
      });
    });
  }
  private requestItem(kind: 4 | 13, id: Bytes) {
    return this.channel.write(Uint8Array.of(...header(kind, 4), ...id));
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
    this.complete(null);
  }
  private acknowledge(stamp: Bytes) {
    const sent = this.upload;
    if (!sent) {
      throw new Error("Unexpected clipboard acknowledgement");
    }
    this.stamp = stamp;
    this.upload = undefined;
    this.known = sent.hash;
    if (sent.paste) {
      if (this.active && this.enabled && this.focused) {
        sent.paste(this.modifier);
      } else {
        this.options.input.cancelPaste();
      }
    }
    if (!sent.paste && !sent.hash) {
      // A drop stages a file. Confirm the same generation when the user
      // later asks to paste it.
      this.complete({ kind: "paste" }, async () => {
        this.options.canvas.focus();
        this.upload = { paste: this.options.input.holdPaste() };
        await this.begin(() => {
          return this.requestItem(13, stamp);
        });
      });
    } else {
      this.complete(null);
    }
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
          this.acknowledge(stamp);
        }
        continue;
      }
      if (size === 0 && kind !== 5) {
        if (kind === 12) {
          return;
        }
        if (kind === 7) {
          this.known = undefined;
          this.stamp = undefined;
          this.fail(new Error("Clipboard request rejected"));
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
      if (this.busy) {
        throw new Error("Clipboard session changed during transfer");
      }
      this.modifier = kind === 11 ? 0xff_e3 : 0xff_eb;
      this.enabled = kind !== 10;
      this.options.input.clipboard(this.enabled);
      this.revision++;
      this.known = undefined;
      this.complete(null);
    } else if (kind === 8) {
      this.known = undefined;
      this.revision++;
      if (!this.busy) {
        this.complete(null);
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
    if (this.busy) {
      this.fail(new Error("Clipboard stream ended"));
    }
  }
}

async function connect(options: Options, signal: AbortSignal) {
  const { session, grantId } = options;
  await options.ensureFresh?.();
  signal.throwIfAborted();
  const stream = await session.openStream("svc:screen", {
    signal,
    authorization: { desktop: grantId },
  });
  signal.throwIfAborted();
  const transfer = new Transfer(options, interactiveChannel(stream), signal);
  transfer.listen();
  options.ready(transfer);
  await transfer.receive().finally(() => {
    if (!signal.aborted) {
      transfer.stop();
      options.ready(undefined);
      stream.reset("closed", "Clipboard ended");
    }
  });
  signal.throwIfAborted();
  return null;
}
async function runClipboard(options: Options, signal: AbortSignal) {
  const session = connect(options, signal);
  const [result] = await Promise.allSettled([session]);
  signal.throwIfAborted();
  if (result.status === "rejected") {
    throwIfAbort(result.reason);
    // An idle channel isn't a pending transfer. Surface a failed connection
    // through the same loadable only once the session has actually failed.
    options.publish(session);
  }
}
export function startClipboard(options: Options, signal: AbortSignal) {
  signal.addEventListener(
    "abort",
    () => {
      options.input.clipboard(false);
    },
    { once: true },
  );
  detach(runClipboard(options, signal), Reason.Daemon, "desktop clipboard");
}
