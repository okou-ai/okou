import { prefillsContract } from "@okouai/api-contracts/contracts/prefills";
import { setupApp } from "../../../__tests__/test-helpers";
import { createRouteMocks } from "./helpers/route-test";
import { createHash, randomUUID } from "node:crypto";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { testContext, accept } from "../../../__tests__/test-context";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { prefillRoutes } from "../prefills";
import { webFileUrlRoutes } from "../web-file-url";

const context = testContext();
const authorization = "Bearer clerk-session";
const sourceBucket = "test-prefills";

interface Account {
  readonly userId: string;
  readonly orgId: string;
}

function account(): Account {
  return { userId: `user_${randomUUID()}`, orgId: `org_${randomUUID()}` };
}

function prefillStorage() {
  mockEnv("R2_PREFILL_BUCKET_NAME", sourceBucket);
  mockEnv("R2_PREFILL_ACCESS_KEY_ID", "prefill-access-key");
  mockEnv("R2_PREFILL_SECRET_ACCESS_KEY", "prefill-secret-key");
  const { endpoint } = installArtifactStorageHttp(context);
  const id = randomUUID();
  const prefix = sourceBucket + "/v1/" + id;
  const publish = async (key: string, content: string, contentType: string) => {
    const response = await fetch(`${endpoint}/${prefix}/${key}`, {
      method: "PUT",
      headers: { "content-type": contentType },
      body: content,
    });
    expect(response.status).toBe(200);
  };
  return { id, publish, sourceUrl: `${endpoint}/${prefix}/files` };
}

