import { http, HttpResponse } from "msw";
import { expect, it } from "vitest";
import { server } from "../../../__tests__/test-server";
import { refreshGrokToken } from "../oauth";

const tokenUrl = "https://auth.x.ai/oauth2/token";
const profileUrl = "https://auth.x.ai/oauth2/userinfo";

function renew() {
  return refreshGrokToken(
    "client",
    "original",
    "subject",
    new AbortController().signal,
  );
}

it("verifies the new access token and uses the returned refresh token on the next exchange", async () => {
  const forms: URLSearchParams[] = [];
  const lookups: (string | null)[] = [];
  server.use(
    http.post(tokenUrl, async ({ request }) => {
      forms.push(new URLSearchParams(await request.text()));
      return HttpResponse.json({
        access_token: `access-${forms.length}`,
        expires_in: 3600,
        ...(forms.length === 1
          ? { refresh_token: "rotated", scope: "openid grok-cli:access" }
          : {}),
      });
    }),
    http.get(profileUrl, ({ request }) => {
      lookups.push(request.headers.get("authorization"));
      return HttpResponse.json({
        sub: "subject",
        email: "changed@example.com",
      });
    }),
  );

  const first = await renew();
  if (!first.ok) {
    throw new Error("Expected a verified refresh");
  }
  const second = await refreshGrokToken(
    "client",
    first.data.refresh_token,
    "subject",
    new AbortController().signal,
  );
  expect(
    forms.map((form) => {
      return Object.fromEntries(form);
    }),
  ).toStrictEqual([
    {
      client_id: "client",
      grant_type: "refresh_token",
      refresh_token: "original",
    },
    {
      client_id: "client",
      grant_type: "refresh_token",
      refresh_token: "rotated",
    },
  ]);
  expect(lookups).toStrictEqual(["Bearer access-1", "Bearer access-2"]);
  expect(second).toStrictEqual({
    ok: true,
    data: {
      access_token: "access-2",
      refresh_token: "rotated",
      expires_in: 3600,
    },
  });
});

it("withholds both tokens when UserInfo resolves a different subject", async () => {
  server.use(
    http.post(tokenUrl, () => {
      return HttpResponse.json({
        access_token: "candidate",
        refresh_token: "other-grant",
        expires_in: 3600,
      });
    }),
    http.get(profileUrl, () => {
      return HttpResponse.json({ sub: "someone-else" });
    }),
  );
  await expect(renew()).resolves.toStrictEqual({
    ok: false,
    errorCode: "subject_mismatch",
  });
});

it.each([
  { field: "access token", grant: { access_token: " " }, sub: "subject" },
  { field: "refresh token", grant: { refresh_token: " " }, sub: "subject" },
  { field: "subject", grant: {}, sub: "subject " },
  { field: "empty scope", grant: { scope: "" }, sub: "subject" },
  {
    field: "scope separator",
    grant: { scope: "openid\tgrok-cli:access" },
    sub: "subject",
  },
  {
    field: "scope token",
    grant: { scope: "grok-cli:access bad\tscope" },
    sub: "subject",
  },
])(
  "rejects a malformed $field before returning a grant",
  async ({ grant, sub }) => {
    server.use(
      http.post(tokenUrl, () => {
        return HttpResponse.json({
          access_token: "candidate",
          refresh_token: "next",
          expires_in: 3600,
          ...grant,
        });
      }),
      http.get(profileUrl, () => {
        return HttpResponse.json({ sub });
      }),
    );
    await expect(renew()).rejects.toThrow();
  },
);

it("refuses a grant that explicitly lost CLI access", async () => {
  server.use(
    http.post(tokenUrl, () => {
      return HttpResponse.json({
        access_token: "candidate",
        scope: "openid email",
        expires_in: 3600,
      });
    }),
  );
  await expect(renew()).resolves.toStrictEqual({
    ok: false,
    errorCode: "missing_cli_scope",
  });
});

it("distinguishes a rejected grant from outages and client configuration errors", async () => {
  const responses = [
    { status: 503, error: "temporarily_unavailable" },
    { status: 401, error: "invalid_client" },
    { status: 400, error: "invalid_grant" },
    { status: 401, error: "access_denied" },
  ];
  server.use(
    http.post(tokenUrl, () => {
      const next = responses.shift();
      if (!next) {
        throw new Error("Unexpected token exchange");
      }
      return HttpResponse.json(
        { error: next.error, error_description: "private provider detail" },
        { status: next.status },
      );
    }),
  );
  await expect(renew()).rejects.toThrow("503");
  await expect(renew()).rejects.toThrow("Grok token refresh failed");
  await expect(renew()).resolves.toStrictEqual({
    ok: false,
    errorCode: "invalid_grant",
  });
  await expect(renew()).resolves.toStrictEqual({
    ok: false,
    errorCode: "access_denied",
  });
});

it("withholds a rotated grant on a UserInfo outage without replaying the exchange", async () => {
  let exchanges = 0;
  server.use(
    http.post(tokenUrl, () => {
      exchanges += 1;
      return HttpResponse.json({
        access_token: "candidate",
        refresh_token: "rotated",
        expires_in: 3600,
      });
    }),
    http.get(profileUrl, () => {
      return new HttpResponse(null, { status: 503 });
    }),
  );
  await expect(renew()).rejects.toThrow("503");
  expect(exchanges).toBe(1);
});

it("does not follow redirects carrying a refresh token or access header", async () => {
  const unexpected: string[] = [];
  server.use(
    http.post(
      tokenUrl,
      () => {
        return HttpResponse.redirect("https://other.example/", 307);
      },
      { once: true },
    ),
    http.post(tokenUrl, () => {
      return HttpResponse.json({ access_token: "candidate", expires_in: 3600 });
    }),
    http.get(profileUrl, () => {
      return HttpResponse.redirect("https://other.example/", 307);
    }),
    http.all("https://other.example/", ({ request }) => {
      unexpected.push(request.method);
      return HttpResponse.json({});
    }),
  );
  await expect(renew()).rejects.toThrow("307");
  await expect(renew()).rejects.toThrow("307");
  expect(unexpected).toStrictEqual([]);
});
