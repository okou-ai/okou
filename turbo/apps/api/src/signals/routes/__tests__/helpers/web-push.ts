import {
  createDecipheriv,
  createECDH,
  hkdfSync,
  randomBytes,
  randomUUID,
  type ECDH,
} from "node:crypto";
import { http, HttpResponse } from "msw";
import { expect, vi } from "vitest";
import { object, url } from "zod";
import type { TestContext } from "../../../../__tests__/test-context";
import { mockOptionalEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { createDeferredPromise } from "../../../utils";
import type { ApiTestUser } from "./api-bdd";
import { createUserConfigBddApi } from "./api-bdd-user-config";

// RFC 8291 uses one authenticated aes128gcm record per Web Push message.
function decryptPush(body: Buffer, receiver: ECDH, auth: Buffer) {
  const salt = body.subarray(0, 16);
  const recordSize = body.readUInt32BE(16);
  const keyLength = body.readUInt8(20);
  expect(keyLength).toBe(65);
  const sender = body.subarray(21, 21 + keyLength);
  const record = body.subarray(21 + keyLength);
  expect(record.length).toBeLessThanOrEqual(recordSize);
  const info = Buffer.concat([
    Buffer.from("WebPush: info\0"),
    receiver.getPublicKey(),
    sender,
  ]);
  const secret = Buffer.from(
    hkdfSync("sha256", receiver.computeSecret(sender), auth, info, 32),
  );
  const key = Buffer.from(
    hkdfSync("sha256", secret, salt, "Content-Encoding: aes128gcm\0", 16),
  );
  const nonce = Buffer.from(
    hkdfSync("sha256", secret, salt, "Content-Encoding: nonce\0", 12),
  );
  const decipher = createDecipheriv("aes-128-gcm", key, nonce, {
    authTagLength: 16,
  });
  decipher.setAuthTag(record.subarray(-16));
  const plaintext = Buffer.concat([
    decipher.update(record.subarray(0, -16)),
    decipher.final(),
  ]);
  const delimiter = plaintext.lastIndexOf(2);
  expect(delimiter).toBeGreaterThanOrEqual(0);
  const padding = plaintext.subarray(delimiter + 1);
  expect(padding).toStrictEqual(Buffer.alloc(padding.length));
  return object({ url: url() }).parse(
    JSON.parse(plaintext.toString("utf8", 0, delimiter)),
  );
}

export async function createWebPushProvider(context: TestContext) {
  const webpush = await vi.importActual<typeof import("web-push")>("web-push");
  const vapid = webpush.generateVAPIDKeys();
  context.mocks.webpush.sendNotification.mockImplementation(
    webpush.sendNotification,
  );

  const api = createUserConfigBddApi(context);
  async function subscribe(actor: ApiTestUser) {
    const receiver = createECDH("prime256v1");
    const auth = randomBytes(16);
    const endpoint = `https://push.example.test/send/${randomUUID()}`;
    const keys = {
      p256dh: receiver.generateKeys().toString("base64url"),
      auth: auth.toString("base64url"),
    };
    async function register(user: ApiTestUser) {
      // Creating a new chat actor disables VAPID. Keep the same sender on account switches.
      mockOptionalEnv("VAPID_PUBLIC_KEY", vapid.publicKey);
      mockOptionalEnv("VAPID_PRIVATE_KEY", vapid.privateKey);
      await api.requestRegisterPush(user, { endpoint, keys }, [201]);
    }
    await register(actor);
    const deliveries: { headers: Headers; body: Buffer }[] = [];
    let beforeResponse: (() => Promise<number>) | undefined;
    server.use(
      http.post(endpoint, async ({ request }) => {
        deliveries.push({
          headers: request.headers,
          body: Buffer.from(await request.arrayBuffer()),
        });
        const wait = beforeResponse;
        beforeResponse = undefined;
        return new HttpResponse(null, { status: wait ? await wait() : 201 });
      }),
    );
    function readPushUrls() {
      return deliveries.map(({ headers, body }) => {
        expect(headers.get("content-encoding")).toBe("aes128gcm");
        expect(headers.get("authorization")).toContain(`k=${vapid.publicKey}`);
        return decryptPush(body, receiver, auth).url;
      });
    }
    function pauseNextResponse(status = 201) {
      const received = createDeferredPromise<void>(context.signal);
      const release = createDeferredPromise<void>(context.signal);
      beforeResponse = async () => {
        received.resolve();
        await release.promise;
        return status;
      };
      return { received: received.promise, reply: release.resolve };
    }
    // HTTP failures produce WebPushError. Simulate an interrupted SDK receipt
    // only after the provider has accepted this browser's encrypted request.
    function abortReceipt(error: DOMException) {
      const accepted = createDeferredPromise<void>(context.signal);
      context.mocks.webpush.sendNotification.mockImplementation(
        async (...args) => {
          const receipt = await webpush.sendNotification(...args);
          if (args[0].endpoint === endpoint) {
            accepted.resolve();
            throw error;
          }
          return receipt;
        },
      );
      return accepted.promise;
    }
    return { register, readPushUrls, pauseNextResponse, abortReceipt };
  }
  return { subscribe };
}