describe("Private prefill attachments", () => {
  it("restores a published task, reuses the same attachment on retry and keeps it private", async () => {
    const { id, publish } = prefillStorage();
    const body = Buffer.from("research notes");
    const file = {
      filename: "notes.txt",
      contentType: "text/plain",
      size: body.length,
      hash: createHash("sha256").update(body).digest("hex"),
    };
    const skipped = "do not import";
    const manifest = {
      version: 1,
      prompt: "Summarize",
      files: [
        {
          ...file,
          filename: "skip.txt",
          size: Buffer.byteLength(skipped),
          hash: createHash("sha256").update(skipped).digest("hex"),
        },
        file,
      ],
    };
    await publish(
      "manifest.json",
      JSON.stringify(manifest),
      "application/json",
    );
    await publish("files/0", skipped, file.contentType);
    // A longer key with matching size cannot stand in for files/1.
    await publish("files/10", body.toString(), file.contentType);
    const owner = account();
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const client = setupApp({ context, routes: prefillRoutes })(
      prefillsContract,
    );
    const headers = { authorization };
    await accept(client.resolve({ headers, body: { id } }), [404]);
    await accept(
      client.importFiles({
        headers,
        body: { id, intentId: randomUUID(), indices: [1] },
      }),
      [404],
    );
    await publish("files/1", body.toString(), file.contentType);
    // Both routes validate the entire manifest, even for a partial selection.
    await publish("files/0", "truncated", file.contentType);
    await accept(client.resolve({ headers, body: { id } }), [404]);
    await accept(
      client.importFiles({
        headers,
        body: { id, intentId: randomUUID(), indices: [1] },
      }),
      [404],
    );
    await publish("files/0", skipped, file.contentType);
    const resolved = await accept(
      client.resolve({ headers, body: { id } }),
      [200],
    );
    expect(resolved.body).toStrictEqual(manifest);
    const empty = await accept(
      client.importFiles({
        headers,
        body: { id, intentId: randomUUID(), indices: [] },
      }),
      [200],
    );
    expect(empty.body.files).toStrictEqual([]);
    const importFiles = async (intentId: string) => {
      const response = await accept(
        client.importFiles({ headers, body: { id, intentId, indices: [1] } }),
        [200],
      );
      return response.body;
    };
    const intentId = randomUUID();
    const first = await importFiles(intentId);
    const retry = await importFiles(intentId);
    const another = await importFiles(randomUUID());
    expect(retry).toStrictEqual(first);
    expect(
      first.files.map((each) => {
        return each.filename;
      }),
    ).toStrictEqual(["notes.txt"]);
    const [imported] = first.files;
    if (!imported) {
      throw new Error("Expected one imported file");
    }
    expect(another.files[0]?.id).not.toBe(imported.id);
    const fileUrl = (who: Account) => {
      createRouteMocks(context).clerk.session(who.userId, who.orgId);
      return setupApp({ context, routes: webFileUrlRoutes })(
        webFilesContract,
      ).fileUrl({
        headers: { authorization },
        query: { file_id: imported.id },
      });
    };
    const ownerUrl = await fileUrl(owner);
    if (ownerUrl.status !== 200) {
      throw new Error("Expected a private download");
    }
    expect(ownerUrl.body.publicUrl).toBeNull();
    const download = await fetch(ownerUrl.body.downloadUrl);
    expect(download.status).toBe(200);
    expect(Buffer.from(await download.arrayBuffer())).toStrictEqual(body);
    const otherUrl = await fileUrl(account());
    expect([ownerUrl.status, otherUrl.status]).toStrictEqual([200, 404]);
  });

  it("extends a selection when the first source download is unavailable on retry", async () => {
    const { id, publish, sourceUrl } = prefillStorage();
    const files = ["first", "second"].map((content) => {
      return {
        filename: `${content}.txt`,
        contentType: "text/plain",
        size: Buffer.byteLength(content),
        hash: createHash("sha256").update(content).digest("hex"),
      };
    });
    await publish("files/0", "first", "text/plain");
    await publish("files/1", "second", "text/plain");
    await publish(
      "manifest.json",
      JSON.stringify({ version: 1, prompt: "Compare", files }),
      "application/json",
    );
    const owner = account();
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const client = setupApp({ context, routes: prefillRoutes })(
      prefillsContract,
    );
    const headers = { authorization };
    const intentId = randomUUID();
    const first = await accept(
      client.importFiles({ headers, body: { id, intentId, indices: [0] } }),
      [200],
    );
    server.use(
      http.get(`${sourceUrl}/0`, () => {
        return new HttpResponse(null, { status: 503 });
      }),
    );
    const extended = await accept(
      client.importFiles({ headers, body: { id, intentId, indices: [1, 0] } }),
      [200],
    );
    expect(extended.body.files).toStrictEqual([
      expect.objectContaining({ filename: "second.txt" }),
      first.body.files[0],
    ]);
  });

  it("recovers a multi-file import with a bad checksum and returns the selection in order", async () => {
    const { id, publish } = prefillStorage();
    const contents = ["first", "second", "third", "fourth", "fifth", ""];
    const files = contents.map((body, index) => {
      return {
        filename: `note-${index}.txt`,
        contentType: "text/plain",
        size: Buffer.byteLength(body),
        hash: createHash("sha256").update(body).digest("hex"),
      };
    });
    for (const [index, body] of contents.entries()) {
      await publish(
        `files/${index}`,
        index === 0 ? "wrong" : body,
        "text/plain",
      );
    }
    await publish(
      "manifest.json",
      JSON.stringify({ version: 1, prompt: "Compare notes", files }),
      "application/json",
    );
    const owner = account();
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const client = setupApp({ context, routes: prefillRoutes })(
      prefillsContract,
    );
    const headers = { authorization };
    const body = { id, intentId: randomUUID(), indices: [3, 2, 5, 4, 0] };
    await expect(client.importFiles({ headers, body })).rejects.toThrow(
      "Unknown response status 500",
    );

    await publish("files/0", "first", "text/plain");
    const imported = await accept(client.importFiles({ headers, body }), [200]);
    expect(
      imported.body.files.map((file) => {
        return file.filename;
      }),
    ).toStrictEqual([
      "note-3.txt",
      "note-2.txt",
      "note-5.txt",
      "note-4.txt",
      "note-0.txt",
    ]);
    const [retry, reversed] = await Promise.all([
      accept(client.importFiles({ headers, body }), [200]),
      accept(
        client.importFiles({
          headers,
          body: { ...body, indices: [...body.indices].reverse() },
        }),
        [200],
      ),
    ]);
    expect(retry.body).toStrictEqual(imported.body);
    expect(reversed.body.files).toStrictEqual(
      [...imported.body.files].reverse(),
    );
    const downloads = setupApp({ context, routes: webFileUrlRoutes })(
      webFilesContract,
    );
    const actual = [];
    for (const file of retry.body.files) {
      const url = await accept(
        downloads.fileUrl({ headers, query: { file_id: file.id } }),
        [200],
      );
      expect(url.body.publicUrl).toBeNull();
      const response = await fetch(url.body.downloadUrl);
      expect(response.status).toBe(200);
      actual.push(await response.text());
    }
    expect(actual).toStrictEqual(["fourth", "third", "", "fifth", "first"]);
  });

  it("refuses to reuse an immutable attachment when the destination bytes differ", async () => {
    const { id, publish } = prefillStorage();
    const content = "notes";
    const file = {
      filename: "notes.txt",
      contentType: "text/plain",
      size: Buffer.byteLength(content),
      hash: createHash("sha256").update(content).digest("hex"),
    };
    await publish("files/0", content, file.contentType);
    await publish(
      "manifest.json",
      JSON.stringify({ version: 1, prompt: "Summarize", files: [file] }),
      "application/json",
    );
    const owner = account();
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const client = setupApp({ context, routes: prefillRoutes })(
      prefillsContract,
    );
    const headers = { authorization };
    const body = { id, intentId: randomUUID(), indices: [0] };
    const imported = await accept(client.importFiles({ headers, body }), [200]);
    const [attachment] = imported.body.files;
    if (!attachment) {
      throw new Error("Expected one imported file");
    }
    const url = await accept(
      setupApp({ context, routes: webFileUrlRoutes })(webFilesContract).fileUrl(
        {
          headers,
          query: { file_id: attachment.id },
        },
      ),
      [200],
    );
    // Simulate a conflicting object directly at the storage boundary.
    const object = new URL(url.body.downloadUrl);
    object.search = "";
    const replaced = await fetch(object, { method: "PUT", body: "other" });
    expect(replaced.status).toBe(200);
    await expect(client.importFiles({ headers, body })).rejects.toThrow(
      "Unknown response status 500",
    );
    const unchanged = await fetch(url.body.downloadUrl);
    await expect(unchanged.text()).resolves.toBe("other");
  });
});
