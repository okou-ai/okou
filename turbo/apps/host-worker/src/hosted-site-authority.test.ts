import {
  afterAll,
  afterEach,
  beforeAll,
  expect,
  it,
  onTestFinished,
  vi,
} from "vitest";
import { ARTIFACT_OG_BRAND } from "@okouai/core/artifact-og";
import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import worker from "./index";
import { fetchWorker } from "./test-helpers";

type Env = Parameters<typeof worker.fetch>[1];
const server = setupServer(
  http.get("https://authority.test/api/host/aliases/:publicSlug", () => {
    return HttpResponse.json({ pointer: null });
  }),
);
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
const endpoint =
  "https://authority.test/api/host/delivery/:siteId/:deploymentId";
const anonymousViewer = { headers: { "X-Okou-Site-Viewer": "anonymous" } };
const sessionViewer = { headers: { "X-Okou-Site-Viewer": "session" } };

function environment(
  configured = true,
  readFile?: () => Promise<void>,
  segment: "okou" | "vm0" = "okou",
  registered = false,
  html: string | Uint8Array<ArrayBuffer> = "<p>ok</p>",
  encoding?: string,
  publication: {
    id?: string;
    storagePrefix?: string;
    spaFallback?: boolean;
    files?: { path: string; contentType: string; body: string }[];
  } = {},
): Env {
  const versionId = publication.id ?? deploymentId;
  const pointerRoot = segment === "okou" ? "sites/brands/okou" : "sites";
  const storedPrefix = `${pointerRoot}/publications/${versionId}`;
  const pointer = {
    version: 1,
    publicBrand: segment,
    publicSlug: "demo",
    siteId,
    deploymentId: versionId,
    prefix: storedPrefix,
    manifestKey: `${storedPrefix}/manifest.json`,
    spaFallback: publication.spaFallback ?? false,
    updatedAt: "2026-10-08T00:00:00Z",
  };
  const manifest = {
    version: 1,
    ...(encoding === undefined ? { immutableContent: true } : {}),
    publicBrand: segment,
    publicSlug: "demo",
    siteId,
    deploymentId: versionId,
    createdAt: pointer.updatedAt,
    spaFallback: publication.spaFallback ?? false,
    files: {
      ...Object.fromEntries(
        (publication.files ?? []).map(({ path, contentType, body }) => {
          return [
            path,
            { path, contentType, size: body.length, sha256: "d".repeat(64) },
          ];
        }),
      ),
      "/index.html": {
        path: "/index.html",
        size: 9,
        sha256: "a".repeat(64),
        contentType: "text/html",
      },
      "/style-12345678.css": {
        path: "/style-12345678.css",
        size: 12,
        sha256: "b".repeat(64),
        contentType: "text/css",
        immutable: true,
      },
      "/report-12345678.js": {
        path: "/report-12345678.js",
        size: 25,
        sha256: "c".repeat(64),
        contentType: "application/javascript",
        immutable: true,
      },
    },
  };
  const objects = new Map<string, string | Uint8Array<ArrayBuffer>>([
    [`${pointerRoot}/demo/active.json`, JSON.stringify(pointer)],
    [`${pointerRoot}/deployments/${versionId}.json`, JSON.stringify(pointer)],
    [`${storedPrefix}/manifest.json`, JSON.stringify(manifest)],
    [`${storedPrefix}/index.html`, html],
    [`${storedPrefix}/style-12345678.css`, "a{color:red}"],
    [`${storedPrefix}/report-12345678.js`, "window.privateReport = 42;"],
  ]);
  for (const file of publication.files ?? [])
    objects.set(storedPrefix + file.path, file.body);
  if (registered) {
    for (const alias of ["demo", `dpl-${versionId}`]) {
      objects.set(
        `artifact-delivery/${segment}/html/${alias}.json`,
        JSON.stringify({
          version: 1,
          kind: "legacy-site",
          publicBrand: segment,
          audience: "public",
          pointerKey:
            alias === "demo"
              ? `${pointerRoot}/demo/active.json`
              : `${pointerRoot}/deployments/${versionId}.json`,
        }),
      );
    }
  }
  if (publication.storagePrefix) {
    for (const [key, body] of new Map(objects)) {
      objects.delete(key);
      objects.set(publication.storagePrefix + key, body);
    }
  }
  return {
    HOST_DOMAIN: "sites.vm0.io",
    OKOU_HOST_DOMAIN: "okou.app",
    ...(configured
      ? {
          HOSTED_SITE_API_ORIGIN: "https://authority.test",
        }
      : {}),
    HOSTED_SITES_BUCKET: {
      head: async () => {
        return null;
      },
      get: async (key) => {
        const body = objects.get(key);
        if (body === undefined) return null;
        if (key === `${storedPrefix}/index.html` && readFile) await readFile();
        const stream = new Response(body).body;
        if (!stream) throw new Error("Expected hosted fixture bytes");
        return {
          size: body.length,
          body: stream,
          httpEtag: '"hosted"',
          writeHttpMetadata: (headers) => {
            if (encoding) headers.set("Content-Encoding", encoding);
          },
        };
      },
    },
  };
}

it("fails closed when the authority omits its access decision", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({ allowed: true });
    }),
  );
  expect(
    (await fetchWorker(new Request("https://demo.okou.app/"), environment()))
      .status,
  ).toBe(503);
});

it("decorates authorized standalone HTML with a shared banner and a credential-free App CTA", async () => {
  server.use(
    http.get(endpoint, ({ request }) => {
      expect(new URL(request.url).searchParams.get("presentation")).toBe(
        "banner",
      );
      return HttpResponse.json({
        allowed: true,
        decision: "allow",
        presentation: {
          showBanner: true,
          title: 'Weekly <report> "Q4"',
          siteUrl: "https://demo.okou.app/",
          downloadAllowed: true,
        },
      });
    }),
  );
  const env = {
    ...environment(
      true,
      undefined,
      "okou",
      true,
      "<!doctype html><html><head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'self'; worker-src 'none'\"></head><body><h1>Original report</h1><script src=\"/report-12345678.js\"></script></body></html>",
    ),
    HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
  };
  const response = await fetchWorker(
    new Request("https://demo.okou.app/?private_parameter=secret", {
      headers: { Accept: "text/html" },
    }),
    env,
  );
  expect(response.status).toBe(200);
  const html = await response.text();
  expect(html).toContain('shadowrootmode="open"');
  expect(html).toContain("Weekly &lt;report&gt; &quot;Q4&quot;");
  expect(html).toContain("Continue with Okou");
  const referral =
    "https://app.okou.ai/?utm_source=artifact&amp;utm_medium=referral&amp;utm_campaign=";
  expect(html).toContain(`href="${referral}hosted_logo"`);
  expect(html).toContain(
    `href="${referral}hosted_continue&amp;prompt=Help+me+work+with+this+artifact%3A+https%3A%2F%2Fdemo.okou.app%2F"`,
  );
  expect(html).toContain('data-okou-banner-download=""');
  expect(html).not.toMatch(/<button[^>]*data-okou-banner-favorite/u);
  expect(html).not.toContain("data-site-id");
  expect(html).toContain(
    "connect-src https://demo.okou.app/.okou/files https://demo.okou.app/.okou/download https://demo.okou.app/.okou/favorite",
  );
  expect(html).toContain("<h1>Original report</h1>");
  expect(html).toContain('<script src="/report-12345678.js"></script>');
  expect(html).not.toContain("private_parameter");
  expect(html).not.toContain("unsafe-inline");
  expect(html).toContain("nonce-");
  expect(response.headers.get("Content-Length")).toBeNull();
  expect(response.headers.get("ETag")).toBeNull();
  expect(response.headers.get("Cache-Control")).toBe("private, no-store");
});

