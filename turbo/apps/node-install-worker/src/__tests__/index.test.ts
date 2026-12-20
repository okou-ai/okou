import { once } from "node:events";
import { readFileSync } from "node:fs";
import { createServer, type IncomingHttpHeaders, type Server } from "node:http";
import type { AddressInfo } from "node:net";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import ts from "typescript";
import { afterEach, describe, expect, it } from "vitest";
import worker, { type Env } from "../index";

interface UpstreamReply {
  readonly status: number;
  readonly body?: string;
  readonly headers?: Record<string, string>;
}

interface RecordedUpstreamRequest {
  readonly url: string;
  readonly headers: IncomingHttpHeaders;
}

const activeServers: Server[] = [];

afterEach(async () => {
  await Promise.all(
    activeServers.splice(0).map((server) => {
      server.closeAllConnections();
      return new Promise<void>((resolve) => {
        server.close(() => {
          resolve();
        });
      });
    }),
  );
});

async function startUpstream(routes: Record<string, UpstreamReply>): Promise<{
  readonly origin: string;
  readonly requests: RecordedUpstreamRequest[];
}> {
  const requests: RecordedUpstreamRequest[] = [];
  const server = createServer((req, res) => {
    const pathname = req.url ?? "/";
    requests.push({ url: pathname, headers: req.headers });
    const match = routes[pathname];
    if (!match) {
      res.writeHead(404);
      res.end();
      return;
    }
    res.writeHead(match.status, match.headers);
    res.end(match.body ?? "");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  activeServers.push(server);
  const address = server.address() as AddressInfo;
  return {
    origin: `http://127.0.0.1:${address.port}/node-updates/okou`,
    requests,
  };
}

function prodEnv(origin: string): Env {
  return {
    NODE_UPDATES_ORIGIN: origin,
    ALLOWED_HOSTNAME: "node.okou.ai",
  };
}

describe("node-install-worker", () => {
  it("serves install.sh at / and /install.sh from R2 origin without forwarding client credentials", async () => {
    const upstream = await startUpstream({
      "/node-updates/okou/install.sh": {
        status: 200,
        body: "#!/bin/sh\necho okou-node\n",
      },
    });
    const env = prodEnv(upstream.origin);

    const response = await worker.fetch(
      new Request("https://node.okou.ai/", {
        headers: {
          Authorization: "Bearer secret",
          Cookie: "session=abc",
        },
      }),
      env,
    );

    expect(response.status).toBe(200);
    expect(response.headers.get("Content-Type")).toBe(
      "text/plain; charset=utf-8",
    );
    expect(response.headers.get("Cache-Control")).toBe("public, max-age=300");
    expect(response.headers.get("X-Content-Type-Options")).toBe("nosniff");
    expect(await response.text()).toBe("#!/bin/sh\necho okou-node\n");

    expect(upstream.requests).toHaveLength(1);
    expect(upstream.requests[0]?.url).toBe("/node-updates/okou/install.sh");
    expect(upstream.requests[0]?.headers.authorization).toBeUndefined();
    expect(upstream.requests[0]?.headers.cookie).toBeUndefined();

    const headResponse = await worker.fetch(
      new Request("https://node.okou.ai/install.sh", { method: "HEAD" }),
      env,
    );
    expect(headResponse.status).toBe(200);
    expect(await headResponse.text()).toBe("");
  });

  it("serves compatible /manifest and full /manifest.json from R2 manifest.json", async () => {
    const manifestPayload = {
      schemaVersion: 1,
      version: "1.28.0",
      pubDate: "2026-12-18T00:00:00.000Z",
    };
    const upstream = await startUpstream({
      "/node-updates/okou/manifest.json": {
        status: 200,
        body: JSON.stringify(manifestPayload),
      },
    });
    const env = prodEnv(upstream.origin);

    const compat = await worker.fetch(
      new Request("https://node.okou.ai/manifest"),
      env,
    );
    expect(compat.status).toBe(200);
    expect(compat.headers.get("Content-Type")).toBe("application/json");
    expect(compat.headers.get("Cache-Control")).toBe("public, max-age=60");
    expect(await compat.json()).toEqual({ "crates/okou-node": "1.28.0" });

    const full = await worker.fetch(
      new Request("https://node.okou.ai/manifest.json"),
      env,
    );
    expect(full.status).toBe(200);
    expect(full.headers.get("Cache-Control")).toBe("no-store");
    expect(await full.json()).toEqual(manifestPayload);
  });

  it("rejects malformed upstream manifest with 502", async () => {
    const upstream = await startUpstream({
      "/node-updates/okou/manifest.json": {
        status: 200,
        body: JSON.stringify({ schemaVersion: 1, version: "../bad" }),
      },
    });

    const response = await worker.fetch(
      new Request("https://node.okou.ai/manifest"),
      prodEnv(upstream.origin),
    );
    expect(response.status).toBe(502);
  });

  it("streams versioned release assets, checksums, and provenance with immutable caching", async () => {
    const upstream = await startUpstream({
      "/node-updates/okou/releases/v1.28.0/okou-node-linux-x86_64": {
        status: 200,
        body: "binary-bytes",
      },
      "/node-updates/okou/releases/v1.28.0/SHA256SUMS": {
        status: 200,
        body: "deadbeef  okou-node-linux-x86_64\n",
      },
      "/node-updates/okou/releases/v1.28.0/provenance.sigstore.json": {
        status: 200,
        body: '{"mediaType":"application/vnd.dev.sigstore.bundle"}',
      },
    });
    const env = prodEnv(upstream.origin);

    const binary = await worker.fetch(
      new Request("https://node.okou.ai/v1.28.0/okou-node-linux-x86_64"),
      env,
    );
    expect(binary.status).toBe(200);
    expect(binary.headers.get("Content-Type")).toBe("application/octet-stream");
    expect(binary.headers.get("Cache-Control")).toBe(
      "public, max-age=31536000, immutable",
    );
    expect(await binary.text()).toBe("binary-bytes");

    const sums = await worker.fetch(
      new Request("https://node.okou.ai/v1.28.0/SHA256SUMS"),
      env,
    );
    expect(sums.status).toBe(200);
    expect(sums.headers.get("Content-Type")).toBe("text/plain; charset=utf-8");

    const provenance = await worker.fetch(
      new Request("https://node.okou.ai/v1.28.0/provenance.sigstore.json"),
      env,
    );
    expect(provenance.status).toBe(200);
    expect(provenance.headers.get("Content-Type")).toBe("application/json");
    expect(upstream.requests).toHaveLength(3);
  });

  it("enforces hostname, method, query string, and path allowlists", async () => {
    const upstream = await startUpstream({});
    const env = prodEnv(upstream.origin);

    expect(
      (await worker.fetch(new Request("https://other.example.com/"), env))
        .status,
    ).toBe(404);
    expect(
      (await worker.fetch(new Request("https://node.okou.ai/?foo=bar"), env))
        .status,
    ).toBe(404);

    const post = await worker.fetch(
      new Request("https://node.okou.ai/", { method: "POST" }),
      env,
    );
    expect(post.status).toBe(405);
    expect(post.headers.get("Allow")).toBe("GET, HEAD");

    expect(
      (
        await worker.fetch(
          new Request("https://node.okou.ai/v1.28.0/unknown-binary"),
          env,
        )
      ).status,
    ).toBe(404);
    expect(upstream.requests).toHaveLength(0);
  });

  it("follows manifest redirects, maps upstream errors and fails fast without NODE_UPDATES_ORIGIN", async () => {
    const redirectTarget = await startUpstream({
      "/redirected": {
        status: 200,
        body: JSON.stringify({
          schemaVersion: 1,
          version: "1.28.0",
          pubDate: "2026-12-18T00:00:00.000Z",
        }),
      },
    });
    const targetUrl = redirectTarget.origin.replace(
      "/node-updates/okou",
      "/redirected",
    );
    const upstream = await startUpstream({
      "/node-updates/okou/releases/v1.28.0/SHA256SUMS": { status: 404 },
      "/node-updates/okou/install.sh": { status: 500 },
      "/node-updates/okou/manifest.json": {
        status: 302,
        headers: { Location: targetUrl },
      },
    });
    const env = prodEnv(upstream.origin);

    expect(
      (
        await worker.fetch(
          new Request("https://node.okou.ai/v1.28.0/SHA256SUMS"),
          env,
        )
      ).status,
    ).toBe(404);
    expect(
      (await worker.fetch(new Request("https://node.okou.ai/"), env)).status,
    ).toBe(502);
    const manifest = await worker.fetch(
      new Request("https://node.okou.ai/manifest"),
      env,
    );
    expect(manifest.status).toBe(200);
    expect(await manifest.json()).toEqual({ "crates/okou-node": "1.28.0" });
    expect(redirectTarget.requests).toHaveLength(1);

    await expect(
      worker.fetch(new Request("https://node.okou.ai/"), {
        NODE_UPDATES_ORIGIN: "   ",
        ALLOWED_HOSTNAME: "node.okou.ai",
      }),
    ).rejects.toThrow("NODE_UPDATES_ORIGIN must be configured");
  });

  it("enables global_fetch_strictly_public in wrangler.jsonc so same-account static.okou.io fetches succeed", () => {
    const configPath = resolve(
      dirname(fileURLToPath(import.meta.url)),
      "../../wrangler.jsonc",
    );
    const parsed = ts.parseConfigFileTextToJson(
      configPath,
      readFileSync(configPath, "utf8"),
    );
    expect(parsed.error).toBeUndefined();
    const config = parsed.config as {
      readonly compatibility_flags?: readonly string[];
    };
    expect(config.compatibility_flags).toContain(
      "global_fetch_strictly_public",
    );
  });
});
