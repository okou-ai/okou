import { hostContract } from "@okouai/api-contracts/contracts/host";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { act, screen, within, waitFor } from "@testing-library/react";
import { test, expect } from "vitest";
import userEvent from "@testing-library/user-event";
import {
  click,
  queryAllByRoleFast,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";

const context = testContext();

const site = "https://field-notes.okou.app";
const logo =
  "/?utm_source=artifact&utm_medium=referral&utm_campaign=hosted_logo";
const back =
  "/?utm_source=artifact&utm_medium=referral&utm_campaign=hosted_back";

async function openNotice(
  reason: string,
  title: string,
  path: string,
  signedOut = false,
  origin = site,
) {
  const query = new URLSearchParams({ reason, url: origin + path });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/hosted-site-access?" + query,
    ...(signedOut ? { auth: null } : {}),
  });
  const card = within(await screen.findByRole("main"));
  await card.findByRole("heading", { name: title });
  return card;
}

const verify = "Verify access to this website";
function linkTarget(card: ReturnType<typeof within>, action: string) {
  const link = card.getByText(action, {
    selector: "a[href]",
  }) as HTMLAnchorElement;
  return link.href;
}

test("hosted-site-access-001 offers a signed-out reader the original journal or the Okou home page", async () => {
  const card = await openNotice(
    "authenticate",
    verify,
    "/journals/field?entry=23",
    true,
  );
  expect(
    card.getByText("Sign in with an account that can access this website."),
  ).toBeInTheDocument();
  expect(linkTarget(card, "Sign in")).toBe(
    site + "/.okou/auth/start?returnTo=%2Fjournals%2Ffield%3Fentry%3D23",
  );
  expect(screen.getByText("Back to Okou", { selector: "a" })).toHaveAttribute(
    "href",
    back,
  );
  expect(document.title).toBe(verify + " | Okou");
});

test("hosted-site-access-002 resumes the draft verification with the current account", async () => {
  const card = await openNotice(
    "authenticate",
    verify,
    "/journals/draft?chapter=4",
  );
  expect(
    card.getByText("Continue to verify access with your current account."),
  ).toBeInTheDocument();
  expect(linkTarget(card, "Continue")).toBe(
    site + "/.okou/auth/start?returnTo=%2Fjournals%2Fdraft%3Fchapter%3D4",
  );
  expect(
    card.getByText("Switch account", { selector: "button" }),
  ).toBeEnabled();
});

test("hosted-site-access-003 restarts an expired report session with its summary view", async () => {
  const title = "Verify your access again";
  const card = await openNotice("expired", title, "/report?view=summary");
  expect(linkTarget(card, "Continue")).toBe(
    site + "/.okou/auth/start?returnTo=%2Freport%3Fview%3Dsummary",
  );
  expect(
    card.getByText("Switch account", { selector: "button" }),
  ).toBeEnabled();
  expect(document.title).toBe(title + " | Okou");
});

test("hosted-site-access-004 lets a denied reader retry the website or switch accounts", async () => {
  const title = "You can’t view this website";
  const card = await openNotice("denied", title, "/journals");
  expect(
    card.getByText("Ask the person who shared this link to check access.", {
      exact: false,
    }),
  ).toBeInTheDocument();
  expect(
    card.getByText("Switch account", { selector: "button" }),
  ).toBeEnabled();
  expect(linkTarget(card, "Try again")).toBe(site + "/journals");
  expect(document.title).toBe(title + " | Okou");
});

const journalPath = "/issue?edition=7";
const accessPath =
  "/hosted-site-access?" +
  new URLSearchParams({ reason: "denied", url: site + journalPath });
const accountReturn = "https://app.okou.ai" + accessPath + "&resume=1";
function openReaderPage(
  quickSwitch: boolean,
  otherSession: "active" | "ended" | "multiple" = "active",
) {
  const reader = {
    id: "reader",
    fullName: "Alex Rivera",
    email: "alex@example.com",
    clientSessions: [
      {
        id: "reader-session",
        status: "active",
        user: { fullName: "Alex Rivera" },
      },
      {
        id: "editor-session",
        status: otherSession === "ended" ? "ended" : "active",
        user: {
          fullName: "Jamie Chen",
          primaryEmailAddress: { emailAddress: "jamie@example.com" },
        },
      },
      {
        id: "author-session",
        status: otherSession === "multiple" ? "active" : "ended",
        user: {
          fullName: "Morgan Lee",
          primaryEmailAddress: { emailAddress: "morgan@example.com" },
        },
      },
      {
        id: "former-session",
        status: "ended",
        user: { fullName: "Former reader" },
      },
    ],
  };
  return setupPage({
    context,
    host: "app.okou.ai",
    path: accessPath,
    auth: {
      user: reader,
      session: { id: "reader-session", token: "reader-token" },
    },
    featureSwitches: {
      [FeatureSwitchKey.HostedSiteAccountSwitch]: quickSwitch,
    },
  });
}

