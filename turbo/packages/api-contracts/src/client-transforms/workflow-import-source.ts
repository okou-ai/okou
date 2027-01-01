import {
  workflowsCollectionContract,
  workflowsDetailContract,
} from "../contracts/workflows";
import type { ClientResponseTransform } from "./types";

const { list } = workflowsCollectionContract;
const { get } = workflowsDetailContract;

// Surface: old iOS app -> new API (docs/fallback.md).
// Installed iOS builds and submitted build 0.155.4 (435) decode `importSource`
// as a required nullable field on workflow list and detail responses. Keep
// returning `importSource: null` for iOS until the iOS floor and submission pin
// advance past `0.155.4`; remove these transforms, their `ios.ts` registrations,
// route bindings, and compat test together (#62097).
export const workflowListIosTransforms: readonly ClientResponseTransform[] = [
  {
    client: "ios",
    method: list.method,
    path: list.path,
    status: 200,
    maxVersion: null,
    since: "#62097",
    transform(body) {
      const items = list.responses[200].parse(body);
      return items.map((item) => {
        return { ...item, importSource: null };
      });
    },
  },
];

export const workflowDetailIosTransforms: readonly ClientResponseTransform[] = [
  {
    client: "ios",
    method: get.method,
    path: get.path,
    status: 200,
    maxVersion: null,
    since: "#62097",
    transform(body) {
      const detail = get.responses[200].parse(body);
      return { ...detail, importSource: null };
    },
  },
];
