import assert from "node:assert/strict";
import { Buffer } from "node:buffer";
import { createHash, generateKeyPairSync, randomUUID } from "node:crypto";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { basename, resolve } from "node:path";
import process from "node:process";
import { test } from "node:test";

import { build } from "esbuild";
import { createSHA256 } from "hash-wasm";
import { SignJWT } from "jose";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";
import { getResponse, http, HttpResponse } from "msw";
import { workerBuildOptions } from "./worker-build-options.mjs";
import {
  bundleApnsTransport,
  bundleTaskWorkflow,
  bundleWorker,
} from "./worker-modules.mjs";
import { workerRequireBanner } from "./worker-bundle-banner.mjs";
import { lowerSchemas, workerSchemas } from "./worker-schemas.mjs";

const apiRoot = resolve(import.meta.dirname, "..");
const { outputFiles } = await build({
  stdin: {
    contents: `const pg = require("pg"); const email = require("@react-email/render"); module.exports = { pg, email };`,
    resolveDir: apiRoot,
  },
  platform: "node",
  format: "cjs",
  bundle: true,
  write: false,
  alias: {
    "pg-native": resolve(apiRoot, "src/worker-unsupported-pg-native.ts"),
    "@react-email/render": resolve(
      apiRoot,
      "src/worker-unsupported-react-email.ts",
    ),
  },
});
const runtimeRequire = createRequire(import.meta.url);
function load(forceNative = false) {
  const commonJsModule = { exports: {} };
  // Isolate pg's native-selection input without changing the test process env.
  const runtimeProcess = {
    ...process,
    env: { ...process.env, NODE_PG_FORCE_NATIVE: forceNative ? "1" : "" },
  };
  new Function("require", "module", "exports", "process", outputFiles[0].text)(
    runtimeRequire,
    commonJsModule,
    commonJsModule.exports,
    runtimeProcess,
  );
  return commonJsModule.exports;
}

test("Worker require interop initializes real Node builtins when import.meta.url is absent", async () => {
  const result = await build({
    stdin: {
      contents: `${workerRequireBanner}\nexport const EventEmitter = require("node:events").EventEmitter; export const processes = [require("process"), require("node:process")];`,
    },
    platform: "node",
    format: "cjs",
    bundle: true,
    write: false,
    // Reproduce the legacy Workers module-registry input, not Node's file URL.
    define: { "import.meta.url": "undefined" },
  });
  const commonJsModule = { exports: {} };
  new Function("require", "module", "exports", result.outputFiles[0].text)(
    runtimeRequire,
    commonJsModule,
    commonJsModule.exports,
  );
  const { EventEmitter, processes } = commonJsModule.exports;
  assert.equal(processes[0], process);
  assert.equal(processes[1], process);
  const emitter = new EventEmitter();
  let observed;
  emitter.on("probe", (value) => {
    observed = value;
  });
  emitter.emit("probe", "worker-native-require");
  assert.equal(observed, "worker-native-require");
});

test("Worker SDK imports load each real module on first synchronous use", async (t) => {
  const { outputFiles: files } = await bundleWorker(apiRoot, [
    {
      name: "sdk-consumer",
      setup(builder) {
        builder.onLoad({ filter: /\/src\/worker\.ts$/ }, () => {
          return {
            resolveDir: apiRoot,
            contents: `
              import { WebClient } from "@slack/web-api";
              import { ZipArchive } from "archiver";
              export { emptyDraft } from "@okouai/core/realtime-draft";
              export function slack() { return new WebClient(); }
              export function zip() { return new ZipArchive(); }
            `,
          };
        });
      },
    },
  ]);
  const dir = await mkdtemp(resolve(tmpdir(), "worker-sdk-"));
  t.after(async () => {
    await rm(dir, { recursive: true, force: true });
  });
  await writeFile(resolve(dir, "package.json"), '{"type":"module"}');
  async function emit(name) {
    const file = files.find((output) => {
      return basename(output.path) === name;
    });
    const path = resolve(dir, name);
    await writeFile(path, file.contents);
    return path;
  }
  // No SDK file is available until the corresponding first call.
  const worker = runtimeRequire(await emit("worker.js"));
  await emit("slack.js");
  const slack = worker.slack();
  assert.equal(typeof slack.chat.postMessage, "function");
  assert.equal(worker.slack().constructor, slack.constructor);
  await emit("archiver.js");
  assert.equal(typeof worker.zip().append, "function");
  await emit("yjs.js");
  assert.ok(worker.emptyDraft() instanceof Uint8Array);

  // Node supplies import.meta.url. Exercise the same emitted files in
  // workerd, where the module registry resolves siblings from the root.
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      name: "worker-sdk",
      compatibilityDate: "2026-09-02",
      compatibilityFlags: ["nodejs_compat"],
      cf: false,
      telemetry: { enabled: false },
      modulesRoot: dir,
      modules: [
        {
          type: "ESModule",
          path: resolve(dir, "entry.js"),
          contents: `
            import { slack, zip, emptyDraft } from "./worker.js";
            export default {
              fetch() {
                return Response.json([
                  typeof slack().chat.postMessage,
                  typeof zip().append,
                  emptyDraft() instanceof Uint8Array,
                ]);
              },
            };
          `,
        },
        ...files
          .filter((file) => {
            return file.path.endsWith(".js");
          })
          .map((file) => {
            return {
              type: "ESModule",
              path: resolve(dir, basename(file.path)),
            };
          }),
      ],
    }),
  );
  t.after(() => {
    return runtime.dispose();
  });
  const response = await runtime.dispatchFetch("https://worker.test/");
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), ["function", "function", true]);
});