test("a modal sign-in keeps the website return when the active workspace changes", async () => {
  const clerk = context.mocks.clerk();
  await openReaderPage(false);
  const trigger = await screen.findByText("Switch account", {
    selector: "button",
  });
  expect(screen.queryByText("jamie@example.com")).toBeNull();
  click(trigger);
  await waitFor(() => {
    expect(mockedClerk.openSignIn).toHaveBeenCalledWith(
      expect.objectContaining({
        forceRedirectUrl: accountReturn,
        fallbackRedirectUrl: accountReturn,
      }),
    );
  });
  act(() => {
    clerk.user(
      { id: "editor", fullName: "Jamie Chen" },
      { id: "new", token: "editor-token" },
    );
    clerk.organization({ activeOrg: { id: "editor-org", name: "Editorial" } });
    clerk.stateChanged();
  });
  // Clerk owns the handoff. The global workspace listener must leave it intact.
  expect(location.href).toBe("https://app.okou.ai" + accessPath);
});

async function openAccountChoices() {
  const trigger = await screen.findByText("Switch account", {
    selector: "button",
  });
  click(trigger);
  await screen.findByText("jamie@example.com");
  return trigger;
}

test("a reader with one alternative must open the menu and choose that account", async () => {
  const redirects = context.mocks.browser.locationReplace();
  await openReaderPage(true);
  const trigger = await screen.findByText("Switch account", {
    selector: "button",
  });
  expect(screen.queryByText("jamie@example.com")).toBeNull();
  expect(
    screen.getByRole("heading", { name: "Try another account" }),
  ).toBeInTheDocument();
  const main = screen.getByRole("main");
  expect(main).toHaveTextContent("alex@example.com can’t access this website.");
  expect(
    screen.getByText("Try again", { selector: "a[href]" }),
  ).toHaveAttribute("href", site + journalPath);
  click(trigger);
  const account = await screen.findByText("jamie@example.com");
  expect(account.closest('[role="menuitem"]')).toHaveAccessibleName(
    "Jamie Chen jamie@example.com Switch",
  );
  expect(screen.queryByText("Alex Rivera")).toBeNull();
  expect(screen.queryByText("Former reader")).toBeNull();
  expect(screen.queryByText("Morgan Lee")).toBeNull();
  expect(mockedClerk.setActive).not.toHaveBeenCalled();
  expect(redirects.calls).toHaveLength(0);
  click(account);
  await waitFor(() => {
    expect(redirects.calls).toStrictEqual([accountReturn]);
  });
  expect(mockedClerk.setActive).toHaveBeenCalledWith(
    expect.objectContaining({ session: "editor-session" }),
  );
  expect(mockedClerk.openSignIn).not.toHaveBeenCalled();
  // The old document still exists while the new page is loading.
  expect(trigger).toBeDisabled();
  expect(screen.getByText("Switching accounts…")).toBeInTheDocument();
  expect(screen.queryByText("Try again", { selector: "a[href]" })).toBeNull();
});

test("closing the chooser leaves the account unchanged and selecting a later row switches only to that account", async () => {
  const redirects = context.mocks.browser.locationReplace();
  await openReaderPage(true, "multiple");
  const trigger = await openAccountChoices();
  expect(screen.getByText("morgan@example.com")).toBeInTheDocument();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByText("jamie@example.com")).toBeNull();
  });
  expect(mockedClerk.setActive).not.toHaveBeenCalled();
  expect(redirects.calls).toHaveLength(0);
  click(trigger);
  click(await screen.findByText("morgan@example.com"));
  await waitFor(() => {
    expect(redirects.calls).toStrictEqual([accountReturn]);
  });
  expect(mockedClerk.setActive).toHaveBeenCalledTimes(1);
  expect(mockedClerk.setActive).toHaveBeenCalledWith(
    expect.objectContaining({ session: "author-session" }),
  );
});

test("a lone signed-in reader can use another login without a stale account choice", async () => {
  await openReaderPage(true, "ended");
  const add = await screen.findByText("Sign in with another account", {
    selector: "button",
  });
  expect(screen.queryByText("jamie@example.com")).toBeNull();
  expect(
    screen.queryByText("Switch account", { selector: "button" }),
  ).toBeNull();
  expect(screen.getByText("alex@example.com")).toBeInTheDocument();
  click(add);
  await waitFor(() => {
    expect(mockedClerk.openSignIn).toHaveBeenCalledWith(
      expect.objectContaining({ forceRedirectUrl: accountReturn }),
    );
  });
  expect(mockedClerk.setActive).not.toHaveBeenCalled();
  expect(add).toBeEnabled();
  expect(
    screen.getByText("Try again", { selector: "a[href]" }),
  ).toHaveAttribute("href", site + journalPath);
});

