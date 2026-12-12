import { gzipSync } from "node:zlib";
import { createHash, randomUUID } from "node:crypto";
import { readFile, readdir, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { testContext } from "../../../test/cli-context";
import { api, conversation, directory } from "./conversation";

const cli = testContext();

describe("WeChat file publication", () => {
  it.each(["explicit", "me", "failed delivery"])(
    "keeps publication separate from delivery for %s",
    async (mode) => {
      const destination = conversation();
      const channelId = destination.id;
      const assetId = randomUUID();
      const messageId = randomUUID();
      const published = {
        assetId,
        url: `https://app.okou.ai/artifacts/${assetId}.csv`,
      };
      const uploadUrl = `https://storage.example.test/${assetId}`;
      const delivery =
        mode === "failed delivery"
          ? { status: "failed", message: "Confirmation unavailable" }
          : { status: "delivered", channelId, messageId, permalink: null };
      const file = join(await cli.directory(), "totals.csv");
      const bytes = Buffer.from("month,total\nMay,42\n");
      await writeFile(file, bytes);
      const transfers: unknown[] = [];
      cli.use(
        directory(destination),
        http.post(api + "/upload-file/init", async ({ request }) => {
          transfers.push(await request.json());
          return HttpResponse.json({
            ...published,
            uploadUrl,
            uploadHeaders: {},
          });
        }),
        http.put(uploadUrl, async ({ request }) => {
          transfers.push({
            auth: request.headers.get("Authorization"),
            data: Buffer.from(await request.arrayBuffer()),
          });
          return new HttpResponse(null, { status: 204 });
        }),
        http.post(api + "/upload-file/complete", async ({ request }) => {
          transfers.push(await request.json());
          return HttpResponse.json({ ...published, delivery });
        }),
      );
      const result = await cli.runCli([
        "wechat",
        "upload-file",
        "--to",
        mode === "me" ? "me" : channelId,
        "--file",
        file,
        "--json",
      ]);
      expect(result.code).toBe(0);
      expect(transfers).toEqual([
        {
          channelId,
          filename: "totals.csv",
          contentType: "text/csv",
          length: bytes.length,
          checksumSha256: createHash("sha256").update(bytes).digest("hex"),
        },
        { auth: null, data: bytes },
        { channelId, assetId },
      ]);
      const receipt: unknown = JSON.parse(result.stdout);
      expect(receipt).toMatchObject({
        integration: "wechat",
        chatId: channelId,
        file: { name: "totals.csv", size: bytes.length, url: published.url },
      });
      if (mode === "failed delivery") {
        expect(receipt).toMatchObject({
          messages: [],
          delivery: { status: "failed", error: "Confirmation unavailable" },
        });
        expect(result.stderr).toContain("Confirmation unavailable");
      } else {
        expect(receipt).toMatchObject({
          messages: [{ id: messageId, url: null }],
          delivery: { status: "delivered" },
        });
      }
    },
  );
});

async function download(response: Response) {
  const folder = await cli.directory();
  const path = join(folder, "balance.txt");
  await writeFile(path, "previous");
  const channelId = randomUUID();
  const messageId = randomUUID();
  const received: unknown[] = [];
  cli.use(
    http.get(api + "/download-file", ({ request }) => {
      received.push({
        auth: request.headers.get("Authorization"),
        ids: Object.fromEntries(new URL(request.url).searchParams),
      });
      return response;
    }),
  );
  const command = await cli.runCli([
    "wechat",
    "download-file",
    "2",
    "--message",
    messageId,
    "--channel",
    channelId,
    "--out",
    path,
  ]);
  expect(received).toEqual([
    {
      auth: "Bearer cli-fixture",
      ids: { channelId, messageId, attachmentId: "2" },
    },
  ]);
  expect(await readdir(folder)).toEqual(["balance.txt"]);
  return { command, path, contents: await readFile(path, "utf8") };
}

describe("WeChat attachment downloads", () => {
  it.each(["fixed", "streamed", "decoded"])(
    "reports the saved size of a %s response",
    async (mode) => {
      const bytes = Buffer.from("June €");
      const body = mode === "decoded" ? gzipSync(bytes) : bytes;
      const headers = new Headers({
        "Content-Type": "text/plain; charset=utf-8",
      });
      if (mode === "fixed") headers.set("Content-Length", String(bytes.length));
      if (mode === "decoded") {
        headers.set("Content-Encoding", "gzip");
        headers.set("Content-Length", String(body.length));
      }
      const { command, contents, path } = await download(
        new HttpResponse(body, { headers }),
      );
      expect(command.code, command.stderr).toBe(0);
      expect(contents).toBe(bytes.toString());
      expect(JSON.parse(command.stdout)).toEqual({
        path,
        mimetype: "text/plain",
        size: bytes.length,
      });
    },
  );

  it.each(["short", "oversized"])(
    "preserves an existing file when the response is %s",
    async (fault) => {
      const headers = new Headers({
        "Content-Type": "application/octet-stream",
      });
      if (fault === "short") headers.set("Content-Length", "128");
      const stream = new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(Buffer.from("begin"));
          if (fault === "oversized")
            controller.enqueue(new Uint8Array(10 * 1024 * 1024));
          controller.close();
        },
      });
      const { command, contents } = await download(
        new HttpResponse(stream, { headers }),
      );
      expect(command.code).toBe(1);
      expect(command.stdout).toBe("");
      expect(command.stderr).toContain(
        fault === "short" ? "incomplete" : "exceeds",
      );
      expect(contents).toBe("previous");
    },
  );
});
