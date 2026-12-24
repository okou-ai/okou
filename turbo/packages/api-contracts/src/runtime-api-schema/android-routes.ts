import { kotlinRouteBindings } from "../kotlin-bindings/bindings";
import { androidUpgradeRequiredSchema } from "../contracts/android-client-compatibility";
import type { RuntimeApiRouteBinding } from "./routes";

export const androidRouteBindings: readonly RuntimeApiRouteBinding[] =
  kotlinRouteBindings.map(({ name, route }) => {
    // Only GET /api/android/updates is exempted from clientCompatibilityMiddleware.
    const exemptFromUpgradeCheck =
      route.method === "GET" && route.path === "/api/android/updates";
    return {
      id: `android.${name}`,
      owner: "android",
      route: {
        ...route,
        responses: exemptFromUpgradeCheck
          ? route.responses
          : { ...route.responses, 426: androidUpgradeRequiredSchema },
      },
    };
  });
