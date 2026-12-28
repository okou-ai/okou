import assert from "node:assert/strict";
import { generateKeyPairSync, verify } from "node:crypto";
import { createServer } from "node:http";
import { test } from "node:test";
import { AppStoreConnect, prepare } from "./testflight.mjs";

const { privateKey, publicKey } = generateKeyPairSync("ec", {
  namedCurve: "P-256",
});

async function apple(t, handler) {
  const requests = [];
  const server = createServer(async (request, response) => {
    try {
      const token = request.headers.authorization?.replace("Bearer ", "");
      const [header, claims, signature] = token.split(".");
      assert.equal(JSON.parse(Buffer.from(header, "base64url")).kid, "key-id");
      assert.equal(
        JSON.parse(Buffer.from(claims, "base64url")).iss,
        "issuer-id",
      );
      assert.ok(
        verify(
          "sha256",
          Buffer.from(`${header}.${claims}`),
          { key: publicKey, dsaEncoding: "ieee-p1363" },
          Buffer.from(signature, "base64url"),
        ),
      );
      let body = "";
      for await (const chunk of request) body += chunk;
      const url = new URL(request.url, "http://localhost");
      const call = {
        url,
        method: request.method,
        body: body ? JSON.parse(body) : undefined,
      };
      requests.push(call);
      const result = await handler(call, requests);
      response.writeHead(result.status ?? 200, {
        "Content-Type": "application/json",
      });
      response.end(JSON.stringify(result.body));
    } catch (error) {
      response.writeHead(500);
      response.end(JSON.stringify({ error: error.message }));
    }
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  t.after(() => {
    server.closeAllConnections();
    server.close();
  });
  const client = new AppStoreConnect({
    keyId: "key-id",
    issuerId: "issuer-id",
    privateKey: privateKey.export({ type: "pkcs8", format: "pem" }),
    apiOrigin: `http://127.0.0.1:${server.address().port}`,
  });
  return { client, requests };
}

function setup({ url }) {
  if (url.pathname === "/v1/apps") return { body: { data: [{ id: "app" }] } };
  if (url.pathname === "/v1/apps/app/betaGroups")
    return {
      body: {
        data: [
          {
            id: "group",
            attributes: { name: "Internal", isInternalGroup: true },
          },
        ],
      },
    };
  if (url.pathname === "/v1/betaGroups/group/betaTesters")
    return { body: { data: [{ id: "tester" }] } };
  if (url.pathname === "/v1/builds")
    return {
      body: {
        data: [{ attributes: { version: "7" } }],
        links: { next: "/page2" },
      },
    };
  if (url.pathname === "/page2")
    return { body: { data: [{ attributes: { version: "2" } }] } };
  throw new Error(`Unexpected request ${url}`);
}

test("resolves the production bundle, internal group and next build across pages", async (t) => {
  const { client, requests } = await apple(t, setup);
  assert.deepEqual(await prepare(client, "0.1.1", "Internal"), {
    appId: "app",
    buildNumber: "8",
  });
  assert.equal(
    requests[0].url.searchParams.get("filter[bundleId]"),
    "ai.okou.ios",
  );
  assert.ok(requests.every((r) => r.method === "GET"));
});

for (const condition of ["external", "missing", "empty"]) {
  test(`preflight refuses ${condition} internal group`, async (t) => {
    const { client, requests } = await apple(t, (call) => {
      if (call.url.pathname.endsWith("/betaGroups") && condition !== "empty") {
        return {
          body: {
            data:
              condition === "missing"
                ? []
                : [
                    {
                      id: "group",
                      attributes: { name: "Internal", isInternalGroup: false },
                    },
                  ],
          },
        };
      }
      if (condition === "empty" && call.url.pathname.endsWith("/betaTesters"))
        return { body: { data: [] } };
      return setup(call);
    });
    await assert.rejects(
      prepare(client, "0.1.1", "Internal"),
      /internal TestFlight group|no testers/,
    );
    assert.ok(requests.every((r) => r.method === "GET"));
  });
}

test("pagination cannot forward Apple credentials to another origin", async (t) => {
  const { client } = await apple(t, () => ({
    body: { data: [], links: { next: "https://example.invalid/steal" } },
  }));
  await assert.rejects(client.list("/v1/apps"), /pagination origin/);
});

test("App Review failures report structured fields without exposing Apple account data", async (t) => {
  const { client } = await apple(t, () => ({
    status: 409,
    body: {
      errors: [
        {
          code: "STATE_ERROR",
          detail: "private reviewer information",
          meta: {
            associatedErrors: {
              version: [
                {
                  code: "ENTITY_ERROR.ATTRIBUTE.REQUIRED",
                  source: { pointer: "/data/attributes/reviewNotes" },
                },
              ],
            },
          },
        },
      ],
    },
  }));
  await assert.rejects(
    client.request("/v1/reviewSubmissions/draft", {
      method: "PATCH",
      body: { data: {} },
    }),
    (error) => {
      assert.match(
        error.message,
        /HTTP 409.*STATE_ERROR.*ENTITY_ERROR.ATTRIBUTE.REQUIRED at \/data\/attributes\/reviewNotes/u,
      );
      assert.doesNotMatch(error.message, /private reviewer/u);
      return true;
    },
  );
});
