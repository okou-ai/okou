import { HttpResponse, http } from "msw";
import { setupServer } from "msw/node";
import {
  afterAll,
  afterEach,
  beforeAll,
  beforeEach,
  describe,
  expect,
  it,
  vi,
} from "vitest";

import {
  buildTestOAuthAuthorizationUrl,
  refreshTestOAuthToken,
} from "../test-oauth/oauth";
import { authCodeGrantFixture } from "./auth-code-grant-fixture";

const server = setupServer();

function authCodeGrant() {
  return authCodeGrantFixture(["read"], "api");
}

function testRefreshSignal(): AbortSignal {
  return new AbortController().signal;
}

beforeAll(() => {
  server.listen({ onUnhandledRequest: "error" });
});

afterAll(() => {
  server.close();
});

describe("test-oauth provider URLs", () => {
  beforeEach(() => {
    vi.stubEnv("OKOU_API_BACKEND_URL", undefined);
    vi.stubEnv("APP_URL", undefined);
  });

  afterEach(() => {
    server.resetHandlers();
    vi.unstubAllEnvs();
    vi.unstubAllGlobals();
  });

  it("prefers the configured API Worker over the App URL", () => {
    vi.stubEnv("APP_URL", "https://app.okou.ai");
    vi.stubEnv(
      "OKOU_API_BACKEND_URL",
      "https://okou-api-preview-pr-12962.vm0.workers.dev/",
    );

    const authorizationUrl = new URL(
      buildTestOAuthAuthorizationUrl(
        authCodeGrant(),
        "test-client",
        "https://app.okou.ai/callback",
        "state-123",
      ),
    );

    expect(authorizationUrl.origin).toBe(
      "https://okou-api-preview-pr-12962.vm0.workers.dev",
    );
    expect(authorizationUrl.pathname).toBe(
      "/api/test/oauth-provider/authorize",
    );
    expect(authorizationUrl.searchParams.get("client_id")).toBe("test-client");
    expect(authorizationUrl.searchParams.get("state")).toBe("state-123");
  });

  it("sends both Vercel and internal preview bypass headers on refresh", async () => {
    vi.stubEnv(
      "OKOU_API_BACKEND_URL",
      "https://okou-api-preview-pr-12962.vm0.workers.dev/",
    );
    vi.stubEnv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret");
    let tokenRequestHeaders: Headers | undefined;

    server.use(
      http.post(
        "https://okou-api-preview-pr-12962.vm0.workers.dev/api/test/oauth-provider/token",
        ({ request }) => {
          tokenRequestHeaders = request.headers;
          return HttpResponse.json({
            access_token: "access-1",
            refresh_token: "refresh-2",
            expires_in: 3600,
            token_type: "Bearer",
            scope: "read",
          });
        },
      ),
    );

    await refreshTestOAuthToken(
      "test-oauth-client",
      "test-oauth-secret",
      "refresh-1",
      testRefreshSignal(),
    );

    expect(tokenRequestHeaders?.get("x-vercel-protection-bypass")).toBe(
      "preview-secret",
    );
    expect(tokenRequestHeaders?.get("x-okou-test-endpoint-bypass")).toBe(
      "preview-secret",
    );
  });

  it("uses the configured app URL when the API URL is a placeholder", () => {
    vi.stubEnv("OKOU_API_BACKEND_URL", "https://{pr}.example.test");
    vi.stubEnv("APP_URL", "https://app.okou.ai");

    const authorizationUrl = new URL(
      buildTestOAuthAuthorizationUrl(
        authCodeGrant(),
        "test-client",
        "https://app.okou.ai/callback",
        "state-123",
      ),
    );

    expect(authorizationUrl.origin).toBe("https://app.okou.ai");
  });

  it("defaults to localhost when no configured URL is available", () => {
    const authorizationUrl = new URL(
      buildTestOAuthAuthorizationUrl(
        authCodeGrant(),
        "test-client",
        "https://app.okou.ai/callback",
        "state-123",
      ),
    );

    expect(authorizationUrl.origin).toBe("http://localhost:3000");
  });

  it("rejects a PR placeholder without a concrete URL", () => {
    vi.stubEnv("APP_URL", "https://{pr}.example.test");

    expect(() => {
      buildTestOAuthAuthorizationUrl(
        authCodeGrant(),
        "test-client",
        "https://app.okou.ai/callback",
        "state-123",
      );
    }).toThrow("A concrete test-oauth app URL is required");
  });
});
