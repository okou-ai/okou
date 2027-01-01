import { expect, it } from "vitest";
import { iosResponseTransforms } from "../ios";
import { selectClientResponseTransforms } from "../select";

const sampleSummary = {
  id: "11111111-1111-4111-8111-111111111111",
  name: "release-check",
  displayName: "Release Check",
  description: null,
  visibility: "private" as const,
  ownerUserId: "user_1",
  createdAt: "2026-04-01T12:00:00.000Z",
  canManage: true,
  canPublish: true,
  official: null,
  shadowedBy: null,
};

const sampleDetail = {
  ...sampleSummary,
  recap: null,
  createdByUserId: "user_1",
  updatedByUserId: "user_1",
  updatedAt: "2026-04-01T12:00:00.000Z",
  instruction: "Check release notes",
  files: [],
  filesVersion: "empty",
  fileContents: [],
  automations: [],
};

it("injects importSource: null into workflow list responses for iOS clients", () => {
  const selected = selectClientResponseTransforms({
    transforms: iosResponseTransforms,
    client: "iOS",
    version: "0.155.4",
    method: "GET",
    path: "/api/workflows",
    status: 200,
  });
  expect(selected).toHaveLength(1);
  const result = selected.reduce<unknown>(
    (body, entry) => {
      return entry.transform(body);
    },
    [sampleSummary],
  );
  expect(result).toStrictEqual([{ ...sampleSummary, importSource: null }]);
});

it("injects importSource: null into workflow detail responses for iOS clients", () => {
  const selected = selectClientResponseTransforms({
    transforms: iosResponseTransforms,
    client: "iOS",
    version: "0.155.4",
    method: "GET",
    path: "/api/workflows/:workflowId",
    status: 200,
  });
  expect(selected).toHaveLength(1);
  const result = selected.reduce<unknown>((body, entry) => {
    return entry.transform(body);
  }, sampleDetail);
  expect(result).toStrictEqual({ ...sampleDetail, importSource: null });
});