function workerModules(files) {
  const scripts = [];
  const wasm = [];
  for (const { path, contents } of files) {
    if (path.endsWith(".js")) {
      scripts.push({ type: "ESModule", path, contents });
    } else if (path.endsWith(".wasm")) {
      wasm.push({ type: "CompiledWasm", path, contents });
    }
  }
  // Miniflare treats the first module as the entry point.
  return [...scripts, ...wasm];
}

async function startTestWorker(t, contents, options) {
  const { outputFiles } = await build({
    ...workerBuildOptions(apiRoot),
    outfile: resolve(apiRoot, "dist-worker/worker.js"),
    write: false,
    stdin: { resolveDir: apiRoot, contents },
  });
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      name: "user-export",
      compatibilityDate: "2026-09-02",
      compatibilityFlags: ["nodejs_compat", "global_fetch_strictly_public"],
      cf: false,
      telemetry: { enabled: false },
      modulesRoot: resolve(apiRoot, "dist-worker"),
      modules: workerModules(outputFiles),
      ...options,
    }),
  );
  t.after(() => {
    return runtime.dispose();
  });
  return runtime;
}

test("Worker preserves bundle file modes and the seed instruction digest", async (t) => {
  const runtime = await startTestWorker(
    t,
    `
      import { Buffer } from "node:buffer";
      import { entriesSync } from "tar";
      import { prepareContentBundle } from "@okouai/core/content-bundle";
      import {
        SINGLE_AGENT_SEED_INSTRUCTIONS,
        SINGLE_AGENT_SEED_INSTRUCTIONS_BUNDLE,
      } from "@okouai/core/seed-instructions";
      import { prepareWorkflowAttachmentBundle } from "@okouai/core/workflow-attachment-bundle";

      function modes(archive) {
        const result = {};
        for (const entry of entriesSync(archive, { strict: true })) {
          result[entry.path] = entry.mode;
        }
        return result;
      }

      export default {
        async fetch() {
          const instructions = {
            path: "instructions.md",
            content: Buffer.from(SINGLE_AGENT_SEED_INSTRUCTIONS),
          };
          const script = { path: "scripts/run.sh", content: Buffer.from("#!/bin/sh\\n"), mode: 0o755 };
          const seed = await prepareContentBundle([instructions]);
          const bundle = await prepareContentBundle([
            instructions,
            script,
            { path: "notes.txt", content: Buffer.from("private"), mode: 0o600 },
            { path: "SKILL.md", content: Buffer.from("skill"), mode: 0o644 },
          ]);
          const attachments = await prepareWorkflowAttachmentBundle(
            "org_test", crypto.randomUUID(),
            [{ path: "README.md", content: Buffer.from("readme") }, script],
          );
          return Response.json({
            seed: seed.descriptor,
            expectedSeed: SINGLE_AGENT_SEED_INSTRUCTIONS_BUNDLE,
            content: modes(bundle.archive),
            attachments: modes(attachments.archive),
          });
        },
      };
    `,
    { name: "bundle-modes" },
  );
  const response = await runtime.dispatchFetch("https://worker.test/");
  assert.equal(response.status, 200);
  const { seed, expectedSeed, content, attachments } = await response.json();
  assert.deepEqual(content, {
    "instructions.md": 0o600,
    "notes.txt": 0o600,
    "SKILL.md": 0o644,
    "scripts/run.sh": 0o755,
  });
  assert.deepEqual(attachments, {
    "README.md": 0o644,
    "scripts/run.sh": 0o755,
  });
  assert.deepEqual(seed, expectedSeed);
});

test("Worker resumes user export SHA-256 checkpoints across runtimes", async (t) => {
  const runtime = await startTestWorker(
    t,
    `
      import { createSHA256 } from "hash-wasm";
      import { Buffer } from "node:buffer";
      export default {
        async fetch(request) {
          const hash = await createSHA256();
          hash.load(Buffer.from(request.headers.get("checkpoint"), "base64"));
          hash.update(new Uint8Array(await request.arrayBuffer()));
          return Response.json({
            checkpoint: Buffer.from(hash.save()).toString("base64"),
            digest: hash.digest("hex"),
          });
        },
      };
    `,
  );
  const prefix = "first inventory page\n";
  const original = (await createSHA256()).update(prefix);
  const expected = createHash("sha256").update(prefix);
  let checkpoint = Buffer.from(original.save()).toString("base64");
  for (const body of [
    Buffer.alloc(4 * 1024 * 1024, 0xab),
    Buffer.from("end"),
  ]) {
    const response = await runtime.dispatchFetch("https://worker.test/", {
      method: "POST",
      headers: { checkpoint },
      body,
    });
    assert.equal(
      response.status,
      200,
      response.ok ? undefined : await response.text(),
    );
    const result = await response.json();
    assert.equal(result.digest, expected.update(body).copy().digest("hex"));
    checkpoint = result.checkpoint;
  }
  const restored = (await createSHA256()).load(
    Buffer.from(checkpoint, "base64"),
  );
  assert.equal(restored.digest("hex"), expected.digest("hex"));
});

