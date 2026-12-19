import type { NativeWebSessionData } from "../native-web-bridge.ts";

export function sampleNativeSession(): NativeWebSessionData {
  return {
    sessionId: "sess_native_embedded",
    user: {
      id: "user_native_embedded",
      fullName: "Native Member",
      firstName: "Native",
      email: "native@okou.ai",
      imageUrl: "https://images.example.test/native.png",
    },
    organization: {
      id: "org_native_embedded",
      name: "Native Workspace",
      imageUrl: "https://images.example.test/org.png",
      hasImage: true,
    },
  };
}

export interface FakeAndroidNativeHost {
  readonly sent: unknown[];
  readonly listenerCount: () => number;
  readonly emitRaw: (data: unknown) => void;
  readonly emitJson: (payload: unknown) => void;
}

export function installAndroidNativeHost(
  signal: AbortSignal,
  onPostMessage?: (parsed: Record<string, unknown>, raw: string) => void,
): FakeAndroidNativeHost {
  const listeners = new Set<(event: MessageEvent<unknown>) => void>();
  const sent: unknown[] = [];

  const host: OkouAndroidNativeWebHost = {
    postMessage(message: string) {
      const parsed = JSON.parse(message) as Record<string, unknown>;
      sent.push(parsed);
      onPostMessage?.(parsed, message);
    },
    addEventListener(type, listener) {
      if (type === "message") {
        listeners.add(listener);
      }
    },
    removeEventListener(type, listener) {
      if (type === "message") {
        listeners.delete(listener);
      }
    },
  };

  Object.defineProperty(window, "okouNativeWeb", {
    configurable: true,
    value: host,
  });
  signal.addEventListener(
    "abort",
    () => {
      Reflect.deleteProperty(window, "okouNativeWeb");
    },
    { once: true },
  );

  const emitRaw = (data: unknown) => {
    const event = new MessageEvent("message", { data });
    for (const listener of Array.from(listeners)) {
      listener(event);
    }
  };

  return {
    sent,
    listenerCount: () => {
      return listeners.size;
    },
    emitRaw,
    emitJson: (payload: unknown) => {
      emitRaw(JSON.stringify(payload));
    },
  };
}

export function installAppleNativeHost(
  signal: AbortSignal,
  handler: (message: unknown) => Promise<unknown>,
): { readonly sent: unknown[] } {
  const sent: unknown[] = [];
  const host: OkouAppleNativeWebHost = {
    postMessage(message: unknown) {
      sent.push(message);
      return handler(message);
    },
  };

  Object.defineProperty(window, "webkit", {
    configurable: true,
    value: { messageHandlers: { okouNativeWeb: host } },
  });
  signal.addEventListener(
    "abort",
    () => {
      Reflect.deleteProperty(window, "webkit");
    },
    { once: true },
  );

  return { sent };
}