it("serves the banner above a separate viewport and the original page inside it", async () => {
  const source = '<h1 style="position:fixed;top:0">Connectors</h1>';
  const env = {
    ...environment(true, undefined, "okou", true, source),
    HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
  };
  server.use(
    http.get(endpoint, ({ request }) => {
      const standalone = new URL(request.url).searchParams.has("presentation");
      return HttpResponse.json({
        allowed: true,
        decision: "allow",
        presentation: standalone
          ? {
              showBanner: true,
              title: "Remote <node>",
              siteUrl: "https://demo.okou.app/",
              downloadAllowed: true,
            }
          : undefined,
      });
    }),
  );
  const url = "https://demo.okou.app/?private_parameter=secret";
  const load = async (destination: string) => {
    const response = await fetchWorker(
      new Request(url, { headers: { "Sec-Fetch-Dest": destination } }),
      env,
    );
    expect(response.status).toBe(200);
    return response.text();
  };
  const shell = await load("document");
  expect(shell).toContain('id="okou-site-banner"');
  expect(shell).toContain(
    '<iframe id="okou-site-content" title="Remote &lt;node&gt;" allowfullscreen>',
  );
  expect(shell).not.toContain("private_parameter");
  expect(shell).not.toContain(source);
  expect(await load("iframe")).toBe(source);
});

it("withholds Site downloads when the owner's plan does not include them", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({
        allowed: true,
        decision: "allow",
        presentation: {
          showBanner: true,
          title: "Report",
          siteUrl: "https://demo.okou.app/",
          downloadAllowed: false,
        },
      });
    }),
  );
  const env = {
    ...environment(),
    HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
  };
  const page = await fetchWorker(
    new Request("https://demo.okou.app/", {
      headers: { "Sec-Fetch-Dest": "document" },
    }),
    env,
  );
  expect(page.status).toBe(200);
  const html = await page.text();
  expect(html).toContain("Continue with Okou");
  expect(html).not.toContain('data-okou-banner-download=""');
  const download = await fetchWorker(
    new Request("https://demo.okou.app/.okou/files", {
      headers: { Accept: "application/json" },
    }),
    env,
  );
  expect(download.status).toBe(402);
  expect(download.headers.get("Cache-Control")).toBe("private, no-store");
});

it("requires the trusted App origin when authorized HTML requests an enabled banner", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({
        allowed: true,
        decision: "allow",
        presentation: {
          showBanner: true,
          title: "Report",
          siteUrl: "https://demo.okou.app/",
          downloadAllowed: true,
        },
      });
    }),
  );
  const response = await fetchWorker(
    new Request("https://demo.okou.app/", {
      headers: { Accept: "text/html" },
    }),
    environment(),
  );
  expect(response.status).toBe(503);
  expect(response.headers.get("Cache-Control")).toBe("private, no-store");
  expect(await response.text()).toBe("Artifact unavailable");
});

it.each([
  { path: "/", destination: "document", showBanner: false },
  { path: "/", destination: "iframe", showBanner: true },
  { path: "/style-12345678.css", destination: "style", showBanner: true },
])(
  "does not inject disabled banners, iframe previews or assets: $path/$destination/$showBanner",
  async ({ path, destination, showBanner }) => {
    server.use(
      http.get(endpoint, () => {
        return HttpResponse.json({
          allowed: true,
          decision: "allow",
          presentation: {
            showBanner,
            title: "Report",
            siteUrl: "https://demo.okou.app/",
            downloadAllowed: true,
          },
        });
      }),
    );
    const response = await fetchWorker(
      new Request(`https://demo.okou.app${path}`, {
        headers: { "Sec-Fetch-Dest": destination },
      }),
      {
        ...environment(),
        HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
      },
    );
    expect(response.status).toBe(200);
    expect(await response.text()).not.toContain("okou-site-banner");
  },
);

it("delivers the original document when the rollout omits presentation metadata", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({ allowed: true, decision: "allow" });
    }),
  );
  const original =
    "<!doctype html><html><body><h1>Business report</h1></body></html>";
  const response = await fetchWorker(
    new Request("https://demo.okou.app/", {
      headers: { "Sec-Fetch-Dest": "document" },
    }),
    {
      ...environment(true, undefined, "okou", false, original),
      HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
    },
  );
  expect(response.status).toBe(200);
  expect(await response.text()).toBe(original);
});

const siteSession = `okou_site_${"a".repeat(64)}`;
const siteSessionHeaders = {
  Cookie: `__Host-okou-site-session=${siteSession}`,
};
const downloadHeaders = {
  ...siteSessionHeaders,
  Accept: "application/json",
  "Sec-Fetch-Dest": "empty",
};

function allowSiteDownloads(restricted = false) {
  server.use(
    http.get(endpoint, ({ request }) => {
      if (
        restricted &&
        request.headers.get("Authorization") !== `Bearer ${siteSession}`
      ) {
        return HttpResponse.json(
          { allowed: false, decision: "authenticate" },
          anonymousViewer,
        );
      }
      expect(new URL(request.url).searchParams.get("presentation")).toBe(
        "banner",
      );
      return HttpResponse.json(
        {
          allowed: true,
          decision: "allow",
          presentation: {
            showBanner: true,
            title: "Report",
            siteUrl: "https://demo.okou.app/",
            downloadAllowed: true,
          },
        },
        restricted ? sessionViewer : anonymousViewer,
      );
    }),
  );
}

it.each([false, true])(
  "downloads a Site's original publication on its own origin (restricted: %s)",
  async (restricted) => {
    allowSiteDownloads(restricted);
    const env = environment();
    if (restricted) {
      const denied = await fetchWorker(
        new Request("https://demo.okou.app/.okou/files", {
          headers: { Accept: "application/json", "Sec-Fetch-Dest": "empty" },
        }),
        env,
      );
      expect(denied.status).toBe(401);
    }
    const response = await fetchWorker(
      new Request("https://demo.okou.app/.okou/files", {
        headers: restricted ? downloadHeaders : { Accept: "application/json" },
      }),
      env,
    );
    expect(response.status).toBe(200);
    expect(response.headers.get("Content-Type")).toBe("application/json");
    const publication = (await response.json()) as {
      publicSlug: string;
      files: { path: string; downloadUrl: string }[];
    };
    expect(publication.publicSlug).toBe("demo");
    expect(
      publication.files
        .map((file) => {
          return file.path;
        })
        .sort(),
    ).toStrictEqual([
      "/index.html",
      "/report-12345678.js",
      "/style-12345678.css",
    ]);
    const expected = new Map([
      ["/index.html", "<p>ok</p>"],
      ["/style-12345678.css", "a{color:red}"],
      ["/report-12345678.js", "window.privateReport = 42;"],
    ]);
    for (const file of publication.files) {
      const url = new URL(file.downloadUrl);
      expect(url.origin).toBe("https://demo.okou.app");
      expect(url.searchParams.get("deploymentId")).toBe(deploymentId);
      const download = await fetchWorker(
        new Request(url, {
          headers: restricted
            ? downloadHeaders
            : { Accept: "application/octet-stream" },
        }),
        env,
      );
      expect(download.status).toBe(200);
      expect(download.headers.get("Content-Disposition")).toBe(
        `attachment; filename*=UTF-8''${file.path.slice(1)}`,
      );
      expect(download.headers.get("Cache-Control")).toBe("private, no-store");
      expect(await download.text()).toBe(expected.get(file.path));
    }
  },
);

it("rechecks access to a listed file after Site access is revoked", async () => {
  allowSiteDownloads(true);
  const env = environment();
  const listing = await fetchWorker(
    new Request("https://demo.okou.app/.okou/files", {
      headers: downloadHeaders,
    }),
    env,
  );
  const publication = (await listing.json()) as {
    files: { downloadUrl: string }[];
  };
  server.use(
    http.get(endpoint, ({ request }) => {
      const authenticated =
        request.headers.get("Authorization") === `Bearer ${siteSession}`;
      return HttpResponse.json(
        authenticated
          ? { allowed: false, decision: "deny" }
          : { allowed: false, decision: "authenticate" },
        authenticated ? sessionViewer : anonymousViewer,
      );
    }),
  );
  const response = await fetchWorker(
    new Request(publication.files[0]!.downloadUrl, {
      headers: downloadHeaders,
    }),
    env,
  );
  expect(response.status).toBe(403);
  expect(await response.text()).toBe("Access denied");
});