test(
  "Worker returns the R2 ETag for a 2 MiB export part",
  { timeout: 10_000 },
  async (t) => {
    // The S3 SDK starts requesting 100 Continue at exactly 2 MiB.
    const bytes = Buffer.alloc(2 * 1024 * 1024, 0xab);
    const runtime = await startTestWorker(
      t,
      `
        import { createStore } from "ccstate";
        import { withRequestRuntime } from "./src/lib/request-runtime";
        import { uploadMultipartS3Part } from "./src/signals/external/s3";
        export default {
          async fetch(request, storage) {
            const { signal } = request;
            const body = new Uint8Array(await request.arrayBuffer());
            return withRequestRuntime({ signal, storage }, async () => {
              const part = await createStore().get(uploadMultipartS3Part({
                bucket: "user", key: "exports/result.zip",
                uploadId: "export", partNumber: 1, body,
              }, signal));
              return Response.json(part);
            });
          },
        };
      `,
      {
        bindings: {
          API_VALIDATED_ENV: JSON.stringify({
            ENV: "preview",
            GIT_COMMIT_SHA: "worker-test",
            R2_ACCOUNT_ID: "account",
            R2_USER_STORAGES_BUCKET_NAME: "user",
            R2_ACCESS_KEY_ID: "writer",
            R2_SECRET_ACCESS_KEY: "writer-secret",
          }),
        },
        async outboundService(request) {
          const url = new globalThis.URL(request.url);
          assert.equal(request.method, "PUT");
          assert.equal(
            url.origin,
            "https://user.account.r2.cloudflarestorage.com",
          );
          assert.equal(url.pathname, "/exports/result.zip");
          assert.equal(url.searchParams.get("uploadId"), "export");
          assert.equal(url.searchParams.get("partNumber"), "1");
          assert.deepEqual(Buffer.from(await request.arrayBuffer()), bytes);
          return new globalThis.Response(null, {
            headers: { ETag: '"part-1"' },
          });
        },
      },
    );
    const response = await runtime.dispatchFetch("https://api.test/upload", {
      method: "POST",
      body: bytes,
    });
    assert.equal(response.status, 200);
    assert.deepEqual(await response.json(), {
      partNumber: 1,
      etag: '"part-1"',
    });
  },
);

test("Worker authenticates Google Pub/Sub pushes with the configured audience", async (t) => {
  const { outputFiles } = await bundleWorker(apiRoot, [workerSchemas]);
  const { privateKey, publicKey } = generateKeyPairSync("rsa", {
    modulusLength: 2048,
  });
  const email = "push@example.test";
  const gmail = "https://original.test/api/webhooks/gmail";
  const forms = "https://original.test/api/webhooks/google-forms";
  const certUrl = "https://www.googleapis.com/oauth2/v1/certs";
  const certificates = http.get(certUrl, ({ request }) => {
    assert.equal(request.url, certUrl);
    return HttpResponse.json({
      test: publicKey.export({ type: "spki", format: "pem" }),
    });
  });
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      name: "worker-pubsub",
      compatibilityDate: "2026-09-02",
      compatibilityFlags: ["nodejs_compat", "global_fetch_strictly_public"],
      cf: false,
      telemetry: { enabled: false },
      modulesRoot: resolve(apiRoot, "dist-worker"),
      modules: workerModules(outputFiles),
      bindings: {
        API_ENV_JSON_PARTS: "1",
        API_ENV_JSON_0: JSON.stringify({
          API_VALIDATED_ENV: JSON.stringify({ DB_POOL_MAX: 10 }),
          ENV: "production",
          GIT_COMMIT_SHA: "worker-test",
          GMAIL_PUBSUB_PUSH_AUDIENCE: gmail,
          GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL: email,
          GOOGLE_FORMS_PUBSUB_PUSH_AUDIENCE: forms,
          GOOGLE_FORMS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL: email,
        }),
      },
      async outboundService(request) {
        const response = await getResponse([certificates], request);
        assert.ok(
          response,
          "Unexpected outbound request during Google authentication",
        );
        return response;
      },
    }),
  );
  t.after(() => {
    return runtime.dispose();
  });

  async function push(path, audience) {
    const token = await new SignJWT({ email, email_verified: true })
      .setProtectedHeader({ alg: "RS256", kid: "test" })
      .setIssuer("https://accounts.google.com")
      .setAudience(audience)
      .setIssuedAt()
      .setExpirationTime("1h")
      .sign(privateKey);
    // An invalid envelope exercises the real authentication boundary without a database.
    return runtime.dispatchFetch(`https://worker.test/api/webhooks/${path}`, {
      method: "POST",
      headers: {
        authorization: `Bearer ${token}`,
        "content-type": "application/json",
      },
      body: "{}",
    });
  }

  for (const [path, audience] of [
    ["gmail", gmail],
    ["google-forms", forms],
  ]) {
    const response = await push(path, audience);
    assert.equal(response.status, 400);
    assert.deepEqual(await response.json(), {
      error: "Invalid Pub/Sub push payload",
    });
  }
  const rejected = await push("gmail", forms);
  assert.equal(rejected.status, 401);
  assert.deepEqual(await rejected.json(), { error: "Unauthorized" });
});

test("Worker decrypts a WeChat attachment from the provider stream", async (t) => {
  const { createCipheriv } = await import("node:crypto");
  const key = Buffer.alloc(16, 7);
  const text = "Verify the full WeChat attachment, including its last block.";
  const cipher = createCipheriv("aes-128-ecb", key, null);
  const encrypted = Buffer.concat([cipher.update(text), cipher.final()]);
  const { outputFiles } = await build({
    ...workerBuildOptions(apiRoot),
    write: false,
    stdin: {
      resolveDir: apiRoot,
      contents: `
        import { downloadWechatInputMedia } from "./src/signals/external/wechat-input-media";
        export default {
          async fetch({ signal }) {
            return await downloadWechatInputMedia({
              type: 4,
              file_item: {
                media: { encrypt_query_param: "fixture", aes_key: "${key.toString("base64")}", encrypt_type: 1 },
                file_name: "notes.txt", len: "${Buffer.byteLength(text)}",
              },
            }, signal);
          },
        };
      `,
    },
  });
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      name: "wechat-inbound",
      compatibilityDate: "2026-09-02",
      compatibilityFlags: ["nodejs_compat", "global_fetch_strictly_public"],
      cf: false,
      telemetry: { enabled: false },
      modules: true,
      script: outputFiles[0].text,
      bindings: {
        API_VALIDATED_ENV: JSON.stringify({
          ENV: "preview",
          GIT_COMMIT_SHA: "worker-test",
        }),
      },
      outboundService(request) {
        assert.equal(
          new globalThis.URL(request.url).hostname,
          "novac2c.cdn.weixin.qq.com",
        );
        return new globalThis.Response(encrypted);
      },
    }),
  );
  t.after(() => {
    return runtime.dispose();
  });
  const response = await runtime.dispatchFetch("https://api.test/wechat-input");
  assert.equal(response.status, 200);
  assert.equal(await response.text(), text);
});

