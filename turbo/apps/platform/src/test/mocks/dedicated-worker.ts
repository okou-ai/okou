import { detach, Reason } from "../../signals/utils.ts";

/** Browser transport boundary; the worker can publish multiple messages per request. */
export function mockDedicatedWorker(
  respond: (
    message: unknown,
    emit: (value: unknown) => void,
  ) => Promise<unknown>,
  signal: AbortSignal,
): () => void {
  const canvas = HTMLCanvasElement.prototype;
  const transfer = Object.getOwnPropertyDescriptor(
    canvas,
    "transferControlToOffscreen",
  );
  Object.defineProperty(canvas, "transferControlToOffscreen", {
    configurable: true,
    value(this: HTMLCanvasElement) {
      return { width: this.width, height: this.height };
    },
  });
  const descriptor = Object.getOwnPropertyDescriptor(globalThis, "Worker");
  class DedicatedWorkerMock extends EventTarget {
    private terminated = false;

    postMessage(message: unknown): void {
      detach(
        this.deliver(message),
        Reason.DomCallback,
        "mock dedicated worker response",
      );
    }

    private async deliver(message: unknown): Promise<void> {
      const data = await respond(message, (value) => {
        this.emit(value);
      });
      this.emit(data);
    }

    private emit(data: unknown) {
      if (data !== undefined && !this.terminated && !signal.aborted) {
        this.dispatchEvent(new MessageEvent("message", { data }));
      }
    }

    terminate(): void {
      this.terminated = true;
    }
  }
  Object.defineProperty(globalThis, "Worker", {
    configurable: true,
    writable: true,
    value: DedicatedWorkerMock,
  });
  return () => {
    if (transfer) {
      Object.defineProperty(canvas, "transferControlToOffscreen", transfer);
    } else {
      Reflect.deleteProperty(canvas, "transferControlToOffscreen");
    }
    if (descriptor) {
      Object.defineProperty(globalThis, "Worker", descriptor);
    } else {
      Reflect.deleteProperty(globalThis, "Worker");
    }
  };
}