it("refuses a file from a different publication version", async () => {
  allowSiteDownloads();
  const response = await fetchWorker(
    new Request(
      `https://demo.okou.app/.okou/download?deploymentId=${siteId}&path=%2Findex.html`,
      { headers: downloadHeaders },
    ),
    environment(),
  );
  expect(response.status).toBe(409);
  expect(await response.text()).toBe("Website changed. Try downloading again.");
});

it("limits download paths to files in the authorized manifest", async () => {
  allowSiteDownloads();
  const response = await fetchWorker(
    new Request(
      `https://demo.okou.app/.okou/download?deploymentId=${deploymentId}&path=%2F..%2Fmanifest.json`,
      { headers: downloadHeaders },
    ),
    environment(),
  );
  expect(response.status).toBe(404);
});

it("offers a signed-in viewer's favorite in the banner when the authority includes it", async () => {
  server.use(
    http.get(endpoint, ({ request }) => {
      expect(request.headers.get("Authorization")).toBe(
        `Bearer ${siteSession}`,
      );
      return HttpResponse.json(
        {
          allowed: true,
          decision: "allow",
          presentation: {
            showBanner: true,
            title: "Report",
            siteUrl: "https://demo.okou.app/",
            downloadAllowed: true,
            favorite: { favorited: true },
          },
        },
        sessionViewer,
      );
    }),
  );
  const response = await fetchWorker(
    new Request("https://demo.okou.app/", {
      headers: { ...siteSessionHeaders, "Sec-Fetch-Dest": "document" },
    }),
    {
      ...environment(
        true,
        undefined,
        "okou",
        true,
        "<!doctype html><html><head></head><body><h1>Report</h1></body></html>",
      ),
      HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
    },
  );
  expect(response.status).toBe(200);
  const html = await response.text();
  expect(html).toContain(`data-site-id="${siteId}"`);
  expect(html).toMatch(
    /<button[^>]*data-okou-banner-favorite=""[^>]*aria-pressed="true"[^>]*aria-label="Remove from favorites"/u,
  );
});

const favoriteEndpoint =
  "https://authority.test/api/host/sites/:siteId/favorite";

function favoriteRequest(
  headers: Record<string, string> = {},
  body: unknown = { siteId, favorited: true },
) {
  return new Request("https://demo.okou.app/.okou/favorite", {
    method: "POST",
    headers: {
      ...siteSessionHeaders,
      Origin: "https://demo.okou.app",
      "Sec-Fetch-Site": "same-origin",
      "Content-Type": "application/json",
      ...headers,
    },
    body: JSON.stringify(body),
  });
}

it("forwards the banner's favorite to the authority with the Site session", async () => {
  const forwarded: unknown[] = [];
  server.use(
    http.put(favoriteEndpoint, async ({ request, params }) => {
      expect(params.siteId).toBe(siteId);
      expect(new URL(request.url).searchParams.get("origin")).toBe(
        "https://demo.okou.app",
      );
      expect(request.headers.get("Authorization")).toBe(
        `Bearer ${siteSession}`,
      );
      forwarded.push(await request.json());
      return HttpResponse.json({ favorited: true });
    }),
  );
  const response = await fetchWorker(favoriteRequest(), environment());
  expect(response.status).toBe(200);
  expect(response.headers.get("Cache-Control")).toBe("private, no-store");
  expect(await response.json()).toStrictEqual({ favorited: true });
  expect(forwarded).toStrictEqual([{ favorited: true }]);
});

it("passes the authority's refusal of a banner favorite through", async () => {
  server.use(
    http.put(favoriteEndpoint, () => {
      return HttpResponse.json(
        {
          error: { code: "NOT_FOUND", message: "Published website not found" },
        },
        { status: 404 },
      );
    }),
  );
  const response = await fetchWorker(favoriteRequest(), environment());
  expect(response.status).toBe(404);
  expect(response.headers.get("Cache-Control")).toBe("private, no-store");
});

const refusedFavorites: readonly {
  readonly from: string;
  readonly headers: Record<string, string>;
  readonly body?: unknown;
  readonly status: number;
}[] = [
  {
    from: "another Site's origin",
    headers: {
      Origin: "https://other.okou.app",
      "Sec-Fetch-Site": "same-site",
    },
    status: 403,
  },
  {
    from: "a same-site request",
    headers: { "Sec-Fetch-Site": "same-site" },
    status: 403,
  },
  {
    from: "a simple form post",
    headers: { "Content-Type": "text/plain" },
    status: 403,
  },
  {
    from: "a viewer without a Site session",
    headers: { Cookie: "" },
    status: 401,
  },
  {
    from: "an invalid body",
    headers: {},
    body: { siteId: "demo", favorited: true },
    status: 400,
  },
];

it.each(refusedFavorites)(
  "refuses a banner favorite from $from without asking the authority",
  async ({ headers, body, status }) => {
    const response = await fetchWorker(
      favoriteRequest(headers, body),
      environment(),
    );
    expect(response.status).toBe(status);
    expect(response.headers.get("Cache-Control")).toBe("private, no-store");
  },
);

it("reserves the favorite path for the banner's POST", async () => {
  const response = await fetchWorker(
    new Request("https://demo.okou.app/.okou/favorite", {
      headers: siteSessionHeaders,
    }),
    environment(),
  );
  expect(response.status).toBe(405);
  expect(response.headers.get("Allow")).toBe("POST");
});

it.each([
  "/.okou/files",
  `/.okou/download?deploymentId=${deploymentId}&path=%2Findex.html`,
])(
  "keeps Site downloads gated when presentation is disabled: %s",
  async (path) => {
    server.use(
      http.get(endpoint, () => {
        return HttpResponse.json(
          { allowed: true, decision: "allow" },
          anonymousViewer,
        );
      }),
    );
    const response = await fetchWorker(
      new Request(`https://demo.okou.app${path}`, { headers: downloadHeaders }),
      environment(),
    );
    expect(response.status).toBe(404);
  },
);

it("fetches the latest banner preference on refresh without republishing", async () => {
  let showBanner = true;
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({
        allowed: true,
        decision: "allow",
        presentation: {
          showBanner,
          title: "Report",
          siteUrl: "https://demo.okou.app/",
          downloadAllowed: true,
        },
      });
    }),
  );
  const env = {
    ...environment(),
    HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
  };
  const request = () => {
    return new Request("https://demo.okou.app/", {
      headers: { Accept: "text/html" },
    });
  };
  expect(await (await fetchWorker(request(), env)).text()).toContain(
    'id="okou-site-banner"',
  );
  showBanner = false;
  expect(await (await fetchWorker(request(), env)).text()).toBe("<p>ok</p>");
});

it("preserves publisher inline scripts and styles already permitted by CSP", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({
        allowed: true,
        decision: "allow",
        presentation: {
          showBanner: true,
          title: "Report",
          siteUrl: "https://demo.okou.app/",
          downloadAllowed: true,
        },
      });
    }),
  );
  const source =
    "<!doctype html><html><head><meta http-equiv=\"Content-Security-Policy\" content=\"script-src 'unsafe-inline'; style-src 'unsafe-inline'\"><style>body{color:teal}</style></head><body><script>window.publisherReady=true</script></body></html>";
  const response = await fetchWorker(
    new Request("https://demo.okou.app/", { headers: { Accept: "text/html" } }),
    {
      ...environment(true, undefined, "okou", true, source),
      HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
    },
  );
  const html = await response.text();
  expect(response.status).toBe(200);
  expect(html).toContain('id="okou-site-banner"');
  expect(html).not.toContain("script-src-elem");
  expect(html).not.toContain("style-src-elem");
  expect(html).toContain("<style>body{color:teal}</style>");
  expect(html).toContain("<script>window.publisherReady=true</script>");
});

