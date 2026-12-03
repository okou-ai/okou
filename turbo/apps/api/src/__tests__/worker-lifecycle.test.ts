import { randomUUID } from "node:crypto";
import { tracing } from "cloudflare:workers";
import { object, string } from "zod";
import {
  AbortMultipartUploadCommand,
  CreateMultipartUploadCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import type { ExecutionContext, Hyperdrive } from "@cloudflare/workers-types";
import { HttpResponse, http } from "msw";
import { onTestFinished } from "vitest";
import { env, mockOptionalEnv } from "../lib/env";
import { now } from "../lib/time";
import { server } from "../mocks/server";
import { createDeferredPromise } from "../signals/utils";
import { testContext } from "./test-context";
import { stubTestVercelRuntimeToken } from "./env-stub";
import { createRouteMocks } from "../signals/routes/__tests__/helpers/route-test";
import { mockGitHubConnectorOAuth } from "../signals/routes/__tests__/helpers/api-bdd-connectors";
import {
  VERTEX_TEXT_URL,
  mockGoogleText,
} from "../signals/routes/__tests__/helpers/google-text";
import {
  GOOGLE_IMPERSONATION_URL,
  VERTEX_VOICE_URL,
  mockGoogleVoice,
  vertexVoiceResponse,
} from "../signals/routes/__tests__/helpers/google-voice";
// Do not call setupApp/isolatePg here. The common case-database adapter has no
// selected database and delegates to original.db(), so Worker AsyncLocalStorage
// selects the request's real pg Pool, not a PGlite or test-owned DB handle.
import worker from "../worker";

const context = testContext();
const routeMocks = createRouteMocks(context);

function latch() {
  return createDeferredPromise<void>(context.signal);
}

function actor() {
  const userId = `user_worker_${randomUUID()}`;
  const orgId = `org_worker_${randomUUID()}`;
  routeMocks.clerk.session(userId, orgId, "org:admin");
  return { userId, orgId };
}

async function connectGitHub() {
  mockGitHubConnectorOAuth({
    userId: 424_242,
    login: `worker-github-${randomUUID().slice(0, 8)}`,
  });
  server.use(
    http.get("https://api.github.com/user/repos", () => {
      return HttpResponse.json([]);
    }),
  );
  const setup = caller();
  const start = await setup.request("/api/connectors/github/oauth/start", {
    method: "POST",
    body: JSON.stringify({ authMethod: "oauth", account: { intent: "add" } }),
  });
  expect(start.status).toBe(200);
  const { authorizationUrl } = object({ authorizationUrl: string() }).parse(
    await start.json(),
  );
  const state = new URL(authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected GitHub OAuth state");
  }
  const callback = await setup.request(
    `/api/connectors/github/callback?code=worker-code&state=${encodeURIComponent(state)}`,
  );
  expect(callback.status).toBe(307);
  await expect(setup.settle()).resolves.toStrictEqual([]);
}

function mockWorkerVertex() {
  const stsUrl = "https://sts.mtls.googleapis.com/v1/token";
  mockGoogleText();
  mockOptionalEnv(
    "GCP_MTLS_CERTIFICATE_CHAIN",
    JSON.stringify(["cHJldmlldy1sZWFm", "cHJldmlldy1jYQ=="]),
  );
  stubTestVercelRuntimeToken(undefined);
  server.use(
    http.post(stsUrl, () => {
      return HttpResponse.json({
        access_token: "worker-sts-token",
        token_type: "Bearer",
        issued_token_type: "urn:ietf:params:oauth:token-type:access_token",
        expires_in: 3600,
      });
    }),
    http.post(GOOGLE_IMPERSONATION_URL, () => {
      return HttpResponse.json({
        accessToken: "worker-impersonated-token",
        expireTime: new Date(now() + 3_599_000).toISOString(),
      });
    }),
  );
  return {
    fetch(url: string, init?: RequestInit) {
      return fetch(url, init);
    },
  };
}

function vertexRecommendationResponse(title: string) {
  return HttpResponse.json({
    candidates: [
      {
        finishReason: "STOP",
        content: {
          parts: [
            {
              text: JSON.stringify({
                kind: "task",
                title,
                outcome: "Ready to start",
                prompt: "Review my recent GitHub repositories.",
                profile: {
                  overview: "Connected GitHub workspace.",
                  professionalIdentity: [],
                  communicationStyle: [],
                  priorities: ["Review active repositories"],
                },
              }),
            },
          ],
        },
      },
    ],
    usageMetadata: {
      promptTokenCount: 100,
      candidatesTokenCount: 25,
      totalTokenCount: 125,
    },
  });
}

function caller(gcpMtls?: {
  fetch: (url: string, init?: RequestInit) => Promise<Response>;
}) {
  const pending: Promise<unknown>[] = [];
  const failures: unknown[] = [];
  const execution = {
    waitUntil(work: Promise<unknown>) {
      pending.push(work);
      // A Workers host observes rejections immediately, including before EOF.
      work.catch((error: unknown) => {
        failures.push(error);
      });
    },
    passThroughOnException() {},
    props: {},
    exports: {},
    tracing,
    abort() {
      throw new Error("Unexpected Workers host abort");
    },
  } satisfies ExecutionContext;
  const databaseUrl = new URL(env("DATABASE_URL"));
  const binding = {
    connectionString: databaseUrl.toString(),
    host: databaseUrl.hostname,
    ip: databaseUrl.hostname,
    port: Number(databaseUrl.port || "5432"),
    user: databaseUrl.username,
    password: databaseUrl.password,
    database: databaseUrl.pathname.slice(1),
    connect(): never {
      throw new Error(
        "Direct Hyperdrive sockets are not supported by the local host",
      );
    },
  } satisfies Hyperdrive;
  async function settle() {
    let joined = 0;
    while (joined < pending.length) {
      const batch = pending.slice(joined);
      joined = pending.length;
      await Promise.allSettled(batch);
    }
    return failures;
  }
  onTestFinished(async () => {
    await settle();
  });
  return {
    settle,
    request(path: string, init: RequestInit = {}) {
      return worker.fetch(
        new Request(`http://worker.local${path}`, {
          ...init,
          signal: AbortSignal.any([
            context.signal,
            ...(init.signal ? [init.signal] : []),
          ]),
          headers: {
            authorization: "Bearer clerk-session",
            "content-type": "application/json",
            ...init.headers,
          },
        }),
        { HYPERDRIVE: binding, GCP_MTLS: gcpMtls },
        execution,
      );
    },
  };
}

async function createThread(title: string) {
  const http = caller();
  const response = await http.request("/api/chat-threads", {
    method: "POST",
    body: JSON.stringify({ title }),
  });
  expect(response.status).toBe(201);
  const body = object({ id: string(), title: string() }).parse(
    await response.json(),
  );
  expect(body).toMatchObject({ title });
  await expect(http.settle()).resolves.toStrictEqual([]);
  return body;
}

test("serves DB-backed foreground writes through response EOF and a subsequent Worker request", async () => {
  actor();
  const created = await createThread("Worker foreground");
  const http = caller();
  const response = await http.request(
    `/api/chat-threads/${created.id}/metadata`,
  );
  expect(response.status).toBe(200);
  await expect(response.json()).resolves.toMatchObject({
    id: created.id,
    title: "Worker foreground",
  });
  await expect(http.settle()).resolves.toStrictEqual([]);
});

test.each(["eof", "cancel"] as const)(
  "continues admitted recommendation DB work after response %s while a concurrent request finishes",
  async (completion) => {
    const { userId } = actor();
    await connectGitHub();
    const gcpMtls = mockWorkerVertex();
    const entered = latch();
    const release = latch();
    context.signal.addEventListener(
      "abort",
      () => {
        if (!release.settled()) {
          release.resolve();
        }
      },
      { once: true },
    );
    const title = `Recommendation via ${completion}`;
    server.use(
      http.post(VERTEX_TEXT_URL, async () => {
        entered.resolve();
        await release.promise;
        return vertexRecommendationResponse(title);
      }),
    );
    const owner = caller(gcpMtls);
    const response = await owner.request("/api/onboarding/recommendations", {
      method: "POST",
      body: JSON.stringify({ industry: "operations", locale: "en-US" }),
    });
    expect(response.status).toBe(202);
    await entered.promise;
    let jobId: string | undefined;
    if (completion === "eof") {
      const body = object({ jobId: string(), status: string() }).parse(
        await response.json(),
      );
      expect(body.status).toMatch(/pending|running/);
      jobId = body.jobId;
    } else {
      await response.body!.cancel("caller stopped reading");
    }
    // Finishing an independent request must not dispose the blocked owner's DB.
    await createThread("Concurrent foreground");
    release.resolve();
    await expect(owner.settle()).resolves.toStrictEqual([]);
    if (jobId) {
      const observer = caller();
      const status = await observer.request(
        `/api/onboarding/recommendations/${jobId}`,
      );
      expect(status.status).toBe(200);
      await expect(status.json()).resolves.toMatchObject({
        jobId,
        status: "completed",
        recommendation: { title },
      });
      await expect(observer.settle()).resolves.toStrictEqual([]);
    } else {
      expect(context.mocks.ably.channelGet).toHaveBeenCalledWith(
        `user:${userId}`,
      );
      expect(context.mocks.ably.publish).toHaveBeenCalledWith(
        "onboardingRecommendationChanged",
        null,
      );
    }
  },
);

test("completes admitted foreground upload after the HTTP caller disconnects", async () => {
  actor();
  const entered = latch();
  const release = latch();
  context.signal.addEventListener(
    "abort",
    () => {
      if (!release.settled()) {
        release.resolve();
      }
    },
    { once: true },
  );
  const receipts: string[] = [];
  context.mocks.s3.send.mockImplementation(async (command: unknown) => {
    if (command instanceof HeadObjectCommand) {
      throw Object.assign(new Error("Object not found"), {
        name: "NotFound",
        $metadata: { httpStatusCode: 404 },
      });
    }
    if (command instanceof PutObjectCommand) {
      return {};
    }
    if (command instanceof CreateMultipartUploadCommand) {
      entered.resolve();
      await release.promise;
      return { UploadId: "owned-worker-upload" };
    }
    if (command instanceof AbortMultipartUploadCommand) {
      receipts.push(String(command.input.UploadId));
      return {};
    }
    throw new Error("Unexpected external S3 operation");
  });
  const http = caller();
  const controller = new AbortController();
  onTestFinished(() => {
    controller.abort();
  });
  const response = http.request("/api/uploads/prepare", {
    method: "POST",
    signal: controller.signal,
    body: JSON.stringify({
      filename: "foreground.txt",
      contentType: "text/plain",
      size: 6 * 1024 * 1024,
      multipart: true,
    }),
  });
  await entered.promise;
  controller.abort(new DOMException("Caller disconnected", "AbortError"));
  await createThread("Surviving foreground");
  release.resolve();
  const completed = await response;
  expect(completed.status).toBe(200);
  await expect(completed.json()).resolves.toMatchObject({
    multipart: { uploadId: "owned-worker-upload" },
  });
  await expect(http.settle()).resolves.toStrictEqual([]);
  expect(receipts).toStrictEqual([]);
});

test("retains the publicly accepted recommendation failure after a background provider fails", async () => {
  actor();
  await connectGitHub();
  const gcpMtls = mockWorkerVertex();
  const entered = latch();
  const release = latch();
  context.signal.addEventListener(
    "abort",
    () => {
      if (!release.settled()) {
        release.resolve();
      }
    },
    { once: true },
  );
  server.use(
    http.post(VERTEX_TEXT_URL, async () => {
      entered.resolve();
      await release.promise;
      return HttpResponse.json(
        { error: { message: "temporary outage" } },
        { status: 503 },
      );
    }),
  );
  const owner = caller(gcpMtls);
  const response = await owner.request("/api/onboarding/recommendations", {
    method: "POST",
    body: JSON.stringify({ industry: "operations", locale: "en-US" }),
  });
  expect(response.status).toBe(202);
  const accepted = object({ jobId: string() }).parse(await response.json());
  await entered.promise;
  release.resolve();
  // Recommendation handles provider failure by persisting failed status, not
  // rejecting its waitUntil. This does not pretend to cover raw host rejection.
  await expect(owner.settle()).resolves.toStrictEqual([]);
  const observer = caller();
  const status = await observer.request(
    `/api/onboarding/recommendations/${accepted.jobId}`,
  );
  expect(status.status).toBe(200);
  await expect(status.json()).resolves.toStrictEqual({
    jobId: accepted.jobId,
    status: "failed",
  });
  await expect(observer.settle()).resolves.toStrictEqual([]);
});

test("uses the certificate binding to call Vertex through the Worker HTTP entrypoint", async () => {
  const stsUrl = "https://sts.mtls.googleapis.com/v1/token";
  const provider =
    "projects/123456789/locations/global/workloadIdentityPools/worker-preview/providers/x509";
  const certificateChain = ["cHJldmlldy1sZWFm", "cHJldmlldy1jYQ=="];
  const scope = "https://www.googleapis.com/auth/cloud-platform";

  actor();
  const setup = caller();
  const onboarding = await setup.request("/api/onboarding/complete", {
    method: "POST",
    body: "{}",
  });
  expect(onboarding.status).toBe(200);
  await expect(onboarding.json()).resolves.toMatchObject({
    onboardingComplete: true,
  });
  await expect(setup.settle()).resolves.toStrictEqual([]);

  mockGoogleVoice();
  mockOptionalEnv("GCP_LLM_WORKLOAD_IDENTITY_PROVIDER", provider);
  mockOptionalEnv(
    "GCP_MTLS_CERTIFICATE_CHAIN",
    JSON.stringify(certificateChain),
  );
  stubTestVercelRuntimeToken(undefined);
  let certificateExchanges = 0;
  const binding = {
    fetch(url: string, init?: RequestInit) {
      certificateExchanges += 1;
      return fetch(url, init);
    },
  };
  server.use(
    http.post(stsUrl, async ({ request }) => {
      expect(request.headers.get("content-type")).toBe("application/json");
      await expect(request.json()).resolves.toStrictEqual({
        grant_type: "urn:ietf:params:oauth:grant-type:token-exchange",
        audience: `//iam.googleapis.com/${provider}`,
        scope,
        requested_token_type: "urn:ietf:params:oauth:token-type:access_token",
        subject_token_type: "urn:ietf:params:oauth:token-type:mtls",
        subject_token: JSON.stringify(certificateChain),
      });
      return HttpResponse.json({
        access_token: "worker-sts-token",
        token_type: "Bearer",
        issued_token_type: "urn:ietf:params:oauth:token-type:access_token",
        expires_in: 3600,
      });
    }),
    http.post(GOOGLE_IMPERSONATION_URL, async ({ request }) => {
      expect(request.headers.get("authorization")).toBe(
        "Bearer worker-sts-token",
      );
      await expect(request.json()).resolves.toStrictEqual({
        scope: [scope],
        lifetime: "3600s",
      });
      return HttpResponse.json({
        accessToken: "worker-impersonated-token",
        expireTime: new Date(now() + 3_599_000).toISOString(),
      });
    }),
    http.post(VERTEX_VOICE_URL, ({ request }) => {
      expect(request.headers.get("authorization")).toBe(
        "Bearer worker-impersonated-token",
      );
      return vertexVoiceResponse("Synthetic worker dictation.");
    }),
  );

  const client = caller(binding);
  const response = await client.request("/api/voice-io/polish/segments", {
    method: "POST",
    body: JSON.stringify({ segments: ["Synthetic worker dictation."] }),
  });
  expect(response.status).toBe(200);
  await expect(response.json()).resolves.toStrictEqual({
    text: "Synthetic worker dictation.",
  });
  await expect(client.settle()).resolves.toStrictEqual([]);
  expect(certificateExchanges).toBe(1);

  const repeated = await client.request("/api/voice-io/polish/segments", {
    method: "POST",
    body: JSON.stringify({ segments: ["Reuse the Worker credential."] }),
  });
  expect(repeated.status).toBe(200);
  await repeated.json();
  await expect(client.settle()).resolves.toStrictEqual([]);
  expect(certificateExchanges).toBe(1);

  const missingBinding = caller();
  const unavailable = await missingBinding.request(
    "/api/voice-io/polish/segments",
    {
      method: "POST",
      body: JSON.stringify({
        segments: ["A cached token cannot replace the binding."],
      }),
    },
  );
  expect(unavailable.status).toBe(503);
  await expect(unavailable.json()).resolves.toMatchObject({
    error: { code: "NOT_CONFIGURED" },
  });
  await expect(missingBinding.settle()).resolves.toStrictEqual([]);
  expect(certificateExchanges).toBe(1);
});
