import {
  computerUseHostsContract,
  computerUseHostSchema,
  type ComputerUseHost,
} from "@okouai/api-contracts/contracts/computer-use";

import { now } from "../../../lib/time.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

export const deviceId = "b0000000-0000-4000-8000-000000000001";
export const runId = "c0000000-0000-4000-8000-000000000001";

export function createRemoteDeviceApprovalHelpers(context: TestContext) {
  function mockResourceHost() {
    const date = new Date(now()).toISOString();
    const host = computerUseHostSchema.parse({
      id: deviceId,
      displayName: "Build Mac",
      status: "online",
      lastSeenAt: date,
      createdAt: date,
      appVersion: "1.9.1",
      osVersion: "macOS 15",
      supportedCapabilities: [],
      permissions: { accessibility: true, screenRecording: true },
    });
    let current: ComputerUseHost = host;
    context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
      return params.hostId === current.id
        ? respond(200, current)
        : respond(404, {
            error: {
              code: "NOT_FOUND",
              message: "Computer-use host not found",
            },
          });
    });
    return () => {
      current = { ...host, status: "offline" };
      context.mocks.ably.trigger("computerUseHostsChanged");
    };
  }

  return { mockResourceHost };
}
