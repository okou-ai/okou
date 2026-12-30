import { ClerkAPIResponseError } from "@clerk/shared/error";
import { waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
const host = "app.okou.ai";
const origin = "https://" + host;
const destination = origin + "/connectors?keywords=google%20drive";

function ticketLink(redirectUrl = destination) {
  return (
    "/sign-in-token?" +
    new URLSearchParams({
      token: "one-time-ticket",
      redirect_url: redirectUrl,
    })
  );
}

function failTicket(code: string, status = 400) {
  const error = new ClerkAPIResponseError("Sign-in failed", {
    status,
    data: [{ code, message: "Sign-in failed" }],
  });
  mockedClerk.client.signIn.__internal_future.ticket.mockResolvedValueOnce({
    error,
  });
  return error;
}

test.each(["ticket_expired_code", "ticket_invalid_code", "session_exists"])(
  "%s sends a signed-out visitor to sign-in with only the original search destination",
  async (code) => {
    failTicket(code);
    await startPage({ context, host, auth: null, path: ticketLink() });
    await waitFor(() => {
      expect(window.location.href).toBe(
        origin +
          "/sign-in?" +
          new URLSearchParams({ redirect_url: destination }),
      );
    });
  },
);

test.each([
  "session_exists",
  "identifier_already_signed_in",
  "ticket_expired_code",
])("%s lets an active member continue to the search page", async (code) => {
  failTicket(code);
  await startPage({ context, host, path: ticketLink() });
  await waitFor(() => {
    expect(window.location.href).toBe(destination);
  });
});

test.each([
  "https://outside.example/search",
  origin + "/sign-in-token?token=other",
])(
  "ticket recovery discards an unsafe or recursive destination %s",
  async (target) => {
    failTicket("ticket_invalid_code");
    await startPage({ context, host, auth: null, path: ticketLink(target) });
    await waitFor(() => {
      expect(window.location.href).toBe(
        origin + "/sign-in?" + new URLSearchParams({ redirect_url: origin }),
      );
    });
  },
);

test("a valid ticket continues to the requested search", async () => {
  await startPage({ context, host, auth: null, path: ticketLink() });
  await waitFor(() => {
    expect(window.location.href).toBe(destination);
  });
});

test("a valid ticket keeps the search destination through organization selection", async () => {
  await startPage({
    context,
    host,
    path: ticketLink(),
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
  [400, "unexpected_failure"],
  [429, "rate_limit_exceeded"],
  [500, "internal_error"],
] as const)(
  "Clerk %i %s still reaches the startup error boundary",
  async (status, code) => {
    const error = failTicket(code, status);
    await expect(
      setupPage({ context, host, auth: null, path: ticketLink() }),
    ).rejects.toBe(error);
  },
);
