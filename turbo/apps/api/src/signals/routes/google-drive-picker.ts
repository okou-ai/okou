import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { command, computed } from "ccstate";

import { notConfigured } from "../../lib/error";
import { optionalEnv } from "../../lib/env";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { downloadPickedFile$ } from "../services/google-drive-picker-content.service";
import { prepareGoogleDrivePickerSession$ } from "../services/google-drive-picker.service";

const featureContext$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);
const config$ = computed(() => {
  const clientId = optionalEnv("GOOGLE_OAUTH_CLIENT_ID");
  const appId = optionalEnv("GOOGLE_PICKER_APP_ID");
  const developerKey = optionalEnv("GOOGLE_PICKER_API_KEY");
  if (!clientId || !appId || !developerKey) {
    return notConfigured("Google Drive Picker is not configured");
  }

  return { status: 200 as const, body: { clientId, appId, developerKey } };
});

const authenticatedConfig$ = authRoute(
  {
    accept: ["session"],
    requireOrganization: true,
    missingOrganizationStatus: 401,
  },
  config$,
);
const getConfig$ = command(async ({ set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const response = await set(authenticatedConfig$, signal);
  signal.throwIfAborted();
  return response;
});

const session$ = command(async ({ get, set }, signal: AbortSignal) => {
  const config = await get(config$);
  signal.throwIfAborted();
  if (config.status !== 200) {
    return config;
  }
  const body = await get(bodyResultOf(googleDrivePickerContract.getSession));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const auth = get(organizationAuthContext$);
  const featureSwitchContext = await get(featureContext$);
  signal.throwIfAborted();
  return await set(
    prepareGoogleDrivePickerSession$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      chatThreadId: body.data.chatThreadId,
      requestedConnectionId: body.data.connectionId,
      clientId: config.body.clientId,
      featureSwitchContext,
    },
    signal,
  );
});
const authenticatedSession$ = authRoute(
  {
    accept: ["session"],
    requireOrganization: true,
    missingOrganizationStatus: 401,
  },
  session$,
);
const getSession$ = command(async ({ set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const response = await set(authenticatedSession$, signal);
  signal.throwIfAborted();
  return response;
});

const download$ = authRoute(
  {
    accept: ["session"],
    requireOrganization: true,
    missingOrganizationStatus: 401,
  },
  command(async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const body = await get(bodyResultOf(googleDrivePickerContract.download));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const auth = get(organizationAuthContext$);
    const featureSwitchContext = await get(featureContext$);
    signal.throwIfAborted();
    return set(
      downloadPickedFile$,
      {
        ...body.data,
        userId: auth.userId,
        orgId: auth.orgId,
        featureSwitchContext,
      },
      signal,
    );
  }),
);

export const googleDrivePickerRoutes: readonly RouteEntry[] = [
  { route: googleDrivePickerContract.download, handler: download$ },
  { route: googleDrivePickerContract.getConfig, handler: getConfig$ },
  { route: googleDrivePickerContract.getSession, handler: getSession$ },
];
