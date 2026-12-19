import { expect, test, vi } from "vitest";
import {
  createNativeWebBridge,
  isNativeWebEmbedded,
  notifyNativeWebHost,
} from "../native-web-bridge.ts";
import { testContext } from "../../signals/__tests__/test-helpers.ts";
import {
  installWebKitMessageHandler,
  installWebMessageBridge,
  sampleNativeSession,
} from "./native-web-bridge-test-helpers.ts";

const context = testContext();

test("isNativeWebEmbedded detects absent, WebMessage, and WebKit bridges", () => {
  expect(isNativeWebEmbedded()).toBeFalsy();

  installWebMessageBridge(context.signal);
  expect(isNativeWebEmbedded()).toBeTruthy();

  Reflect.deleteProperty(window, "__okouNativeWeb");
  expect(isNativeWebEmbedded()).toBeFalsy();

  installWebKitMessageHandler(context.signal, () => {
    return Promise.resolve({ ok: true, data: {} });
  });
  expect(isNativeWebEmbedded()).toBeTruthy();
});

test("WebMessage transport correlates out-of-order concurrent requests and removes listeners on settle", async () => {
  const host = installWebMessageBridge(context.signal);
  const bridge = createNativeWebBridge();

  expect(host.listenerCount()).toBe(0);

  const sessionPromise = bridge.getSession(context.signal);
  const tokenPromise = bridge.getToken(
    { forceRefresh: true, organizationId: "org_override" },
    context.signal,
  );
  const reverifyPromise = bridge.reverify(context.signal);

  expect(host.listenerCount()).toBe(3);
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
  expect(host.listenerCount()).toBe(3);

  // Reply out of order: 3 -> 2 -> 1.
  host.emitJson({ id: "3", ok: true, data: { verified: true } });
  await expect(reverifyPromise).resolves.toBeTruthy();
  expect(host.listenerCount()).toBe(2);

  host.emitJson({ id: "2", ok: true, data: { token: "jwt_refreshed" } });
  await expect(tokenPromise).resolves.toBe("jwt_refreshed");
  expect(host.listenerCount()).toBe(1);

  host.emitJson({ id: "1", ok: true, data: sampleNativeSession() });
  await expect(sessionPromise).resolves.toStrictEqual(sampleNativeSession());
  expect(host.listenerCount()).toBe(0);
});

test("WebMessage transport rejects invalid envelopes, invalid payloads, timeouts, and sync throws while cleaning up listeners", async () => {
  const host = installWebMessageBridge(context.signal);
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

  const timedOut = bridge.getToken(undefined, context.signal);
  expect(host.listenerCount()).toBe(1);
  await expect(timedOut).rejects.toMatchObject({ name: "TimeoutError" });
  expect(host.listenerCount()).toBe(0);

  const throwingHost = installWebMessageBridge(context.signal, () => {
    throw new Error("WebView IPC unavailable");
  });
  await expect(bridge.getSession(context.signal)).rejects.toThrow(
    "WebView IPC unavailable",
  );
  expect(throwingHost.listenerCount()).toBe(0);
});

test("WebKit Promise transport supports object and JSON replies, error envelopes, and fire-and-forget notifications", async () => {
  const replySpy = vi.fn<(message: unknown) => Promise<unknown>>(
    (message: unknown) => {
      const request = message as { readonly type: string };
      if (request.type === "getSession") {
        return Promise.resolve({ ok: true, data: sampleNativeSession() });
      }
      if (request.type === "getToken") {
        return Promise.resolve(
          JSON.stringify({ ok: true, data: { token: "webkit_jwt_1" } }),
        );
      }
      if (request.type === "reverify") {
        return Promise.resolve({ ok: false, error: "Biometric unavailable" });
      }
      return Promise.reject(new Error("Host ignored notification"));
    },
  );
  const { sent } = installWebKitMessageHandler(context.signal, replySpy);
  const bridge = createNativeWebBridge();

  await expect(bridge.getSession(context.signal)).resolves.toStrictEqual(
    sampleNativeSession(),
  );
  await expect(
    bridge.getToken(
      { forceRefresh: true, organizationId: "org_webkit" },
      context.signal,
    ),
  ).resolves.toBe("webkit_jwt_1");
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
      organizationId: "org_webkit",
    },
    { id: "3", type: "reverify" },
    { type: "close", reason: "settings_dismissed" },
    { type: "workspaceUpdated" },
  ]);
});
