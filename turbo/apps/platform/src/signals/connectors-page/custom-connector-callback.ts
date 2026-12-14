import { computed } from "ccstate";
import { uuid } from "zod";
import { customConnectorByIdContract } from "@okouai/api-contracts/client/custom-connectors";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { pathParams$, searchParams$ } from "../route.ts";

export const callbackCustomConnector$ = computed(async (get) => {
  if (get(pathParams$)?.connectorSlug !== "custom") {
    return null;
  }
  const id = uuid().safeParse(get(searchParams$).get("customConnectorId"));
  if (!id.success || !get(authenticatedSessionKey$)) {
    return null;
  }
  const client = get(apiClient$)(customConnectorByIdContract);
  const result = await accept(
    client.get({ params: { id: id.data } }),
    [200, 401, 403, 404],
  );
  // The receipt remains usable after sign-out, workspace changes or deletion.
  return result.status === 200 ? result.body : null;
});
