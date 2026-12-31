import { DomUtils, parseDocument } from "htmlparser2";
import { escapeUTF8 } from "entities";
import { GetObjectCommand, PutObjectCommand } from "@aws-sdk/client-s3";
import { createHash, randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import type { TestContext } from "../../../../__tests__/test-context";
import { mockEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";

/** Presigning grants a URL. Only a successful PUT creates the object. */
export function installArtifactStorageHttp(
  context: TestContext,
  endpoint = `https://${randomUUID()}.r2.example.com`,
) {
  mockEnv("S3_ENDPOINT", endpoint);
  mockEnv("S3_FORCE_PATH_STYLE", "true");
  context.mocks.s3.useRealGetObject.mockReturnValue(true);
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  context.mocks.s3.useRealListObjects.mockReturnValue(true);
  context.mocks.s3.useRealUploads.mockReturnValue(true);
  const grants = new Map<string, string>();
  const signedPuts: {
    readonly url: string;
    readonly contentLength?: number;
  }[] = [];
  context.mocks.s3.getSignedUrl.mockImplementation((_client, command) => {
    if (
      !(
        command instanceof PutObjectCommand ||
        command instanceof GetObjectCommand
      ) ||
      !command.input.Bucket ||
      !command.input.Key
    ) {
      throw new Error("Expected a file upload or download");
    }
    const url = new URL(
      `${endpoint}/${command.input.Bucket}/${command.input.Key}`,
    );
    url.searchParams.set("grant", randomUUID());
    const isPut = command instanceof PutObjectCommand;
    grants.set(url.href, isPut ? "PUT" : "GET");
    if (isPut) {
      signedPuts.push({
        url: url.href,
        contentLength: command.input.ContentLength,
      });
    }
    return Promise.resolve(url.href);
  });
  const objects = new Map<string, { bytes: ArrayBuffer; headers: Headers }>();
  const puts: { key: string; body: string }[] = [];
  const headPaths: string[] = [];
  const putPaths: string[] = [];
  function read(method: "HEAD" | "GET", url: URL) {
    if (method === "GET" && url.searchParams.get("list-type") === "2") {
      return list(url);
    }
    const { pathname } = url;
    if (method === "HEAD") {
      headPaths.push(pathname);
    }
    const object = objects.get(decodeURIComponent(pathname));
    if (!object) {
      return method === "HEAD"
        ? new HttpResponse(null, { status: 404 })
        : HttpResponse.xml("<Error><Code>NoSuchKey</Code></Error>", {
            status: 404,
          });
    }
    return new HttpResponse(method === "HEAD" ? null : object.bytes.slice(0), {
      headers: object.headers,
    });
  }
  function list(url: URL) {
    const root = decodeURIComponent(url.pathname).replace(/\/$/u, "") + "/";
    const prefix = url.searchParams.get("prefix") ?? "";
    const contents = [];
    for (const [path, object] of objects) {
      if (path.startsWith(root + prefix)) {
        const key = escapeUTF8(path.slice(root.length));
        contents.push(
          `<Contents><Key>${key}</Key><Size>${object.bytes.byteLength}</Size><LastModified>2026-01-01T00:00:00Z</LastModified></Contents>`,
        );
      }
    }
    return HttpResponse.xml(
      `<ListBucketResult><IsTruncated>false</IsTruncated>${contents.join("")}</ListBucketResult>`,
    );
  }
  server.use(
    http.all(`${endpoint}/*`, async ({ request }) => {
      const url = new URL(request.url);
      if (
        url.searchParams.has("grant") &&
        grants.get(request.url) !== request.method
      ) {
        return new HttpResponse(null, { status: 403 });
      }
      if (request.method === "HEAD" || request.method === "GET") {
        return read(request.method, url);
      }
      if (request.method === "POST" && url.searchParams.has("delete")) {
        const body = parseDocument(await request.text(), { xmlMode: true });
        const deleted = DomUtils.getElementsByTagName("Key", body.children).map(
          (node) => {
            const key = DomUtils.textContent(node);
            objects.delete(`${url.pathname.replace(/\/$/u, "")}/${key}`);
            return `<Deleted><Key>${escapeUTF8(key)}</Key></Deleted>`;
          },
        );
        return HttpResponse.xml(
          `<DeleteResult>${deleted.join("")}</DeleteResult>`,
        );
      }
      if (request.method !== "PUT") {
        return new HttpResponse(null, { status: 405 });
      }
      const path = decodeURIComponent(url.pathname);
      putPaths.push(path);
      const current = objects.get(path);
      const match = request.headers.get("if-match");
      if (
        (request.headers.get("if-none-match") === "*" && current) ||
        (match && match !== current?.headers.get("etag"))
      ) {
        return HttpResponse.xml(
          "<Error><Code>PreconditionFailed</Code></Error>",
          { status: 412 },
        );
      }
      const bytes = await request.arrayBuffer();
      const checksum = request.headers.get("x-amz-checksum-sha256");
      if (
        checksum &&
        checksum !==
          createHash("sha256").update(new Uint8Array(bytes)).digest("base64")
      ) {
        return new HttpResponse(null, { status: 400 });
      }
      const etag = `"${createHash("sha256").update(new Uint8Array(bytes)).digest("hex")}"`;
      const headers = new Headers({
        "content-length": String(bytes.byteLength),
        "content-type":
          request.headers.get("content-type") ?? "application/octet-stream",
        etag,
      });
      for (const [name, value] of request.headers) {
        if (name.startsWith("x-amz-meta-")) {
          headers.set(name, value);
        }
      }
      objects.set(path, { bytes, headers });
      if (path.endsWith(".json")) {
        puts.push({ key: path, body: new TextDecoder().decode(bytes) });
      }
      return new HttpResponse(null, { headers: { etag } });
    }),
  );
  return { endpoint, puts, headPaths, putPaths, signedPuts };
}
