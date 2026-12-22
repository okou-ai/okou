import { vi } from "vitest";
import { initSentry } from "../../../lib/sentry.ts";
import { createHash } from "node:crypto";
import {
  hostContract,
  type HostedSiteFilesResponse,
} from "@okouai/api-contracts/contracts/host";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { HttpResponse } from "msw";
import { mockNow, now } from "../../../lib/time.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  catPng,
  entryHtml,
  publication,
  stylesheet,
} from "./hosted-download-boundaries.ts";

export function grantedPublicationMembers() {
  return [
    {
      path: "/index.html",
      contentType: "text/html",
      bytes: new TextEncoder().encode(entryHtml),
    },
    {
      path: "/assets/site.css",
      contentType: "text/css",
      bytes: new TextEncoder().encode(stylesheet),
    },
    { path: "/assets/cat.png", contentType: "image/png", bytes: catPng },
    ...Array.from({ length: 6 }, (_, index) => {
      return {
        path: `/assets/module-${index}.js`,
        contentType: "application/javascript",
        bytes: new TextEncoder().encode(`export const value = ${index};`),
      };
    }),
  ];
}

export function serveGrantedPublication(
  context: TestContext,
  options: {
    readonly single?: boolean;
    readonly imageRoute?: boolean;
    readonly slow?: "renew" | "revoked" | "redeployed";
    readonly publicPage?: boolean;
    readonly multiBatch?: boolean;
  } = {},
) {
  const start = new Date("2026-12-10T00:00:00Z").getTime();
  mockNow(start, context.signal);
  const siteId = crypto.randomUUID();
  const deploymentId = crypto.randomUUID();
  const origin = `https://dpl-${deploymentId}.okou.app`;
  const files = grantedPublicationMembers()
    .slice(0, options.single ? 1 : options.multiBatch || options.slow ? 9 : 3)
    .map((file) => {
      return {
        ...file,
        path:
          options.imageRoute && file.path === "/assets/cat.png"
            ? "/image"
            : file.path,
      };
    });
  function metadata(): HostedSiteFilesResponse {
    const renewed = now() > start;
    const token = (renewed ? "b" : "a").repeat(48);
    return {
      siteId,
      deploymentId:
        renewed && options.slow === "redeployed"
          ? crypto.randomUUID()
          : deploymentId,
      publicSlug: "launch-site",
      url: publication,
      fileCount: files.length,
      size: files.reduce((size, file) => {
        return size + file.bytes.length;
      }, 0),
      manifestHash: "a".repeat(64),
      downloadExpiresAt: new Date(now() + 300_000).toISOString(),
      files: files.map((file) => {
        return {
          path: file.path,
          contentType: file.contentType,
          size: file.bytes.length,
          sha256: createHash("sha256").update(file.bytes).digest("hex"),
          downloadUrl: `${origin}/.okou/download/${token}?${new URLSearchParams({ path: file.path })}`,
        };
      }),
    };
  }
  context.mocks.api(hostContract.files, ({ respond }) => {
    return now() > start && options.slow === "revoked"
      ? respond(404, {
          error: { code: "NOT_FOUND", message: "Access revoked" },
        })
      : respond(200, metadata());
  });
  context.mocks.api(hostContract.publicFiles, ({ respond }) => {
    return now() > start && options.slow === "revoked"
      ? respond(404, {
          error: { code: "NOT_FOUND", message: "Access revoked" },
        })
      : respond(200, metadata());
  });
  context.mocks.api(artifactDownloadsContract.publicFiles, ({ respond }) => {
    return now() > start && options.slow === "revoked"
      ? respond(404, {
          error: { code: "NOT_FOUND", message: "Access revoked" },
        })
      : respond(200, metadata());
  });
  context.mocks.api(hostContract.sitePreview, ({ respond }) => {
    return respond(200, { url: publication, expiresAt: null });
  });
  const firstBatch = options.slow ? context.mocks.deferred<void>() : null;
  let firstBatchReads = 0;
  context.mocks.http.get(
    `${origin}/.okou/download/:token`,
    async ({ params, request }) => {
      if (params.token === "a".repeat(48) && now() >= start + 300_000) {
        return new HttpResponse(null, { status: 404 });
      }
      const path = new URL(request.url).searchParams.get("path");
      const file = files.find((member) => {
        return member.path === path;
      });
      if (!file) {
        return new HttpResponse(null, { status: 404 });
      }
      if (firstBatch && params.token === "a".repeat(48)) {
        firstBatchReads += 1;
        if (firstBatchReads === 4) {
          mockNow(start + 301_000, context.signal);
          firstBatch.resolve();
        }
        await firstBatch.promise;
      }
      return new HttpResponse(file.bytes, {
        headers: { "Content-Type": file.contentType },
      });
    },
  );
  context.mocks.http.get(publication, () => {
    return options.publicPage
      ? HttpResponse.html(
          "<html><head><meta property='og:title' content='Injected'></head></html>",
        )
      : new HttpResponse("Authentication required", { status: 401 });
  });
  return metadata;
}

export function captureDownloadFailure(context: TestContext) {
  const sentry = context.mocks.sentry();
  initSentry();
  const reporter = vi.spyOn(console, "error");
  const previous = reporter.getMockImplementation();
  reporter.mockImplementation((...args) => {
    if (args.includes("Hosted publication download failed")) {
      return;
    }
    previous?.(...args);
  });
  return sentry;
}
