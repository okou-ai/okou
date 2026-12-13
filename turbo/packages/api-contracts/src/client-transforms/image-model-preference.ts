import type { ExpandedImageModel } from "../contracts/image-models";
import { modelsV2Contract } from "../contracts/models";
import { userModelPreferenceContract } from "../contracts/user-model-preference";
import type { ClientResponseTransform } from "./types";

// Old native app -> new API: installed response contracts cannot decode Nano
// Banana 3. Omit only that optional value, preserving the member's stored choice.
// Android builds after 0.134.0 read expanded image IDs as optional strings.
// Keep the iOS transform until iOS adopts that model. Remove each transform
// when its native floor excludes incompatible builds (#55486).
const LAST_ANDROID_LEGACY_IMAGE_MODEL_VERSION = "0.134.0";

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
  ].flatMap((route) => {
    return (["ios", "android"] as const).map((client) => {
      return {
        client,
        method: route.method,
        path: route.path,
        status: 200,
        maxVersion:
          client === "android" ? LAST_ANDROID_LEGACY_IMAGE_MODEL_VERSION : null,
        since: "#55473",
        transform: (body) => {
          return nativeImagePreference(route.responses[200].parse(body));
        },
      };
    });
  });

export const modelListImagePreferenceTransforms: readonly ClientResponseTransform[] =
  (["ios", "android"] as const).map((client) => {
    return {
      client,
      method: modelsV2Contract.list.method,
      path: modelsV2Contract.list.path,
      status: 200,
      maxVersion:
        client === "android" ? LAST_ANDROID_LEGACY_IMAGE_MODEL_VERSION : null,
      since: "#55473",
      transform: (body) => {
        const parsed = modelsV2Contract.list.responses[200].parse(body);
        return {
          ...parsed,
          preference: nativeImagePreference(parsed.preference),
        };
      },
    };
  });
