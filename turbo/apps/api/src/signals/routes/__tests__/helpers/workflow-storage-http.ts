import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import type { TestContext } from "../../../../__tests__/test-context";
import { env } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { mockR2BundleSigning } from "./execution-content-bundle";

export function installWorkflowStorageHttp(context: TestContext) {
  mockR2BundleSigning();
  context.mocks.s3.useRealGetObject.mockReturnValue(true);
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  context.mocks.s3.useRealUploads.mockReturnValue(true);
  const bucket = `https://${env("R2_USER_STORAGES_BUCKET_NAME")}.${env("R2_ACCOUNT_ID")}.r2.cloudflarestorage.com`;
  const bundles = `${bucket}/bundles/v1/*`;
  const archives = `${bucket}/workflow-attachments/*`;
  const objects = new Map<string, ArrayBuffer>();
  // Each small workflow archive is uploaded as a single part and read after completion.
  const uploads = new Map<string, { path: string; part?: ArrayBuffer }>();
  server.use(
    http.head(bundles, ({ request }) => {
      const body = objects.get(new URL(request.url).pathname);
      return body
        ? new HttpResponse(null, {
            headers: { "Content-Length": String(body.byteLength) },
          })
        : new HttpResponse(null, { status: 404 });
    }),
    http.put(bundles, async ({ request }) => {
      const { pathname } = new URL(request.url);
      if (
        request.headers.get("If-None-Match") === "*" &&
        objects.has(pathname)
      ) {
        return new HttpResponse(null, { status: 412 });
      }
      objects.set(pathname, await request.arrayBuffer());
      return new HttpResponse(null);
    }),
    http.post(archives, ({ request }) => {
      const { pathname, searchParams } = new URL(request.url);
      if (searchParams.has("uploads")) {
        const uploadId = randomUUID();
        uploads.set(uploadId, { path: pathname });
        return HttpResponse.xml(
          `<InitiateMultipartUploadResult><UploadId>${uploadId}</UploadId></InitiateMultipartUploadResult>`,
        );
      }
      const uploadId = searchParams.get("uploadId") ?? "";
      const upload = uploads.get(uploadId);
      if (!upload?.part || upload.path !== pathname) {
        return new HttpResponse(null, { status: 404 });
      }
      uploads.delete(uploadId);
      objects.set(pathname, upload.part);
      return HttpResponse.xml("<CompleteMultipartUploadResult/>");
    }),
    http.put(archives, async ({ request }) => {
      const { pathname, searchParams } = new URL(request.url);
      const upload = uploads.get(searchParams.get("uploadId") ?? "");
      if (upload?.path !== pathname || searchParams.get("partNumber") !== "1") {
        return new HttpResponse(null, { status: 400 });
      }
      upload.part = await request.arrayBuffer();
      return new HttpResponse(null, { headers: { ETag: '"part-1"' } });
    }),
    http.get(`${bucket}/*`, ({ request }) => {
      const body = objects.get(new URL(request.url).pathname);
      return body
        ? new HttpResponse(body, {
            headers: { "Content-Length": String(body.byteLength) },
          })
        : HttpResponse.xml("<Error><Code>NoSuchKey</Code></Error>", {
            status: 404,
          });
    }),
  );
}