test("while switching, competing actions are unavailable until a failed switch settles", async () => {
  const pending = createDeferredPromise<void>(
    { rejection: "owner" },
    context.signal,
  );
  await openReaderPage(true);
  mockedClerk.setActive.mockImplementationOnce(() => {
    return pending.promise;
  });
  const account = await openAccountChoices();
  click(screen.getByText("jamie@example.com"));
  await screen.findByText("Switching accounts…");
  expect(account).toBeDisabled();
  expect(
    screen.getByText("Sign in with another account", { selector: "button" }),
  ).toBeDisabled();
  expect(screen.queryByText("Try again", { selector: "a[href]" })).toBeNull();
  pending.reject(new Error("Session expired"));
  await screen.findByRole("alert");
  expect(account).toBeEnabled();
  expect(screen.queryByText("Switching accounts…")).toBeNull();
});

test("a failed quick switch leaves the reader able to sign in to another account", async () => {
  await openReaderPage(true);
  mockedClerk.setActive.mockRejectedValueOnce(new Error("Session ended"));
  await openAccountChoices();
  click(screen.getByText("jamie@example.com"));
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Couldn’t switch accounts. Try again.",
  );
  click(
    screen.getByText("Sign in with another account", { selector: "button" }),
  );
  await waitFor(() => {
    expect(mockedClerk.openSignIn).toHaveBeenCalledWith(
      expect.objectContaining({ forceRedirectUrl: accountReturn }),
    );
  });
});

test.each([site, "https://journal.example.net"])(
  "the signed-in account returns through the verified origin %s with its original path",
  async (origin) => {
    context.mocks.api(
      hostContract.resolveCustomDomain,
      ({ params, respond }) => {
        expect(params.hostname).toBe("journal.example.net");
        return respond(200, {
          siteId: "debc91b1-686e-422c-bbaa-3099e9c6a05f",
          publicSlug: "journal",
          revision: "60f39550-ea37-4968-be5f-71897d3702a0",
        });
      },
    );
    const redirects = context.mocks.browser.locationReplace();
    const query = new URLSearchParams({
      reason: "denied",
      url: origin + journalPath,
      resume: "1",
    });
    await startPage({
      context,
      host: "app.okou.ai",
      path: "/hosted-site-access?" + query,
    });
    await waitFor(() => {
      expect(redirects.calls).toStrictEqual([
        origin + "/.okou/auth/start?returnTo=%2Fissue%3Fedition%3D7",
      ]);
    });
  },
);

test("a return cannot automatically navigate to a custom domain whose binding was removed", async () => {
  context.mocks.api(hostContract.resolveCustomDomain, ({ respond }) => {
    return respond(200, null);
  });
  const redirects = context.mocks.browser.locationReplace();
  const query = new URLSearchParams({
    reason: "denied",
    url: "https://former.example.net/issue",
    resume: "1",
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/hosted-site-access?" + query,
  });
  expect(
    screen.getByRole("heading", { name: "You can’t view this website" }),
  ).toBeInTheDocument();
  expect(redirects.calls).toStrictEqual([]);
});

test("hosted-site-access-005 lets a reader retry the original temporarily unavailable page", async () => {
  const title = "This website is temporarily unavailable";
  const path = "/journals/field?entry=23";
  const card = await openNotice("unavailable", title, path);
  expect(linkTarget(card, "Try again")).toBe(site + path);
  expect(document.title).toBe(title + " | Okou");
});

test.each([
  [
    "active",
    "https://journal.example.net",
    "https://journal.example.net/.okou/auth/start?returnTo=%2Fissue%3Fedition%3D7",
  ],
  ["removed", "https://former.example.net", null],
] as const)(
  "The expired %s custom domain offers its resolved destination",
  async (state, origin, expected) => {
    context.mocks.api(
      hostContract.resolveCustomDomain,
      ({ params, respond }) => {
        expect(params.hostname).toBe(new URL(origin).hostname);
        return respond(
          200,
          state === "active"
            ? {
                siteId: "debc91b1-686e-422c-bbaa-3099e9c6a05f",
                publicSlug: "journal",
                revision: "60f39550-ea37-4968-be5f-71897d3702a0",
              }
            : null,
        );
      },
    );
    const card = await openNotice(
      "expired",
      "Verify your access again",
      "/issue?edition=7",
      true,
      origin,
    );
    const signIn = card.queryByText("Sign in", { selector: "a[href]" });
    expect(signIn?.getAttribute("href") ?? null).toBe(expected);
    const destinations = queryAllByRoleFast("link").map((link) => {
      return link.getAttribute("href");
    });
    expect(destinations).toStrictEqual(
      expected ? [logo, back, expected] : [logo, back],
    );
  },
);

