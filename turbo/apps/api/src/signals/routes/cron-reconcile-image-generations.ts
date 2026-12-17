import { cronReconcileImageGenerationsContract } from "@okouai/api-contracts/contracts/cron";
import type { RouteEntry } from "../route-entry";
import { reconcileOpenAiImageJobs$ } from "../services/openai-image-generation.service";
import { cronRoute } from "./cron-auth";

export const cronReconcileImageGenerationsRoutes: readonly RouteEntry[] = [
  {
    route: cronReconcileImageGenerationsContract.process,
    handler: cronRoute(reconcileOpenAiImageJobs$),
  },
];
