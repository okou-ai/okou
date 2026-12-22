import { HttpResponse } from "msw";
import { expect, test } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { mockNow, now } from "../../../lib/time";
import { createDesktopUpdatePublicApi } from "./helpers/desktop-update-public";

const context = testContext();
const desktop = createDesktopUpdatePublicApi(context);

test("desktop-updates-13-serves-a-recent-release-while-the-release-host-is-down-001 serves the last release for 30 minutes, then reports the outage", async () => {
  context.mocks.signalTimers.delay.mockResolvedValue(undefined);
  const start = now();
  mockNow(start);
  desktop.serveManifestResponses([
    () => {
      return HttpResponse.json(
        desktop.stableManifest("0.52.0", {
          "0.52.0": desktop.darwinArm64Release(
            "0.52.0",
            desktop.okouZipUrl("0.52.0"),
          ),
        }),
      );
    },
    () => {
      return new HttpResponse(null, { status: 503 });
    },
  ]);

  const published = await desktop.appcastRequest();
  mockNow(start + 10 * 60_000);
  const duringOutage = await desktop.appcastRequest();
  mockNow(start + 31 * 60_000);
  const afterStaleWindow = await desktop.appcastRequest();

  expect(published.status).toBe(200);
  expect(duringOutage.status).toBe(200);
  await expect(duringOutage.text()).resolves.toContain(
    "<sparkle:version>0.52.0</sparkle:version>",
  );
  expect(afterStaleWindow.status).toBe(503);
});
