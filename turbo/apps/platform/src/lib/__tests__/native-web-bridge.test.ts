import { expect, test, vi } from "vitest";
import {
  createNativeWebBridge,
  isNativeWebEmbedded,
  notifyNativeWebHost,
  type NativeWebSessionData,
} from "../native-web-bridge.ts";
import { testContext } from "../../signals/__tests__/test-helpers.ts";

const context = testContext();

function sampleSession(): NativeWebSessionData {
  return {
    sessionId: "sess_native_1",
    user: {
      id: "user_native_1",
      fullName: "Ada Lovelace",
      firstName: "Ada",
      email: "ada@okou.ai",
      imageUrl: "https://images.example.test/ada.png",
    },
    organization: {
      id: "org_native_1",
      name: "Analytical Engine",
      imageUrl: "https://images.example.test/org.png",
      hasImage: true,
    },
  };
}

interface FakeAndroidHost {
  readonly sent: unknown[];
  readonly listenerCount: () => number;
  readonly emitRaw: (data: unknown) => void;
  readonly emitJson: (payload: unknown) => void;
}

function installAndroidHost(
  onPostMessage?: (parsed: Record<string, unknown>, raw: string) => void,
): FakeAndroidHost {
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
  context.signal.addEventListener(
    "abort",
    () => {
      Reflect.deleteProperty(window, "okouNativeWeb");
    },
    { once: true },
  );

  return {
    sent,
    listenerCount: () => {
      return listeners.size;
    },
    emitRaw: (data: unknown) => {
      const event = new MessageEvent("message", { data });
      for (const listener of Array.from(listeners)) {
        listener(event);
      }
    },
    emitJson: (payload: unknown) => {
      const event = new MessageEvent("message", {
        data: JSON.stringify(payload),
      });
      for (const listener of Array.from(listeners)) {
        listener(event);
      }
    },
  };
}

function installAppleHost(handler: (message: unknown) => Promise<unknown>): {
  readonly sent: unknown[];
} {
  const sent: unknown[] = [];
  const host: OkouAppleNativeWebHost = {
    postMessage(message: unknown) {
      sent.push(message);
      return handler(message);
    },
  };

  Object.defineProperty(window, "webkit", {
    configurable: true,
    value: {
      messageHandlers: {
        okouNativeWeb: host,
      },
    },
  });
  context.signal.addEventListener(
    "abort",
    () => {
      Reflect.deleteProperty(window, "webkit");
    },
    { once: true },
  );

  return { sent };
}

test("isNativeWebEmbedded detects absent, Android, and Apple hosts", () => {
  expect(isNativeWebEmbedded()).toBeFalsy();

  installAndroidHost();
  expect(isNativeWebEmbedded()).toBeTruthy();

  Reflect.deleteProperty(window, "okouNativeWeb");
  expect(isNativeWebEmbedded()).toBeFalsy();

  installAppleHost(() => {
    return Promise.resolve({ ok: true, data: {} });
  });
  expect(isNativeWebEmbedded()).toBeTruthy();
});

test("Android transport correlates out-of-order concurrent requests and detaches idle listener", async () => {
  const host = installAndroidHost();
  const bridge = createNativeWebBridge();

  expect(host.listenerCount()).toBe(0);

  const sessionPromise = bridge.getSession(context.signal);
  const tokenPromise = bridge.getToken(
    { forceRefresh: true, organizationId: "org_override" },
    context.signal,
  );
  const reverifyPromise = bridge.reverify(context.signal);

  expect(host.listenerCount()).toBe(1);
  expect(host.sent).toStrictEqual([
    { id: "1", type: "getSession" },
    {
      id: "2",
      type: "getToken",
      forceRefresh: true,
      organizationId: "org_override",
    },
    { id: "3", type: "reverify" },
  ]);

  // Ignore unrelated / malformed JSON frames without disrupting in-flight calls.
  host.emitRaw("{not-valid-json");
  host.emitJson({ id: "999", ok: true, data: { token: "stale" } });
  expect(host.listenerCount()).toBe(1);

  // Reply out of order: 3 -> 2 -> 1.
  host.emitJson({ id: "3", ok: true, data: { verified: true } });
  await expect(reverifyPromise).resolves.toBeTruthy();
  expect(host.listenerCount()).toBe(1);

  host.emitJson({ id: "2", ok: true, data: { token: "jwt_refreshed" } });
  await expect(tokenPromise).resolves.toBe("jwt_refreshed");
  expect(host.listenerCount()).toBe(1);

  host.emitJson({ id: "1", ok: true, data: sampleSession() });
  await expect(sessionPromise).resolves.toStrictEqual(sampleSession());
  expect(host.listenerCount()).toBe(0);
});

