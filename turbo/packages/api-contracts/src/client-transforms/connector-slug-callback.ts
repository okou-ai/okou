import { builtinConnectorsSlugCallbackContract } from "../contracts/connectors-slug-callback";
import type { ClientResponseTransform } from "./types";

// Installed iOS builds bind GET /api/connectors/:connectorSlug/callback with
// nativeAppReturn.platform restricted to "ios". Real iOS calls only ever submit
// ios-https states, so omitting non-iOS return metadata preserves the exact
// contract without affecting iOS behavior. Remove this transform, route mount,
// and test once the enforced iOS App Store floor excludes older builds.
export const connectorSlugCallbackIosTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: builtinConnectorsSlugCallbackContract.callback.method,
      path: builtinConnectorsSlugCallbackContract.callback.path,
      status: 200,
      maxVersion: null,
      since: "#57545",
      transform: (body) => {
        const parsed =
          builtinConnectorsSlugCallbackContract.callback.responses[200].parse(
            body,
          );
        if (parsed.nativeAppReturn?.platform === "android") {
          const { nativeAppReturn: _omitted, ...rest } = parsed;
          return rest;
        }
        return parsed;
      },
    },
  ];
