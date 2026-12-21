import { command, computed } from "ccstate";
import { parse, serialize } from "hono/utils/cookie";
import { number, object, string, uuid } from "zod";
import {
  CLIENT_SESSION_ID_HEADER,
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_IOS,
  CLIENT_VERSION_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { iosBuildIdentitySchema } from "@okouai/api-contracts/contracts/ios-client-compatibility";
import type { DraftSnapshot } from "@okouai/api-contracts/validators/chat-threads";
import { compareAppVersions } from "../../lib/app-version";
import { signJsonToken, verifyJsonToken } from "../../lib/signed-token";
import { now } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { cookie$, request$, setResHeader$ } from "../context/hono";

// Old iOS -> API. Before 0.111.0 the composer reads before every PATCH but
// cannot echo sync. Remove this bridge and its tests when both enforced iOS
// floors exclude these builds and the submitted build supports PUT.
const cookieName = "__Secure-okou-ios-draft";
const maxAgeSeconds = 120;
const sessionIdSchema = uuid();
const receiptSchema = object({
  signature: string().length(64),
  expiresAt: number().int(),
});

const legacySession$ = computed((get) => {
  const request = get(request$);
  if (
    request.header(CLIENT_TYPE_HEADER) !== CLIENT_TYPE_IOS ||
    get(organizationAuthContext$).tokenType !== "session"
  ) {
    return;
  }
  const version = iosBuildIdentitySchema.shape.version.safeParse(
    request.header(CLIENT_VERSION_HEADER),
  );
  if (
    !version.success ||
    (compareAppVersions(version.data, "0.111.0") ?? 0) >= 0
  ) {
    return;
  }
  const session = sessionIdSchema.safeParse(
    request.header(CLIENT_SESSION_ID_HEADER),
  );
  if (session.success) {
    return { domainPrefix: `ios-draft-read:${session.data}:` };
  }
});

// The snapshot signature already binds the user, workspace, thread, epoch,
// revision and document. URLSession returns the receipt on the same path.
export const rememberIosDraft$ = command(
  ({ get, set }, snapshot: DraftSnapshot) => {
    const session = get(legacySession$);
    if (!session) {
      return;
    }
    const value = signJsonToken(
      {
        signature: snapshot.signature,
        expiresAt: now() + maxAgeSeconds * 1000,
      },
      session,
    );
    set(setResHeader$, "Cache-Control", "private, no-store");
    set(
      setResHeader$,
      "Set-Cookie",
      serialize(cookieName, value, {
        path: get(request$).path,
        maxAge: maxAgeSeconds,
        secure: true,
        httpOnly: true,
        sameSite: "Lax",
      }),
      { append: true },
    );
  },
);

export const iosDraftReadSignature$ = computed((get) => {
  const session = get(legacySession$);
  const cookies = get(cookie$);
  if (!session || !cookies) {
    return;
  }
  const value = parse(cookies, cookieName)[cookieName];
  if (!value) {
    return;
  }
  const receipt = verifyJsonToken(value, receiptSchema, session);
  if (receipt && receipt.expiresAt > now()) {
    return receipt.signature;
  }
});
