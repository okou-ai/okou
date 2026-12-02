import { describe, expect, it } from "vitest";

import { apiBackendUrl } from "../api-backend-url";
import { mockEnv } from "../env";
import { getOAuthApiOrigin } from "../oauth-origin";

describe("API backend URL", () => {
  it("returns the canonical URL byte-for-byte", () => {
    const value =
      "https://canonical-only.example.test/path?query=preserved#fragment";
    mockEnv("OKOU_API_BACKEND_URL", value);

    expect(apiBackendUrl()).toBe(value);
  });
});

describe("OAuth API origin", () => {
  const request = new Request("https://request.example.test/oauth");

  it("uses a first-party API backend origin", () => {
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai/configured/path");
    mockEnv("APP_URL", "https://app.vm6.ai");

    expect(getOAuthApiOrigin(request)).toBe("https://api.okou.ai");
  });

  it.each([
    ["https://app.vm7.ai:8443", "https://api.vm7.ai:8443"],
    ["https://pr-123-app.vm6.ai/chats", "https://pr-123-api.vm6.ai"],
  ])(
    "registers a tunneled backend on the API sibling of %s",
    (appUrl, expected) => {
      mockEnv("OKOU_API_BACKEND_URL", "https://tunnel-alice-www.vm7.ai");
      mockEnv("APP_URL", appUrl);

      expect(getOAuthApiOrigin(request)).toBe(expected);
    },
  );

  it("keeps a backend without a first-party API sibling", () => {
    mockEnv("OKOU_API_BACKEND_URL", "http://localhost:3000/");
    mockEnv("APP_URL", "http://localhost:3002");

    expect(getOAuthApiOrigin(request)).toBe("http://localhost:3000");
  });
});
