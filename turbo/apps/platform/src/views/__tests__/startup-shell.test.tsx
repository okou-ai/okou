import type { ClerkOptions } from "@clerk/shared/types";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import html from "../../../index.html?raw";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../__tests__/page-helper.ts";
import { startPlatformEntrypoint } from "../../lib/platform-entrypoint.ts";
import { testContext } from "../../signals/__tests__/test-helpers.ts";
import { createBootstrapRoot } from "../../test/bootstrap-skeleton.ts";
import { prepareSignedOutDocument } from "./entrypoint-fixture.ts";

const context = testContext();

function openShell(
  host: string,
  desktop = false,
  logger: Pick<Console, "error"> = console,
) {
  const page = new DOMParser().parseFromString(
    html
      .replaceAll("%VITE_CLERK_PUBLISHABLE_KEY_PROD%", "fixture-production")
      .replaceAll("%VITE_CLERK_PUBLISHABLE_KEY_PREVIEW%", "fixture-preview")
      .replaceAll(
        "__OKOU_CLERK_INSTANCE_PROD__",
        "https://identity.example.test/core.js",
      )
      .replaceAll(
        "__OKOU_CLERK_INSTANCE_PREVIEW__",
        "https://preview.example.test/core.js",
      ),
    "text/html",
  );
  const core = page.querySelector<HTMLScriptElement>("#okou-clerk-core-script");
  const source = page.querySelector(
    "script[data-okou-clerk-bootstrap]",
  )?.textContent;
  if (!core || !source) {
    throw new Error("Missing Clerk bootstrap in deployed document");
  }
  const loadGate = context.mocks.deferred<void>();
  const provider = {
    on: vi.fn<() => void>(),
    load: vi.fn<(options: ClerkOptions) => Promise<void>>((_options) => {
      return loadGate.promise;
    }),
  };
  const shell: Pick<Window, "__okouClerkBootstrap" | "__okouClerkRouter"> & {
    Clerk: typeof provider;
    okouDesktop?: { failed: () => void };
  } = { Clerk: provider };
  if (desktop) {
    shell.okouDesktop = { failed: vi.fn<() => void>() };
  }
  const run = new Function(
    "location",
    "document",
    "window",
    "console",
    source,
  ) as (
    location: URL,
    document: Document,
    window: typeof shell,
    console: Pick<Console, "error">,
  ) => void;
  run(new URL("/workflows", "https://" + host), page, shell, logger);
  const runtime = shell.__okouClerkBootstrap?.runtime;
  if (!runtime) {
    throw new Error("Shell did not publish the identity runtime");
  }
  // Keep subsequent script insertions inert. Each test delivers the browser
  // load or error event instead of making an external request.
  const scripts = page.createDocumentFragment();
  scripts.appendChild(core);
  return { scripts, core, shell, runtime, loadGate, provider };
}

function control(role: "button" | "link", name: string): HTMLElement {
  const found = queryAllByRoleFast(role).find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.trim() === name
    );
  });
  if (!found) {
    throw new Error(`Expected the ${name} ${role}`);
  }
  return found;
}

