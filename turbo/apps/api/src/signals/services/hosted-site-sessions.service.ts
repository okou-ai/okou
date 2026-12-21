import { resolveHostedCustomDomain$ } from "./hosted-site-domains.service";
import { createHash, randomBytes } from "node:crypto";
import { command } from "ccstate";
import { and, eq, gt } from "drizzle-orm";
import { hostedSiteBrowserSessions } from "@okouai/db/schema/hosted-site-browser-session";
import {
  HOSTED_SITE_AUTH_CALLBACK_PATH,
  hostedSiteSessionTokenSchema,
} from "@okouai/api-contracts/contracts/hosted-site-access";
import { env } from "../../lib/env";
import { hostedLinkOrigin } from "../../lib/link-layout";
import { nowDate } from "../../lib/time";
import { request$ } from "../context/hono";
import { db$, writeDb$ } from "../external/db";
import {
  authenticateClerkSession,
  clerk$,
  isClerkResourceNotFound,
} from "../external/clerk";
import { settle } from "../utils";
import {
  checkHostedSiteAccess$,
  readHostedSitePolicy$,
} from "./hosted-site-access.service";
import { hostedSiteSessionOrigin$ } from "./hosted-site-session-origin.service";

const CODE_LIFETIME_MS = 2 * 60 * 1000;
const SESSION_LIFETIME_MS = 7 * 24 * 60 * 60 * 1000;

function hash(value: string) {
  return createHash("sha256").update(value).digest("hex");
}

function supportedOrigin(origin: string) {
  const url = new URL(origin);
  const sample = new URL(hostedLinkOrigin("current", "site"));
  const suffix = sample.hostname.slice("site".length);
  const label = url.hostname.endsWith(suffix)
    ? url.hostname.slice(0, -suffix.length)
    : "";
  return (
    url.origin === origin &&
    url.protocol === sample.protocol &&
    url.port === sample.port &&
    /^[a-z0-9][a-z0-9-]*$/u.test(label)
  );
}

const liveSession$ = command(
  async (
    { get },
    identity: { readonly userId: string; readonly clerkSessionId: string },
    signal: AbortSignal,
  ) => {
    const read = await settle(
      get(clerk$).sessions.getSession(
        identity.clerkSessionId,
        undefined,
        signal,
      ),
      signal,
    );
    if (!read.ok) {
      if (isClerkResourceNotFound(read.error)) {
        return null;
      }
      throw read.error;
    }
    // A live session also names the App workspace its user currently has open.
    return read.value.id === identity.clerkSessionId &&
      read.value.userId === identity.userId &&
      read.value.status === "active" &&
      read.value.expireAt > nowDate().getTime()
      ? { orgId: read.value.lastActiveOrganizationId ?? null }
      : null;
  },
);

const resolveSessionOrigin$ = command(
  async (
    { set },
    args: { readonly siteId: string; readonly origin: string },
    signal: AbortSignal,
  ): Promise<{ readonly customDomainRevision: string | null } | null> => {
    if (supportedOrigin(args.origin)) {
      return { customDomainRevision: null };
    }
    const url = new URL(args.origin);
    if (
      url.origin !== args.origin ||
      args.origin !== `https://${url.hostname}`
    ) {
      return null;
    }
    const binding = await set(resolveHostedCustomDomain$, url.hostname, signal);
    return binding?.siteId === args.siteId
      ? { customDomainRevision: binding.revision }
      : null;
  },
);

export const authorizeHostedSiteSession$ = command(
  async (
    { get, set },
    args: {
      readonly siteId: string;
      readonly origin: string;
      readonly codeChallenge: string;
      readonly state: string;
    },
    signal: AbortSignal,
  ) => {
    const resolvedOrigin = await set(resolveSessionOrigin$, args, signal);
    if (!resolvedOrigin) {
      return { status: "denied" as const };
    }
    const policy = await set(readHostedSitePolicy$, args.siteId, signal);
    if (!policy || policy.site.linkLayoutSegment !== "okou") {
      return { status: "denied" as const };
    }
    const suffix = new URL(hostedLinkOrigin("current", "site")).hostname.slice(
      4,
    );
    if (
      resolvedOrigin.customDomainRevision === null &&
      !(await set(
        hostedSiteSessionOrigin$,
        {
          siteId: args.siteId,
          publicSlug: policy.site.publicSlug,
          label: new URL(args.origin).hostname.slice(0, -suffix.length),
        },
        signal,
      ))
    ) {
      return { status: "denied" as const };
    }
    const request = get(request$).raw;
    const authorization = request.headers.get("Authorization");
    // The bridge accepts only a real session issued to the trusted App. Run
    // tokens, caller-supplied identities and hosted-origin Clerk JWTs cannot mint sessions.
    const auth = await authenticateClerkSession(
      new Request(request.url, {
        headers: authorization ? { Authorization: authorization } : {},
        signal,
      }),
      { authorizedParties: [new URL(env("APP_URL")).origin] },
    );
    signal.throwIfAborted();
    const identity = auth.identity;
    if (
      !identity?.sessionId ||
      !(await set(
        liveSession$,
        { userId: identity.userId, clerkSessionId: identity.sessionId },
        signal,
      ))
    ) {
      return { status: "unauthenticated" as const };
    }
    const access = await set(
      checkHostedSiteAccess$,
      { siteId: args.siteId, userId: identity.userId },
      signal,
    );
    if (!access.allowed) {
      return { status: "denied" as const };
    }
    const code = randomBytes(32).toString("hex");
    await set(writeDb$)
      .insert(hostedSiteBrowserSessions)
      .values({
        siteId: args.siteId,
        origin: args.origin,
        customDomainRevision: resolvedOrigin.customDomainRevision,
        userId: identity.userId,
        clerkSessionId: identity.sessionId,
        codeHash: hash(code),
        codeChallenge: args.codeChallenge,
        expiresAt: new Date(nowDate().getTime() + CODE_LIFETIME_MS),
      });
    signal.throwIfAborted();
    const callback = new URL(HOSTED_SITE_AUTH_CALLBACK_PATH, args.origin);
    callback.searchParams.set("code", code);
    callback.searchParams.set("state", args.state);
    return { status: "ok" as const, callbackUrl: callback.href };
  },
);

