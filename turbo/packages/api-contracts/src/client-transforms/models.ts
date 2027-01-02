import { modelsV2Contract } from "../contracts/models";
import { modelListImagePreferenceTransforms } from "./image-model-preference";
import type { ClientResponseTransform } from "./types";

export const modelListIosTransforms: readonly ClientResponseTransform[] = [
  ...modelListImagePreferenceTransforms,
  // Before 0.159.0, iOS presents unknown providers as built-in. Remove this
  // transform when both iOS floors exclude those readers (#56083, item 10).
  {
    client: "ios",
    method: modelsV2Contract.list.method,
    path: modelsV2Contract.list.path,
    status: 200,
    maxVersion: "0.158.1",
    since: "#62321",
    transform: (body) => {
      const parsed = modelsV2Contract.list.responses[200].parse(body);
      return {
        ...parsed,
        models: parsed.models.filter((model) => {
          return model.provider !== "grok";
        }),
      };
    },
  },
];
