import { randomBytes } from "node:crypto";

import { HttpResponse, http } from "msw";
import { onTestFinished } from "vitest";
import { literal, object, string } from "zod";

import { stubTestAwsKmsEnvironment } from "../../../../__tests__/env-stub";
import { mockOptionalEnv } from "../../../../lib/env";
import {
  getSecretKmsClient,
  setSecretKmsClientForTests,
} from "../../../../lib/secret-kms-client";
import { handlers as defaultHandlers } from "../../../../mocks/handlers/index";
import { server } from "../../../../mocks/server";

const KEY_ID =
  "arn:aws:kms:us-west-2:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
const encryptionContext = object({
  purpose: literal("vm0-stored-secret"),
}).strict();
const generateRequest = object({
  KeyId: literal("alias/okou-secrets-test"),
  KeySpec: literal("AES_256"),
  EncryptionContext: encryptionContext,
}).strict();
const decryptRequest = object({
  KeyId: literal(KEY_ID),
  CiphertextBlob: string().min(1),
  EncryptionContext: encryptionContext,
}).strict();

function kmsResponse(body: Record<string, string>, status = 200) {
  return HttpResponse.json(body, {
    status,
    headers: { "content-type": "application/x-amz-json-1.1" },
  });
}

function registerSecretKmsHttp(configSource: "process" | "application"): void {
  const previousClient = getSecretKmsClient();
  const previousHandlers = server.listHandlers();
  const restoreEnvironment = stubTestAwsKmsEnvironment(configSource);
  // The SDK-chain case has no application credentials; only the SDK observes
  // stubbed process input. Application env itself is fixed at module load.
  mockOptionalEnv(
    "AWS_REGION",
    configSource === "application" ? "us-west-2" : undefined,
  );
  mockOptionalEnv(
    "AWS_ACCESS_KEY_ID",
    configSource === "application" ? "kms-http-test-access-key" : undefined,
  );
  mockOptionalEnv(
    "AWS_SECRET_ACCESS_KEY",
    configSource === "application" ? "kms-http-test-secret-key" : undefined,
  );
  mockOptionalEnv("AWS_SESSION_TOKEN", undefined);
  const dataKeys = new Map<string, string>();
  onTestFinished(() => {
    // The live snapshot also includes this case's Clerk handlers.
    server.resetHandlers(...defaultHandlers);
    setSecretKmsClientForTests(previousClient);
    restoreEnvironment();
    dataKeys.clear();
  });
  setSecretKmsClientForTests(undefined);
  // afterEach drops runtime overrides before run owners cancel their runs.
  // Keep this handler and its data keys in the reset list until they finish.
  server.resetHandlers(
    http.post("https://kms.us-west-2.amazonaws.com/", async ({ request }) => {
      const authorization = request.headers.get("authorization") ?? "";
      if (
        request.headers.get("content-type") !== "application/x-amz-json-1.1" ||
        !authorization.startsWith(
          "AWS4-HMAC-SHA256 Credential=kms-http-test-access-key/",
        ) ||
        !authorization.includes("/us-west-2/kms/aws4_request,")
      ) {
        return kmsResponse({ __type: "InvalidSignatureException" }, 400);
      }
      const body: unknown = await request.json();
      const target = request.headers.get("x-amz-target");
      if (target === "TrentService.GenerateDataKey") {
        if (!generateRequest.safeParse(body).success) {
          return kmsResponse({ __type: "ValidationException" }, 400);
        }
        const plaintext = randomBytes(32).toString("base64");
        const ciphertext = randomBytes(48).toString("base64");
        dataKeys.set(ciphertext, plaintext);
        return kmsResponse({
          KeyId: KEY_ID,
          Plaintext: plaintext,
          CiphertextBlob: ciphertext,
        });
      }
      if (target === "TrentService.Decrypt") {
        const parsed = decryptRequest.safeParse(body);
        if (!parsed.success) {
          return kmsResponse({ __type: "ValidationException" }, 400);
        }
        const plaintext = dataKeys.get(parsed.data.CiphertextBlob);
        if (!plaintext) {
          return kmsResponse({ __type: "InvalidCiphertextException" }, 400);
        }
        return kmsResponse({
          KeyId: KEY_ID,
          Plaintext: plaintext,
          EncryptionAlgorithm: "SYMMETRIC_DEFAULT",
        });
      }
      return kmsResponse({ __type: "UnknownOperationException" }, 400);
    }),
    ...previousHandlers,
  );
}

/** Register before the actor so its requests and teardown retain this boundary. */
export function mockSecretKmsHttp(): void {
  registerSecretKmsHttp("process");
}

export function mockSecretKmsApplicationEnvHttp(): void {
  registerSecretKmsHttp("application");
}
