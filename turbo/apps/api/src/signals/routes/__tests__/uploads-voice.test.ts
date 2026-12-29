import { randomUUID } from "node:crypto";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import {
  beforeAll,
  beforeEach,
  describe,
  expect,
  it,
  onTestFinished,
} from "vitest";
import {
  compileTestWorker,
  type TestWorkerFactory,
} from "../../../../scripts/worker-test-runtime.mjs";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import type { StorageBindings } from "../../../lib/request-runtime";
import type { VoicePatch } from "../../../lib/voice-ogg";
import { createUploadsVoiceRoutes } from "../uploads-voice";
import { webFileUrlRoutes } from "../web-file-url";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
describe("private voice uploads in workerd", () => {
  const packets = Array.from({ length: 250 }, () => {
    return "+P/+";
  }); // 5 s of mono Opus silence.
  let createWorker: TestWorkerFactory;
  let worker: ReturnType<TestWorkerFactory>;
  let storage: StorageBindings;

  beforeAll(async () => {
    createWorker = await compileTestWorker(
      'export { VoiceUpload } from "./src/lib/voice-upload"; export default {};',
    );
  });

  beforeEach(async () => {
    worker = createWorker({
      name: "voice-upload",
      durableObjects: {
        VOICE_UPLOADS: { className: "VoiceUpload", useSQLite: true },
      },
      r2Buckets: ["PRIVATE_ARTIFACTS_BUCKET"],
    });
    onTestFinished(() => {
      return worker.dispose();
    });
    storage = {
      VOICE_UPLOADS: await worker.getDurableObjectNamespace("VOICE_UPLOADS"),
      PRIVATE_ARTIFACTS_BUCKET: await worker.getR2Bucket(
        "PRIVATE_ARTIFACTS_BUCKET",
      ),
    } as unknown as StorageBindings;
  });

  function patch(body: VoicePatch) {
    const routes = createUploadsVoiceRoutes(() => {
      return storage;
    });
    const client = setupApp({ context, routes })(uploadsContract);
    return client.voice({ body, headers });
  }

  it("uploads-voice-001 stages a private prefix, isolates owners and completes one trimmed clip across lost replies", async () => {
    const member = createRouteMocks(context).clerk;
    const user = "user_" + randomUUID();
    const org = "org_" + randomUUID();
    member.session(user, org);
    const recordingId = randomUUID();
    const first = { recordingId, offset: 0, packets };
    const tail = {
      recordingId,
      offset: 250,
      packets: ["+P/+"],
      samples: 80_128,
    };
    const bucket = await worker.getR2Bucket("PRIVATE_ARTIFACTS_BUCKET");
    const staged = await accept(patch(first), [200]);
    expect(staged.body).toStrictEqual({ offset: 250 });
    expect((await accept(patch(first), [200])).body).toStrictEqual(staged.body);
    expect(
      (await bucket.list({ prefix: "private-artifacts/" })).objects,
    ).toHaveLength(0);
    await accept(patch({ ...first, offset: 1 }), [409]);
    member.session("user_" + randomUUID(), org);
    await accept(patch({ ...first, offset: 250 }), [409]);
    member.session(user, org);
    const complete = await accept(patch(tail), [200]);
    expect((await accept(patch(tail), [200])).body).toStrictEqual(
      complete.body,
    );
    expect(complete.body.offset).toBe(251);
    const key = "private-artifacts/" + complete.body.fileId + "/voice.ogg";
    expect(
      (await bucket.list()).objects.map((object) => {
        return object.key;
      }),
    ).toStrictEqual([key]);
    const clip = await bucket.get(key);
    expect(clip?.httpMetadata?.contentType).toBe("audio/ogg");
    const bytes = Buffer.from(await clip!.arrayBuffer());
    expect(bytes.subarray(0, 4).toString()).toBe("OggS");
    expect(bytes.subarray(28, 36).toString()).toBe("OpusHead");
    const last = bytes.lastIndexOf("OggS");
    expect(bytes[last + 5]).toBe(4);
    expect(bytes.readUInt32LE(last + 6)).toBe(tail.samples * 3 + 312);

    // Serve the published R2 metadata through the signed file lookup used by
    // all players. Neither the last packet nor the codec delay adds time.
    context.mocks.s3.send.mockResolvedValue({
      ContentLength: bytes.length,
      Metadata: clip?.customMetadata,
    });
    context.mocks.s3.getSignedUrl.mockResolvedValue(
      "https://cdn.example.org/clip.ogg",
    );
    const files = setupApp({ context, routes: webFileUrlRoutes })(
      webFilesContract,
    );
    const query = { file_id: complete.body.fileId! };
    const resolved = await accept(files.fileUrl({ headers, query }), [200]);
    expect(resolved.body.voiceDurationSeconds).toBe(5.008);
    context.mocks.s3.send.mockResolvedValue({ ContentLength: bytes.length });
    const legacy = await accept(files.fileUrl({ headers, query }), [200]);
    expect(legacy.body).not.toHaveProperty("voiceDurationSeconds");
  });

  it("uploads-voice-002 rejects invalid audio and prevents a delayed append from reviving a discarded recording", async () => {
    createRouteMocks(context).clerk.session(
      "user_" + randomUUID(),
      "org_" + randomUUID(),
    );
    const recordingId = randomUUID();
    const first = { recordingId, offset: 0, packets };
    await accept(patch({ ...first, packets: ["!!!!"] }), [400]);
    await accept(patch(first), [200]);
    await accept(patch({ ...first, packets: [], discard: true }), [200]);
    await accept(patch(first), [409]);
    const bucket = await worker.getR2Bucket("PRIVATE_ARTIFACTS_BUCKET");
    expect((await bucket.list()).objects).toHaveLength(0);
  });
});
