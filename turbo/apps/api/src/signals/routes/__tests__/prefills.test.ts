import { prefillsContract } from "@okouai/api-contracts/contracts/prefills";
import { setupApp } from "../../../__tests__/test-helpers";
import { createRouteMocks } from "./helpers/route-test";
import { createHash, randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import {
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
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

interface StoredObject {
  readonly body: Buffer;
  readonly contentType: string | undefined;
  readonly metadata: Record<string, string> | undefined;
}

/** Private R2 buckets for prefill content and imported artifacts. */
function objectStorage() {
  mockEnv("R2_PREFILL_BUCKET_NAME", sourceBucket);
  mockEnv("R2_PREFILL_ACCESS_KEY_ID", "prefill-access-key");
  mockEnv("R2_PREFILL_SECRET_ACCESS_KEY", "prefill-secret-key");
  const objects = new Map<string, StoredObject>();
  const etag = (body: Buffer) => {
    return `"${createHash("sha256").update(body).digest("hex")}"`;
  };
  context.mocks.s3.send.mockImplementation((command: unknown) => {
    if (command instanceof PutObjectCommand) {
      const key = `${command.input.Bucket}/${command.input.Key}`;
      if (command.input.IfNoneMatch === "*" && objects.has(key)) {
        return Promise.reject(
          Object.assign(new Error("Object already exists"), {
            name: "PreconditionFailed",
            $metadata: { httpStatusCode: 412 },
          }),
        );
      }
      const body = command.input.Body;
      if (typeof body !== "string" && !(body instanceof Uint8Array)) {
        return Promise.reject(new Error("Expected object bytes"));
      }
      const bytes = Buffer.from(body);
      objects.set(key, {
        body: bytes,
        contentType: command.input.ContentType,
        metadata: command.input.Metadata,
      });
      return Promise.resolve({ ETag: etag(bytes) });
    }
    if (
      command instanceof HeadObjectCommand ||
      command instanceof GetObjectCommand
    ) {
      const stored = objects.get(
        `${command.input.Bucket}/${command.input.Key}`,
      );
      if (!stored) {
        return Promise.reject(
          Object.assign(new Error("Object is missing"), {
            name: "NotFound",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      const head = {
        ContentLength: stored.body.length,
        ContentType: stored.contentType,
        Metadata: stored.metadata,
        ETag: etag(stored.body),
      };
      return Promise.resolve(
        command instanceof GetObjectCommand
          ? { ...head, Body: Readable.from([stored.body]) }
          : head,
      );
    }
    return Promise.reject(new Error("Unexpected storage operation"));
  });
  return objects;
}

describe("Private prefill attachments", () => {
  it("restores a published task, reuses the same attachment on retry and keeps it private", async () => {
    const objects = objectStorage();
    const id = randomUUID();
    const prefix = sourceBucket + "/v1/" + id;
    const body = Buffer.from("research notes");
    const file = {
      filename: "notes.txt",
      contentType: "text/plain",
      size: body.length,
      hash: createHash("sha256").update(body).digest("hex"),
    };
    const manifest = { version: 1, prompt: "Summarize", files: [file] };
    objects.set(prefix + "/manifest.json", {
      body: Buffer.from(JSON.stringify(manifest)),
      contentType: "application/json",
      metadata: undefined,
    });
    objects.set(prefix + "/files/0", {
      body,
      contentType: file.contentType,
      metadata: undefined,
    });
    const owner = account();
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const client = setupApp({ context, routes: prefillRoutes })(
      prefillsContract,
    );
    const headers = { authorization };
    const resolved = await accept(
      client.resolve({ headers, body: { id } }),
      [200],
    );
    expect(resolved.body).toStrictEqual(manifest);
    const importFiles = async (intentId: string) => {
      const response = await accept(
        client.importFiles({ headers, body: { id, intentId, indices: [0] } }),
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
    const otherUrl = await fileUrl(account());
    expect([ownerUrl.status, otherUrl.status]).toStrictEqual([200, 404]);
  });
});
