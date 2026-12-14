import { expect, test, vi } from "vitest";
import { screen } from "@testing-library/react";
import { acquisitionEventsContract } from "@okouai/api-contracts/contracts/acquisition-events";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";

// Capture delivery at the analytics SDK boundary, before background batching.
const { ingest } = vi.hoisted(() => {
  return {
    ingest:
      vi.fn<(_dataset: string, records: readonly { name: string }[]) => void>(),
  };
});
vi.mock("@axiomhq/js", () => {
  return {
    Axiom: class {
      ingest = ingest;
      flush() {
        return Promise.resolve();
      }
    },
  };
});

const context = testContext();
test("onboarding-start-005 the staging onboarding page reports its start to the staging acquisition endpoint", async () => {
  const start = createDeferredPromise<string>(context.signal);
  context.mocks.api(
    acquisitionEventsContract.record,
    ({ body, request, respond }) => {
      if (body.tag === "onboarding-start" && !start.settled()) {
        start.resolve(request.url);
      }
      return respond(204);
    },
  );
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  await setupPage({
    context,
    host: "staging-app.omby.ai",
    path: "/onboarding",
  });
  await screen.findByRole("heading", { name: "What kind of work do you do?" });
  await expect(start.promise).resolves.toBe(
    "https://staging-www.omby.ai/api/events",
  );
});

test("onboarding-start-004 an onboarded member reaches the composer without an acquisition telemetry event", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: false,
    onboardingComplete: true,
  });
  await setupPage({
    context,
    path: "/onboarding",
    host: "app.okou.ai",
    env: { VITE_AXIOM_CLIENT_TELEMETRY_TOKEN: "local-onboarding-telemetry" },
  });
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.toBeVisible();
  const records = ingest.mock.calls.flatMap(([, batch]) => {
    return batch;
  });
  expect(records).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({
        "attributes.http.route": "/api/onboarding/status",
      }),
    ]),
  );
  expect(
    records.some((record) => {
      return record.name === "acquisition.event.send";
    }),
  ).toBeFalsy();
});

test("onboarding-start-001 The industry choice stays interactive while the acquisition endpoint holds the authenticated start", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  const release = context.mocks.deferred<void>();
  const arrival = context.mocks.deferred<{
    url: string;
    token: string | null;
    id: string;
    live: AbortSignal;
    started: unknown[];
  }>();
  context.mocks.api(
    acquisitionEventsContract.record,
    async ({ request, body, respond }) => {
      if (body.tag === "onboarding-start") {
        if (!arrival.settled()) {
          arrival.resolve({
            url: request.url,
            token: request.headers.get("Authorization"),
            id: body.eventId,
            live: request.signal,
            started: ingest.mock.calls
              .flatMap(([, batch]) => {
                return batch;
              })
              .filter((r) => {
                return r.name === "acquisition.event.send";
              }),
          });
        }
        await release.promise;
      }
      return respond(204);
    },
  );
  await setupPage({
    context,
    path: "/onboarding",
    host: "app.okou.ai",
    env: { VITE_AXIOM_CLIENT_TELEMETRY_TOKEN: "local-onboarding-telemetry" },
  });
  const event = await arrival.promise;
  expect(event.url).toBe("https://www.okou.ai/api/events");
  expect(event.token).toBe("Bearer test-token");
  expect(event.id).toMatch(
    /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/iu,
  );
  const start = event.started.find((value) => {
    return (
      value &&
      typeof value === "object" &&
      "name" in value &&
      value.name === "acquisition.event.send"
    );
  });
  expect(start).toMatchObject({
    "attributes.custom": {
      "okou.client.outcome": "started",
      "okou.acquisition.event.tag": "onboarding-start",
      "okou.acquisition.event.user_id": "test-user-123",
      "okou.acquisition.event.org_id": "org_default",
    },
  });
  expect(start).not.toHaveProperty(["status.code"]);
  await screen.findByRole("heading", {
    name: "What kind of work do you do?",
  });
  const choice = await screen.findByRole("radio", { name: /marketing/i });
  click(choice);
  expect(choice).toBeChecked();
  expect(event.live.aborted).toBeFalsy();
});
