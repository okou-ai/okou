import {
  isObject,
  previewHeaders,
  requestJson,
  RunnerApiError,
} from "./api-response";

export interface CliTokenOptions {
  readonly apiUrl: string;
  readonly clerkSessionToken: string;
  readonly vercelAutomationBypassSecret?: string;
}

export async function issueCliToken(options: CliTokenOptions): Promise<string> {
  const commonHeaders = previewHeaders(options.vercelAutomationBypassSecret);

  const device = await postJson(
    "create CLI device authorization",
    new URL("/api/cli/auth/device", options.apiUrl),
    commonHeaders,
    {},
  );
  const deviceCode = readStringProperty(
    device,
    "device_code",
    "CLI device authorization",
  );

  const approveHeaders = new Headers(commonHeaders);
  approveHeaders.set("Authorization", `Bearer ${options.clerkSessionToken}`);
  await postJson(
    "approve CLI device authorization",
    new URL("/api/cli/auth/approve", options.apiUrl),
    approveHeaders,
    { device_code: deviceCode },
  );

  const credential = await postJson(
    "exchange CLI device authorization",
    new URL("/api/cli/auth/token", options.apiUrl),
    commonHeaders,
    { device_code: deviceCode },
  );
  return readStringProperty(credential, "access_token", "CLI token exchange");
}

async function postJson(
  operation: string,
  url: URL,
  headers: Headers,
  body: object,
): Promise<unknown> {
  return await requestJson(operation, url, {
    method: "POST",
    headers,
    body: JSON.stringify(body),
  });
}

function readStringProperty(
  value: unknown,
  property: string,
  operation: string,
): string {
  if (!isObject(value)) {
    throw new RunnerApiError(`${operation} returned no ${property}`);
  }
  const propertyValue = value[property];
  if (typeof propertyValue !== "string" || propertyValue.length === 0) {
    throw new RunnerApiError(`${operation} returned no ${property}`);
  }
  return propertyValue;
}
