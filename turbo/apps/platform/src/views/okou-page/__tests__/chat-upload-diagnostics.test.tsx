// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { findAction } from "./connector-integrations-test-helpers.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { HttpResponse } from "msw";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
const context = testContext();
const filename = "private-recording.mp4",
  size = 5 * 1024 * 1024;
function storage(host = "upload.example.org", abortFails = false) {
  const record = {
    id: crypto.randomUUID(),
    filename,
    contentType: "video/mp4",
    size,
    url: "https://cdn.example.org/video",
  };
  const endpoint = `https://${host}/confidential/private-object?X-Amz-Signature=private-signature`;
  context.mocks.api(uploadsContract.prepare, ({ respond }) => {
    return respond(200, {
      ...record,
      multipart: {
        uploadId: "movie",
        partSize: size,
        parts: [{ partNumber: 1, uploadUrl: endpoint }],
      },
    });
  });
  context.mocks.api(uploadsContract.abortMultipart, ({ body, respond }) => {
    if (abortFails) {
      return respond(500, {
        error: { code: "INTERNAL_ERROR", message: "Abort unavailable" },
      });
    }
    return respond(200, { id: body.id });
  });
  context.mocks.api(uploadsContract.completeMultipart, ({ respond }) => {
    return respond(200, record);
  });
  const telemetry = context.mocks.sentry();
  initSentry();
  return telemetry;
}
async function attach() {
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const input = await screen.findByLabelText("Attach", { selector: "input" });
  await userEvent
    .setup({ delay: null })
    .upload(
      input,
      new File([new Uint8Array(size)], filename, { type: "video/mp4" }),
    );
}
test("chat-upload-diagnostics-002 a video upload can recover on the last attempt after network and HTTP errors", async () => {
  const telemetry = storage("upload.example.org", true);
  const retry = context.mocks.deferred<void>();
  const failures = [
    HttpResponse.error(),
    new HttpResponse(null, { status: 408 }),
    new HttpResponse(null, {
      status: 429,
      headers: {
        "Retry-After": "0",
        "Access-Control-Expose-Headers": "Retry-After",
      },
    }),
    new HttpResponse(null, { status: 503 }),
  ];
  context.mocks.http.put("https://upload.example.org/*", async () => {
    const failure = failures.shift();
    if (failure) {
      return failure;
    }
    await retry.promise;
    return new HttpResponse(null, { status: 200 });
  });
  await attach();
  await expect(
    screen.findByRole("progressbar", { name: "Loading " + filename }),
  ).resolves.toBeVisible();
  retry.resolve();
  const remove = await findAction("button", "Remove " + filename);
  expect(remove).toBeEnabled();
  expect(screen.queryByRole("progressbar")).toBeNull();
  expect(screen.queryByText("Abort unavailable")).toBeNull();
  expect(
    telemetry.reports.filter((r) => {
      return r.type === "exception";
    }),
  ).toStrictEqual([]);
});

test("chat-upload-diagnostics-001 A storage outage leaves the named video failed and reports its terminal part", async () => {
  const telemetry = storage();
  context.mocks.http.put("https://upload.example.org/*", () => {
    return HttpResponse.error();
  });
  await attach();
  await screen.findByText("Failed to upload " + filename + ".");
  await waitFor(() => {
    const exceptions = telemetry.reports
      .filter((report) => {
        return report.type === "exception";
      })
      .filter((report) => {
        return (
          typeof report.error === "object" &&
          report.error !== null &&
          "diagnostics" in report.error
        );
      });
    const errors = exceptions.map((report) => {
      return report.error;
    });
    expect(JSON.stringify(errors)).not.toMatch(
      /private-object|private-signature|private-recording/,
    );
    expect(errors).toContainEqual(
      expect.objectContaining({
        diagnostics: expect.objectContaining({
          file_size: size,
          total_bytes: size,
          part_number: 1,
          part_count: 1,
          attempt: 5,
          restarted: true,
          source_probe: "readable",
          multipart_cleanup: "aborted",
          transfer_stage: expect.stringMatching(
            /^(no_progress_observed|progress_observed|body_sent)$/,
          ),
          request_event: "error",
          response_status: 0,
          target_origin: "other",
          target_protocol: "https",
          network_observation: "no_readable_response",
          upload_completed: expect.any(Boolean),
          with_credentials: false,
        }),
      }),
    );
  });
});

test("chat-upload-diagnostics-003 a storage refusal reports the HTTP status without the signed target", async () => {
  const host = "private-account.r2.cloudflarestorage.com";
  const telemetry = storage(host);
  context.mocks.http.put(`https://${host}/*`, () => {
    return new HttpResponse(null, {
      status: 403,
      headers: {
        "Retry-After": "17",
        "Access-Control-Expose-Headers": "Retry-After",
      },
    });
  });
  await attach();
  await screen.findByText("Failed to upload " + filename + ".");
  await waitFor(() => {
    const exceptions = telemetry.reports.filter((report) => {
      return report.type === "exception";
    });
    expect(exceptions).toContainEqual(
      expect.objectContaining({
        error: expect.objectContaining({
          diagnostics: expect.objectContaining({
            attempt: 1,
            restarted: false,
            transfer_stage: "response_readable",
            request_event: "load",
            response_status: 403,
            retry_after_ms: 17_000,
            target_origin: "cloudflare_r2",
            network_observation: "http_response",
          }),
        }),
      }),
    );
    for (const report of exceptions) {
      expect(JSON.stringify(report.error)).not.toMatch(
        /private-account|private-object|private-signature|private-recording/,
      );
    }
  });
});