test.each([
  {
    id: "platform-entrypoint-012",
    browser: "desktop Chrome",
    ua: "Mozilla/5.0 Chrome/137.0",
    heading: "Update Chrome to continue",
    link: "Update Chrome",
    url: "https://www.google.com/chrome/",
  },
  {
    id: "platform-entrypoint-013",
    browser: "desktop Chromium",
    ua: "Mozilla/5.0 Chromium/137.0",
    heading: "Update Chromium to continue",
    link: "Update Chromium",
    url: "https://www.chromium.org/getting-involved/download-chromium/",
  },
  {
    id: "platform-entrypoint-014",
    browser: "desktop Edge",
    ua: "Mozilla/5.0 Chrome/137.0 Edg/137.0",
    heading: "Update Edge to continue",
    link: "Update Edge",
    url: "https://www.microsoft.com/edge/download",
  },
  {
    id: "platform-entrypoint-015",
    browser: "mobile Edge",
    ua: "Mozilla/5.0 (Linux; Android 14) Chrome/137.0 Mobile EdgA/137.0",
    heading: "Update Edge to continue",
    link: "Update Edge",
    url: "https://www.microsoft.com/edge/download",
  },
  {
    id: "platform-entrypoint-016",
    browser: "desktop Opera",
    ua: "Mozilla/5.0 Chrome/137.0 OPR/123.0",
    heading: "Use a supported browser to continue",
    link: "Get the latest Chrome",
    url: "https://www.google.com/chrome/",
  },
  {
    id: "platform-entrypoint-020",
    browser: "desktop Firefox",
    ua: "Mozilla/5.0 (X11; Linux x86_64) Gecko/20100101 Firefox/127.0",
    heading: "Update Firefox to continue",
    link: "Update Firefox",
    url: "https://www.mozilla.org/firefox/new/",
  },
  {
    id: "platform-entrypoint-021",
    browser: "macOS Safari",
    ua: "Mozilla/5.0 (Macintosh) Version/18.1 Safari/605.1",
    heading: "Update Safari to continue",
    link: "Update Safari",
    url: "https://support.apple.com/safari",
  },
  {
    id: "platform-entrypoint-022",
    browser: "iPhone Chrome",
    ua: "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) CriOS/150.0 Mobile Safari/604.1",
    heading: "Update iOS to continue",
    link: "Update iOS",
    url: "https://support.apple.com/HT204204",
  },
])(
  "$id directs a visitor using $browser to its download page",
  async ({ ua, heading, link, url }) => {
    const telemetry = context.mocks.sentry();
    vi.spyOn(navigator, "userAgent", "get").mockReturnValue(ua);
    const root = createBootstrapRoot();
    document.body.append(root);
    try {
      startPlatformEntrypoint();
      const guidance = within(await screen.findByRole("status"));
      expect(guidance.getByRole("heading", { name: heading })).toBeVisible();
      expect(guidance.getByText(link, { selector: "a" })).toHaveAttribute(
        "href",
        url,
      );
      expect(telemetry.initializations).toStrictEqual([]);
      expect(telemetry.reports).toStrictEqual([]);
    } finally {
      root.remove();
    }
  },
);

test("platform-entrypoint-001 An abandoned page preserves its original cancellation reason", () => {
  const reason = new DOMException("Page stopped", "AbortError");
  vi.stubGlobal("_okou", {
    ...window._okou,
    rootSignal: AbortSignal.abort(reason),
  });
  const telemetry = context.mocks.sentry();
  const root = createBootstrapRoot();
  document.body.append(root);
  try {
    let stopped: unknown;
    try {
      startPlatformEntrypoint();
    } catch (error) {
      stopped = error;
    }
    expect(stopped).toBe(reason);
    expect(root).toBeEmptyDOMElement();
    expect(telemetry.initializations).toStrictEqual([]);
  } finally {
    root.remove();
  }
});

test("clerk-bootstrap-001 Agents requests the production identity resource with same-origin account URLs", async () => {
  const { core, runtime, provider, loadGate } = openShell("app.okou.ai");
  expect(core.dataset.clerkPublishableKey).toBe("fixture-production");
  core.dispatchEvent(new Event("load"));
  await runtime;
  expect(provider.load).toHaveBeenCalledWith(
    expect.objectContaining({
      signInUrl: "https://app.okou.ai/sign-in",
      signUpUrl: "https://app.okou.ai/sign-up",
      afterSignOutUrl: "https://app.okou.ai/sign-in",
    }),
  );
  loadGate.resolve();
});

test.each([
  [
    "app.okou.ai",
    "https://identity.example.test/core.js",
    "fixture-production",
  ],
  [
    "pr-1-app.omby.ai",
    "https://preview.example.test/core.js",
    "fixture-preview",
  ],
])(
  "Desktop on %s loads Clerk once from its own instance if the CDN fails",
  async (host, src, key) => {
    const { scripts, core, shell, runtime, loadGate, provider } = openShell(
      host,
      true,
    );
    core.dispatchEvent(new Event("error"));
    const fallback = scripts.querySelector<HTMLScriptElement>(
      "#okou-clerk-core-script",
    );
    expect(fallback?.src).toBe(src);
    expect(fallback?.dataset.clerkPublishableKey).toBe(key);
    expect(fallback?.crossOrigin).toBe("anonymous");
    expect(provider.load).not.toHaveBeenCalled();
    fallback?.dispatchEvent(new Event("load"));
    const identity = await runtime;
    expect(provider.load).toHaveBeenCalledTimes(1);
    expect(shell.okouDesktop?.failed).not.toHaveBeenCalled();
    loadGate.resolve();
    await identity.loaded;
  },
);