test("Worker sends a WeChat file that the recipient can decrypt", async (t) => {
  const { createDecipheriv } = await import("node:crypto");
  const file = Buffer.from("WeChat attachment with a partial final block.");
  const bot = "https://ilinkai.weixin.qq.com/ilink/bot";
  let encrypted;
  let media;
  const provider = [
    http.post(`${bot}/getuploadurl`, () => {
      return HttpResponse.json({ ret: 0, upload_param: "upload" });
    }),
    http.post(
      "https://novac2c.cdn.weixin.qq.com/c2c/upload",
      async ({ request }) => {
        encrypted = Buffer.from(await request.arrayBuffer());
        return new HttpResponse(null, {
          headers: { "x-encrypted-param": "download" },
        });
      },
    ),
    http.post(`${bot}/sendmessage`, async ({ request }) => {
      const { msg } = await request.json();
      media = msg.item_list[0].file_item.media;
      return HttpResponse.json({ ret: 0, message_id: "123" });
    }),
  ];
  const runtime = await startTestWorker(
    t,
    `
      import { WECHAT_ORIGIN } from "@okouai/core/wechat-client";
      import { uploadWechatMedia, sendWechatMedia } from "./src/signals/external/wechat-media";
      export default {
        async fetch(request) {
          const { signal } = request;
          const chat = { baseUrl: WECHAT_ORIGIN, token: "fixture", senderId: "recipient@im.wechat" };
          const item = await uploadWechatMedia({
            ...chat, filename: "notes.txt", contentType: "text/plain",
            bytes: new Uint8Array(await request.arrayBuffer()),
          }, signal);
          return Response.json(await sendWechatMedia({
            ...chat, item, contextToken: "context", clientId: "client",
          }, signal));
        },
      };
    `,
    {
      name: "wechat-outbound",
      bindings: {
        API_VALIDATED_ENV: JSON.stringify({
          ENV: "preview",
          GIT_COMMIT_SHA: "worker-test",
        }),
      },
      async outboundService(request) {
        const response = await getResponse(provider, request);
        assert.ok(response, "Unexpected outbound WeChat request");
        return response;
      },
    },
  );
  const response = await runtime.dispatchFetch(
    "https://api.test/wechat-output",
    {
      method: "POST",
      body: file,
    },
  );
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), { message_id: "123" });
  assert.equal(media.encrypt_query_param, "download");
  const hex = Buffer.from(media.aes_key, "base64").toString("ascii");
  const decipher = createDecipheriv(
    "aes-128-ecb",
    Buffer.from(hex, "hex"),
    null,
  );
  assert.deepEqual(
    Buffer.concat([decipher.update(encrypted), decipher.final()]),
    file,
  );
});

test("Worker sends the signed content length on streamed prefill PUTs", async (t) => {
  const bytes = Buffer.from("prefill attachment");
  const digest = createHash("sha256").update(bytes).digest();
  const { outputFiles } = await build({
    ...workerBuildOptions(apiRoot),
    write: false,
    stdin: {
      resolveDir: apiRoot,
      contents: `
        import { createStore } from "ccstate";
        import { streamPrivateAttachment$ } from "./src/signals/external/s3";
        export default {
          async fetch({ signal }) {
            await createStore().set(streamPrivateAttachment$, {
              previouslyReserved: false,
              sourceBucket: "prefills", sourceKey: "files/0",
              destination: { bucket: "private", key: "file", metadata: {} },
              contentType: "text/plain",
              size: ${bytes.length},
              sha256: "${digest.toString("hex")}",
            }, signal);
            return new Response("ok");
          },
        };
      `,
    },
  });
  const puts = [];
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      name: "prefill-transfer",
      compatibilityDate: "2026-09-02",
      compatibilityFlags: ["nodejs_compat"],
      cf: false,
      telemetry: { enabled: false },
      modules: true,
      script: outputFiles[0].text,
      bindings: {
        API_VALIDATED_ENV: JSON.stringify({
          ENV: "preview",
          GIT_COMMIT_SHA: "worker-test",
          S3_ENDPOINT: "https://storage.test",
          S3_FORCE_PATH_STYLE: "true",
          R2_PREFILL_BUCKET_NAME: "prefills",
          R2_PREFILL_ACCESS_KEY_ID: "reader",
          R2_PREFILL_SECRET_ACCESS_KEY: "reader-secret",
          R2_PRIVATE_ARTIFACTS_BUCKET_NAME: "private",
          R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID: "writer",
          R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY: "writer-secret",
        }),
      },
      async outboundService(request) {
        if (request.method === "GET") {
          // A checksum makes the SDK wrap the GET body in a validation stream.
          return new globalThis.Response(bytes, {
            headers: {
              "content-length": String(bytes.length),
              "x-amz-checksum-sha256": digest.toString("base64"),
            },
          });
        }
        assert.equal(request.method, "PUT");
        puts.push({
          headers: request.headers,
          body: Buffer.from(await request.arrayBuffer()),
        });
        return new globalThis.Response(null);
      },
    }),
  );
  t.after(() => {
    return runtime.dispose();
  });
  const response = await runtime.dispatchFetch("https://api.test/import");
  assert.equal(response.status, 200, await response.text());
  assert.equal(puts.length, 1);
  const [{ headers, body }] = puts;
  assert.match(
    headers.get("authorization"),
    /SignedHeaders=[^,]*;content-length;/,
  );
  assert.equal(headers.get("content-length"), String(bytes.length));
  assert.equal(headers.get("x-amz-checksum-sha256"), digest.toString("base64"));
  assert.equal(headers.get("if-none-match"), "*");
  assert.deepEqual(body, bytes);
});

