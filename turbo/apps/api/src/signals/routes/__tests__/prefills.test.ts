import { prefillsContract } from "@okouai/api-contracts/contracts/prefills";
import { setupApp } from "../../../__tests__/test-helpers";
import { createRouteMocks } from "./helpers/route-test";
import { createHash, randomUUID } from "node:crypto";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { describe, expect, it } from "vitest";

import { testContext, accept } from "../../../__tests__/test-context";
import { mockEnv } from "../../../lib/env";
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

describe("Private prefill attachments", () => {
  it("restores a published task, reuses the same attachment on retry and keeps it private", async () => {
    mockEnv("R2_PREFILL_BUCKET_NAME", sourceBucket);
    mockEnv("R2_PREFILL_ACCESS_KEY_ID", "prefill-access-key");
    mockEnv("R2_PREFILL_SECRET_ACCESS_KEY", "prefill-secret-key");
    const { endpoint } = installArtifactStorageHttp(context);
    const id = randomUUID();
    const prefix = sourceBucket + "/v1/" + id;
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
    const publish = async (
      key: string,
      content: string,
      contentType: string,
    ) => {
      const response = await fetch(`${endpoint}/${prefix}/${key}`, {
        method: "PUT",
        headers: { "content-type": contentType },
        body: content,
      });
      expect(response.status).toBe(200);
    };
    await publish(
      "manifest.json",
      JSON.stringify(manifest),
      "application/json",
    );
    await publish("files/0", skipped, file.contentType);
    const owner = account();
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const client = setupApp({ context, routes: prefillRoutes })(
      prefillsContract,
    );
    const headers = { authorization };
    await accept(
      client.importFiles({
        headers,
        body: { id, intentId: randomUUID(), indices: [1] },
      }),
      [404],
    );
    await publish("files/1", body.toString(), file.contentType);
    const resolved = await accept(
      client.resolve({ headers, body: { id } }),
      [200],
    );
    expect(resolved.body).toStrictEqual(manifest);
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
});