it("keeps an unsupported compressed document readable without rewriting its bytes", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({
        allowed: true,
        decision: "allow",
        presentation: {
          showBanner: true,
          title: "Report",
          siteUrl: "https://demo.okou.app/",
          downloadAllowed: true,
        },
      });
    }),
  );
  // A Brotli-encoded HTML document from the external storage boundary.
  const body = new Uint8Array([
    27, 25, 0, 248, 141, 148, 171, 171, 83, 205, 227, 51, 132, 38, 99, 218, 222,
    114, 16, 66, 106, 73, 64, 136, 169, 231, 204, 238, 78, 244,
  ]);
  const env = {
    ...environment(true, undefined, "okou", true, body, "br"),
    HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
  };
  const response = await fetchWorker(
    new Request("https://demo.okou.app/", { headers: { Accept: "text/html" } }),
    env,
  );
  expect(response.status).toBe(200);
  expect(response.headers.get("Content-Encoding")).toBe("br");
  expect(new Uint8Array(await response.arrayBuffer())).toStrictEqual(body);
});

it("fails closed without a configured authority", async () => {
  expect(
    (
      await fetchWorker(
        new Request("https://demo.okou.app/"),
        environment(false),
      )
    ).status,
  ).toBe(503);
});

it.each(["/", "/style-12345678.css"])(
  "never reads restricted content without a site session: %s",
  async (path) => {
    let reads = 0;
    server.use(
      http.get(endpoint, () => {
        return HttpResponse.json({ allowed: false, decision: "authenticate" });
      }),
    );
    const response = await fetchWorker(
      new Request(`https://demo.okou.app${path}`),
      environment(true, async () => {
        reads++;
      }),
    );
    expect(response.status).toBe(401);
    expect(reads).toBe(0);
  },
);

it.each(["GET", "HEAD"])(
  "isolates restricted scripts from sibling hosts while preserving Public embedding: %s",
  async (method) => {
    const token = `okou_site_${"a".repeat(64)}`;
    for (const restricted of [true, false]) {
      server.use(
        http.get(endpoint, ({ request }) => {
          expect(request.headers.get("Authorization")).toBe(`Bearer ${token}`);
          return HttpResponse.json(
            { allowed: true, decision: "allow" },
            restricted ? sessionViewer : anonymousViewer,
          );
        }),
      );
      const response = await fetchWorker(
        new Request("https://demo.okou.app/report-12345678.js", {
          method,
          headers: {
            Cookie: `__Host-okou-site-session=${token}`,
            Origin: "https://another-publisher.okou.app",
            "Sec-Fetch-Site": "same-site",
            "Sec-Fetch-Mode": "no-cors",
            "Sec-Fetch-Dest": "script",
          },
        }),
        environment(),
      );
      expect(response.status).toBe(200);
      expect(response.headers.get("Content-Type")).toBe(
        "application/javascript",
      );
      expect(response.headers.get("Access-Control-Allow-Origin")).toBeNull();
      expect(response.headers.get("Cross-Origin-Resource-Policy")).toBe(
        restricted ? "same-origin" : null,
      );
      expect(await response.text()).toBe(
        method === "GET" ? "window.privateReport = 42;" : "",
      );
    }
  },
);

it("checks a controlled download grant on every GET and HEAD, without caching the bytes", async () => {
  let allowed = true;
  let reads = 0;
  const token = "a".repeat(48);
  server.use(
    http.get(
      "https://authority.test/api/host/downloads/:token",
      ({ request, params }) => {
        expect(params.token).toBe(token);
        expect(new URL(request.url).searchParams.get("deploymentId")).toBe(
          deploymentId,
        );
        expect(new URL(request.url).searchParams.get("path")).toBe(
          "/index.html",
        );
        return HttpResponse.json({
          file: allowed
            ? { key: `${prefix}/index.html`, contentType: "text/html", size: 9 }
            : null,
        });
      },
    ),
  );
  const env = environment(true, async () => {
    reads++;
  });
  const url = `https://dpl-${deploymentId}.okou.app/.okou/download/${token}?path=%2Findex.html`;
  const first = await fetchWorker(new Request(url), env);
  expect(first.status).toBe(200);
  expect(await first.text()).toBe("<p>ok</p>");
  expect(first.headers.get("Content-Disposition")).toBe(
    "attachment; filename*=UTF-8''index.html",
  );
  expect(first.headers.get("Cache-Control")).toBe("private, no-store");
  const head = await fetchWorker(new Request(url, { method: "HEAD" }), env);
  expect(head.status).toBe(200);
  expect(await head.text()).toBe("");
  allowed = false;
  expect((await fetchWorker(new Request(url), env)).status).toBe(404);
  expect(reads).toBe(2);
});

it.each([
  { segment: "okou" as const, domain: "okou.app", registered: false },
  { segment: "okou" as const, domain: "okou.app", registered: true },
  { segment: "vm0" as const, domain: "sites.vm0.io", registered: false },
  { segment: "vm0" as const, domain: "sites.vm0.io", registered: true },
])(
  "checks $segment pointers with registration=$registered through the same owner",
  async ({ segment, domain, registered }) => {
    let allowed = true;
    server.use(
      http.get(endpoint, ({ request }) => {
        expect(new URL(request.url).searchParams.get("publicBrand")).toBe(
          segment,
        );
        return HttpResponse.json({
          allowed,
          decision: allowed ? "allow" : "deny",
        });
      }),
    );
    const env = environment(true, undefined, segment, registered);
    for (const alias of ["demo", `dpl-${deploymentId}`]) {
      const url = `https://${alias}.${domain}/`;
      allowed = true;
      expect((await fetchWorker(new Request(url), env)).status).toBe(200);
      allowed = false;
      expect((await fetchWorker(new Request(url), env)).status).toBe(404);
    }
  },
);

it("serves a renamed alias through the current binding without changing immutable URLs", async () => {
  server.use(
    http.get(
      "https://authority.test/api/host/aliases/:publicSlug",
      ({ params }) => {
        return HttpResponse.json({
          pointer:
            params.publicSlug === "renamed"
              ? {
                  version: 1,
                  publicBrand: "okou",
                  publicSlug: "demo",
                  siteId,
                  deploymentId,
                  prefix,
                  manifestKey: `${prefix}/manifest.json`,
                  spaFallback: false,
                  updatedAt: "2026-10-19T00:00:00Z",
                }
              : null,
        });
      },
    ),
    http.get(endpoint, ({ request }) => {
      const alias = new URL(request.url).searchParams.get("alias");
      return HttpResponse.json({
        allowed: alias === "renamed" || alias === `dpl-${deploymentId}`,
        decision:
          alias === "renamed" || alias === `dpl-${deploymentId}`
            ? "allow"
            : "deny",
      });
    }),
  );
  const env = environment(true, undefined, "okou", true);
  const renamed = await fetchWorker(
    new Request("https://renamed.okou.app/"),
    env,
  );
  expect(renamed.status).toBe(200);
  expect(await renamed.text()).toBe("<p>ok</p>");
  expect(renamed.headers.get("Cache-Control")).toContain("no-store");
  expect(
    (await fetchWorker(new Request("https://demo.okou.app/"), env)).status,
  ).toBe(404);
  expect(
    (
      await fetchWorker(
        new Request(`https://dpl-${deploymentId}.okou.app/`),
        env,
      )
    ).status,
  ).toBe(200);
});

it("requires current authority even when an alias resolver returns a pointer", async () => {
  server.use(
    http.get("https://authority.test/api/host/aliases/:publicSlug", () => {
      return HttpResponse.json({
        pointer: {
          version: 1,
          publicBrand: "okou",
          publicSlug: "demo",
          siteId,
          deploymentId,
          prefix,
          manifestKey: `${prefix}/manifest.json`,
          spaFallback: false,
          updatedAt: "2026-10-19T00:00:00Z",
        },
      });
    }),
    http.get(endpoint, () => {
      return HttpResponse.json(
        { allowed: false, decision: "deny" },
        anonymousViewer,
      );
    }),
  );
  const response = await fetchWorker(
    new Request("https://renamed.okou.app/", { headers: siteSessionHeaders }),
    environment(),
  );
  expect(response.status).toBe(404);
  expect(response.headers.get("Cache-Control")).toContain("no-store");
});

