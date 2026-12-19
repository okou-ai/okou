import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { env } from "../../../lib/env";
import { authenticateClerkSession } from "../../external/clerk";

const context = testContext();

describe("authenticateClerkSession", () => {
  it("accepts a native Clerk session JWT without azp when sent from an embedded app origin", async () => {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return {
          userId: "user_native_1",
          sessionId: "sess_native_1",
          orgId: "org_native_1",
          orgRole: "org:admin",
          sessionClaims: { sub: "user_native_1" },
          has: ({ reverification }: { reverification: string }) => {
            return reverification === "moderate";
          },
        };
      },
    });

    const request = new Request("https://api.okou.ai/api/auth/me", {
      headers: {
        Authorization: "Bearer native-clerk-session-jwt",
        Origin: "https://app.okou.ai",
        "X-Client-Type": "app",
      },
    });

    const result = await authenticateClerkSession(request);

    expect(context.mocks.clerk.authenticateRequest).toHaveBeenCalledWith(
      request,
      { acceptsToken: "session_token" },
    );
    expect(result).toStrictEqual({
      identity: {
        recentlyVerified: true,
        userId: "user_native_1",
        sessionId: "sess_native_1",
        orgId: "org_native_1",
        orgRole: "org:admin",
      },
    });
  });

  it("rejects a session JWT whose azp belongs to a user-hosted public site domain", async () => {
    const publicHostDomain = env("OKOU_PUBLIC_HOST_DOMAIN");
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return {
          userId: "user_site_1",
          sessionId: "sess_site_1",
          orgId: "org_site_1",
          orgRole: "org:member",
          sessionClaims: {
            sub: "user_site_1",
            azp: `https://demo.${publicHostDomain}`,
          },
        };
      },
    });

    const request = new Request("https://api.okou.ai/api/auth/me", {
      headers: {
        Authorization: "Bearer hosted-site-session-jwt",
        Origin: "https://app.okou.ai",
      },
    });

    const result = await authenticateClerkSession(request);

    expect(result).toStrictEqual({ identity: null });
  });
});
