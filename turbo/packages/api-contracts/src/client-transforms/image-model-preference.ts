import type { ExpandedImageModel } from "../contracts/image-models";
import { modelsV2Contract } from "../contracts/models";
import { userModelPreferenceContract } from "../contracts/user-model-preference";
import type { ClientResponseTransform } from "./types";

// Old iOS app -> new API: installed response contracts cannot decode Nano
// Banana 3. Omit only that optional value, preserving the member's stored choice.
// Remove these transforms, route mounts, registries and tests once the enforced
// iOS floor excludes incompatible builds (#55486). Android is pre-launch and
// uses its minimum supported version floor instead of response transforms.
function nativeImagePreference<
  T extends { readonly selectedExpandedImageModel?: ExpandedImageModel },
>(preference: T) {
  const { selectedExpandedImageModel, ...compatible } = preference;
  return selectedExpandedImageModel === "google/gemini-nano-banana-3"
    ? compatible
    : preference;
}

export const imageModelPreferenceTransforms: readonly ClientResponseTransform[] =
  [
    userModelPreferenceContract.get,
    userModelPreferenceContract.update,
    userModelPreferenceContract.updateImageModel,
  ].map((route) => {
    return {
      client: "ios",
      method: route.method,
      path: route.path,
      status: 200,
      maxVersion: null,
      since: "#55473",
      transform: (body) => {
        return nativeImagePreference(route.responses[200].parse(body));
      },
    };
  });

export const modelListImagePreferenceTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: modelsV2Contract.list.method,
      path: modelsV2Contract.list.path,
      status: 200,
      maxVersion: null,
      since: "#55473",
      transform: (body) => {
        const parsed = modelsV2Contract.list.responses[200].parse(body);
        return {
          ...parsed,
          preference: nativeImagePreference(parsed.preference),
        };
      },
    },
  ];
