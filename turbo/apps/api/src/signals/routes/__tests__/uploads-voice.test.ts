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
import {
  accept,
  testContext,
  withStorageBindings,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import type { StorageBindings } from "../../../lib/request-runtime";
import type { VoicePatch } from "../../../lib/voice-ogg";
import { uploadsVoiceRoutes } from "../uploads-voice";
import { webFileUrlRoutes } from "../web-file-url";
import { createBddApi } from "./helpers/api-bdd";
import { createMcpWebApi } from "./helpers/mcp-web-api";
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
    const client = setupApp({ context, routes: uploadsVoiceRoutes })(
      uploadsContract,
    );
    return withStorageBindings(context, storage, () => {
      return client.voice({ body, headers });
    });
  }

  const mcp = createMcpWebApi(context);

  function upload(token: string, body: VoicePatch) {
    return withStorageBindings(context, storage, () => {
      return mcp.call(token, "upload_voice_chunk", body);
    });
  }

  it("pf-094 uploads Opus in order through MCP, sends the clip and restricts playback to the owner", async () => {
    const member = createBddApi(context).user({ orgRole: "org:member" });
    const issue = mcp.authorize(member);
    const token = issue();
    const peer = issue({ sub: "user_" + randomUUID() });
    const recordingId = randomUUID();
    // RFC 6716 code 3, one silence frame padded to 240 bytes. The full
    // five-second batch exceeds the ordinary 64 KiB MCP envelope.
    const padded = Buffer.concat([
      Buffer.from([0xfb, 0x41, 235, 0xff, 0xfe]),
      Buffer.alloc(235),
    ]).toString("base64");
    const first = {
      recordingId,
      offset: 0,
      packets: Array.from({ length: 250 }, () => {
        return padded;
      }),
    };
    const staged = await upload(token, first);
    expect(staged.structuredContent).toStrictEqual({ offset: 250 });
    const tail = {
      recordingId,
      offset: 250,
      packets: ["+P/+"],
      samples: 80_128,
    };
    const completed = await upload(token, tail);
    const receipt = uploadsContract.voice.responses[200].parse(
      completed.structuredContent,
    );
    expect(receipt.offset).toBe(251);
    expect(receipt.fileId).toBeTruthy();
    expect((await upload(token, tail)).structuredContent).toStrictEqual(
      receipt,
    );

    const clip = { fileId: receipt.fileId };
    const sent = await mcp.call(token, "send_chat_message", {
      userMessage: { version: 1, parts: [{ type: "voice", clips: [clip] }] },
    });
    expect(sent.structuredContent).toMatchObject({
      threadId: expect.any(String),
    });
    const url = "https://r2.example.test/signed-voice.ogg";
    context.mocks.s3.getSignedUrl.mockResolvedValue(url);
    await expect(
      mcp.call(token, "get_voice_playback_url", clip),
    ).resolves.toMatchObject({
      structuredContent: { url },
    });
    await expect(
      mcp.call(peer, "get_voice_playback_url", clip),
    ).resolves.toMatchObject({
      isError: true,
      structuredContent: { error: { code: "NOT_FOUND" } },
    });
  });

  it("discards a staged MCP recording and rejects its delayed final call", async () => {
    const token = mcp.authorize(createBddApi(context).user())({
      scope: "okou:chat:send",
    });
    const recordingId = randomUUID();
    const staged = await upload(token, { recordingId, offset: 0, packets });
    expect(staged.structuredContent).toStrictEqual({ offset: 250 });
    const discard = await upload(token, {
      recordingId,
      offset: 250,
      packets: [],
      discard: true,
    });
    expect(discard.structuredContent).toStrictEqual({ offset: 0 });
    await expect(
      upload(token, {
        recordingId,
        offset: 250,
        packets: ["+P/+"],
        samples: 80_128,
      }),
    ).resolves.toMatchObject({
      isError: true,
      structuredContent: { error: { code: "CONFLICT" } },
    });
  });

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
