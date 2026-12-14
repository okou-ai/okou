import { createHmac, timingSafeEqual } from "node:crypto";
import { command } from "ccstate";
import { marketingHandoffsContract } from "@okouai/api-contracts/contracts/marketing-handoffs";
import {
  badRequestMessage,
  notConfigured,
  notFound,
  resourceUnavailable,
} from "../../lib/error";
import { env } from "../../lib/env";
import { now } from "../../lib/time";
import { requiredAuthContext$ } from "../auth/auth-context";
import { request$, setResHeader$, authorization$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import {
  canReadMarketingContent$,
  claimMarketingManifest$,
  importMarketingFiles$,
  marketingHandoffBucket,
  readMarketingManifest$,
} from "../services/marketing-handoff.service";
import type { RouteEntry } from "../route-entry";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";

const SESSION_COOKIE = "__Host-okou-marketing-handoff";
const SESSION_TTL_SECONDS = 7 * 24 * 60 * 60;

function signSession(value: string): string {
  return createHmac("sha256", Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex"))
    .update(`marketing-handoff-session-v1:${value}`)
    .digest("hex");
}

function equalSecret(left: string, right: string): boolean {
  const a = Buffer.from(left);
  const b = Buffer.from(right);
  return a.length === b.length && timingSafeEqual(a, b);
}

function anonymousSession(cookie: string | undefined): {
  subject: string;
} | null {
  const token = cookie
    ?.split(";")
    .map((part) => {
      return part.trim();
    })
    .find((part) => {
      return part.startsWith(`${SESSION_COOKIE}=`);
    })
    ?.slice(SESSION_COOKIE.length + 1);
  if (!token || token.length > 512) {
    return null;
  }
  const match =
    /^([a-f0-9]{64})\.([0-9]{10,13})\.([A-Za-z0-9_-]{0,100})\.([A-Za-z0-9_-]{0,100})\.([a-f0-9]{64})$/u.exec(
      token,
    );
  if (!match) {
    return null;
  }
  const [, id, expiry, userId, orgId, signature] = match;
  if (!id || !expiry || !signature) {
    return null;
  }
  const expiresAt = Number(expiry);
  const payload = `${id}.${expiry}.${userId}.${orgId}`;
  if (
    expiresAt <= now() ||
    expiresAt > now() + SESSION_TTL_SECONDS * 1000 ||
    !equalSecret(signSession(payload), signature)
  ) {
    return null;
  }
  return {
    subject: `session:${id}`,
  };
}

function trustedOrigin(origin: string | undefined): boolean {
  if (!origin) {
    return false;
  }
  if (origin === new URL(env("APP_URL")).origin) {
    return true;
  }
  if (env("ENV") === "production" || !URL.canParse(origin)) {
    return false;
  }
  const url = new URL(origin);
  return (
    url.protocol === "https:" &&
    /^(?:(?:pr-[0-9]+|staging)-(?:www|app)\.(?:omby\.ai|vm6\.ai)|(?:pr-[0-9]+|staging)-app-okou-app-preview\.vm0\.workers\.dev|www\.vm7\.ai:8443)$/u.test(
      url.host,
    )
  );
}

const handoffContext$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const request = get(request$);
  if (!trustedOrigin(request.header("origin"))) {
    return resourceUnavailable("Marketing handoff origin is not allowed");
  }
  let userId: string | undefined;
  let orgId: string | undefined;
  if (get(authorization$)) {
    const auth = await set(requiredAuthContext$, {}, signal);
    if ("status" in auth) {
      return auth;
    }
    if (auth.tokenType !== "session") {
      return resourceUnavailable("A browser session is required");
    }
    userId = auth.userId;
    orgId = auth.orgId;
  }
  const anonymous = anonymousSession(request.header("cookie"));
  const bucket = marketingHandoffBucket();
  if (
    !bucket ||
    !env("R2_MARKETING_HANDOFF_ACCESS_KEY_ID") ||
    !env("R2_MARKETING_HANDOFF_SECRET_ACCESS_KEY")
  ) {
    return notConfigured("Marketing handoff storage is not configured");
  }
  const sessionSubject = anonymous?.subject ?? null;
  const subject = userId ? `user:${userId}` : sessionSubject;
  return {
    bucket,
    userId,
    orgId,
    sessionSubject,
    subjects: [
      ...new Set(
        [subject, sessionSubject].filter((value): value is string => {
          return value !== null;
        }),
      ),
    ],
  };
});

const authorizedManifest$ = command(
  async ({ set }, hash: string, signal: AbortSignal) => {
    const context = await set(handoffContext$, signal);
    if ("status" in context) {
      return context;
    }
    if (!context.userId) {
      return resourceUnavailable("Sign in to receive this content");
    }
    const stored = await set(
      readMarketingManifest$,
      { bucket: context.bucket, hash },
      signal,
    );
    if (!stored) {
      return notFound("Content not found");
    }
    const { hash: resourceHash, manifest } = stored;
    if (
      !(await set(
        canReadMarketingContent$,
        { resourceType: "manifest", resourceHash, subjects: context.subjects },
        signal,
      ))
    ) {
      return notFound("Content not found");
    }
    const claimed = await set(
      claimMarketingManifest$,
      {
        hash: resourceHash,
        userId: context.userId,
        sessionSubject: context.sessionSubject,
        manifest,
      },
      signal,
    );
    if (!claimed) {
      return notFound("Content not found");
    }
    return { ...context, userId: context.userId, manifest, hash: resourceHash };
  },
);

const resolve$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(marketingHandoffsContract.resolve));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { hash } = get(pathParamsOf(marketingHandoffsContract.resolve));
  const result = await set(authorizedManifest$, hash, signal);
  return "status" in result
    ? result
    : { status: 200 as const, body: result.manifest };
});

const import$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(marketingHandoffsContract.import));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { hash } = get(pathParamsOf(marketingHandoffsContract.import));
  const result = await set(authorizedManifest$, hash, signal);
  if ("status" in result) {
    return result;
  }
  if (!result.orgId) {
    return resourceUnavailable("Choose a workspace before importing files");
  }
  const suspended = await set(rejectSuspendedOrg$, result.orgId, signal);
  if (suspended) {
    return suspended;
  }
  const indices = body.data.indices;
  if (
    indices?.some((index) => {
      return index >= result.manifest.files.length;
    })
  ) {
    return badRequestMessage("Invalid file selection");
  }
  const selected = result.manifest.files
    .map((file, index) => {
      return { file, index, key: `files/${file.hash}` };
    })
    .filter(({ index }) => {
      return !indices || indices.includes(index);
    });
  const files = await set(
    importMarketingFiles$,
    {
      ...result,
      orgId: result.orgId,
      intentId: body.data.intentId,
      files: selected,
    },
    signal,
  );
  return { status: 200 as const, body: { files } };
});

const manifestPolicy: Readonly<{ maxBytes: number; tooLargeMessage: string }> =
  {
    maxBytes: 128 * 1024,
    tooLargeMessage: "Handoff manifest is too large",
  };
export const marketingHandoffsRoutes: readonly RouteEntry[] = [
  {
    route: marketingHandoffsContract.resolve,
    handler: resolve$,
    requestBodyPolicy: manifestPolicy,
  },
  {
    route: marketingHandoffsContract.import,
    handler: import$,
    requestBodyPolicy: manifestPolicy,
  },
];
