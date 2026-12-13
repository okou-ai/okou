import { command } from "ccstate";
import { integrationsGithubContract } from "@okouai/api-contracts/contracts/integrations-github";

import { bindAuth } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import {
  connectGithubUser$,
  getGithubInstallation$,
} from "../services/integrations-github.service";
import type { RouteEntry } from "../route-entry";

const githubReadRoute = bindAuth({
  requireOrganization: true,
  requiredCapability: "github:read",
});

const connectUserBody$ = bodyResultOf(integrationsGithubContract.connectUser);

const connectGithubUserInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const body = await get(connectUserBody$);
    signal.throwIfAborted();

    if (!body.ok) {
      return body.response;
    }

    const result = await set(connectGithubUser$, body.data, signal);
    signal.throwIfAborted();

    return result;
  },
);

const connectGithubUserRoute = bindAuth({ requireOrganization: true });

export const integrationsGithubRoutes: readonly RouteEntry[] = [
  githubReadRoute(
    integrationsGithubContract.getInstallation,
    getGithubInstallation$,
  ),
  connectGithubUserRoute(
    integrationsGithubContract.connectUser,
    connectGithubUserInner$,
  ),
];