test("Worker forwards the exact slice of a multi-block R2 file to Slack", async (t) => {
  const received = [];
  const runtime = await startTestWorker(
    t,
    `
      import { createStore } from "ccstate";
      import { withRequestRuntime } from "./src/lib/request-runtime";
      import { downloadS3BufferWithMaxBytes$ } from "./src/signals/external/s3";
      import { uploadSlackFileBytes } from "./src/signals/external/slack-file-upload";
      export default {
        fetch({ signal }, storage) {
          return withRequestRuntime({ signal, storage }, async () => {
            const store = createStore();
            const read = (key, maxBytes) => store.set(downloadS3BufferWithMaxBytes$, {
              bucket: "private", key, maxBytes,
            }, signal);
            const file = await read("file", 512 * 1024 + 3);
            await uploadSlackFileBytes(
              "https://files.slack.com/upload/v1/file", file.subarray(1, -1), signal,
            );
            const empty = await read("empty", 0);
            return Response.json([file.byteLength, empty.byteLength]);
          });
        },
      };
    `,
    {
      name: "worker-file-transfer",
      r2Buckets: ["PRIVATE_ARTIFACTS_BUCKET"],
      bindings: {
        API_VALIDATED_ENV: JSON.stringify({
          ENV: "preview",
          GIT_COMMIT_SHA: "worker-test",
          R2_PRIVATE_ARTIFACTS_BUCKET_NAME: "private",
        }),
      },
      async outboundService(request) {
        assert.equal(request.url, "https://files.slack.com/upload/v1/file");
        received.push(Buffer.from(await request.arrayBuffer()));
        return new globalThis.Response("ok");
      },
    },
  );
  const bucket = await runtime.getR2Bucket("PRIVATE_ARTIFACTS_BUCKET");
  const file = Buffer.alloc(512 * 1024 + 3, "abcde");
  await bucket.put("file", file);
  await bucket.put("empty", "");
  const response = await runtime.dispatchFetch("https://api.test/transfer");
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), [file.length, 0]);
  assert.deepEqual(received, [file.subarray(1, -1)]);
});

test("Worker cancels a pending R2 read when the caller aborts", async (t) => {
  const runtime = await startTestWorker(
    t,
    `
      import { createStore } from "ccstate";
      import { withRequestRuntime } from "./src/lib/request-runtime";
      import { downloadS3Buffer } from "./src/signals/external/s3";
      export default {
        async fetch() {
          const abort = new AbortController();
          let cancelled = false;
          const body = new ReadableStream({
            type: "bytes",
            pull() {
              // No more bytes will arrive to wake the reader.
              abort.abort();
            },
            cancel() { cancelled = true; },
          });
          const storage = {
            USER_STORAGES_BUCKET: { get: async () => ({ body, size: 4096 }) },
          };
          const signal = abort.signal;
          try {
            await withRequestRuntime({ signal, storage }, () =>
              createStore().get(downloadS3Buffer("user", "file", signal))
            );
            return new Response("Unexpected completed download", { status: 500 });
          } catch (error) {
            return Response.json({ error: error.name, cancelled, locked: body.locked });
          }
        },
      };
    `,
    {
      name: "worker-file-cancellation",
      bindings: {
        API_VALIDATED_ENV: JSON.stringify({
          ENV: "preview",
          GIT_COMMIT_SHA: "worker-test",
          R2_USER_STORAGES_BUCKET_NAME: "user",
        }),
      },
    },
  );
  const response = await runtime.dispatchFetch("https://api.test/cancel");
  assert.deepEqual(await response.json(), {
    error: "AbortError",
    cancelled: true,
    locked: false,
  });
});