it.each(["demo", `dpl-${deploymentId}`])(
  "checks current authority on every request to %s even when bytes remain",
  async (alias) => {
    let allowed = true;
    server.use(
      http.get(endpoint, ({ params, request }) => {
        expect(params).toMatchObject({ siteId, deploymentId });
        const query = new URL(request.url).searchParams;
        expect(query.get("alias")).toBe(alias);
        expect(query.get("publicSlug")).toBe("demo");
        expect(query.get("publicBrand")).toBe("okou");
        expect(query.get("prefix")).toBe(prefix);
        expect(query.get("manifestKey")).toBe(`${prefix}/manifest.json`);
        return HttpResponse.json(
          { allowed, decision: allowed ? "allow" : "deny" },
          { headers: { "Cache-Control": "private, no-store" } },
        );
      }),
    );
    const env = environment();
    const url = `https://${alias}.okou.app/`;
    expect((await fetchWorker(new Request(url), env)).status).toBe(200);
    allowed = false;
    for (const method of ["GET", "HEAD"]) {
      const denied = await fetchWorker(new Request(url, { method }), env);
      expect(denied.status).toBe(404);
      expect(denied.headers.get("Cache-Control")).toContain("no-store");
    }
  },
);

it("keeps protected assets out of HTTP caches", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({ allowed: true, decision: "allow" });
    }),
  );
  const url = "https://demo.okou.app/style-12345678.css";
  const protectedResponse = await fetchWorker(new Request(url), environment());
  expect(protectedResponse.status).toBe(200);
  expect(protectedResponse.headers.get("Cache-Control")).toContain("no-store");
});

it("rejects new requests after revocation but lets an already admitted read finish", async () => {
  let allowed = true;
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({
        allowed,
        decision: allowed ? "allow" : "deny",
      });
    }),
  );
  const entered = Promise.withResolvers<void>();
  const release = Promise.withResolvers<void>();
  const env = environment(true, async () => {
    entered.resolve();
    await release.promise;
  });
  const pending = fetchWorker(new Request("https://demo.okou.app/"), env);
  onTestFinished(async () => {
    release.resolve();
    await Promise.allSettled([pending]);
  });
  await entered.promise;
  allowed = false;
  expect(
    (await fetchWorker(new Request("https://demo.okou.app/"), env)).status,
  ).toBe(404);
  release.resolve();
  const admitted = await pending;
  expect(admitted.status).toBe(200);
  expect(await admitted.text()).toBe("<p>ok</p>");
});

it("cancels a pending authority request with the incoming request", async () => {
  const entered = Promise.withResolvers<void>();
  const release = Promise.withResolvers<void>();
  server.use(
    http.get(endpoint, async () => {
      entered.resolve();
      await release.promise;
      return HttpResponse.json({ allowed: true, decision: "allow" });
    }),
  );
  const controller = new AbortController();
  const pending = fetchWorker(
    new Request("https://demo.okou.app/", { signal: controller.signal }),
    environment(),
  );
  onTestFinished(async () => {
    release.resolve();
    await Promise.allSettled([pending]);
  });
  await entered.promise;
  controller.abort();
  expect((await pending).status).toBe(503);
  release.resolve();
});

it.each([404, 500])(
  "keeps a missing or failed authority endpoint (%s) unavailable",
  async (status) => {
    server.use(
      http.get(endpoint, () => {
        return new HttpResponse(null, { status });
      }),
    );
    const response = await fetchWorker(
      new Request("https://demo.okou.app/"),
      environment(),
    );
    expect(response.status).toBe(503);
    expect(response.headers.get("Cache-Control")).toContain("no-store");
  },
);

it("treats a malformed authority response as unavailable", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({});
    }),
  );
  expect(
    (await fetchWorker(new Request("https://demo.okou.app/"), environment()))
      .status,
  ).toBe(503);
});

it("withholds site content when the authority cannot classify a credentialed viewer", async () => {
  const lookups: (string | null)[] = [];
  server.use(
    http.get(endpoint, ({ request }) => {
      lookups.push(request.headers.get("Authorization"));
      return HttpResponse.json({ allowed: true, decision: "allow" });
    }),
  );
  const response = await fetchWorker(
    new Request("https://demo.okou.app/", { headers: siteSessionHeaders }),
    environment(),
  );
  expect(response.status).toBe(503);
  expect(await response.text()).toBe("Artifact unavailable");
  expect(lookups).toEqual([`Bearer ${siteSession}`]);
});

it("serves version-bound OG in the initial HTML while preserving authored metadata", async () => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({ allowed: true, decision: "allow" });
    }),
    http.get(
      "https://authority.test/api/artifact-og/metadata",
      ({ request }) => {
        expect(new URL(request.url).searchParams.get("id")).toBe(deploymentId);
        expect(request.headers.get("cookie")).toBeNull();
        return HttpResponse.json({
          available: true,
          title: "Published report",
          description: "Published summary",
          url: "https://demo.okou.app/",
          imageUrl: `https://authority.test/api/artifact-og/image?kind=host&id=${deploymentId}&version=one`,
        });
      },
    ),
  );
  const env = {
    ...environment(
      true,
      undefined,
      "okou",
      true,
      '<html><head><title>Authored</title><meta property="og:title" content="Custom title"></head><body>Public report</body></html>',
    ),
    ARTIFACT_OG_API_ORIGIN: "https://authority.test",
  };
  const response = await fetchWorker(
    new Request("https://demo.okou.app/?tracking=secret", {
      headers: { Cookie: "session=owner" },
    }),
    env,
  );
  const html = await response.text();
  expect(html).toContain('property="og:title" content="Custom title"');
  expect(html).toContain(`id=${deploymentId}&amp;version=one`);
  expect(html).not.toContain("tracking");
  expect(html.indexOf('property="og:image"')).toBeLessThan(
    html.indexOf("</head>"),
  );
  expect(response.headers.get("ETag")).toBeNull();
  expect(response.headers.get("Content-Length")).toBeNull();
  expect(response.headers.get("Cache-Control")).toBe("private, no-store");
});

it.each(["demo", `dpl-${deploymentId}`])(
  "normalizes authored image URLs on %s when artifact previews are enabled",
  async (alias) => {
    server.use(
      http.get(endpoint, () => {
        return HttpResponse.json({ allowed: true, decision: "allow" });
      }),
      http.get("https://authority.test/api/artifact-og/metadata", () => {
        return HttpResponse.json({
          available: true,
          title: "Report",
          description: "Summary",
          url: `https://${alias}.okou.app/`,
          imageUrl: "https://authority.test/platform-cover.png",
        });
      }),
    );
    const response = await fetchWorker(
      new Request(`https://${alias}.okou.app/`),
      {
        ...environment(
          true,
          undefined,
          "okou",
          true,
          '<html><head><meta property="og:image" content="cover.png"><meta property="og:image:width" content="1200"></head><body><img src="cover.png"></body></html>',
        ),
        ARTIFACT_OG_API_ORIGIN: "https://authority.test",
      },
    );
    expect(response.status).toBe(200);
    const html = await response.text();
    expect(html).toContain(
      `property="og:image" content="https://${alias}.okou.app/cover.png"`,
    );
    expect(html).toContain('property="og:image:width" content="1200"');
    expect(html).toContain('<body><img src="cover.png"></body>');
    expect(html).not.toContain("platform-cover.png");
    expect(html).toContain('property="og:title" content="Report"');
    expect(html).toContain(
      `name="twitter:image" content="https://${alias}.okou.app/cover.png"`,
    );
    expect(response.headers.get("ETag")).toBeNull();
    expect(response.headers.get("Content-Length")).toBeNull();
    expect(response.headers.get("Cache-Control")).toBe("private, no-store");
  },
);

