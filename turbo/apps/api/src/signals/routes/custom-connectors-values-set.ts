import { command } from "ccstate";
import { customConnectorValuesContract } from "@okouai/api-contracts/contracts/custom-connectors";

import { organizationAuthContext$ } from "../auth/auth-context";
import { bindOrgAuth } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { setCustomConnectorValues$ } from "../services/custom-connector.service";
import type { RouteEntry } from "../route-entry";

const setValuesInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(customConnectorValuesContract.set));
  const bodyResult = await get(bodyResultOf(customConnectorValuesContract.set));
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(
    setCustomConnectorValues$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      connectorId: params.id,
      values: bodyResult.data.values,
      account: bodyResult.data.account,
    },
    signal,
  );
  signal.throwIfAborted();
  if ("status" in result) {
    return result;
  }

  return { status: 200 as const, body: result };
});

const setValuesRoute = bindOrgAuth({ requiredCapability: "connector:write" });

export const customConnectorsValuesSetRoutes: readonly RouteEntry[] = [
  setValuesRoute(customConnectorValuesContract.set, setValuesInner$),
];
