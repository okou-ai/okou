import { describe, expect, it } from "vitest";
import { handleRequest, type Env } from "../index";

const ORIGIN = "https://static.okou.io/node-updates/okou";
const PROD_ENV: Env = {
  NODE_UPDATES_ORIGIN: ORIGIN,
  ALLOWED_HOSTNAME: "node.okou.ai",
};

interface RecordedRequest {
  readonly url: string;
  readonly init: RequestInit | undefined;
}

function mockFetch(
  responses: Record<string, () => Response | Promise<Response>>,
) {
  const calls: RecordedRequest[] = [];
  const impl = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url =
      typeof input === "string"
        ? input
        : input instanceof URL
          ? input.href
          : input.url;
    calls.push({ url, init });
    const factory = responses[url];
    if (!factory) {
      return new Response(null, { status: 404 });
    }
    return await factory();
  }) as typeof fetch;
  return { calls, impl };
}

describe("node-install-worker", () => {
  it("serves install.sh at / and /install.sh from R2 origin without forwarding client credentials", async () => {
    const { calls, impl } = mockFetch({
      [`${ORIGIN}/install.sh`]: () => {
        return new Response("#!/bin/sh\necho okou-node\n", { status: 200 });
      },
    });

    const response = await handleRequest(
      new Request("https://node.okou.ai/", {
        headers: {
          Authorization: "Bearer secret",
          Cookie: "session=abc",
        },
      }),
      PROD_ENV,
      impl,
    );

    expect(response.status).toBe(200);
    expect(response.headers.get("Content-Type")).toBe(
      "text/plain; charset=utf-8",
    );
    expect(response.headers.get("Cache-Control")).toBe("public, max-age=300");
    expect(response.headers.get("X-Content-Type-Options")).toBe("nosniff");
    expect(await response.text()).toBe("#!/bin/sh\necho okou-node\n");

    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe(`${ORIGIN}/install.sh`);
    const forwardedHeaders = new Headers(calls[0]?.init?.headers);
    expect(forwardedHeaders.get("Authorization")).toBeNull();
    expect(forwardedHeaders.get("Cookie")).toBeNull();
    expect(calls[0]?.init?.redirect).toBe("error");

    const headResponse = await handleRequest(
      new Request("https://node.okou.ai/install.sh", { method: "HEAD" }),
      PROD_ENV,
      impl,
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
    const { impl } = mockFetch({
      [`${ORIGIN}/manifest.json`]: () => {
        return new Response(JSON.stringify(manifestPayload), { status: 200 });
      },
    });

    const compat = await handleRequest(
      new Request("https://node.okou.ai/manifest"),
      PROD_ENV,
      impl,
    );
    expect(compat.status).toBe(200);
    expect(compat.headers.get("Content-Type")).toBe("application/json");
    expect(compat.headers.get("Cache-Control")).toBe("public, max-age=60");
    expect(await compat.json()).toEqual({ "crates/okou-node": "1.28.0" });

    const full = await handleRequest(
      new Request("https://node.okou.ai/manifest.json"),
      PROD_ENV,
      impl,
    );
    expect(full.status).toBe(200);
    expect(full.headers.get("Cache-Control")).toBe("no-store");
    expect(await full.json()).toEqual(manifestPayload);
  });

  it("rejects malformed upstream manifest with 502", async () => {
    const { impl } = mockFetch({
      [`${ORIGIN}/manifest.json`]: () => {
        return new Response(
          JSON.stringify({ schemaVersion: 1, version: "../bad" }),
          {
            status: 200,
          },
        );
      },
    });

    const response = await handleRequest(
      new Request("https://node.okou.ai/manifest"),
      PROD_ENV,
      impl,
    );
    expect(response.status).toBe(502);
  });

  it("streams versioned release assets, checksums, and provenance with immutable caching", async () => {
    const { calls, impl } = mockFetch({
      [`${ORIGIN}/releases/v1.28.0/okou-node-linux-x86_64`]: () => {
        return new Response("binary-bytes", { status: 200 });
      },
      [`${ORIGIN}/releases/v1.28.0/SHA256SUMS`]: () => {
        return new Response("deadbeef  okou-node-linux-x86_64\n", {
          status: 200,
        });
      },
      [`${ORIGIN}/releases/v1.28.0/provenance.sigstore.json`]: () => {
        return new Response(
          '{"mediaType":"application/vnd.dev.sigstore.bundle"}',
          {
            status: 200,
          },
        );
      },
    });

    const binary = await handleRequest(
      new Request("https://node.okou.ai/v1.28.0/okou-node-linux-x86_64"),
      PROD_ENV,
      impl,
    );
    expect(binary.status).toBe(200);
    expect(binary.headers.get("Content-Type")).toBe("application/octet-stream");
    expect(binary.headers.get("Cache-Control")).toBe(
      "public, max-age=31536000, immutable",
    );
    expect(await binary.text()).toBe("binary-bytes");

    const sums = await handleRequest(
      new Request("https://node.okou.ai/v1.28.0/SHA256SUMS"),
      PROD_ENV,
      impl,
    );
    expect(sums.status).toBe(200);
    expect(sums.headers.get("Content-Type")).toBe("text/plain; charset=utf-8");

    const provenance = await handleRequest(
      new Request("https://node.okou.ai/v1.28.0/provenance.sigstore.json"),
      PROD_ENV,
      impl,
    );
    expect(provenance.status).toBe(200);
    expect(provenance.headers.get("Content-Type")).toBe("application/json");
    expect(calls).toHaveLength(3);
  });

  it("enforces hostname, method, query string, and path allowlists", async () => {
    const { calls, impl } = mockFetch({});

    const wrongHost = await handleRequest(
      new Request("https://other.example.com/"),
      PROD_ENV,
      impl,
    );
    expect(wrongHost.status).toBe(404);

    const withQuery = await handleRequest(
      new Request("https://node.okou.ai/?foo=bar"),
      PROD_ENV,
      impl,
    );
    expect(withQuery.status).toBe(404);

    const post = await handleRequest(
      new Request("https://node.okou.ai/", { method: "POST" }),
      PROD_ENV,
      impl,
    );
    expect(post.status).toBe(405);
    expect(post.headers.get("Allow")).toBe("GET, HEAD");

    const unknownAsset = await handleRequest(
      new Request("https://node.okou.ai/v1.28.0/unknown-binary"),
      PROD_ENV,
      impl,
    );
    expect(unknownAsset.status).toBe(404);
    expect(calls).toHaveLength(0);
  });

  it("maps upstream 404 to 404 and upstream errors to 502", async () => {
    const { impl } = mockFetch({
      [`${ORIGIN}/releases/v1.28.0/SHA256SUMS`]: () => {
        return new Response(null, { status: 404 });
      },
      [`${ORIGIN}/install.sh`]: () => {
        return new Response(null, { status: 500 });
      },
      [`${ORIGIN}/manifest.json`]: () => {
        throw new Error("network down");
      },
    });

    expect(
      (
        await handleRequest(
          new Request("https://node.okou.ai/v1.28.0/SHA256SUMS"),
          PROD_ENV,
          impl,
        )
      ).status,
    ).toBe(404);
    expect(
      (
        await handleRequest(
          new Request("https://node.okou.ai/"),
          PROD_ENV,
          impl,
        )
      ).status,
    ).toBe(502);
    expect(
      (
        await handleRequest(
          new Request("https://node.okou.ai/manifest"),
          PROD_ENV,
          impl,
        )
      ).status,
    ).toBe(502);
  });
});