it.each(["disabled", "unavailable"])(
  "keeps public HTML readable when OG is %s",
  async (state) => {
    server.use(
      http.get(endpoint, () => {
        return HttpResponse.json({ allowed: true, decision: "allow" });
      }),
      http.get("https://authority.test/api/artifact-og/metadata", () => {
        return state === "disabled"
          ? HttpResponse.json({ available: false })
          : new HttpResponse(null, { status: 503 });
      }),
    );
    const body = '<body><img src="cover.png">Report</body>';
    const documentMetadata =
      '<title>Report</title><meta name="description" content="Authored summary"><link rel="canonical" href="https://reports.example/report">';
    const original =
      "<head>" +
      documentMetadata +
      '<meta property="og:image" content="cover.png"><meta property="og:image:width" content="1200"><meta property="og:image:secure_url" content="https://images.example/cover.png"><meta name="twitter:image" content="https://images.example/twitter.png"></head>' +
      body;
    const response = await fetchWorker(new Request("https://demo.okou.app/"), {
      ...environment(true, undefined, "okou", true, original),
      ARTIFACT_OG_API_ORIGIN: "https://authority.test",
    });
    expect(response.status).toBe(200);
    const html = await response.text();
    if (state === "disabled") {
      expect(html).toContain(
        `property="og:image" content="${ARTIFACT_OG_BRAND.imageUrl}"`,
      );
      expect(html).toContain(
        `name="twitter:image" content="${ARTIFACT_OG_BRAND.imageUrl}"`,
      );
      expect(html).not.toContain('property="og:image:width"');
      expect(html).not.toContain('property="og:image:secure_url"');
      expect(html).not.toContain("images.example");
      expect(html).toContain(documentMetadata);
      expect(html).toContain('property="og:title" content="Okou"');
      expect(html).toContain(body);
      expect(response.headers.get("ETag")).toBeNull();
      expect(response.headers.get("Content-Length")).toBeNull();
      expect(response.headers.get("Cache-Control")).toBe("private, no-store");
      expect(response.headers.get("CDN-Cache-Control")).toBe("no-store");
      expect(response.headers.get("Cloudflare-CDN-Cache-Control")).toBe(
        "no-store",
      );
    } else {
      expect(html).toBe(original);
      expect(response.headers.get("ETag")).toBe('"hosted"');
    }
  },
);

it.each(["https://demo.okou.app", "https://www.customer-example.net"])(
  "authorizes a private Site at %s before showing its HTML on the first visit",
  async (origin) => {
    const token = `okou_site_${"a".repeat(64)}`;
    let viewerAllowed = true;
    const hostname = new URL(origin).hostname;
    const revision = "00000000-0000-4000-8000-000000000031";
    server.use(
      http.get(
        "https://authority.test/api/host/custom-domains/:hostname",
        ({ params }) => {
          return HttpResponse.json(
            params.hostname === hostname
              ? { siteId, publicSlug: "demo", revision }
              : null,
          );
        },
      ),
      http.get("https://authority.test/api/host/aliases/:publicSlug", () => {
        return HttpResponse.json({
          pointer: {
            version: 1,
            publicBrand: "okou",
            siteId,
            deploymentId,
            publicSlug: "demo",
            prefix,
            manifestKey: `${prefix}/manifest.json`,
            spaFallback: false,
            updatedAt: "2026-10-08T00:00:00Z",
          },
        });
      }),
      http.get(endpoint, ({ request }) => {
        const authenticated =
          request.headers.get("Authorization") === `Bearer ${token}`;
        return HttpResponse.json(
          authenticated
            ? viewerAllowed
              ? { allowed: true, decision: "allow" }
              : { allowed: false, decision: "deny" }
            : { allowed: false, decision: "authenticate" },
          authenticated ? sessionViewer : anonymousViewer,
        );
      }),
    );
    const env = {
      ...environment(),
      HOSTED_SITE_AUTH_URL: "https://app.okou.ai/hosted-site-authorize",
    };
    const initial = await fetchWorker(
      new Request(`${origin}/`, { headers: { Accept: "text/html" } }),
      env,
    );
    expect(initial.status).toBe(302);
    const bridge = new URL(initial.headers.get("Location")!);
    expect(bridge.pathname).toBe("/hosted-site-authorize");
    expect(bridge.searchParams.get("siteId")).toBe(siteId);
    expect(bridge.searchParams.get("origin")).toBe(origin);
    const pending = initial.headers.getSetCookie()[0]!.split(";")[0]!;
    server.use(
      http.post(
        `https://authority.test/api/host/sites/${siteId}/sessions`,
        () => {
          return HttpResponse.json({
            sessionToken: token,
            expiresAt: new Date(Date.now() + 3600_000).toISOString(),
          });
        },
      ),
    );
    const response = await fetchWorker(
      new Request(
        `${origin}/.okou/auth/callback?code=${"b".repeat(64)}&state=${bridge.searchParams.get("state")}`,
        { headers: { Cookie: pending } },
      ),
      env,
    );
    expect(response.status).toBe(303);
    expect(response.headers.get("Location")).toBe(`${origin}/`);
    expect(response.headers.getSetCookie().join(";")).toContain(
      "__Host-okou-site-session=",
    );
    expect(await response.text()).toBe("");
    const document = await fetchWorker(
      new Request(`${origin}/`, {
        headers: {
          Cookie: `__Host-okou-site-session=${token}`,
          "Sec-Fetch-Dest": "document",
        },
      }),
      env,
    );
    expect(document.status).toBe(200);
    expect(await document.text()).toBe("<p>ok</p>");
    viewerAllowed = false;
    const denied = await fetchWorker(
      new Request(`${origin}/`, {
        headers: {
          Cookie: `__Host-okou-site-session=${token}`,
          Accept: "text/html",
        },
      }),
      env,
    );
    expect(denied.status).toBe(302);
    const recovery = new URL(denied.headers.get("Location")!);
    expect(recovery.origin).toBe("https://app.okou.ai");
    expect(recovery.searchParams.get("reason")).toBe("denied");
    expect(recovery.searchParams.get("url")).toBe(`${origin}/`);
    const expired = await fetchWorker(
      new Request(
        `${origin}/.okou/auth/callback?code=${"b".repeat(64)}&state=${"a".repeat(43)}`,
        {
          headers: { Accept: "text/html" },
        },
      ),
      env,
    );
    expect(expired.status).toBe(302);
    const restart = new URL(expired.headers.get("Location")!);
    expect(restart.searchParams.get("reason")).toBe("expired");
    expect(restart.searchParams.get("url")).toBe(`${origin}/`);
  },
);

const previewApi = "https://okou-api-preview-pr-60216.vm0.workers.dev";
const previewOrigin = "https://renamed--pr-60216.sites.vm7.io";
function previewEnvironment(): Env {
  return {
    ...environment(
      true,
      undefined,
      "okou",
      false,
      "<p>private</p>",
      undefined,
      {
        storagePrefix: "previews/pr-60216/",
      },
    ),
    HOST_DOMAIN: "sites.vm7.io",
    OKOU_HOST_DOMAIN: "sites.vm7.io",
    OKOU_PREVIEW_JOB_REF: "pr-60216",
    HOSTED_SITE_API_ORIGIN: previewApi,
    HOSTED_SITE_AUTH_URL: "https://pr-60216-app.omby.ai/hosted-site-authorize",
    VERCEL_AUTOMATION_BYPASS_SECRET: "test-preview-only",
  };
}

