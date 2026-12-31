import { waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { startPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
const host = "app.okou.ai";
const origin = "https://" + host;
const destination = origin + "/connectors?keywords=google%20drive";

function legacyLink(redirectUrl: string) {
  return (
    "/sign-in-token?" +
    new URLSearchParams({
      token: "one-time-ticket",
      redirect_url: redirectUrl,
    })
  );
}

test("a signed-out visitor must sign in normally to continue a connector search", async () => {
  await startPage({
    context,
    host,
    auth: null,
    path: legacyLink(destination),
  });
  await waitFor(() => {
    expect(window.location.href).toBe(
      origin + "/sign-in?" + new URLSearchParams({ redirect_url: destination }),
    );
  });
});

test("an active member goes directly to the original connector search", async () => {
  await startPage({ context, host, path: legacyLink(destination) });
  await waitFor(() => {
    expect(window.location.href).toBe(destination);
  });
});

test("a pending session keeps the search destination through organization selection", async () => {
  await startPage({
    context,
    host,
    path: legacyLink(destination),
    auth: {
      user: {
        id: "member",
        fullName: "Erin Ward",
        clientSessions: [
          {
            id: "pending",
            status: "pending",
            currentTask: { key: "choose-organization" },
          },
        ],
      },
    },
  });
  await waitFor(() => {
    expect(window.location.href).toBe(
      origin +
        "/sign-in/tasks/choose-organization?" +
        new URLSearchParams({ redirect_url: destination }),
    );
  });
});

test.each([
  "/sign-in-token",
  legacyLink("https://outside.example/search"),
  legacyLink(origin + "/SIGN-IN-TOKEN/?token=other"),
])(
  "a missing, untrusted or recursive destination returns to the app after sign-in (%s)",
  async (path) => {
    await startPage({ context, host, auth: null, path });
    await waitFor(() => {
      expect(window.location.href).toBe(
        origin + "/sign-in?" + new URLSearchParams({ redirect_url: origin }),
      );
    });
  },
);
