import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { mockMonotonicNow, now } from "../../../lib/time.ts";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();

function serveSnapshot(initial: Response) {
  let snapshot = initial;
  context.mocks.http.get(
    "https://static.okou.io/service-status/v1.json",
    () => {
      return snapshot.clone();
    },
  );
  return (next: Response) => {
    snapshot = next;
  };
}

test("service-status-notice-001 the investigating incident links to its update and can be dismissed", async () => {
  const title = "Delayed API requests in the billing region";
  serveSnapshot(incidentSnapshot("api-billing-delay", title));
  context.mocks.browser.matchMedia((query) => {
    return query === "(min-width: 48rem)";
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const region = await screen.findByRole("region", {
    name: "Service status updates",
  });
  const incident = within(region).getByRole("status", {
    name: "Investigating: " + title,
  });
  expect(within(incident).getByText(title)).toBeInTheDocument();
  expect(within(incident).getByText("Investigating")).toBeInTheDocument();
  expect(
    queryAllByRoleFast("link", incident).find((link) => {
      return link.textContent?.trim() === "View latest updates";
    }),
  ).toHaveAttribute("href", "https://status.okou.ai/api-billing-delay");
  const dismiss = queryAllByRoleFast("button", incident).find((button) => {
    return button.getAttribute("aria-label") === "Dismiss service update";
  });
  if (!dismiss) {
    throw new Error("Missing dismiss control for the billing incident");
  }
  click(dismiss);
  await waitFor(() => {
    expect(
      screen.queryByRole("region", { name: "Service status updates" }),
    ).not.toBeInTheDocument();
  });
});

test("service-status-notice-003 mobile home displays its navigation and the current API incident", async () => {
  context.mocks.browser.matchMedia(false);
  serveSnapshot(
    incidentSnapshot(
      "mobile-api-delay",
      "Delayed API requests on the public gateway",
    ),
  );
  await setupPage({ context, path: "/connectors", host: "app.okou.ai" });
  const nav = await screen.findByRole("navigation", {
    name: "Main navigation",
  });
  const home = queryAllByRoleFast("link", nav).find((link) => {
    return link.textContent?.trim() === "Chats";
  });
  if (!home) {
    throw new Error("Missing Chats tab in mobile navigation");
  }
  click(home);
  const incident = await screen.findByRole("status", {
    name: "Investigating: Delayed API requests on the public gateway",
  });
  await waitFor(() => {
    expect(window.location.pathname).toBe("/");
    expect(incident).toBeVisible();
    expect(
      screen.getByRole("navigation", { name: "Main navigation" }),
    ).toBeVisible();
  });
});

function incidentSnapshot(id: string, name: string) {
  return HttpResponse.json({
    checkedAt: now(),
    summary: {
      page: { url: "https://status.okou.ai", status: "HASISSUES" },
      activeIncidents: [{ id, name, status: "INVESTIGATING" }],
      activeMaintenances: [],
    },
  });
}

test("A signed-in page picks up an incident, a missed maintenance update and resolution", async () => {
  context.mocks.browser.matchMedia(true);
  const update = serveSnapshot(incidentSnapshot("uploads", "Slow uploads"));
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  await screen.findByText("Slow uploads");
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(
        "service-status",
        "serviceStatusChanged",
      ),
    ).toBeTruthy();
  });

  context.mocks.ably.triggerConnectionState("disconnected");
  update(incidentSnapshot("network", "Slow network"));
  context.mocks.ably.triggerReconnect();
  await screen.findByText("Slow network");
  expect(screen.queryByText("Slow uploads")).not.toBeInTheDocument();

  update(incidentSnapshot("messages", "Delayed messages"));
  context.mocks.ably.triggerOnChannel("service-status", "serviceStatusChanged");
  await screen.findByText("Delayed messages");
  expect(screen.queryByText("Slow network")).not.toBeInTheDocument();

  update(
    HttpResponse.json({
      checkedAt: now(),
      summary: {
        page: { url: "https://status.okou.ai", status: "UNDERMAINTENANCE" },
        activeIncidents: [],
        activeMaintenances: [
          {
            id: "migration",
            name: "Storage migration",
            status: "INPROGRESS",
          },
        ],
      },
    }),
  );
  context.mocks.ably.triggerChannelGap("service-status");
  await screen.findByText("Storage migration");
  expect(screen.queryByText("Delayed messages")).not.toBeInTheDocument();

  update(
    HttpResponse.json({
      checkedAt: now(),
      summary: {
        page: { url: "https://status.okou.ai", status: "UP" },
        activeIncidents: [],
        activeMaintenances: [],
      },
    }),
  );
  context.mocks.ably.triggerOnChannel("service-status", "serviceStatusChanged");
  await waitFor(() => {
    expect(screen.queryByText("Storage migration")).not.toBeInTheDocument();
  });
});

test.each([
  { state: "missing", status: 404 },
  { state: "unavailable", status: 503 },
  { state: "stale", status: 200 },
])(
  "A signed-out page reads public notices when the snapshot is $state and refreshes on return",
  async ({ status }) => {
    context.mocks.browser.matchMedia(true);
    const visibility = context.mocks.browser.visibilityState("visible");
    const update = serveSnapshot(
      status === 200
        ? HttpResponse.json({
            checkedAt: now() - 15 * 60_000,
            summary: {
              page: { url: "https://status.okou.ai", status: "UP" },
              activeIncidents: [],
              activeMaintenances: [],
            },
          })
        : new HttpResponse(null, { status }),
    );
    context.mocks.http.get("https://status.okou.ai/summary.json", () => {
      return HttpResponse.json({
        page: { url: "https://status.okou.ai", status: "HASISSUES" },
        activeIncidents: [
          { id: "api", name: "API degradation", status: "MONITORING" },
        ],
      });
    });
    await setupPage({
      context,
      auth: null,
      host: "app.okou.ai",
      path: "/connectors/google-drive/redirecting",
    });
    await screen.findByText("API degradation");
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(
        "service-status",
        "serviceStatusChanged",
      ),
    ).toBeFalsy();
    visibility.changeTo("hidden");
    update(incidentSnapshot("files", "File delay"));
    visibility.changeTo("visible");
    await screen.findByText("File delay");
    expect(screen.queryByText("API degradation")).not.toBeInTheDocument();
  },
);

test("A slow subscription cannot hide an active notice and catches up after attaching", async () => {
  context.mocks.browser.matchMedia(true);
  mockMonotonicNow(0, context.signal);
  const gate = context.mocks.ably.deferSubscribeOnChannel(
    "service-status",
    "serviceStatusChanged",
  );
  const update = serveSnapshot(incidentSnapshot("uploads", "Slow uploads"));
  await setupPage({ context, host: "app.okou.ai", path: "/" });
  await gate.started;
  mockMonotonicNow(1500, context.signal);
  await screen.findByText("Slow uploads");
  update(incidentSnapshot("queue", "Queue delays"));
  gate.attach();
  await screen.findByText("Queue delays");
  expect(screen.queryByText("Slow uploads")).not.toBeInTheDocument();
});
