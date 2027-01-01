import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { RETIRED_RUN_MODEL_MESSAGE } from "../../lib/model-provider-config";
import { creditExpiresRecord } from "@okouai/db/schema/credit-expires-record";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { command } from "ccstate";
import { and, eq, gt, lte, sql, sum } from "drizzle-orm";
import {
  nullableDriverValueDecoder,
  pgInt8ToSafeIntegerDecoder,
} from "../../lib/db-structured-result";
import {
  badRequestMessage,
  insufficientCredits,
  paidPlanRequired,
} from "../../lib/error";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  loadOrgPlanCapabilities$,
  type OrgPlanCapabilities,
} from "./org-plan-entitlement-read.service";
import { getSpendableUsagePackCredits$ } from "./usage-pack-credit.service";
import {
  catalogModelForSelectedId,
  catalogRunModelRouteAccess,
} from "./model-route-capabilities.service";
import {
  catalogHasProviderRoute,
  isCatalogModelRunnable,
  type ModelCatalog,
} from "./model-catalog.service";

type RunAdmissionFailure =
  | ReturnType<typeof insufficientCredits>
  | ReturnType<typeof paidPlanRequired>
  | ReturnType<typeof badRequestMessage>;

export interface OrgCreditAvailability {
  readonly planKey: OrgPlanCapabilities["planKey"];
  readonly status: OrgPlanCapabilities["status"];
  readonly restrictedBuiltInModels: boolean;
  readonly spendableCredits: number;
  readonly usagePackCredits: number;
}
type OrgPlanRunAdmissionCapabilities = Pick<
  OrgPlanCapabilities,
  "status" | "restrictedBuiltInModels"
>;

/** Preserve the unsignalled availability phase and its single expiry sample. */
export const resolveOrgCreditAvailability$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
    },
  ): Promise<OrgCreditAvailability | null> => {
    const db = get(db$);
    const at = nowDate();
    const expired = db.$with("expired").as(
      db
        .select({
          total: sql`COALESCE(${sum(creditExpiresRecord.remaining)}, 0)::bigint`
            .mapWith(pgInt8ToSafeIntegerDecoder)
            .as("total"),
        })
        .from(creditExpiresRecord)
        .where(
          and(
            eq(creditExpiresRecord.orgId, params.orgId),
            lte(creditExpiresRecord.expiresAt, at),
            gt(creditExpiresRecord.remaining, sql`0`),
          ),
        ),
    );
    const rows = await db
      .with(expired)
      .select({
        credits: sql`${orgMetadata.credits}`.mapWith(
          nullableDriverValueDecoder(pgInt8ToSafeIntegerDecoder),
        ),
        unsettledExpired: expired.total,
      })
      .from(expired)
      .leftJoin(orgMetadata, eq(orgMetadata.orgId, params.orgId));

    const row = rows[0];
    if (!row || row.credits === null) {
      return null;
    }

    const credits = row.credits;
    const spendableCredits = credits - row.unsettledExpired;
    const capabilities = await set(loadOrgPlanCapabilities$, params.orgId);
    if (!capabilities) {
      return null;
    }
    const usagePackCredits = await set(getSpendableUsagePackCredits$, {
      orgId: params.orgId,
      userId: params.userId,
      at,
    });
    return {
      planKey: capabilities.planKey,
      status: capabilities.status,
      restrictedBuiltInModels: capabilities.restrictedBuiltInModels,
      spendableCredits,
      usagePackCredits,
    };
  },
);

/**
 * Runtime guard from the run's catalog snapshot: the selected model must be
 * an active catalog model with an enabled route, and a Built-in run needs an
 * enabled Built-in route. Retired or unknown IDs are resolved (or rejected)
 * before admission; this only stops an unresolved ID from reaching a runner.
 * Every run model, Built-in or personal subscription, is a catalog model.
 */
function checkCatalogRunRoute(
  catalog: ModelCatalog,
  params: {
    readonly modelProviderType: string | null | undefined;
    readonly selectedModel?: string | null;
  },
): RunAdmissionFailure | undefined {
  if (!params.selectedModel) {
    return undefined;
  }
  // Normalized through the catalog like the plan check: a catalog model ID,
  // or a route upstream ID that names exactly one catalog model.
  const model = catalogModelForSelectedId(catalog, params.selectedModel);
  if (model === null || !isCatalogModelRunnable(catalog, model)) {
    return badRequestMessage(RETIRED_RUN_MODEL_MESSAGE);
  }
  return isBuiltInModelProviderType(params.modelProviderType) &&
    !catalogHasProviderRoute(catalog, model)
    ? badRequestMessage(RETIRED_RUN_MODEL_MESSAGE)
    : undefined;
}

/**
 * The denial for a catalog model a free (restricted) plan cannot run on the
 * requested route. It names the catalog's free Built-in models and the one
 * other way in: the member's own connected subscription.
 */
function restrictedPlanModelRequired(
  catalog: ModelCatalog,
  displayName: string,
): ReturnType<typeof paidPlanRequired> {
  const freeModels = catalog.models
    .filter((model) => {
      return model.builtInOnRestrictedPlans && model.replacedBy === null;
    })
    .map((model) => {
      return model.displayName;
    });
  const choose =
    freeModels.length > 0 ? `choose ${freeModels.join(" or ")} or ` : "";
  return paidPlanRequired(
    displayName,
    `On the free plan, ${choose}connect your own Claude Code or Codex subscription.`,
  );
}

interface RunModelRoute {
  readonly catalog: ModelCatalog;
  readonly modelProviderType: string;
  readonly selectedModel: string;
}

/** Every route, including a member subscription, requires an active plan. */
export function checkOrgPlanRunAdmission(
  route: RunModelRoute,
  capabilities: OrgPlanRunAdmissionCapabilities | null,
): RunAdmissionFailure | undefined {
  return (
    checkCatalogRunRoute(route.catalog, route) ??
    (capabilities?.status === "active" ? undefined : insufficientCredits())
  );
}

/** Check the workspace entitlement when a connected subscription cannot cover the run. */
export function checkRestrictedPlanModelAccess(
  route: RunModelRoute,
): RunAdmissionFailure | undefined {
  const { catalog, selectedModel, modelProviderType } = route;
  if (
    catalogRunModelRouteAccess(
      catalog,
      selectedModel,
      modelProviderType,
      true,
    ) === "allowed"
  ) {
    return undefined;
  }
  const model = catalog.byModel.get(
    catalogModelForSelectedId(catalog, selectedModel) ?? "",
  );
  return model
    ? restrictedPlanModelRequired(catalog, model.displayName)
    : insufficientCredits();
}
