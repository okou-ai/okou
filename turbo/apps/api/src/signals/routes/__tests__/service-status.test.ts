import { createHmac, randomUUID } from "node:crypto";
import { HeadObjectCommand, PutObjectCommand } from "@aws-sdk/client-s3";
import { cronServiceStatusContract } from "@okouai/api-contracts/contracts/cron";
import { webhookInstatusContract } from "@okouai/api-contracts/contracts/webhooks";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { serviceStatusRoutes } from "../service-status";
import { captureAblyPublications } from "./helpers/ably-publications";

const context = testContext();
const request = setupRawAppRequest({ context, routes: serviceStatusRoutes });
const cron = setupApp({ context, routes: serviceStatusRoutes })(
  cronServiceStatusContract,
);
const webhookSecret = "test-instatus-signing-key";

function notify(secret = webhookSecret) {
  const body = JSON.stringify({ incident: { name: "Outdated webhook title" } });
  return request(webhookInstatusContract.post.path, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      "x-instatus-webhook-signature": createHmac("sha256", secret)
        .update(body)
        .digest("hex"),
    },
    body,
  });
}

function reconcile() {
  return accept(
    cron.sync({ headers: { authorization: "Bearer test-cron-secret" } }),
    [200],
  );
}

function serveStatus() {
  mockEnv("ENV", "production");
  mockEnv("INSTATUS_WEBHOOK_SECRET", webhookSecret);
  let version: { ETag: string; Metadata: Record<string, string> } | undefined;
  let cached: unknown;
  context.mocks.s3.send.mockImplementation((command: unknown) => {
    if (
      !(
        command instanceof HeadObjectCommand ||
        command instanceof PutObjectCommand
      ) ||
      command.input.Bucket !== env("R2_STATIC_BUCKET_NAME") ||
      command.input.Key !== "service-status/v1.json"
    ) {
      return Promise.reject(
        new Error("Unexpected service status storage request"),
      );
    }
    if (command instanceof HeadObjectCommand) {
      return version
        ? Promise.resolve(version)
        : Promise.reject(
            Object.assign(new Error("Missing"), { name: "NotFound" }),
          );
    }
    const input = command.input;
    if (version ? input.IfMatch !== version.ETag : input.IfNoneMatch !== "*") {
      return Promise.reject(
        Object.assign(new Error("Revision changed"), {
          name: "PreconditionFailed",
        }),
      );
    }
    if (typeof input.Body !== "string") {
      return Promise.reject(new Error("Expected a JSON snapshot"));
    }
    cached = JSON.parse(input.Body);
    version = { ETag: randomUUID(), Metadata: input.Metadata ?? {} };
    return Promise.resolve({ ETag: version.ETag });
  });
  const page = { url: "https://status.okou.ai", status: "HASISSUES" };
  const incident = {
    id: "files",
    name: "Delayed uploads",
    status: "INVESTIGATING",
  };
  server.use(
    http.get("https://status.okou.ai/summary.json", () => {
      return HttpResponse.json({
        page,
        activeIncidents: [
          { ...incident, lastUpdate: { message: "Extra details" } },
        ],
      });
    }),
  );
  return {
    read: () => {
      return cached;
    },
    page,
    incident,
  };
}

test("only the production webhook with a valid signature or an authorized cron can refresh notices", async () => {
  mockEnv("INSTATUS_WEBHOOK_SECRET", webhookSecret);
  expect((await notify()).status).toBe(503);
  mockEnv("ENV", "production");
  expect((await notify("different-key")).status).toBe(401);
  const denied = await accept(
    cron.sync({ headers: { authorization: "Bearer wrong" } }),
    [401],
  );
  expect(denied.status).toBe(401);
});

test("publishes only after updating the public snapshot and reconciles a missed resolution", async () => {
  const status = serveStatus();
  const snapshots: unknown[] = [];
  const messages = captureAblyPublications(context, {
    onPublish: () => {
      snapshots.push(status.read());
    },
  });
  expect((await notify()).status).toBe(200);
  expect(snapshots).toStrictEqual([
    {
      checkedAt: expect.any(Number),
      summary: {
        page: status.page,
        activeIncidents: [status.incident],
        activeMaintenances: [],
      },
    },
  ]);
  expect((await notify()).status).toBe(200);
  expect((await reconcile()).body).toStrictEqual({ published: false });

  const page = { url: "https://status.okou.ai", status: "UP" };
  server.use(
    http.get("https://status.okou.ai/summary.json", () => {
      return HttpResponse.json({ page });
    }),
  );
  expect((await reconcile()).body).toStrictEqual({ published: true });
  expect(snapshots[1]).toMatchObject({
    summary: { page, activeIncidents: [], activeMaintenances: [] },
  });
  expect(messages).toHaveLength(2);
  for (const message of messages) {
    expect(message).toMatchObject({
      channel: "service-status",
      name: "serviceStatusChanged",
    });
    expect(message.data ?? null).toBeNull();
  }
});

test("a failed Ably delivery is reconciled even when service status has not changed again", async () => {
  serveStatus();
  captureAblyPublications(context, { reject: true });
  expect((await notify()).status).toBe(500);
  const messages = captureAblyPublications(context);
  expect((await reconcile()).body).toStrictEqual({ published: true });
  expect((await reconcile()).body).toStrictEqual({ published: false });
  expect(messages).toHaveLength(1);
});

test("a malformed upstream response cannot erase an active incident", async () => {
  const status = serveStatus();
  const messages = captureAblyPublications(context);
  expect((await notify()).status).toBe(200);
  server.use(
    http.get("https://status.okou.ai/summary.json", () => {
      return HttpResponse.json({ error: "Invalid upstream data" });
    }),
  );
  expect((await notify()).status).toBe(500);
  expect(status.read()).toMatchObject({
    summary: { activeIncidents: [status.incident] },
  });
  expect(messages).toHaveLength(1);
});

test("an overlapping slow response cannot restore a resolved notice", async () => {
  const status = serveStatus();
  const messages = captureAblyPublications(context);
  expect((await notify()).status).toBe(200);
  const started = createDeferredPromise<void>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  server.use(
    http.get("https://status.okou.ai/summary.json", async () => {
      if (!started.settled()) {
        started.resolve();
        await release.promise;
        return HttpResponse.json({
          page: status.page,
          activeIncidents: [status.incident],
        });
      }
      return HttpResponse.json({
        page: { url: "https://status.okou.ai", status: "UP" },
      });
    }),
  );
  const pending = reconcile();
  await started.promise;
  expect((await notify()).status).toBe(200);
  release.resolve();
  expect((await pending).body).toStrictEqual({ published: false });
  expect(status.read()).toMatchObject({ summary: { activeIncidents: [] } });
  expect(messages).toHaveLength(2);
});