test("Desktop reports failure to the native owner when both script sources fail", async () => {
  const logger = { error: vi.fn<Console["error"]>() };
  const { scripts, core, shell, runtime, provider } = openShell(
    "app.okou.ai",
    true,
    logger,
  );
  core.dispatchEvent(new Event("error"));
  scripts
    .querySelector("#okou-clerk-core-script")
    ?.dispatchEvent(new Event("error"));
  await expect(runtime).rejects.toThrow("Clerk core resource is unavailable");
  expect(scripts.querySelector("#okou-clerk-core-script")).toBeNull();
  expect(logger.error).toHaveBeenCalledWith(
    "Clerk core bootstrap failed",
    expect.any(Error),
  );
  expect(shell.okouDesktop?.failed).toHaveBeenCalledTimes(1);
  expect(provider.load).not.toHaveBeenCalled();
});

test("A regular browser keeps the existing single Clerk script request", async () => {
  const logger = { error: vi.fn<Console["error"]>() };
  const { scripts, core, runtime } = openShell("app.okou.ai", false, logger);
  core.dispatchEvent(new Event("error"));
  await expect(runtime).rejects.toThrow("Clerk core resource is unavailable");
  expect(scripts.querySelector("#okou-clerk-core-script")).toBeNull();
  expect(logger.error).toHaveBeenCalledWith(
    "Clerk core bootstrap failed",
    expect.any(Error),
  );
});

test("clerk-bootstrap-004 Shell publishes the same pending load that belongs to the loaded SDK", async () => {
  const { core, runtime, provider, loadGate } = openShell("app.okou.ai");
  expect(provider.load).not.toHaveBeenCalled();
  core.dispatchEvent(new Event("load"));
  const identity = await runtime;
  expect(identity.clerk).toBe(provider);
  expect(identity.loaded).toBe(loadGate.promise);
  expect(provider.load.mock.calls[0]?.[0]).toMatchObject({
    afterSignOutUrl: "https://app.okou.ai/sign-in",
    signInUrl: "https://app.okou.ai/sign-in",
    signUpUrl: "https://app.okou.ai/sign-up",
  });
  loadGate.resolve();
  await identity.loaded;
});

test("clerk-bootstrap-003 Early Clerk navigation sends sign-in to the browser", async () => {
  const { core, runtime, provider, loadGate } = openShell("app.okou.ai");
  core.dispatchEvent(new Event("load"));
  await runtime;
  const browserNavigate = vi.fn<(url: string | URL) => void>();
  await provider.load.mock.calls[0]?.[0].routerPush?.("/sign-in", {
    windowNavigate: browserNavigate,
  });
  expect(browserNavigate).toHaveBeenCalledWith("/sign-in");
  loadGate.resolve();
});

test("clerk-bootstrap-005 Each shell uses its own host for sign-in", async () => {
  for (const host of [
    "app.okou.ai",
    "okou.ai",
    "team.app.okou.ai",
    "app.okou.ai.evil.example",
    "pr-30199-app.omby.ai",
  ]) {
    const { core, runtime, provider, loadGate } = openShell(host);
    core.dispatchEvent(new Event("load"));
    await runtime;
    expect(provider.load.mock.calls[0]?.[0].signInUrl).toBe(
      "https://" + host + "/sign-in",
    );
    loadGate.resolve();
  }
});

test("The error page retains support and theme controls (dark: false)", async () => {
  await setupPage({ context, path: "/_/error", auth: null });
  const alert = await screen.findByRole("alert");
  const theme = control("button", "Toggle theme");
  expect(theme).toHaveAttribute("aria-pressed", "false");

  click(theme);

  await waitFor(() => {
    expect(theme).toHaveAttribute("aria-pressed", "true");
  });
  expect(alert).toHaveTextContent("We're here to help");
  expect(alert).toHaveTextContent("Give it another try or reach out");
  expect(
    queryAllByRoleFast("link", alert).map((link) => {
      return [link.textContent?.trim(), link.getAttribute("href")];
    }),
  ).toStrictEqual([["support", "mailto:contact@okou.ai"]]);
  expect(control("link", "Go to Okou home")).toHaveAttribute("href", "/");
});

test("platform-entrypoint-002 Chrome 138 enters the application and shows the signed-out page", async () => {
  const { sentry } = prepareSignedOutDocument(
    context,
    "https://app.okou.ai/sign-in",
  );
  startPlatformEntrypoint();
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toBeVisible();
  expect(sentry.initializations).toHaveLength(1);
});
