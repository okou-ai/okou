import { browserActiveSessionSchema } from "@okouai/api-contracts/contracts/browser";
import type { RunnerBrowserCreateInput } from "@okouai/api-contracts/contracts/runner-browser";
import {
  enum as zEnum,
  iso,
  literal,
  number,
  strictObject,
  string,
  unknown as zUnknown,
  uuid,
  type ZodType,
  type infer as zInfer,
} from "zod";

import { ApiRequestError } from "../../lib/api/core/client-factory";
import {
  invokeRunnerRpc,
  rpcErrorSchema,
  RunnerRpcProtocolError,
  type RunnerRpcLocalFailure,
  type RunnerRpcResponseReader,
} from "../../lib/runner-rpc";

const MAX_RESPONSE_BYTES = 24 * 1024 + 1; // runner-rpc-proto frame limit plus newline.
const browserSchema = browserActiveSessionSchema.omit({
  liveUrl: true,
  window: true,
});
const openSchema = strictObject({ ok: literal(true), browser: browserSchema });
const restartSchema = strictObject({ ok: literal(true) });
const diagnoseSchema = strictObject({
  ok: literal(true),
  lastProxyExit: strictObject({
    reason: zEnum([
      "owner-cancelled",
      "upstream-socket-closed",
      "upstream-socket-error",
      "control-transport-retired",
      "native-client-aborted",
      "window-removed",
      "window-refresh-failed",
      "window-cleanup-failed",
      "last-client-disconnected",
      "unclaimed-listener-timeout",
      "startup-failed",
      "closed",
    ]),
    closeCode: number().int().min(1000).max(4999).optional(),
    instanceId: uuid(),
    closedAt: iso.datetime(),
  }).nullable(),
});
const businessFailureSchema = strictObject({
  ok: literal(false),
  error: strictObject({
    status: number().int().min(400).max(599),
    code: string().regex(/^[A-Z0-9_]{1,128}$/u),
    message: string().min(1).max(2048),
  }),
});
const resultEnvelopeSchema = strictObject({
  type: literal("result"),
  data: zUnknown(),
});

export type AttachedBrowser = zInfer<typeof browserSchema>;

class BrowserResponse<T> implements RunnerRpcResponseReader<T> {
  private chunks: Buffer[] = [];
  private bytes = 0;
  private outcome?: { value: T } | { error: Error };

  constructor(private readonly schema: ZodType<T>) {}

  async read(chunk: unknown, _json: boolean, signal: AbortSignal) {
    signal.throwIfAborted();
    if (!Buffer.isBuffer(chunk)) throw new RunnerRpcProtocolError();
    this.bytes += chunk.length;
    if (this.bytes > MAX_RESPONSE_BYTES) throw new RunnerRpcProtocolError();
    this.chunks.push(chunk);
  }

  finish(code: number | null, termination: NodeJS.Signals | null) {
    const line = Buffer.concat(this.chunks, this.bytes);
    const newline = line.indexOf(10);
    if (termination !== null || newline < 0 || newline !== line.length - 1) {
      throw new RunnerRpcProtocolError();
    }
    let raw: unknown;
    try {
      raw = JSON.parse(
        new TextDecoder("utf-8", { fatal: true }).decode(
          line.subarray(0, newline),
        ),
      );
    } catch {
      throw new RunnerRpcProtocolError();
    }
    if (code === 1) {
      const failure = rpcErrorSchema.safeParse(raw);
      if (!failure.success) throw new RunnerRpcProtocolError();
      const { code: reason, delivery } = failure.data;
      this.setFailure(reason, delivery);
      return;
    }
    const envelope = resultEnvelopeSchema.safeParse(raw);
    if (code !== 0 || !envelope.success) throw new RunnerRpcProtocolError();
    const businessFailure = businessFailureSchema.safeParse(envelope.data.data);
    if (businessFailure.success) {
      const { message, code, status } = businessFailure.data.error;
      this.outcome = { error: new ApiRequestError(message, code, status) };
      return;
    }
    const result = this.schema.safeParse(envelope.data.data);
    if (!result.success) throw new RunnerRpcProtocolError();
    this.outcome = { value: result.data };
  }

  fail(reason: RunnerRpcLocalFailure, delivery: "not_started" | "unknown") {
    this.setFailure(reason, delivery);
  }

  private setFailure(reason: string, delivery: string) {
    this.outcome = {
      error: new Error(
        `Browser Runner RPC failed (${reason}, delivery: ${delivery}). Inspect the current Browser state before continuing.`,
      ),
    };
  }

  output(): T {
    if (!this.outcome) throw new RunnerRpcProtocolError();
    if ("error" in this.outcome) throw this.outcome.error;
    return this.outcome.value;
  }
}

export async function useBrowserViaRpc() {
  return (
    await invokeRunnerRpc("browser.use", {}, new BrowserResponse(openSchema))
  ).browser;
}

export async function createBrowserViaRpc(request: RunnerBrowserCreateInput) {
  return (
    await invokeRunnerRpc(
      "browser.create",
      request,
      new BrowserResponse(openSchema),
    )
  ).browser;
}

export async function restartBrowserViaRpc(instanceId: string): Promise<void> {
  await invokeRunnerRpc(
    "browser.restart",
    { instanceId },
    new BrowserResponse(restartSchema),
  );
}

export async function diagnoseBrowserViaRpc() {
  return (
    await invokeRunnerRpc(
      "browser.diagnose",
      {},
      new BrowserResponse(diagnoseSchema),
    )
  ).lastProxyExit;
}