test("Android transport rejects invalid envelopes, invalid payloads, and timeouts while cleaning up listeners", async () => {
  const host = installAndroidHost();
  const bridge = createNativeWebBridge(20);

  const badEnvelope = bridge.getSession(context.signal);
  host.emitJson({ id: "1", unexpected: true });
  await expect(badEnvelope).rejects.toThrow(
    "Invalid native web bridge response envelope",
  );
  expect(host.listenerCount()).toBe(0);

  const badPayload = bridge.getSession(context.signal);
  host.emitJson({ id: "2", ok: true, data: { sessionId: "" } });
  await expect(badPayload).rejects.toThrow(
    "Invalid native web bridge getSession response payload",
  );
  expect(host.listenerCount()).toBe(0);

  const nullToken = bridge.getToken(undefined, context.signal);
  host.emitJson({ id: "3", ok: true, data: { token: null } });
  await expect(nullToken).resolves.toBeNull();

  const emptyToken = bridge.getToken(undefined, context.signal);
  host.emitJson({ id: "4", ok: true, data: { token: "" } });
  await expect(emptyToken).resolves.toBeNull();

  // Short timeout cleans up pending request and detaches listener.
  const timedOut = bridge.getToken(undefined, context.signal);
  expect(host.listenerCount()).toBe(1);
  await expect(timedOut).rejects.toMatchObject({ name: "TimeoutError" });
  expect(host.listenerCount()).toBe(0);
});

test("Android transport cleans up pending entry and detaches listener when postMessage throws synchronously", async () => {
  const host = installAndroidHost(() => {
    throw new Error("WebView IPC unavailable");
  });
  const bridge = createNativeWebBridge();

  await expect(bridge.getSession(context.signal)).rejects.toThrow(
    "WebView IPC unavailable",
  );
  expect(host.listenerCount()).toBe(0);
});

test("Apple Promise transport supports object and JSON replies, error envelopes, and fire-and-forget notifications", async () => {
  const replySpy = vi.fn<(message: unknown) => Promise<unknown>>(
    (message: unknown) => {
      const request = message as { readonly type: string };
      if (request.type === "getSession") {
        return Promise.resolve({ ok: true, data: sampleSession() });
      }
      if (request.type === "getToken") {
        return Promise.resolve(
          JSON.stringify({ ok: true, data: { token: "apple_jwt_1" } }),
        );
      }
      if (request.type === "reverify") {
        return Promise.resolve({ ok: false, error: "Biometric unavailable" });
      }
      return Promise.reject(new Error("Host ignored notification"));
    },
  );
  const { sent } = installAppleHost(replySpy);
  const bridge = createNativeWebBridge();

  await expect(bridge.getSession(context.signal)).resolves.toStrictEqual(
    sampleSession(),
  );
  await expect(
    bridge.getToken(
      { forceRefresh: true, organizationId: "org_apple" },
      context.signal,
    ),
  ).resolves.toBe("apple_jwt_1");
  await expect(bridge.reverify(context.signal)).rejects.toThrow(
    "Biometric unavailable",
  );

  notifyNativeWebHost({ type: "close", reason: "settings_dismissed" });
  notifyNativeWebHost({ type: "workspaceUpdated" });

  expect(sent).toStrictEqual([
    { id: "1", type: "getSession" },
    {
      id: "2",
      type: "getToken",
      forceRefresh: true,
      organizationId: "org_apple",
    },
    { id: "3", type: "reverify" },
    { type: "close", reason: "settings_dismissed" },
    { type: "workspaceUpdated" },
  ]);
});