// The bridge leaves this document before rendering a page; the browser destination is its completion signal.
function verificationPath(origin: string, returnTo?: string) {
  const query = new URLSearchParams({
    state: "s".repeat(43),
    origin,
    siteId: "9d8fc853-d2b7-489c-b63e-6edb41c52029",
    codeChallenge: "p".repeat(43),
  });
  if (returnTo) {
    query.set("returnTo", returnTo);
  }
  return "/hosted-site-authorize?" + query;
}

test("a signed-out website reader gets a tagged sign-in link with the original authorization return", async () => {
  const path = verificationPath(site, "/issue?edition=7");
  await startPage({ context, path, host: "app.okou.ai", auth: null });
  await waitFor(() => {
    expect(location.pathname).toBe("/sign-in");
  });
  expect(Object.fromEntries(new URL(location.href).searchParams)).toStrictEqual(
    {
      redirect_url: "https://app.okou.ai" + path,
      utm_source: "artifact",
      utm_medium: "referral",
      utm_campaign: "hosted_access",
    },
  );
});

test.each([
  {
    id: "002",
    status: 403,
    reason: "denied",
    site: "https://reports.okou.app",
    returnTo: undefined,
  },
  {
    id: "004",
    status: 500,
    reason: "unavailable",
    site: "https://demo.okou.app",
    returnTo: "/report?view=summary",
  },
] as const)(
  "hosted-site-authorization-$id redirects the $status response to the website recovery destination",
  async ({ status, reason, site, returnTo }) => {
    context.mocks.api(hostContract.authorizeSiteSession, ({ respond }) => {
      return respond(status, {
        error: {
          code: status === 403 ? "FORBIDDEN" : "INTERNAL_SERVER_ERROR",
          message: "Site session could not be issued",
        },
      });
    });
    await startPage({
      context,
      host: "app.okou.ai",
      path: verificationPath(site, returnTo),
    });
    await waitFor(() => {
      return expect(location.pathname).toBe("/hosted-site-access");
    });
    const recovery = new URL(location.href);
    expect(recovery.origin + recovery.pathname).toBe(
      "https://app.okou.ai/hosted-site-access",
    );
    expect(Object.fromEntries(recovery.searchParams)).toStrictEqual({
      reason,
      url: site + (returnTo ?? "/"),
    });
  },
);

test.each(["https://archive.okou.app", "https://journal.example.net"])(
  "An invited website viewer without an organization reaches the signed callback at %s",
  async (origin) => {
    const path = verificationPath(origin, "/annual-report");
    const callback = new URL("/.okou/auth/callback", origin);
    callback.searchParams.set("code", "d".repeat(64));
    callback.searchParams.set(
      "state",
      new URL(path, origin).searchParams.get("state")!,
    );
    context.mocks.api(
      hostContract.authorizeSiteSession,
      ({ params, body, respond }) => {
        expect(params.siteId).toBe("9d8fc853-d2b7-489c-b63e-6edb41c52029");
        expect(body).toStrictEqual({
          origin,
          state: "s".repeat(43),
          codeChallenge: "p".repeat(43),
        });
        return respond(200, { callbackUrl: callback.href });
      },
    );
    await startPage({
      context,
      host: "app.okou.ai",
      path,
      auth: {
        user: { id: "invited-reader", fullName: "Invited Reader" },
        organization: { activeOrg: null, memberships: [] },
      },
    });
    await waitFor(() => {
      expect(location.href).toBe(callback.href);
    });
  },
);

test("A custom-domain grant denial keeps the original path for recovery", async () => {
  const site = "https://journal.example.net";
  context.mocks.api(hostContract.authorizeSiteSession, ({ respond }) => {
    return respond(403, {
      error: { code: "FORBIDDEN", message: "This invitation has expired" },
    });
  });
  await startPage({
    context,
    host: "app.okou.ai",
    path: verificationPath(site, "/issue?edition=7"),
  });
  await waitFor(() => {
    const dest = new URL(location.href);
    expect(dest.pathname).toBe("/hosted-site-access");
    expect(Object.fromEntries(dest.searchParams)).toStrictEqual({
      url: site + "/issue?edition=7",
      reason: "denied",
    });
  });
});