test("Worker keeps same-key objects isolated in all four R2 buckets", async (t) => {
  const { outputFiles } = await build({
    ...workerBuildOptions(apiRoot),
    write: false,
    stdin: {
      resolveDir: apiRoot,
      contents: `
        import { createStore } from "ccstate";
        import { withRequestRuntime } from "./src/lib/request-runtime";
        import {
          putS3Object, downloadS3Buffer, deleteS3Objects, s3ObjectHead, s3ObjectHead$,
          putHostedSitesS3Object, downloadHostedSitesS3Buffer, headHostedSiteFileSize$,
          checkS3ObjectExists$, s3ObjectExists,
        } from "./src/signals/external/s3";
        export default {
          fetch({ signal }, storage) {
            return withRequestRuntime({ signal, storage }, async () => {
              const store = createStore();
              await store.get(putS3Object("private", "file", "secret", "text/plain", {
                metadata: { visibility: "internal" },
              }));
              await store.get(putS3Object("public", "file", "shared", "text/plain"));
              await store.get(putS3Object("user", "file", "user data", "text/plain"));
              await store.get(putHostedSitesS3Object("sites", "file", "site data", "text/html"));
              const head = await store.set(s3ObjectHead$, "private", "file", signal);
              await store.get(deleteS3Objects("public", ["file"], signal));
              return Response.json({
                head,
                contents: (await store.get(downloadS3Buffer("private", "file"))).toString(),
                user: (await store.get(downloadS3Buffer("user", "file"))).toString(),
                siteSize: await store.set(headHostedSiteFileSize$, "sites", "file", signal),
                site: (await store.get(downloadHostedSitesS3Buffer("sites", "file"))).toString(),
                privateExists: await store.set(checkS3ObjectExists$, "private", "file", signal),
                publicExists: await store.get(s3ObjectExists("public", "file")),
                removed: await store.get(s3ObjectHead("public", "file")),
              });
            });
          },
        };
      `,
    },
  });
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      name: "worker-storage",
      compatibilityDate: "2026-09-02",
      compatibilityFlags: ["nodejs_compat"],
      cf: false,
      telemetry: { enabled: false },
      modules: true,
      script: outputFiles[0].text,
      r2Buckets: [
        "PRIVATE_ARTIFACTS_BUCKET",
        "PUBLIC_ARTIFACTS_BUCKET",
        "USER_STORAGES_BUCKET",
        "HOSTED_SITES_BUCKET",
      ],
      bindings: {
        API_VALIDATED_ENV: JSON.stringify({
          ENV: "preview",
          GIT_COMMIT_SHA: "worker-test",
          R2_USER_STORAGES_BUCKET_NAME: "user",
          R2_HOSTED_SITES_BUCKET_NAME: "sites",
          R2_PRIVATE_ARTIFACTS_BUCKET_NAME: "private",
          R2_USER_ARTIFACTS_BUCKET_NAME: "public",
        }),
      },
      outboundService() {
        throw new Error("Bound R2 operations must stay inside the Worker");
      },
    }),
  );
  t.after(() => {
    return runtime.dispose();
  });
  const response = await runtime.dispatchFetch("https://api.test/storage");
  assert.equal(response.status, 200);
  const {
    head,
    contents,
    removed,
    user,
    site,
    siteSize,
    privateExists,
    publicExists,
  } = await response.json();
  assert.equal(privateExists, true);
  assert.equal(publicExists, false);
  assert.equal(user, "user data");
  assert.equal(site, "site data");
  assert.equal(siteSize, 9);
  assert.equal(contents, "secret");
  assert.equal(head.contentType, "text/plain");
  assert.equal(head.metadata.visibility, "internal");
  assert.match(head.etag, /^".+"$/);
  assert.equal(removed.kind, "missing");
  const privateBucket = await runtime.getR2Bucket("PRIVATE_ARTIFACTS_BUCKET");
  assert.equal(await (await privateBucket.get("file")).text(), "secret");
});

test("Worker pg shim preserves real JS client initialization without connecting", () => {
  const { pg } = load();
  const client = new pg.Client();
  assert.equal(typeof client.query, "function");
  assert.ok(client.connection);
  assert.equal(client._connected, false);
  // Reading the lazy branch is also safe; only native construction fails.
  assert.throws(() => {
    return new pg.native.Client();
  }, /pg-native\/libpq is unsupported.*JavaScript.*NODE_PG_FORCE_NATIVE/);
});

test("forced native selection fails actionably on client construction, not startup", () => {
  const { pg } = load(true);
  assert.throws(() => {
    return new pg.Client();
  }, /pg-native\/libpq is unsupported/);
});

test("optional React renderer initializes safely and never fabricates email HTML", () => {
  const { email } = load();
  assert.throws(() => {
    return email.render();
  }, /Supply pre-rendered html\/text to Resend/);
});

test("Worker MCP shims keep validation and defer each SDK's wire schemas", async () => {
  const result = await build({
    stdin: {
      contents: `
        export { preloadSchemas as client } from "@modelcontextprotocol/client";
        export { preloadSchemas as server } from "@modelcontextprotocol/server";
        export { CORS_IS_POSSIBLE, DefaultJsonSchemaValidator } from "@modelcontextprotocol/client/_shims";
        export { process as serverProcess } from "@modelcontextprotocol/server/_shims";
      `,
      resolveDir: apiRoot,
    },
    platform: "node",
    format: "cjs",
    conditions: ["workerd", "worker", "module"],
    plugins: [workerSchemas],
    external: ["zod/v4"],
    bundle: true,
    write: false,
  });
  let objects = 0;
  const zod = runtimeRequire("zod/v4");
  const observed = {
    ...zod,
    object(...args) {
      objects++;
      return zod.object(...args);
    },
  };
  const mod = { exports: {} };
  new Function("require", "module", result.outputFiles[0].text)((name) => {
    return name === "zod/v4" ? observed : runtimeRequire(name);
  }, mod);
  const sdk = mod.exports;
  assert.equal(sdk.CORS_IS_POSSIBLE, false);
  assert.throws(() => {
    return sdk.serverProcess.stdin;
  }, /not supported/);
  const validate = new sdk.DefaultJsonSchemaValidator().getValidator({
    type: "string",
  });
  assert.equal(validate("ok").valid, true);
  assert.equal(validate(42).valid, false);
  for (const preload of [sdk.client, sdk.server]) {
    const before = objects;
    preload();
    assert.ok(objects > before);
    const warmed = objects;
    preload();
    assert.equal(objects, warmed);
  }
});

async function loadContracts(source) {
  const dir = resolve(apiRoot, "../../packages/api-contracts/src/contracts");
  const contents = lowerSchemas(resolve(dir, "fixture.ts"), source) ?? source;
  const calls = [];
  const zod = runtimeRequire("zod");
  const result = await build({
    stdin: { contents, loader: "ts", resolveDir: dir },
    plugins: [workerSchemas],
    bundle: true,
    write: false,
    format: "cjs",
    platform: "node",
    external: ["zod"],
  });
  const mod = { exports: {} };
  new Function("require", "module", result.outputFiles[0].text)((name) => {
    assert.equal(name, "zod");
    return {
      ...zod,
      string(...args) {
        const schema = zod.string(...args);
        calls.push(schema);
        return schema;
      },
    };
  }, mod);
  return { ...mod.exports, calls };
}