it("opens a private preview in its own tab through the protected API and a site session", async () => {
  const env = previewEnvironment();
  const token = `okou_site_${"a".repeat(64)}`;
  const protectedRequest = (request: Request) => {
    return (
      request.headers.get("x-vercel-protection-bypass") === "test-preview-only"
    );
  };
  server.use(
    http.get(`${previewApi}/api/host/aliases/renamed`, ({ request }) => {
      if (!protectedRequest(request))
        return new HttpResponse(null, { status: 403 });
      const current =
        new URL(request.url).searchParams.get("publicBrand") === "okou";
      return HttpResponse.json({
        pointer: current
          ? {
              version: 1,
              publicBrand: "okou",
              siteId,
              deploymentId,
              publicSlug: "renamed",
              prefix,
              manifestKey: `${prefix}/manifest.json`,
              spaFallback: false,
              updatedAt: "2026-10-08T00:00:00Z",
            }
          : null,
      });
    }),
    http.get(
      `${previewApi}/api/host/delivery/${siteId}/${deploymentId}`,
      ({ request }) => {
        if (!protectedRequest(request))
          return new HttpResponse(null, { status: 403 });
        return request.headers.get("Authorization") === `Bearer ${token}`
          ? HttpResponse.json(
              { allowed: true, decision: "allow" },
              sessionViewer,
            )
          : HttpResponse.json(
              { allowed: false, decision: "authenticate" },
              anonymousViewer,
            );
      },
    ),
    http.post(
      `${previewApi}/api/host/sites/${siteId}/sessions`,
      ({ request }) => {
        if (!protectedRequest(request))
          return new HttpResponse(null, { status: 403 });
        return HttpResponse.json({
          sessionToken: token,
          expiresAt: new Date(Date.now() + 3600_000).toISOString(),
        });
      },
    ),
  );
  const first = await fetchWorker(
    new Request(previewOrigin, {
      headers: { Accept: "text/html", "x-vercel-protection-bypass": "visitor" },
    }),
    env,
  );
  const bridge = new URL(first.headers.get("Location")!);
  expect(bridge.origin + bridge.pathname).toBe(env.HOSTED_SITE_AUTH_URL);
  expect(bridge.searchParams.get("origin")).toBe(previewOrigin);
  expect(bridge.href).not.toContain("test-preview-only");
  const callback = await fetchWorker(
    new Request(
      `${previewOrigin}/.okou/auth/callback?code=${"b".repeat(64)}&state=${bridge.searchParams.get("state")}`,
      { headers: { Cookie: first.headers.getSetCookie()[0]!.split(";")[0]! } },
    ),
    env,
  );
  expect(callback.status).toBe(303);
  const document = await fetchWorker(
    new Request(callback.headers.get("Location")!, {
      headers: {
        Cookie: callback.headers
          .getSetCookie()
          .map((cookie) => {
            return cookie.split(";")[0];
          })
          .join("; "),
        Accept: "text/html",
      },
    }),
    env,
  );
  expect(document.status).toBe(200);
  expect(await document.text()).toBe("<p>private</p>");
});

it("keeps the preview credential off other APIs and redirect targets", async () => {
  const foreign = "https://okou-api-preview-staging.vm0.workers.dev";
  const seen: string[] = [];
  server.use(
    http.get(`${previewApi}/api/host/aliases/renamed`, () => {
      return HttpResponse.redirect(`${foreign}/api/host/aliases/renamed`);
    }),
    http.get(`${foreign}/api/host/aliases/renamed`, ({ request }) => {
      if (request.headers.has("x-vercel-protection-bypass"))
        seen.push(request.url);
      return HttpResponse.json({ pointer: null });
    }),
  );
  for (const origin of [foreign, previewApi]) {
    const response = await fetchWorker(new Request(previewOrigin), {
      ...previewEnvironment(),
      HOSTED_SITE_API_ORIGIN: origin,
    });
    expect(response.status).toBe(503);
  }
  expect(seen).toEqual([]);
});

it("routes exact custom hostnames through live delivery authority before reading cached website files", async () => {
  const hostname = "www.customer-example.net";
  let revision = "00000000-0000-4000-8000-000000000031";
  let denied = false;
  let reads = 0;
  server.use(
    http.get(
      "https://authority.test/api/host/custom-domains/:hostname",
      ({ params }) => {
        expect(params.hostname).toBe(hostname);
        return HttpResponse.json({ siteId, publicSlug: "demo", revision });
      },
    ),
    http.get("https://authority.test/api/host/aliases/:publicSlug", () => {
      return HttpResponse.json({
        pointer: {
          version: 1,
          publicBrand: "okou",
          siteId,
          deploymentId,
          publicSlug: "demo",
          prefix,
          manifestKey: `${prefix}/manifest.json`,
          spaFallback: false,
          updatedAt: "2026-10-08T00:00:00Z",
        },
      });
    }),
    http.get(endpoint, ({ request }) => {
      const url = new URL(request.url);
      expect(url.searchParams.get("hostname")).toBe(hostname);
      expect(url.searchParams.get("bindingRevision")).toBe(revision);
      return HttpResponse.json(
        denied
          ? { allowed: false, decision: "deny" }
          : { allowed: true, decision: "allow" },
      );
    }),
  );
  const env = {
    ...environment(true, async () => {
      reads++;
    }),
    HOSTED_SITE_ASSET_GRANT_KEY: "ab".repeat(32),
  };
  const request = () => {
    return new Request(`https://${hostname}/`);
  };
  const first = await fetchWorker(request(), env);
  expect(first.status).toBe(200);
  expect(await first.text()).toBe("<p>ok</p>");
  expect(first.headers.get("Cache-Control")).toContain("no-store");
  expect(reads).toBe(1);
  const [grant] = first.headers.getSetCookie();
  const asset = () => {
    return new Request(`https://${hostname}/report-12345678.js`, {
      headers: { Cookie: grant!.split(";")[0]! },
    });
  };
  denied = true;
  expect((await fetchWorker(asset(), env)).status).toBe(200);
  revision = "00000000-0000-4000-8000-000000000032";
  expect((await fetchWorker(asset(), env)).status).toBe(404);
  const next = await fetchWorker(request(), env);
  expect(next.status).toBe(404);
  expect(reads).toBe(1);
});
it("does not treat an unknown custom hostname's first label as a platform alias", async () => {
  server.use(
    http.get("https://authority.test/api/host/custom-domains/:hostname", () => {
      return HttpResponse.json(null);
    }),
  );
  const response = await fetchWorker(
    new Request("https://demo.customer-example.net/"),
    environment(),
  );
  expect(response.status).toBe(404);
});
it("keeps pending domain probes separate from website content", async () => {
  const proof = "a".repeat(64);
  server.use(
    http.get(
      "https://authority.test/api/host/custom-domain-probes/:domainId",
      ({ request, params }) => {
        expect(params.domainId).toBe(siteId);
        expect(new URL(request.url).searchParams.get("hostname")).toBe(
          "www.customer-example.net",
        );
        return HttpResponse.json({ proof });
      },
    ),
  );
  const response = await fetchWorker(
    new Request(
      `https://connect.okou.app/.okou/domain-verification?domainId=${siteId}&hostname=www.customer-example.net&proof=${proof}`,
    ),
    environment(),
  );
  expect(response.status).toBe(200);
  expect(await response.json()).toEqual({ proof });
  expect(response.headers.get("Cache-Control")).toBe("no-store");
});

const assetOrigin = "https://demo.okou.app";
const assetSession = `okou_site_${"c".repeat(64)}`;
const sessionCookie = `__Host-okou-site-session=${assetSession}`;
const fixtureGrantKey = "ab".repeat(32);
function browserRequest(
  path: string,
  cookies = sessionCookie,
  headers?: Record<string, string>,
) {
  return new Request(new URL(path, assetOrigin), {
    headers: { Cookie: cookies, ...headers },
  });
}

function browserCookies(response: Response) {
  const [cookie] = response.headers.getSetCookie();
  expect(cookie).toContain("__Host-okou-site-assets=");
  expect(cookie).toContain("Path=/; Secure; HttpOnly; SameSite=Lax");
  return `${sessionCookie}; ${cookie!.split(";")[0]}`;
}

function assetAuthority() {
  let calls = 0;
  let revoked = false;
  server.use(
    http.get(endpoint, ({ request }) => {
      calls++;
      const authenticated =
        request.headers.get("Authorization") === `Bearer ${assetSession}`;
      return HttpResponse.json(
        authenticated
          ? { allowed: !revoked, decision: revoked ? "deny" : "allow" }
          : { allowed: false, decision: "authenticate" },
        authenticated ? sessionViewer : anonymousViewer,
      );
    }),
  );
  return {
    count: () => {
      return calls;
    },
    revoke: () => {
      revoked = true;
    },
  };
}

