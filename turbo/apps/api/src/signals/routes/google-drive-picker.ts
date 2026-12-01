import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed } from "ccstate";

import { notConfigured, notFound } from "../../lib/error";
import { optionalEnv } from "../../lib/env";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";

const featureContext$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);
const config$ = computed(async (get) => {
  const context = await get(featureContext$);
  if (!isFeatureEnabled(FeatureSwitchKey.GoogleDrivePicker, context)) {
    return notFound("Not found");
  }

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

export const googleDrivePickerRoutes: readonly RouteEntry[] = [
  { route: googleDrivePickerContract.getConfig, handler: getConfig$ },
];
