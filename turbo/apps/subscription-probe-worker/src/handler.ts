import {
  probeCodexResetCreditConsumeRequestSchema,
  probeUsageRequestSchema,
} from "./protocol";

const SECRET_HEX_PATTERN = /^[0-9a-f]{64}$/i;
const CONTAINER_POOL_SIZE = 4;
const UTF8_ENCODER = new TextEncoder();

export interface ProbeHandlerEnv {
  /** 256-bit HKDF subkey derived from SECRETS_ENCRYPTION_KEY (64 hex chars). */
  readonly SUBSCRIPTION_PROBE_SECRET?: string;
}

export interface ContainerFetcher {
  fetch(request: Request): Promise<Response>;
}

async function verifyBearerSecret(
  authorizationHeader: string | null,
  expectedSecret: string | undefined,
): Promise<boolean> {
  if (!expectedSecret || !SECRET_HEX_PATTERN.test(expectedSecret)) {
    return false;
  }
  if (!authorizationHeader || !authorizationHeader.startsWith("Bearer ")) {
    return false;
  }
  const provided = authorizationHeader.slice("Bearer ".length).trim();
  if (!provided) {
    return false;
  }
  const [providedDigest, expectedDigest] = await Promise.all([
    crypto.subtle.digest("SHA-256", UTF8_ENCODER.encode(provided)),
    crypto.subtle.digest("SHA-256", UTF8_ENCODER.encode(expectedSecret)),
  ]);
  const a = new Uint8Array(providedDigest);
  const b = new Uint8Array(expectedDigest);
  if (a.byteLength !== b.byteLength) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.byteLength; i += 1) {
    diff |= (a[i] ?? 0) ^ (b[i] ?? 0);
  }
  return diff === 0;
}

function selectContainerSlot(): string {
  const randomByte = new Uint8Array(1);
  crypto.getRandomValues(randomByte);
  const slot = (randomByte[0] ?? 0) % CONTAINER_POOL_SIZE;
  return `probe-slot-${slot}`;
}

async function parseJsonBody(request: Request): Promise<unknown> {
  try {
    return await request.json();
  } catch {
    return undefined;
  }
}

export async function handleProbeWorkerFetch(
  request: Request,
  env: ProbeHandlerEnv,
  resolveContainer: (slot: string) => ContainerFetcher,
): Promise<Response> {
  const url = new URL(request.url);

  if (request.method === "GET" && url.pathname === "/healthz") {
    return Response.json({ ok: true }, { status: 200 });
  }

  if (request.method !== "POST") {
    return Response.json({ error: "Method not allowed" }, { status: 405 });
  }

  if (
    url.pathname !== "/v1/probe/usage" &&
    url.pathname !== "/v1/probe/codex-reset-credit/consume"
  ) {
    return Response.json({ error: "Not found" }, { status: 404 });
  }

  const authorized = await verifyBearerSecret(
    request.headers.get("authorization"),
    env.SUBSCRIPTION_PROBE_SECRET,
  );
  if (!authorized) {
    return Response.json({ error: "Unauthorized" }, { status: 401 });
  }

  const rawBody = await parseJsonBody(request);
  if (rawBody === undefined) {
    return Response.json({ error: "Invalid JSON body" }, { status: 400 });
  }

  const validated =
    url.pathname === "/v1/probe/usage"
      ? probeUsageRequestSchema.safeParse(rawBody)
      : probeCodexResetCreditConsumeRequestSchema.safeParse(rawBody);

  if (!validated.success) {
    return Response.json({ error: "Invalid request payload" }, { status: 400 });
  }

  const container = resolveContainer(selectContainerSlot());
  const containerRequest = new Request(`http://container${url.pathname}`, {
    method: "POST",
    headers: {
      "content-type": "application/json",
    },
    body: JSON.stringify(validated.data),
  });
  return await container.fetch(containerRequest);
}
