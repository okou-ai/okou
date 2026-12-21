import {
  afterAll,
  afterEach,
  beforeAll,
  expect,
  it,
  onTestFinished,
  vi,
} from "vitest";
import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import { fetchWorker } from "./test-helpers";
import type worker from "./index";

const server = setupServer();
beforeAll(() => {
  return server.listen({ onUnhandledRequest: "error" });
});
afterEach(() => {
  return server.resetHandlers();
});
afterAll(() => {
  return server.close();
});

const siteId = "00000000-0000-4000-8000-000000000001";
const deploymentId = "00000000-0000-4000-8000-000000000002";
const prefix = `sites/brands/okou/publications/${deploymentId}`;
const lifetime = 30 * 60 * 1000;

function fixture(fileCount = 2, owner = true) {
  const start = Date.now();
  const clock = vi.spyOn(Date, "now").mockReturnValue(start);
  onTestFinished(() => {
    return clock.mockRestore();
  });
  const token = Array.from(
    crypto.getRandomValues(new Uint8Array(24)),
    (byte) => {
      return byte.toString(16).padStart(2, "0");
    },
  ).join("");
  const files = Object.fromEntries(
    Array.from({ length: fileCount }, (_, index) => {
      return [`/file-${index}.html`, { contentType: "text/html", size: 9 }];
    }),
  );
  const grant = JSON.stringify({
    version: 1,
    ...(owner
      ? {
          mode: "owner-deployment",
          issuedAt: new Date(start).toISOString(),
          manifestHash: "a".repeat(64),
          publicBrand: "okou",
        }
      : {}),
    siteId,
    deploymentId,
    prefix,
    files,
    viewerId: "owner",
    revision: null,
    expiresAt: new Date(start + lifetime).toISOString(),
  });
  let reads = 0;
  let authorizations = 0;
  let allowed = true;
  server.use(
    http.get("https://authority.test/api/host/downloads/:token", () => {
      authorizations++;
      return HttpResponse.json({
        file: allowed
          ? { key: `${prefix}/file-0.html`, size: 9, contentType: "text/html" }
          : null,
      });
    }),
  );
  const env: Parameters<typeof worker.fetch>[1] = {
    HOST_DOMAIN: "sites.vm0.io",
    OKOU_HOST_DOMAIN: "okou.app",
    HOSTED_SITE_API_ORIGIN: "https://authority.test",
    HOSTED_SITES_BUCKET: {
      head: async () => {
        return null;
      },
      get: async (key) => {
        if (key === `site-downloads/${token}.json`) reads++;
        const body =
          key === `site-downloads/${token}.json`
            ? grant
            : Object.keys(files).some((path) => {
                  return key === `${prefix}${path}`;
                })
              ? "<p>ok</p>"
              : undefined;
        if (body === undefined) return null;
        return {
          body: new Response(body).body!,
          size: body.length,
          httpEtag: '"original"',
          writeHttpMetadata: () => {},
        };
      },
    },
  };
  return {
    env,
    start,
    clock,
    reads: () => {
      return reads;
    },
    authorizations: () => {
      return authorizations;
    },
    revoke: () => {
      allowed = false;
    },
    request: (
      path = "/file-0.html",
      id = deploymentId,
      method = "GET",
      domain = "okou.app",
    ) => {
      const url = new URL(
        `https://dpl-${id}.${domain}/.okou/download/${token}`,
      );
      url.searchParams.set("path", path);
      return new Request(url, { method });
    },
  };
}

it("serves 1,000 original files over ten minutes with one R2 grant read and zero authorization calls", async () => {
  const f = fixture(1000);
  for (let index = 0; index < 1000; index++) {
    f.clock.mockReturnValue(f.start + index * 600);
    const response = await fetchWorker(f.request(`/file-${index}.html`), f.env);
    expect(response.status).toBe(200);
    expect(response.headers.get("Cache-Control")).toBe("private, no-store");
    expect(await response.text()).toBe("<p>ok</p>");
  }
  expect(f.reads()).toBe(1);
  expect(f.authorizations()).toBe(0);
});

it("coalesces simultaneous grant reads while keeping GET and HEAD downloads private", async () => {
  const f = fixture();
  const responses = await Promise.all(
    Array.from({ length: 12 }, (_, index) => {
      return fetchWorker(
        f.request("/file-0.html", deploymentId, index % 2 ? "HEAD" : "GET"),
        f.env,
      );
    }),
  );
  for (let index = 0; index < responses.length; index++) {
    expect(responses[index]!.status).toBe(200);
    expect(await responses[index]!.text()).toBe(index % 2 ? "" : "<p>ok</p>");
  }
  expect(f.reads()).toBe(1);
  expect(f.authorizations()).toBe(0);
});

it("checks expiry, deployment, layout and exact manifest membership after warming a grant", async () => {
  const f = fixture();
  expect((await fetchWorker(f.request(), f.env)).status).toBe(200);
  for (const path of [
    "/manifest.json",
    "/missing.html",
    "/../file-0.html",
    "//file-0.html",
    "/a\\file-0.html",
    "/a\0.html",
  ]) {
    expect((await fetchWorker(f.request(path), f.env)).status).toBe(404);
  }
  expect(
    (await fetchWorker(f.request("/file-0.html", siteId), f.env)).status,
  ).toBe(404);
  expect(
    (
      await fetchWorker(
        f.request("/file-0.html", deploymentId, "GET", "sites.vm0.io"),
        f.env,
      )
    ).status,
  ).toBe(404);
  f.clock.mockReturnValue(f.start + lifetime - 1);
  expect((await fetchWorker(f.request("/file-1.html"), f.env)).status).toBe(
    200,
  );
  f.clock.mockReturnValue(f.start + lifetime);
  expect((await fetchWorker(f.request(), f.env)).status).toBe(404);
  expect(
    (await fetchWorker(f.request("/file-0.html", deploymentId, "HEAD"), f.env))
      .status,
  ).toBe(404);
  expect(f.authorizations()).toBe(0);
});

it("retains live revocation for grants without the owner capability", async () => {
  const f = fixture(2, false);
  expect((await fetchWorker(f.request(), f.env)).status).toBe(200);
  expect(
    (await fetchWorker(f.request("/file-0.html", deploymentId, "HEAD"), f.env))
      .status,
  ).toBe(200);
  f.revoke();
  expect((await fetchWorker(f.request(), f.env)).status).toBe(404);
  expect(f.authorizations()).toBe(3);
  expect(f.reads()).toBe(1);
});
