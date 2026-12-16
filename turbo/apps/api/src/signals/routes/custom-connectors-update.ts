import { command } from "ccstate";
import { customConnectorByIdContract } from "@okouai/api-contracts/contracts/custom-connectors";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import {
  shareCustomConnector$,
  getCustomConnectorResponse,
  updateCustomConnectorDefinition$,
} from "../services/custom-connector.service";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";

const updateInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);

  const params = get(pathParamsOf(customConnectorByIdContract.update));
  const bodyResult = await get(
    bodyResultOf(customConnectorByIdContract.update),
  );
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(
    updateCustomConnectorDefinition$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      id: params.id,
      input: bodyResult.data,
    },
    signal,
  );
  signal.throwIfAborted();
  if ("status" in result) {
    return result;
  }

  const connector = await get(
    getCustomConnectorResponse({
      orgId: auth.orgId,
      userId: auth.userId,
      connectorId: result.id,
    }),
  );
  signal.throwIfAborted();
  if (!connector) {
    return notFound("Custom connector not found");
  }
  return { status: 200 as const, body: connector };
});

const shareInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(customConnectorByIdContract.share));
  const body = await get(bodyResultOf(customConnectorByIdContract.share));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  return await set(
    shareCustomConnector$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      id: params.id,
      mode: body.data.mode,
    },
    signal,
  );
});

export const customConnectorsUpdateRoutes: readonly RouteEntry[] = [
  {
    route: customConnectorByIdContract.share,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "connector:write",
      },
      shareInner$,
    ),
  },
  {
    route: customConnectorByIdContract.update,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "connector:write",
      },
      updateInner$,
    ),
  },
];