export const exchangeHostedSiteSession$ = command(
  async (
    { get, set },
    args: {
      readonly siteId: string;
      readonly origin: string;
      readonly code: string;
      readonly codeVerifier: string;
    },
    signal: AbortSignal,
  ) => {
    const resolvedOrigin = await set(resolveSessionOrigin$, args, signal);
    if (!resolvedOrigin) {
      return null;
    }
    const condition = and(
      eq(hostedSiteBrowserSessions.siteId, args.siteId),
      eq(hostedSiteBrowserSessions.origin, args.origin),
      eq(hostedSiteBrowserSessions.codeHash, hash(args.code)),
      eq(
        hostedSiteBrowserSessions.codeChallenge,
        createHash("sha256").update(args.codeVerifier).digest("base64url"),
      ),
      gt(hostedSiteBrowserSessions.expiresAt, nowDate()),
    );
    const [pending] = await get(db$)
      .select()
      .from(hostedSiteBrowserSessions)
      .where(condition)
      .limit(1);
    signal.throwIfAborted();
    if (
      !pending ||
      pending.customDomainRevision !== resolvedOrigin.customDomainRevision ||
      !(await set(liveSession$, pending, signal))
    ) {
      return null;
    }
    const sessionToken = `okou_site_${randomBytes(32).toString("hex")}`;
    const expiresAt = new Date(nowDate().getTime() + SESSION_LIFETIME_MS);
    // One atomic transition consumes the code; concurrent or replayed exchanges lose.
    const session = await set(writeDb$)
      .update(hostedSiteBrowserSessions)
      .set({
        codeHash: null,
        codeChallenge: null,
        tokenHash: hash(sessionToken),
        expiresAt,
      })
      .where(
        and(condition, gt(hostedSiteBrowserSessions.expiresAt, nowDate())),
      );
    signal.throwIfAborted();
    return session.rowCount
      ? { sessionToken, expiresAt: expiresAt.toISOString() }
      : null;
  },
);

export interface HostedSiteViewer {
  readonly userId: string;
  /** The workspace the viewer's App session currently has open. */
  readonly orgId: string | null;
}

export interface HostedSiteSession extends HostedSiteViewer {
  readonly siteId: string;
}

function bearerSiteSessionToken(authorization: string | undefined) {
  const token = hostedSiteSessionTokenSchema.safeParse(
    authorization?.startsWith("Bearer ") ? authorization.slice(7) : null,
  );
  return token.success ? token.data : undefined;
}

/** The user behind a verified site browser session. */
export const hostedSiteSessionViewer$ = command(
  async (
    { get, set },
    args: { readonly siteId: string; readonly origin: string },
    signal: AbortSignal,
  ): Promise<HostedSiteViewer | undefined> => {
    const token = bearerSiteSessionToken(get(request$).header("Authorization"));
    if (!token) {
      return undefined;
    }
    const resolvedOrigin = await set(resolveSessionOrigin$, args, signal);
    if (!resolvedOrigin) {
      return undefined;
    }
    const [session] = await get(db$)
      .select()
      .from(hostedSiteBrowserSessions)
      .where(
        and(
          eq(hostedSiteBrowserSessions.siteId, args.siteId),
          eq(hostedSiteBrowserSessions.origin, args.origin),
          eq(hostedSiteBrowserSessions.tokenHash, hash(token)),
          gt(hostedSiteBrowserSessions.expiresAt, nowDate()),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (
      !session ||
      session.customDomainRevision !== resolvedOrigin.customDomainRevision
    ) {
      return undefined;
    }
    const live = await set(liveSession$, session, signal);
    return live && session.expiresAt.getTime() > nowDate().getTime()
      ? { userId: session.userId, orgId: live.orgId }
      : undefined;
  },
);

/** Resolve the verified site browser session bound to an origin without a client-supplied site ID. */
export const hostedSiteSessionByOrigin$ = command(
  async (
    { get, set },
    args: { readonly origin: string },
    signal: AbortSignal,
  ): Promise<HostedSiteSession | undefined> => {
    const token = bearerSiteSessionToken(get(request$).header("Authorization"));
    if (!token) {
      return undefined;
    }
    const [session] = await get(db$)
      .select()
      .from(hostedSiteBrowserSessions)
      .where(
        and(
          eq(hostedSiteBrowserSessions.origin, args.origin),
          eq(hostedSiteBrowserSessions.tokenHash, hash(token)),
          gt(hostedSiteBrowserSessions.expiresAt, nowDate()),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!session) {
      return undefined;
    }
    const resolvedOrigin = await set(
      resolveSessionOrigin$,
      { siteId: session.siteId, origin: args.origin },
      signal,
    );
    if (
      !resolvedOrigin ||
      session.customDomainRevision !== resolvedOrigin.customDomainRevision
    ) {
      return undefined;
    }
    const live = await set(liveSession$, session, signal);
    return live && session.expiresAt.getTime() > nowDate().getTime()
      ? { siteId: session.siteId, userId: session.userId, orgId: live.orgId }
      : undefined;
  },
);
