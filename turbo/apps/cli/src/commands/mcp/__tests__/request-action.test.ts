import { afterEach, beforeEach, expect, test, vi } from "vitest";
import {
  issuedActions,
  actionPath,
  stubChatActions,
} from "../../../test/fixtures/chat-actions";
import { requestActionCommand } from "../request-action";
stubChatActions();
const connectionId = "30000000-1234-4234-a000-000000000456";
beforeEach(() => {
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_TOKEN", "test-token");
});
afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
});
test("returns a review URL for one typed Google request", async () => {
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  const operation = { kind: "groups.list", pageSize: 3 };
  await requestActionCommand.parseAsync([
    "node",
    "request-action",
    "--connection-id",
    connectionId,
    "--input",
    JSON.stringify(operation),
  ]);
  expect(issuedActions).toEqual([
    {
      schemaVersion: 1,
      request: {
        actionType: "google.workspace",
        arguments: { connectionId, operation },
      },
    },
  ]);
  expect(log).toHaveBeenCalledWith("http://localhost:3000" + actionPath);
});
test("shows how to supply a filter without requesting access", async () => {
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  await requestActionCommand.parseAsync([
    "node",
    "request-action",
    "--schema",
    "sheets.values.batchGetByDataFilter",
  ]);
  expect(log).toHaveBeenCalledWith(
    expect.stringContaining("developerMetadataLookup"),
  );
  expect(issuedActions).toHaveLength(0);
});