test("Worker contracts allocate only the requested fields and preserve shared Zod values", async () => {
  const { routes, visible, shadow, read, calls } = await loadContracts(`
    import { initContract } from "./trpc-contract";
    import { string as text, object } from "zod";
    const c = initContract();
    const shared = object({ label: text() });
    export const visible = text();
    export const routes = c.router({
      edit: { method:"POST", path:"/edit", body: shared, query: object({ id: text() }),
        responses: { 200: shared, 400: text(), 404: visible } }
    });
    export function read() { return { shared }; }
    export function shadow(shared) { return shared; }
  `);
  assert.deepEqual(calls, [visible]);
  assert.equal(shadow("local"), "local");
  const route = routes.edit;
  assert.deepEqual(Object.keys(route.responses), ["200", "400", "404"]);
  assert.equal(route.responses[404], visible);
  assert.equal(route.responses[400].parse("err"), "err");
  assert.equal(calls.length, 2);
  assert.equal(route.body, route.responses[200]);
  assert.equal(route.body, read().shared);
  assert.equal(calls.length, 2);
  const clone = route.body.clone();
  assert.equal(clone.shape.label, route.body.shape.label);
  assert.equal(route.body.safeParse({ label: 1 }).success, false);
  assert.equal(calls.length, 3);
  const query = route.query;
  assert.deepEqual(query.parse({ id: "1", drop: true }), { id: "1" });
  assert.equal(route.query, query);
  assert.equal(calls.length, 4);
});

test("Worker defers pure fields of an exported shape without delaying effects or changing validation", async () => {
  const { effects, value, projected, calls } = await loadContracts(`
    import { strictObject as record, string, object } from "zod";
    export const effects = [];
    function configure() {
      effects.push("configured");
      return {};
    }
    export const value = record({
      label: string().trim().min(1),
      nested: object({ tag: string(), marker: string(configure()) })
    });
    export const projected = value.pick({ label: true });
  `);
  assert.deepEqual(effects, ["configured"]);
  assert.equal(calls.length, 1);
  assert.deepEqual(projected.parse({ label: " hi " }), { label: "hi" });
  assert.equal(calls.length, 2);
  assert.equal(value.shape.label, projected.shape.label);
  const data = { label: "hi", nested: { tag: "a", marker: "b" } };
  assert.deepEqual(value.parse(data), data);
  assert.equal(value.safeParse({ ...data, extra: true }).success, false);
  assert.equal(calls.length, 3);
  assert.deepEqual(effects, ["configured"]);
});

test("Worker leaves effects, metadata and ordinary JSON initializers eager", () => {
  const source = `
    import { string, object } from "zod";
    import { string as other } from "./unrelated";
    const responseJsonSchema = { type:"object", properties:{}, required:["slugs"] };
    const unrelatedSchema = other();
    const configured = string(options());
    const registered = string().meta({id:"test"});
    const shape = object({ ...readFields() });
    const parsed = string().parse("test");
    const dynamic = object({ [readKey()]: string() });
  `;
  assert.equal(lowerSchemas(resolve(apiRoot, "test.ts"), source), undefined);
});

test("nested Worker schemas defer pure fields but keep strict checks and refinements", async () => {
  const { events, effects, calls } = await loadContracts(`
    import { array, discriminatedUnion, literal, object, string } from "zod";
    export const effects = [];
    function configure() {
      effects.push("configured");
      return (value) => value.label !== "reserved";
    }
    export const events = array(discriminatedUnion("kind", [
      object({ kind: literal("add"), label: string().trim() }).strict().refine(configure()),
      object({ kind: literal("remove"), id: string().min(1) }).strict()
    ]));
  `);
  assert.deepEqual(effects, ["configured"]);
  assert.equal(calls.length, 0);
  const add = { kind: "add", label: "hello" };
  assert.deepEqual(events.parse([{ ...add, label: " hello " }]), [add]);
  assert.equal(
    events.safeParse([{ ...add, label: "reserved" }]).success,
    false,
  );
  assert.equal(events.safeParse([{ ...add, extra: true }]).success, false);
  assert.equal(events.safeParse([{ kind: "remove", id: "" }]).success, false);
  assert.equal(calls.length, 2);
  assert.deepEqual(effects, ["configured"]);
});

test("Worker preserves the first validation issue after a shape spread", async () => {
  const { account, calls } = await loadContracts(`
    import { object, string, number } from "zod";
    const base = { key: number() };
    const shared = number().refine(value => value > 0);
    export const account = object({ ...base, id: string(), target: shared }).strict();
  `);
  assert.equal(calls.length, 1);
  assert.deepEqual(
    account.safeParse({}).error.issues.map((issue) => {
      return issue.path;
    }),
    [["key"], ["id"], ["target"]],
  );
});

test("Worker loads connector authorization fields on first validation and reuses them", async () => {
  const { auth, calls } = await loadContracts(`
    export { connectorCatalogAuthMethodSchema as auth }
      from "@okouai/connectors/connector-catalog/artifacts/source";
  `);
  const method = {
    id: "basic",
    label: "Basic",
    description: null,
    visible: true,
    storage: { version: 1, secrets: [], variables: [] },
    grant: { kind: "none" },
    access: { kind: "none" },
    revoke: { kind: "none" },
  };
  const initial = calls.length;
  assert.deepEqual(auth.parse(method), method);
  const loaded = calls.length;
  assert.ok(loaded > initial);
  assert.equal(auth.safeParse({ ...method, label: "" }).success, false);
  assert.equal(auth.safeParse({ ...method, extra: true }).success, false);
  assert.equal(calls.length, loaded);
});