it("admits one document and 100 distinct private assets with one check and bounds browser freshness by its grant", async () => {
  const authority = assetAuthority();
  const start = Date.now();
  const clock = vi.spyOn(Date, "now").mockReturnValue(start);
  onTestFinished(() => {
    clock.mockRestore();
  });
  const files = Array.from({ length: 100 }, (_, index) => {
    return {
      path: `/assets/data-${index.toString(16).padStart(8, "0")}.json`,
      contentType: "application/json",
      body: JSON.stringify(index),
    };
  });
  const env = {
    ...environment(true, undefined, "okou", true, undefined, undefined, {
      files,
    }),
    HOSTED_SITE_ASSET_GRANT_KEY: fixtureGrantKey,
  };
  const reads = vi.spyOn(env.HOSTED_SITES_BUCKET, "get");
  const document = await fetchWorker(browserRequest("/"), env);
  expect(document.headers.get("Cache-Control")).toBe("private, no-store");
  expect(document.headers.getSetCookie()[0]).toContain("Max-Age=3600");
  const cookies = browserCookies(document);
  clock.mockReturnValue(start + 600_001);
  const responses = await Promise.all(
    files.map(({ path }) => {
      return fetchWorker(browserRequest(path, cookies), env);
    }),
  );
  expect(
    await Promise.all(
      responses.map((response) => {
        return response.text();
      }),
    ),
  ).toEqual(
    files.map((file) => {
      return file.body;
    }),
  );
  expect(authority.count()).toBe(1);
  expect(
    reads.mock.calls.filter(([key]) => {
      return key === prefix + "/manifest.json";
    }),
  ).toHaveLength(1);
  const first = responses[0]!;
  expect(first.headers.get("Cache-Control")).toBe(
    "private, max-age=2999, must-revalidate",
  );
  expect(first.headers.getSetCookie()).toEqual([]);
  const file = files[0]!;
  clock.mockReturnValue(start + 2_700_001);
  const fresh = await fetchWorker(
    browserRequest(file.path, cookies, {
      "If-None-Match": `W/${first.headers.get("ETag")}`,
    }),
    env,
  );
  expect(fresh.status).toBe(304);
  expect(fresh.headers.get("Cache-Control")).toBe(
    "private, max-age=899, must-revalidate",
  );
  expect(fresh.headers.get("Date")).toBe(
    new Date(start + 2_700_001).toUTCString(),
  );
  expect(await fresh.text()).toBe("");
  expect(authority.count()).toBe(1);
  expect(
    reads.mock.calls.filter(([key]) => {
      return key === prefix + file.path;
    }),
  ).toHaveLength(1);
});

it.each([
  { path: "/favicon.svg", encoding: undefined },
  { path: "/style-12345678.css", encoding: "identity" },
])(
  "revalidates fixed paths and legacy publication bytes at $path",
  async ({ path, encoding }) => {
    assetAuthority();
    const env = {
      ...environment(true, undefined, "okou", true, undefined, encoding, {
        files: [
          {
            path: "/favicon.svg",
            contentType: "image/svg+xml",
            body: "<svg/>",
          },
        ],
      }),
      HOSTED_SITE_ASSET_GRANT_KEY: fixtureGrantKey,
    };
    const first = await fetchWorker(browserRequest(path), env);
    expect(first.status).toBe(200);
    expect(first.headers.get("Cache-Control")).toBe("private, no-cache");
    const conditional = await fetchWorker(
      browserRequest(path, browserCookies(first), {
        "If-None-Match": first.headers.get("ETag")!,
      }),
      env,
    );
    expect(conditional.status).toBe(304);
    expect(conditional.headers.get("Cache-Control")).toBe("private, no-cache");
  },
);

it("checks all documents and downloads live, and rejects a stored asset at the original one-hour expiry", async () => {
  const authority = assetAuthority();
  const start = Date.now();
  const clock = vi.spyOn(Date, "now").mockReturnValue(start);
  onTestFinished(() => {
    clock.mockRestore();
  });
  const env = {
    ...environment(true, undefined, "okou", true, undefined, undefined, {
      spaFallback: true,
      files: [
        {
          path: "/document.data",
          contentType: " Text/HTML; charset=utf-8",
          body: "<p>page</p>",
        },
      ],
    }),
    HOSTED_SITE_ASSET_GRANT_KEY: fixtureGrantKey,
  };
  const asset = "/style-12345678.css";
  const cookies = browserCookies(await fetchWorker(browserRequest("/"), env));
  authority.revoke();
  clock.mockReturnValue(start + 3_599_999);
  const lastRead = await fetchWorker(browserRequest(asset, cookies), env);
  expect(lastRead.status).toBe(200);
  expect(lastRead.headers.get("Cache-Control")).toBe(
    "private, max-age=0, must-revalidate",
  );
  expect(lastRead.headers.getSetCookie()).toEqual([]);
  for (const path of [
    "/",
    "/index.html",
    "/document.data",
    "/.okou/files",
    "/missing",
    "/unlisted.jpg",
  ]) {
    const response = await fetchWorker(
      browserRequest(path, cookies, { Accept: "*/*" }),
      env,
    );
    expect(response.status).toBe(403);
  }
  clock.mockReturnValue(start + 3_600_000);
  const denied = await fetchWorker(
    browserRequest(asset, cookies, {
      "If-None-Match": lastRead.headers.get("ETag")!,
    }),
    env,
  );
  expect(denied.status).toBe(403);
  expect(denied.headers.get("Cache-Control")).toContain("no-store");
});

it("binds an asset grant to the current session, origin, deployment and signature", async () => {
  const authority = assetAuthority();
  const env = {
    ...environment(true, undefined, "okou", true),
    HOSTED_SITE_ASSET_GRANT_KEY: fixtureGrantKey,
  };
  const asset = "/style-12345678.css";
  const cookies = browserCookies(await fetchWorker(browserRequest("/"), env));
  const grant = cookies.split("; ")[1]!;
  const first = await fetchWorker(browserRequest(asset, cookies), env);
  const conditional = { "If-None-Match": first.headers.get("ETag")! };
  authority.revoke();
  expect(
    (await fetchWorker(browserRequest(asset, grant, conditional), env)).status,
  ).toBe(401);
  const switched = cookies.replace(assetSession, `okou_site_${"e".repeat(64)}`);
  expect(
    (await fetchWorker(browserRequest(asset, switched, conditional), env))
      .status,
  ).toBe(401);
  const edited = cookies.slice(0, -1) + (cookies.endsWith("f") ? "0" : "f");
  expect(
    (await fetchWorker(browserRequest(asset, edited, conditional), env)).status,
  ).toBe(403);
  expect(
    (
      await fetchWorker(
        browserRequest(
          `https://dpl-${deploymentId}.okou.app${asset}`,
          cookies,
          conditional,
        ),
        env,
      )
    ).status,
  ).toBe(403);
  const redeployed = {
    ...environment(true, undefined, "okou", true, undefined, undefined, {
      id: "00000000-0000-4000-8000-000000000099",
    }),
    HOSTED_SITE_ASSET_GRANT_KEY: fixtureGrantKey,
  };
  expect(
    (await fetchWorker(browserRequest(asset, cookies, conditional), redeployed))
      .status,
  ).toBe(403);
});

it("renews simultaneous ordinary asset reads through one in-flight check per session", async () => {
  const authority = assetAuthority();
  const env = {
    ...environment(),
    HOSTED_SITE_ASSET_GRANT_KEY: fixtureGrantKey,
  };
  const start = Date.now();
  const clock = vi.spyOn(Date, "now").mockReturnValue(start);
  onTestFinished(() => {
    clock.mockRestore();
  });
  const expired = browserCookies(await fetchWorker(browserRequest("/"), env));
  clock.mockReturnValue(start + 3_600_000);
  const responses = await Promise.all(
    Array.from({ length: 12 }, () => {
      return fetchWorker(browserRequest("/report-12345678.js", expired), env);
    }),
  );
  expect(
    responses.every((response) => {
      return response.status === 200;
    }),
  ).toBe(true);
  expect(authority.count()).toBe(2);
  expect(responses[0]!.headers.get("Cache-Control")).toBe(
    "private, max-age=3600, must-revalidate",
  );
  const next = await fetchWorker(
    browserRequest("/style-12345678.css", browserCookies(responses[0]!)),
    env,
  );
  expect(next.status).toBe(200);
  expect(authority.count()).toBe(2);
});
