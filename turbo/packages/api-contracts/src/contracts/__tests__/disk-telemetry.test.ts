import { describe, expect, it } from "vitest";
import {
  CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
  formatRunErrorForExternalSurface,
} from "../errors";
import { knownRunFailureReasonSchema } from "../run-failure-reasons";
import { webhookCompleteContract } from "../webhooks";

describe("bounded disk failure reasons", () => {
  it("recognizes home exhaustion while retaining open receiver tokens and generic display", () => {
    expect(
      knownRunFailureReasonSchema.parse("guest_home_filesystem_full"),
    ).toBe("guest_home_filesystem_full");
    expect(
      formatRunErrorForExternalSurface({
        code: "RUN_FAILED",
        message: "disk full",
        failureReason: "guest_home_filesystem_full",
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    for (const failureReason of [
      "guest_root_filesystem_full",
      "guest_home_filesystem_full",
      "future_disk_reason",
    ]) {
      expect(
        webhookCompleteContract.complete.body.parse({
          runId: "run",
          exitCode: 1,
          failureReason,
        }).failureReason,
      ).toBe(failureReason);
    }
    expect(
      webhookCompleteContract.complete.body.safeParse({
        runId: "run",
        exitCode: 1,
        failureReason: "private/".repeat(100),
      }).success,
    ).toBe(false);
  });
});