test("the deployed APNs transport rejects HTTP callers without contacting Apple", async (t) => {
  const transport = runtimeRequire("../wrangler.apns.json");
  const service = await bundleApnsTransport(apiRoot);
  assert.equal(service.outputFiles[0].path, resolve(apiRoot, transport.main));
  const requests = [];
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      cf: false,
      telemetry: { enabled: false },
      name: transport.name,
      compatibilityDate: transport.compatibility_date,
      compatibilityFlags: transport.compatibility_flags,
      modules: true,
      script: service.outputFiles[0].text,
      outboundService(request) {
        requests.push(request.url);
        assert.fail("An HTTP caller must not trigger an APNs request");
      },
    }),
  );
  t.after(() => {
    return runtime.dispose();
  });
  const response = await runtime.dispatchFetch("https://transport.test/send", {
    method: "POST",
  });
  assert.equal(response.status, 404);
  assert.equal(await response.text(), "");
  assert.deepEqual(requests, []);
});

async function createTaskWorkflowRuntime(name, expectedId) {
  const bundle = await bundleTaskWorkflow(apiRoot);
  return new Miniflare(
    convertV4MiniflareOptions({
      cf: false,
      telemetry: { enabled: false },
      workers: [
        {
          name,
          compatibilityDate: "2026-09-02",
          modulesRoot: apiRoot,
          modules: [
            {
              type: "ESModule",
              path: resolve(apiRoot, "schedule.js"),
              // Local Workflow.create has no scheduled event source.
              contents: `
                import { ApiTaskWorkflow } from "./dist-worker/task-workflow.js";
                export { default } from "./dist-worker/task-workflow.js";
                export class Scheduled extends ApiTaskWorkflow {
                  run(event, step) {
                    return super.run({ ...event, schedule: event.payload.schedule }, step);
                  }
                }
              `,
            },
            {
              type: "ESModule",
              path: bundle.outputFiles[0].path,
              contents: bundle.outputFiles[0].text,
            },
          ],
          workflowExports: { Scheduled: { name } },
          workflows: { MONITOR: { name, className: "Scheduled" } },
          serviceBindings: {
            TASKS: { name: "api", entrypoint: "ApiTaskRunner" },
          },
        },
        {
          name: "api",
          compatibilityDate: "2026-09-02",
          modules: true,
          script: `
            import { WorkerEntrypoint } from "cloudflare:workers";
            let pending = 0;
            let progress = 0;
            let recovered = 0;
            const direct = new Set();
            export default { fetch() { return Response.json({ progress, recovered, direct: direct.size }); } };
            export class ApiTaskRunner extends WorkerEntrypoint {
              admitMonitor(time, capabilities) {
                // A pre-upgrade API returns a scalar and has no progress RPC.
                if (time === 1_800_000_060_000) return "duplicate";
                if (time !== 1_800_000_000_000) throw new Error("Wrong occurrence");
                if (!capabilities) throw new Error("Missing capability check");
                pending += 5;
                return { outcome: "admitted", workflowProgress: true, continuations: true };
              }
              consumeContinuation(key) {
                if (key === undefined) {
                  recovered++;
                  return "completed";
                }
                if (key !== ${JSON.stringify(expectedId)}) throw new Error("Expected only the opaque key");
                if (direct.has(key)) return "idle";
                direct.add(key);
                return "completed";
              }
              consumeWorkflowProgress() {
                progress++;
                return "completed";
              }
              consumeMonitor(time) {
                if (time === 1_800_000_060_000 && pending === 0) return "idle";
                if (pending === 5 && time !== 1_800_000_000_000) throw new Error("Expected current occurrence");
                if (pending < 5 && time !== undefined) throw new Error("Expected backlog scan");
                if (pending === 0) return "idle";
                pending--;
                return "completed";
              }
            }
          `,
        },
      ],
    }),
  );
}

test("a scheduled Workflow admits the UTC occurrence and bounds recovery work per wake", async (t) => {
  const name = "api-task-pilot";
  const taskId = randomUUID();
  const runtime = await createTaskWorkflowRuntime(name, taskId);
  t.after(() => {
    return runtime.dispose();
  });
  const response = await runtime.dispatchFetch("https://workflow.test/");
  assert.equal(response.status, 404);
  const { MONITOR } = await runtime.getBindings(name);
  async function run(params) {
    const instance = await MONITOR.create({ params });
    await t.waitFor(async () => {
      const { status } = await instance.status();
      assert.equal(status, "complete");
    });
    return (await instance.status()).output;
  }
  const schedule = { cron: "* * * * *", scheduledTime: 1_800_000_000_000 };
  assert.deepEqual(await run({ schedule }), [
    "completed",
    "completed",
    "completed",
    "completed",
  ]);
  const api = await runtime.getWorker("api");
  async function progressBatches() {
    return (await api.fetch("https://fixture.test/")).json();
  }
  assert.deepEqual(await progressBatches(), {
    progress: 4,
    recovered: 4,
    direct: 0,
  });
  assert.deepEqual(await run({}), ["completed"]);
  assert.deepEqual(await run({}), []);
  assert.deepEqual(
    await run({ schedule: { ...schedule, scheduledTime: 1_800_000_060_000 } }),
    [],
  );
  assert.deepEqual(await progressBatches(), {
    progress: 4,
    recovered: 4,
    direct: 0,
  });
  const wake = { apiTask: taskId };
  assert.equal(await run(wake), "completed");
  assert.equal(await run(wake), "idle");
  assert.deepEqual(await progressBatches(), {
    progress: 4,
    recovered: 4,
    direct: 1,
  });
});
