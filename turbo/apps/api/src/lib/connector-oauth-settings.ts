import { envSingleton, optionalEnv } from "./env";

// Authorization URL builders receive public settings and client identity only.
export const connectorOAuthSettings = envSingleton(() => {
  return {
    vercelIntegrationSlug: optionalEnv("VERCEL_INTEGRATION_SLUG"),
    mercuryOAuthEnvironment: optionalEnv("MERCURY_OAUTH_ENVIRONMENT"),
  };
});
