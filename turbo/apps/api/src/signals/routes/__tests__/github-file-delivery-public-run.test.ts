import {
  integrationsGithubUploadCompleteContract,
  integrationsGithubUploadInitContract,
} from "@okouai/api-contracts/contracts/integrations";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { integrationsGithubUploadCompleteRoutes } from "../integrations-github-upload-complete";
import { integrationsGithubUploadInitRoutes } from "../integrations-github-upload-init";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createGithubBddApi } from "./helpers/api-bdd-github";
import { installHostedUploadTransport } from "./helpers/api-bdd-host-files";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();

test(
  "integrations-github-files-005 uploads the Runner's PDF and posts its download link to the issue",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const [installation, run] = await Promise.all([
      owner.run(() => {
        return createGithubBddApi(context).installGithubApp(owner.actor, {
          targetLogin: "okou-ai",
        });
      }),
      owner.sendChatRun(owner.actor, {
        prompt: "Deliver the report to GitHub",
      }),
    ]);
    const input = await owner.executionInput(run.runId);
    const storage = createChatCallbacksApi(context).acceptChatObjectStorage();
    installHostedUploadTransport(context, storage);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(input)}`,
    };
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const prep = await accept(
      setupApp({ context, routes: integrationsGithubUploadInitRoutes })(
        integrationsGithubUploadInitContract,
      ).init({
        headers,
        body: {
          filename: "report.pdf",
          contentType: "application/pdf",
          length: 1234,
        },
      }),
      [200],
    );
    const upload = await fetch(prep.body.uploadUrl, {
      method: "PUT",
      headers: {
        "Content-Type": "application/pdf",
        ...prep.body.uploadHeaders,
      },
      body: new Uint8Array(1234),
    });
    expect(upload.status).toBe(200);
    const delivered: unknown[] = [];
    server.use(
      http.post(
        `https://api.github.com/app/installations/${installation.remoteInstallationId}/access_tokens`,
        () => {
          return HttpResponse.json(
            {
              token: "ghs_test_token",
              expires_at: new Date(now() + 3_600_000).toISOString(),
            },
            { status: 201 },
          );
        },
      ),
      http.post(
        "https://api.github.com/repos/okou-ai/okou/issues/42/comments",
        async ({ request }) => {
          expect(request.headers.get("authorization")).toBe(
            "Bearer ghs_test_token",
          );
          delivered.push(await request.json());
          return HttpResponse.json({ id: 98_765 }, { status: 201 });
        },
      ),
    );
    const result = await accept(
      setupApp({ context, routes: integrationsGithubUploadCompleteRoutes })(
        integrationsGithubUploadCompleteContract,
      ).complete({
        headers,
        body: {
          uploadId: prep.body.uploadId,
          repo: "okou-ai/okou",
          issueNumber: 42,
          caption: "Daily report",
        },
      }),
      [200],
    );
    const url = new URL(prep.body.fileUrl, env("APP_URL")).href;
    expect(delivered).toStrictEqual([
      { body: `Daily report\n\n[report.pdf](${url})` },
    ]);
    expect(result.body).toStrictEqual({
      commentId: "98765",
      repo: "okou-ai/okou",
      issueNumber: 42,
      filename: "report.pdf",
      mimetype: "application/pdf",
      size: 1234,
      url: prep.body.fileUrl,
    });
  },
);
