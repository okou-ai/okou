import { integrationsSlackUploadInitContract } from "@okouai/api-contracts/contracts/integrations";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { integrationsSlackUploadInitRoutes } from "../integrations-slack-upload-init";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";

const context = testContext();
const slack = createPublicSlackOrgApi(context);
const credentials = createRunExecutionCredentials(context, {
  plan: "limited-free",
  preferences: false,
});
const upload = setupApp({ context, routes: integrationsSlackUploadInitRoutes })(
  integrationsSlackUploadInitContract,
);

async function runHeaders(actor: ApiTestUser) {
  const { token } = await credentials.forActor(actor);
  context.mocks.slack.createClient.mockClear();
  context.mocks.slack.files.getUploadURLExternal.mockClear();
  return { authorization: `Bearer ${token}` };
}

async function allocate(
  actor: ApiTestUser,
  botToken: string,
  filename: string,
  length: number,
  fileId: string,
) {
  const headers = await runHeaders(actor);
  const uploadUrl = `https://files.slack.com/upload/v1/${fileId}`;
  const provider = context.mocks.slack.files.getUploadURLExternal;
  provider.mockResolvedValueOnce({
    ok: true,
    upload_url: uploadUrl,
    file_id: fileId,
  });
  const result = await accept(
    upload.init({ headers, body: { filename, length } }),
    [200],
  );
  expect(result.body).toStrictEqual({ uploadUrl, fileId });
  expect(
    new Set(
      context.mocks.slack.createClient.mock.calls.map(([token]) => {
        return token;
      }),
    ),
  ).toStrictEqual(new Set([botToken]));
  expect(provider.mock.calls).toStrictEqual([[{ filename, length }]]);
  return result.body;
}

test(
  "integrations-slack-upload-init-005 returns the connected workspace provider upload allocation",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const installed = await slack.installOrg({ withConnection: true });
    const result = await allocate(
      installed.actor,
      installed.botToken,
      "quarterly.csv",
      4096,
      "F-mock-file",
    );
    expect(result).toStrictEqual({
      uploadUrl: "https://files.slack.com/upload/v1/F-mock-file",
      fileId: "F-mock-file",
    });
  },
);

test(
  "integrations-slack-upload-init-004 denies an installed workspace's unconnected member",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const installed = await slack.installOrg();
    const headers = await runHeaders(installed.actor);
    const result = await accept(
      upload.init({ headers, body: { filename: "private.txt", length: 42 } }),
      [404],
    );
    expect(result.body.error.code).toBe("NOT_FOUND");
    expect(
      context.mocks.slack.files.getUploadURLExternal,
    ).not.toHaveBeenCalled();
  },
);

test(
  "integrations-slack-upload-init-006 denies canonical files beyond Slack's upload limit",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const installed = await slack.installOrg({ withConnection: true });
    const headers = await runHeaders(installed.actor);
    const denied = await accept(
      upload.init({
        headers,
        body: {
          filename: "legacy-archive.zip",
          length: 100 * 1024 * 1024 + 1,
          canonical: {
            contentType: "application/zip",
            checksumSha256: "f".repeat(64),
            channel: "C_LEGACY_DIRECT",
          },
        },
      }),
      [400],
    );
    expect(denied.body.error).toStrictEqual({
      code: "BAD_REQUEST",
      message: "File too large (max 100 MB)",
    });
    expect(
      context.mocks.slack.files.getUploadURLExternal,
    ).not.toHaveBeenCalled();
  },
);
