import { createHash, randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import {
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
  type S3ClientConfig,
} from "@aws-sdk/client-s3";
import { beforeEach, describe, expect, it } from "vitest";
import {
  marketingHandoffsContract,
  type MarketingHandoffManifest,
} from "@okouai/api-contracts/contracts/marketing-handoffs";
import { prefillsContract } from "@okouai/api-contracts/contracts/prefills";
import { prefillRoutes } from "../prefills";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { testContext, accept } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { mockEnv } from "../../../lib/env";
import { marketingHandoffsRoutes } from "../marketing-handoffs";
import { webFileUrlRoutes } from "../web-file-url";
import { createRouteMocks } from "./helpers/route-test";

describe("Marketing content handoff", () => {
  const context = testContext();
  const mocks = createRouteMocks(context);
  const origin = "https://pr-123-www.vm6.ai";
  const auth = { authorization: "Bearer clerk-session" };
  const routes = [
    ...prefillRoutes,
    ...marketingHandoffsRoutes,
    ...webFileUrlRoutes,
  ];
  const api = () => {
    return setupApp({ context, routes })(marketingHandoffsContract);
  };
  let actor = { userId: "", orgId: "" };
  let taskId = "";
  let intentId = "";
  let objects = new Map<
    string,
    { bytes: Buffer; type: string; metadata: Record<string, string> }
  >();

  function authenticateActor() {
    actor = { userId: `user_${randomUUID()}`, orgId: `org_${randomUUID()}` };
    mocks.clerk.session(actor.userId, actor.orgId);
    return actor;
  }

  function manifest(
    prompt = `Prepare a business report ${taskId}`,
  ): MarketingHandoffManifest {
    return { version: 1, prompt, options: {}, files: [] };
  }

  async function create(
    body = manifest(),
    cookie?: string,
    authenticated = true,
  ) {
    return await accept(
      api().create({
        body,
        headers: authenticated ? auth : {},
        extraHeaders: { origin, ...(cookie ? { cookie } : {}) },
      }),
      [200],
    );
  }

  async function guestCookie() {
    const response = await accept(
      api().session({ body: {}, headers: auth, extraHeaders: { origin } }),
      [200],
    );
    const cookie = response.headers.get("set-cookie");
    expect(cookie).toContain("HttpOnly");
    expect(cookie).toContain("Secure");
    expect(cookie).not.toContain("Domain=");
    if (!cookie) {
      throw new Error("Missing guest cookie");
    }
    return cookie.split(";")[0]!;
  }

  beforeEach(() => {
    taskId = randomUUID();
    intentId = randomUUID();
    mockEnv("APP_URL", "https://app.okou.ai");
    mockEnv("R2_MARKETING_HANDOFF_BUCKET_NAME", "test-marketing-handoffs");
    mockEnv("R2_MARKETING_HANDOFF_ACCESS_KEY_ID", "test-marketing-key");
    mockEnv("R2_MARKETING_HANDOFF_SECRET_ACCESS_KEY", "test-marketing-secret");
    objects = new Map();
    context.mocks.s3.send.mockImplementation((command: unknown) => {
      if (command instanceof PutObjectCommand) {
        const key = `${command.input.Bucket}/${command.input.Key}`;
        if (command.input.IfNoneMatch === "*" && objects.has(key)) {
          return Promise.reject(
            Object.assign(new Error("Exists"), {
              name: "PreconditionFailed",
              $metadata: { httpStatusCode: 412 },
            }),
          );
        }
        const body = command.input.Body;
        if (typeof body !== "string" && !(body instanceof Uint8Array)) {
          throw new Error("Unexpected upload body");
        }
        objects.set(key, {
          bytes:
            typeof body === "string" ? Buffer.from(body) : Buffer.from(body),
          type: command.input.ContentType ?? "application/octet-stream",
          metadata: command.input.Metadata ?? {},
        });
        return Promise.resolve({ ETag: '"stored"' });
      }
      if (
        command instanceof GetObjectCommand ||
        command instanceof HeadObjectCommand
      ) {
        const object = objects.get(
          `${command.input.Bucket}/${command.input.Key}`,
        );
        if (!object) {
          return Promise.reject(
            Object.assign(new Error("Missing"), {
              name: "NoSuchKey",
              $metadata: { httpStatusCode: 404 },
            }),
          );
        }
        return Promise.resolve({
          Body: Readable.from([object.bytes]),
          ContentLength: object.bytes.length,
          ContentType: object.type,
          Metadata: object.metadata,
          ETag: '"stored"',
        });
      }
      throw new Error("Unexpected storage operation");
    });
    authenticateActor();
  });

  function receivePrefill() {
    mockEnv("ENV", "preview");
    mockEnv("R2_PREFILL_BUCKET_NAME", "test-prefill");
    mockEnv("R2_PREFILL_ACCESS_KEY_ID", "test-prefill-key");
    mockEnv("R2_PREFILL_SECRET_ACCESS_KEY", "test-prefill-secret");
    const prefix = "test-prefill/v1/" + taskId;
    const files = ["first.txt", "second.txt"].map((filename, index) => {
      const bytes = Buffer.from("synthetic " + filename);
      objects.set(prefix + "/files/" + index, {
        bytes,
        type: "text/plain",
        metadata: {},
      });
      return {
        filename,
        hash: createHash("sha256").update(bytes).digest("hex"),
        contentType: "text/plain",
        size: bytes.length,
      };
    });
    const document = {
      version: 1,
      prompt: "Review synthetic invoice",
      files,
      model: "demo-model",
      connector: "sheets",
      introduce: "must be discarded",
      options: { skipOnboarding: true },
    };
    const manifestKey = prefix + "/manifest.json";
    objects.set(manifestKey, {
      bytes: Buffer.from(JSON.stringify(document)),
      type: "application/json",
      metadata: {},
    });
    return {
      client: setupApp({ context, routes })(prefillsContract),
      document,
      manifestKey,
      prefix,
    };
  }

  it("resolves the App-owned v1 contract for a session without a guest cookie and imports only checked files on explicit send", async () => {
    const { client, document } = receivePrefill();
    const response = await accept(
      client.resolve({ headers: auth, body: { id: taskId } }),
      [200],
    );
    expect(response.headers.get("cache-control")).toContain("no-store");
    expect(response.body).toStrictEqual({
      version: 1,
      prompt: document.prompt,
      model: document.model,
      connector: document.connector,
      files: document.files,
    });
    expect(objects.size).toBe(3);
    const args = {
      headers: auth,
      body: { id: taskId, intentId, indices: [1] },
    };
    const receipt = await accept(client.importFiles(args), [200]);
    expect(
      receipt.body.files.map((file) => {
        return file.filename;
      }),
    ).toStrictEqual(["second.txt"]);
    expect((await accept(client.importFiles(args), [200])).body).toStrictEqual(
      receipt.body,
    );
    const ownerFile = receipt.body.files[0]!;
    const fileClient = setupApp({ context, routes })(webFilesContract);
    expect(
      (
        await fileClient.fileUrl({
          query: { file_id: ownerFile.id },
          headers: auth,
        })
      ).status,
    ).toBe(200);
    authenticateActor();
    expect(
      (
        await fileClient.fileUrl({
          query: { file_id: ownerFile.id },
          headers: auth,
        })
      ).status,
    ).toBe(404);
  });

  it("rejects invalid ids, expired manifests, unsupported versions and incomplete attachments", async () => {
    const { client, manifestKey, prefix } = receivePrefill();
    const resolve = (id = taskId) => {
      return client.resolve({ headers: auth, body: { id } });
    };
    expect((await resolve("1234")).status).toBe(400);
    expect((await resolve(randomUUID())).status).toBe(404);
    objects.delete(prefix + "/files/0");
    expect((await resolve()).status).toBe(404);
    objects.set(manifestKey, {
      bytes: Buffer.from('{"version":2,"prompt":"invalid","files":[]}'),
      type: "application/json",
      metadata: {},
    });
    expect((await resolve()).status).toBe(404);
  });

  it("lets signed-in production members resolve private prefills and existing handoffs", async () => {
    const { client, document } = receivePrefill();
    const args = { headers: auth, body: { id: taskId } };
    mockEnv("ENV", "production");
    const restored = await accept(client.resolve(args), [200]);
    expect(restored.body.prompt).toBe(document.prompt);
    expect(restored.body.files).toStrictEqual(document.files);
    for (const site of ["https://www.okou.ai", "https://www.vm0.ai"]) {
      const legacy = await api().create({
        body: manifest(),
        headers: auth,
        extraHeaders: { origin: site },
      });
      expect(legacy.status).toBe(200);
    }
    expect(
      (await client.resolve({ body: { id: taskId }, headers: {} })).status,
    ).toBe(401);
  });

  it.each([".", ".."])(
    'rejects the special filename "%s" before storing content',
    async (filename) => {
      const response = await api().upload({
        body: {
          filename,
          contentType: "text/plain",
          data: Buffer.from("Feedback").toString("base64"),
        },
        headers: auth,
        extraHeaders: { origin },
      });
      expect(response.status).toBe(400);
    },
  );

  it("keeps identical content stable, versions edits, and leaves the old manifest readable", async () => {
    const first = await create();
    const duplicate = await create();
    const edited = await create(manifest("A different task"));
    expect(first.body.shortHash).toBe(first.body.hash.slice(0, 12));
    expect(duplicate.body.hash).toBe(first.body.hash);
    expect(edited.body.hash).not.toBe(first.body.hash);
    const resolved = await accept(
      api().resolve({
        params: first.body,
        body: {},
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    expect(resolved.body).toStrictEqual(manifest());
    const short = await accept(
      api().resolve({
        params: { hash: first.body.shortHash },
        body: {},
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    expect(short.body).toStrictEqual(resolved.body);
  });

  it("rejects a colliding short address without overwriting or granting access to the first task", async () => {
    const firstActor = actor;
    const firstManifest = manifest("Short handoff collision 12975700");
    const first = await create(firstManifest);
    const colliding = manifest("Short handoff collision 15460718");
    authenticateActor();
    const rejected = await api().create({
      body: colliding,
      headers: auth,
      extraHeaders: { origin },
    });
    expect(rejected.status).toBe(409);
    expect(
      (
        await api().resolve({
          params: { hash: first.body.shortHash },
          body: {},
          headers: auth,
          extraHeaders: { origin },
        })
      ).status,
    ).toBe(404);
    mocks.clerk.session(firstActor.userId, firstActor.orgId);
    const resolved = await accept(
      api().resolve({
        params: { hash: first.body.shortHash },
        body: {},
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    expect(resolved.body).toStrictEqual(firstManifest);
  });

  it("reserves a short address for only one of two concurrent colliding tasks", async () => {
    const bodies = [
      manifest("Short handoff collision 12975700"),
      manifest("Short handoff collision 15460718"),
    ];
    const responses = await Promise.all(
      bodies.map((body) => {
        return api().create({ body, headers: auth, extraHeaders: { origin } });
      }),
    );
    expect(
      responses
        .map((response) => {
          return response.status;
        })
        .sort(),
    ).toStrictEqual([200, 409]);
    const resolved = await accept(
      api().resolve({
        params: { hash: "23aab54ca8ed" },
        body: {},
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    expect(resolved.body).toStrictEqual(
      bodies[
        responses.findIndex((response) => {
          return response.status === 200;
        })
      ],
    );
  });

  it("returns not found for an unknown short address", async () => {
    const response = await api().resolve({
      params: { hash: "000000000000" },
      body: {},
      headers: auth,
      extraHeaders: { origin },
    });
    expect(response.status).toBe(404);
  });

  it("does not grant another user access merely because they know the hash", async () => {
    const created = await create();
    authenticateActor();
    const result = await api().resolve({
      params: { hash: created.body.shortHash },
      body: {},
      headers: auth,
      extraHeaders: { origin },
    });
    expect(result.status).toBe(404);
  });

  it("gives independent grants to two users who submit identical content", async () => {
    const firstActor = actor;
    const first = await create();
    authenticateActor();
    const second = await create();
    expect(second.body.hash).toBe(first.body.hash);
    mocks.clerk.session(firstActor.userId, firstActor.orgId);
    expect(
      (
        await api().resolve({
          params: first.body,
          body: {},
          headers: auth,
          extraHeaders: { origin },
        })
      ).status,
    ).toBe(200);
  });

  it("reuses the handoff transport across independent requests", async () => {
    for (const prompt of ["First task", "Second task", "Third task"]) {
      await create(manifest(`${prompt} ${taskId}`));
    }
    const configs = context.mocks.s3.requestConfig.mock.calls.map(
      ([config]) => {
        return config as S3ClientConfig;
      },
    );
    const transport = configs[0]?.requestHandler;
    expect(transport).toBeDefined();
    for (const config of configs) {
      expect(config.requestHandler).toBe(transport);
      expect(config.credentials).toMatchObject({
        accessKeyId: "test-marketing-key",
        secretAccessKey: "test-marketing-secret",
      });
    }
  });

  it("authorizes every account with the same cookie and retains their independent grants", async () => {
    const firstActor = actor;
    const cookie = await guestCookie();
    const created = await create(manifest(), cookie, false);
    for (let index = 0; index < 3; index++) {
      if (index > 0) {
        authenticateActor();
      }
      await accept(
        api().resolve({
          params: created.body,
          body: {},
          headers: auth,
          extraHeaders: { origin, cookie },
        }),
        [200],
      );
      await accept(
        api().resolve({
          params: created.body,
          body: {},
          headers: auth,
          extraHeaders: { origin },
        }),
        [200],
      );
    }
    authenticateActor();
    const unrelatedCookie = await guestCookie();
    const unrelatedHeaders: Record<string, string>[] = [
      { origin },
      { origin, cookie: unrelatedCookie },
    ];
    for (const headers of unrelatedHeaders) {
      const result = await api().resolve({
        params: created.body,
        body: {},
        headers: auth,
        extraHeaders: headers,
      });
      expect(result.status).toBe(404);
    }
    mocks.clerk.session(firstActor.userId, firstActor.orgId);
    await accept(
      api().resolve({
        params: created.body,
        body: {},
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
  });

  it("does not authorize a new account with an expired cookie", async () => {
    const cookie = await guestCookie();
    const created = await create(manifest(), cookie, false);
    await accept(
      api().resolve({
        params: created.body,
        body: {},
        headers: auth,
        extraHeaders: { origin, cookie },
      }),
      [200],
    );
    mockNow(now() + 7 * 24 * 60 * 60 * 1000 + 1);
    // Receiving once keeps that account's grant after the browser grant expires.
    await accept(
      api().resolve({
        params: created.body,
        body: {},
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    authenticateActor();
    const result = await api().resolve({
      params: created.body,
      body: {},
      headers: auth,
      extraHeaders: { origin, cookie },
    });
    expect(result.status).toBe(404);
  });

  it("shares authenticated submissions and their files with the submitting browser session", async () => {
    const cookie = await guestCookie();
    const uploaded = await accept(
      api().upload({
        body: {
          filename: "shared.txt",
          contentType: "text/plain",
          data: Buffer.from("shared browser task").toString("base64"),
        },
        headers: auth,
        extraHeaders: { origin, cookie },
      }),
      [200],
    );
    const original = await create(
      { ...manifest(), files: [uploaded.body] },
      cookie,
    );
    authenticateActor();
    await accept(
      api().resolve({
        params: original.body,
        body: {},
        headers: auth,
        extraHeaders: { origin, cookie },
      }),
      [200],
    );
    const edited = await create(
      { ...manifest("Edited by the second account"), files: [uploaded.body] },
      cookie,
    );
    const imported = await accept(
      api().import({
        params: edited.body,
        body: { intentId },
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    expect(imported.body.files).toMatchObject([
      { filename: uploaded.body.filename, size: uploaded.body.size },
    ]);
    authenticateActor();
    // The original cookie retains file access for editing before resolving a manifest.
    await create(
      { ...manifest("Edited by the third account"), files: [uploaded.body] },
      cookie,
    );
    await accept(
      api().resolve({
        params: edited.body,
        body: {},
        headers: auth,
        extraHeaders: { origin, cookie },
      }),
      [200],
    );
  });

  it("rejects a tampered guest session", async () => {
    const cookie = await guestCookie();
    const created = await create(manifest(), cookie, false);
    const tampered = cookie.slice(0, -1) + (cookie.endsWith("a") ? "b" : "a");
    expect(
      (
        await api().resolve({
          params: created.body,
          body: {},
          headers: auth,
          extraHeaders: { origin, cookie: tampered },
        })
      ).status,
    ).toBe(404);
  });

  it("authorizes two accounts receiving from the same browser session concurrently", async () => {
    const firstActor = actor;
    const cookie = await guestCookie();
    const created = await create(manifest(), cookie, false);
    const secondActor = authenticateActor();
    context.mocks.clerk.authenticateRequest.mockImplementation(
      (request: unknown) => {
        if (!(request instanceof Request)) {
          throw new Error("Expected an authentication request");
        }
        const identity =
          request.headers.get("authorization") === "Bearer handoff-a"
            ? firstActor
            : secondActor;
        return Promise.resolve({
          isAuthenticated: true,
          toAuth: () => {
            return { ...identity, orgRole: "org:admin" };
          },
        });
      },
    );
    const attempts = await Promise.all(
      ["handoff-a", "handoff-b"].map((token) => {
        return api().resolve({
          params: created.body,
          body: {},
          headers: { authorization: `Bearer ${token}` },
          extraHeaders: { origin, cookie },
        });
      }),
    );
    expect(
      attempts
        .map((response) => {
          return response.status;
        })
        .sort(),
    ).toStrictEqual([200, 200]);
  });

  it("keeps guest-uploaded files authorized after sign-in and prompt editing", async () => {
    const cookie = await guestCookie();
    const uploaded = await accept(
      api().upload({
        body: {
          filename: "guest.txt",
          contentType: "text/plain",
          data: Buffer.from("guest bytes").toString("base64"),
        },
        extraHeaders: { origin, cookie },
      }),
      [200],
    );
    const original = await create(
      { ...manifest(), files: [uploaded.body] },
      cookie,
      false,
    );
    await accept(
      api().resolve({
        params: original.body,
        body: {},
        headers: auth,
        extraHeaders: { origin, cookie },
      }),
      [200],
    );
    const edited = await create({
      ...manifest("Edited after signing in"),
      files: [uploaded.body],
    });
    expect(edited.body.hash).not.toBe(original.body.hash);
    expect(
      (
        await api().import({
          params: edited.body,
          body: { intentId },
          headers: auth,
          extraHeaders: { origin },
        })
      ).status,
    ).toBe(200);
  });

  it("cannot attach another account's file by hash", async () => {
    const file = await accept(
      api().upload({
        body: {
          filename: "notes.txt",
          contentType: "text/plain",
          data: Buffer.from("private notes").toString("base64"),
        },
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    authenticateActor();
    expect(
      (
        await api().create({
          body: { ...manifest(), files: [file.body] },
          headers: auth,
          extraHeaders: { origin },
        })
      ).status,
    ).toBe(404);
  });

  it("imports files privately with stable identities on retry", async () => {
    const uploaded = await accept(
      api().upload({
        body: {
          filename: "notes.txt",
          contentType: "text/plain",
          data: Buffer.from("private notes").toString("base64"),
        },
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    const created = await create({ ...manifest(), files: [uploaded.body] });
    const first = await accept(
      api().import({
        params: created.body,
        body: { intentId },
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    const retry = await accept(
      api().import({
        params: { hash: created.body.shortHash },
        body: { intentId },
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    expect(retry.body).toStrictEqual(first.body);
    const anotherUse = await accept(
      api().import({
        params: created.body,
        body: { intentId: randomUUID() },
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    expect(anotherUse.body.files[0]?.id).not.toBe(first.body.files[0]?.id);
    expect(first.body.files).toHaveLength(1);
    const file = first.body.files[0]!;
    expect(file.filename).toBe("notes.txt");
    const fileClient = setupApp({ context, routes })(webFilesContract);
    expect(
      (await fileClient.fileUrl({ query: { file_id: file.id }, headers: auth }))
        .status,
    ).toBe(200);
    authenticateActor();
    expect(
      (await fileClient.fileUrl({ query: { file_id: file.id }, headers: auth }))
        .status,
    ).toBe(404);
  });

  it("rejects a manifest whose declared size differs from uploaded bytes", async () => {
    const uploaded = await accept(
      api().upload({
        body: {
          filename: "notes.txt",
          contentType: "text/plain",
          data: Buffer.from("private notes").toString("base64"),
        },
        headers: auth,
        extraHeaders: { origin },
      }),
      [200],
    );
    expect(
      (
        await api().create({
          body: { ...manifest(), files: [{ ...uploaded.body, size: 1 }] },
          headers: auth,
          extraHeaders: { origin },
        })
      ).status,
    ).toBe(400);
  });

  it("rejects requests from another origin even when the user is authenticated", async () => {
    expect(
      (
        await api().create({
          body: manifest(),
          headers: auth,
          extraHeaders: { origin: "https://untrusted.example" },
        })
      ).status,
    ).toBe(403);
  });
});
