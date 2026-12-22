import { christmasContract as api } from "@okouai/api-contracts/contracts/christmas";
import { command } from "ccstate";
import { christmasEnabled$ } from "../services/christmas-campaign.service";
import { conflict } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  claimChristmas,
  readChristmas,
  reserveChristmas,
} from "../services/christmas-2026";

const status$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const enabled = await get(christmasEnabled$);
  signal.throwIfAborted();
  const body = enabled
    ? await readChristmas(set(writeDb$), get(organizationAuthContext$))
    : {
        active: false,
        bonus: false,
        offer: "closed" as const,
        completed: [],
        claims: [],
      };
  signal.throwIfAborted();
  return { status: 200 as const, body };
});
const launchBody$ = bodyResultOf(api.reserve);
const reserve$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(launchBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const enabled = await get(christmasEnabled$);
  signal.throwIfAborted();
  const reserved =
    enabled &&
    (await reserveChristmas(
      set(writeDb$),
      get(organizationAuthContext$),
      body.data,
    ));
  signal.throwIfAborted();
  return reserved
    ? { status: 200 as const, body: { reserved } }
    : conflict("Christmas launch unavailable");
});
const claimBody$ = bodyResultOf(api.claim);
const claim$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(claimBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const enabled = await get(christmasEnabled$);
  signal.throwIfAborted();
  const recorded =
    enabled &&
    (await claimChristmas(
      set(writeDb$),
      get(organizationAuthContext$),
      body.data.gift,
      signal,
    ));
  signal.throwIfAborted();
  if (!recorded) {
    return conflict("Gift not available");
  }
  const { body: progress } = await set(status$, signal);
  return { status: 202 as const, body: progress };
});
const auth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;
export const christmasRoutes: readonly RouteEntry[] = [
  { route: api.status, handler: authRoute(auth, status$) },
  { route: api.reserve, handler: authRoute(auth, reserve$) },
  { route: api.claim, handler: authRoute(auth, claim$) },
];
