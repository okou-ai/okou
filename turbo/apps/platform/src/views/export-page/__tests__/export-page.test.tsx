import {
  userExportContract,
  type UserExportJob,
} from "@okouai/api-contracts/contracts/user-export";
import { act, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
const NOW = "2026-11-20T09:00:00.000Z";
const DOWNLOAD_URL = "https://exports.example.test/okou-export.zip?sig=abc";
const USER_CHANNEL = "user:test-user-123";
const TOPIC = "userExportChanged";
const pending = {
  id: "e0000000-0000-4000-a000-000000000a01",
  status: "pending",
  createdAt: NOW,
  completedAt: null,
  expiresAt: null,
  downloadUrl: null,
  error: null,
} as const satisfies UserExportJob;

function serveExport(initial: UserExportJob | null) {
  let job = initial;
  context.mocks.api(userExportContract.get, ({ respond }) => {
    return respond(200, {
      job,
      canExport: !job || job.status === "failed",
      nextExportAt: null,
    });
  });
  return (next: UserExportJob) => {
    job = next;
  };
}

test("A new export reads the private download link on the owner's notification", async () => {
  const update = serveExport(null);
  context.mocks.api(userExportContract.post, ({ respond }) => {
    update(pending);
    return respond(202, { jobId: pending.id, status: "pending" });
  });
  await setupPage({ context, path: "/export" });
  click(await screen.findByText("Export my data"));
  await screen.findByText("Preparing your export");
  update({
    ...pending,
    status: "completed",
    completedAt: NOW,
    downloadUrl: DOWNLOAD_URL,
  });
  context.mocks.ably.triggerOnChannel(USER_CHANNEL, TOPIC);
  context.mocks.ably.triggerOnChannel(USER_CHANNEL, TOPIC);
  const download = await screen.findByText("Download export");
  expect(download.closest("a")).toHaveAttribute("href", DOWNLOAD_URL);
});

test("A running export catches up on failure after a connection gap", async () => {
  const update = serveExport({ ...pending, status: "running" });
  await setupPage({ context, path: "/export" });
  await screen.findByText("Preparing your export");
  context.mocks.ably.triggerConnectionState("disconnected");
  update({ ...pending, status: "failed", completedAt: NOW });
  context.mocks.ably.triggerReconnect();
  await expect(
    screen.findByText("Export did not finish"),
  ).resolves.toBeVisible();
});

test("A slow subscription leaves the first read available and catches up when attached", async () => {
  const gate = context.mocks.ably.deferSubscribeOnChannel(USER_CHANNEL, TOPIC);
  const update = serveExport(pending);
  await setupPage({ context, path: "/export" });
  await gate.started;
  await screen.findByText("Preparing your export");
  update({
    ...pending,
    status: "completed",
    completedAt: NOW,
    downloadUrl: DOWNLOAD_URL,
  });
  gate.attach();
  await expect(screen.findByText("Download export")).resolves.toBeVisible();
});

test("Returning to the page recovers an export when the subscription failed", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const failed = context.mocks.ably.rejectSubscribe(TOPIC, "Unavailable");
  const update = serveExport(pending);
  await setupPage({ context, path: "/export" });
  await failed;
  await screen.findByText("Preparing your export");
  visibility.changeTo("hidden");
  update({ ...pending, status: "failed", completedAt: NOW });
  visibility.changeTo("visible");
  await expect(
    screen.findByText("Export did not finish"),
  ).resolves.toBeVisible();
});

test("a stale status cannot overwrite the completed export after returning to the page", async () => {
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  let completed = false;
  context.mocks.api(userExportContract.get, async ({ respond }) => {
    const ready = completed;
    if (!ready) {
      if (!started.settled()) {
        started.resolve();
      }
      await release.promise;
    }
    return respond(200, {
      job: ready
        ? {
            ...pending,
            status: "completed",
            completedAt: NOW,
            downloadUrl: DOWNLOAD_URL,
          }
        : pending,
      canExport: false,
      nextExportAt: null,
    });
  });
  await setupPage({ context, path: "/export" });
  try {
    await started.promise;
    await screen.findByText("Checking export status");
    window.history.pushState(null, "", "/");
    window.dispatchEvent(new PopStateEvent("popstate"));
    await waitFor(() => {
      expect(screen.queryByText("Checking export status")).toBeNull();
    });
    completed = true;
    window.history.pushState(null, "", "/export");
    window.dispatchEvent(new PopStateEvent("popstate"));
    await screen.findByText("Download export");
  } finally {
    await act(() => {
      release.resolve();
      return release.promise;
    });
  }
  expect(screen.getByText("Download export").closest("a")).toHaveAttribute(
    "href",
    DOWNLOAD_URL,
  );
  expect(screen.queryByText("Preparing your export")).toBeNull();
});

test("A completed export shows its contents, expiry, and cooldown", async () => {
  const now = new Date(NOW);
  mockNow(now, context.signal);
  const expiresAt = new Date(now.getTime() + (24 + 12) * 60 * 60 * 1000);
  context.mocks.api(userExportContract.get, ({ respond }) => {
    return respond(200, {
      job: {
        id: "e0000000-0000-4000-a000-000000000a01",
        status: "completed",
        createdAt: "2026-11-20T08:00:00.000Z",
        completedAt: "2026-11-20T08:05:00.000Z",
        expiresAt: expiresAt.toISOString(),
        downloadUrl: DOWNLOAD_URL,
        error: null,
      },
      canExport: true,
      nextExportAt: null,
    });
  });
  // The API still enforces the 24-hour cooldown when a new export starts.
  context.mocks.api(userExportContract.post, ({ respond }) => {
    return respond(429, {
      error: { code: "RATE_LIMITED", message: "Export cooldown active" },
    });
  });
  await setupPage({ context, path: "/export" });
  const download = await screen.findByText("Download export");
  const page = document.querySelector<HTMLElement>("main") ?? document.body;
  for (const item of [
    "Your chat threads",
    "Your chat messages",
    "Instructions",
    "Instructions for workflows you can access",
    "Your current memory files",
    "Artifact, attachment, and workflow supporting files are not included.",
  ]) {
    expect(within(page).getByText(item)).toBeInTheDocument();
  }
  expect(download.closest("a")).toHaveAttribute("href", DOWNLOAD_URL);
  expect(
    within(page).getByText(/The download link expires in/u),
  ).toHaveTextContent("The download link expires in 1d 12h.");

  click(
    queryAllByRoleFast("button", page).find((button) => {
      return button.textContent?.trim() === "Export again";
    }) as HTMLElement,
  );

  await expect(
    screen.findByText("You can export once every 24 hours."),
  ).resolves.toBeInTheDocument();
});
