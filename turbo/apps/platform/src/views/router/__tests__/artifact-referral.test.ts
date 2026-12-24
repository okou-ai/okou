import { cleanup, screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";

const context = testContext();
const host = "app.okou.ai";
const tag = "utm_source=artifact&utm_medium=referral&utm_campaign=";

function pageviews() {
  vi.spyOn(navigator, "webdriver", "get").mockReturnValue(false);
  const requests: Request[] = [];
  context.mocks.http.post("https://plausible.io/api/event", ({ request }) => {
    requests.push(request);
    return new Response(null, { status: 202 });
  });
  return requests;
}

test("continuing a shared artifact keeps the prompt through login but reports only one sanitized landing", async () => {
  const requests = pageviews();
  const prompt = "Summarize https://app.okou.ai/artifacts/shore023ab.png";
  const query = new URLSearchParams({ prompt, extra: "private" });
  await startPage({
    context,
    host,
    auth: null,
    path: "/?" + tag + "shared_continue&" + query + "#detail",
  });
  await waitFor(() => {
    expect(location.pathname).toBe("/sign-in");
  });
  expect(Object.fromEntries(new URL(location.href).searchParams)).toStrictEqual(
    {
      redirect_url: "https://app.okou.ai/?" + query + "#detail",
    },
  );
  expect(requests).toHaveLength(1);
  expect(requests[0].credentials).toBe("omit");
  expect(requests[0].referrerPolicy).toBe("no-referrer");
  await expect(requests[0].json()).resolves.toStrictEqual({
    domain: "okou.ai",
    name: "pageview",
    url: "https://app.okou.ai/?" + tag + "shared_continue",
    referrer: null,
  });
});

test("a background Continue counts once when the reader opens the redirected sign-in tab", async () => {
  const requests = pageviews();
  const tab = context.mocks.browser.visibilityState("hidden");
  const target = "https://app.okou.ai/?prompt=Private#detail";
  const departure = createTestRuntime(context);
  installPlatformLifecycle(departure.signal);
  await startPage({
    context: departure,
    host,
    auth: null,
    path: "/?" + tag + "hosted_continue&prompt=Private#detail",
  });
  await waitFor(() => {
    expect(location.pathname).toBe("/sign-in");
  });
  const address = location.href;
  expect(new URL(address).searchParams.get("redirect_url")).toBe(target);
  expect(requests).toHaveLength(0);

  cleanup();
  vi.mocked(history.replaceState).mockRestore();
  departure.dispose();
  const arrival = createTestRuntime(context);
  installPlatformLifecycle(arrival.signal);
  await setupPage({ context: arrival, host, auth: null, path: address });
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toHaveAttribute(
    "data-clerk-force-redirect-url",
    target,
  );
  expect(location.search).toBe(
    "?" + new URLSearchParams({ redirect_url: target }),
  );
  expect(requests).toHaveLength(0);
  tab.changeTo("visible");
  tab.changeTo("hidden");
  tab.changeTo("visible");
  await waitFor(() => {
    expect(requests).toHaveLength(1);
  });
  await expect(requests[0].json()).resolves.toStrictEqual({
    domain: "okou.ai",
    name: "pageview",
    url: "https://app.okou.ai/?" + tag + "hosted_continue",
    referrer: null,
  });
});

test("the shared access marker is consumed without forwarding or changing the Clerk fragment", async () => {
  const requests = pageviews();
  const hash =
    "#/?" +
    new URLSearchParams({
      redirect_url: "https://app.okou.ai/artifacts/shore023ab.png",
    });
  await setupPage({
    context,
    host,
    auth: null,
    path: "/sign-in?" + tag + "shared_access" + hash,
  });
  expect(location.search).toBe("");
  expect(location.hash).toBe(hash);
  expect(requests).toHaveLength(1);
  await expect(requests[0].json()).resolves.toStrictEqual({
    domain: "okou.ai",
    name: "pageview",
    url: "https://app.okou.ai/sign-in?" + tag + "shared_access",
    referrer: null,
  });
});

test("a hosted access landing keeps the private destination with Clerk and waits for a visible tab", async () => {
  const requests = pageviews();
  const tab = context.mocks.browser.visibilityState("hidden");
  const target = "https://app.okou.ai/hosted-site-authorize?state=private";
  const query = new URLSearchParams({ redirect_url: target });
  await setupPage({
    context,
    host,
    auth: null,
    path: "/sign-in?" + query + "&" + tag + "hosted_access",
  });
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toHaveAttribute(
    "data-clerk-force-redirect-url",
    target,
  );
  expect(requests).toHaveLength(0);
  tab.changeTo("visible");
  tab.changeTo("hidden");
  tab.changeTo("visible");
  await waitFor(() => {
    expect(requests).toHaveLength(1);
  });
  await expect(requests[0].json()).resolves.toStrictEqual({
    domain: "okou.ai",
    name: "pageview",
    url: "https://app.okou.ai/sign-in?" + tag + "hosted_access",
    referrer: null,
  });
});

test.each([
  [host, "utm_source=google&utm_medium=cpc"],
  [host, "utm_source=google&utm_medium=referral&utm_campaign=shared_access"],
  [host, "utm_source=artifact&utm_medium=cpc&utm_campaign=shared_access"],
  [host, tag + "shared_logo"],
  [host, tag + "shared_continue&redirect_url=https://other.example/"],
  [host, tag + "hosted_continue&redirect_url=https://app.okou.ai/settings"],
  [host, tag + "unknown"],
  [host, tag + "shared_access&utm_campaign=private"],
  ["staging-app.omby.ai", tag + "shared_access"],
])(
  "no referral pageview on %s for sign-in with %s",
  async (hostname, query) => {
    const requests = pageviews();
    await setupPage({
      context,
      host: hostname,
      path: "/sign-in?" + query,
      auth: null,
    });
    await expect(
      screen.findByTestId("clerk-sign-in"),
    ).resolves.toBeInTheDocument();
    expect(requests).toHaveLength(0);
  },
);

test("a Plausible opt-out skips the landing and leaves the artifact prompt usable", async () => {
  const requests = pageviews();
  const storage = new Storage();
  storage.setItem("plausible_ignore", "true");
  vi.spyOn(window, "localStorage", "get").mockReturnValue(storage);
  await setupPage({
    context,
    host,
    path: "/?" + tag + "hosted_continue&prompt=Review+the+report",
  });
  await expect(
    screen.findByText("Review the report", {
      selector: "[contenteditable=true] p",
    }),
  ).resolves.toBeInTheDocument();
  expect(requests).toHaveLength(0);
});
