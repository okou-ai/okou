import {
  array,
  boolean,
  iso,
  literal,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
export { GET_STARTED_REWARDS_CHANGED_EVENT } from "../validators/get-started";

const c = initContract();

export const getStartedQuestKeySchema = zEnum([
  "connector",
  "presentation",
  "website",
  "slack",
  "imessage",
  "workflow",
  "invite",
  "checkin",
]);
export type GetStartedQuestKey = zInfer<typeof getStartedQuestKeySchema>;

export const getStartedClaimStatusSchema = zEnum([
  "pending",
  "reviewing",
  "granted",
  "rejected",
  "ineligible",
]);
export type GetStartedClaimStatus = zInfer<typeof getStartedClaimStatusSchema>;

export const getStartedClaimSchema = object({
  id: uuid(),
  questKey: getStartedQuestKeySchema,
  status: getStartedClaimStatusSchema,
  rewardAmount: number().int().nonnegative(),
  rewardTarget: zEnum(["user", "org"]),
  reason: string().nullable(),
  submittedAt: iso.datetime(),
  grantedAt: iso.datetime().nullable(),
  expiresAt: iso.datetime().nullable(),
});
export type GetStartedClaim = zInfer<typeof getStartedClaimSchema>;

const progressSchema = object({
  completed: number().int().nonnegative(),
  total: number().int().nonnegative(),
});
export type GetStartedProgress = zInfer<typeof progressSchema>;

export const getStartedStatusSchema = object({
  serverNow: iso.datetime(),
  nextResetAt: iso.datetime(),
  claimedToday: boolean(),
  /** Consecutive UTC days the user has checked in, counting back from today. */
  checkinStreak: number().int().nonnegative(),
  progress: progressSchema,
  quests: array(
    object({
      key: getStartedQuestKeySchema,
      /** An eligible member can complete the iMessage row through Slack instead. */
      offersSlackAlternative: boolean().optional(),
      /** A zero amount means this task has no current invoice offer. */
      rewardAmount: number().int().nonnegative(),
      rewardTarget: zEnum(["user", "org"]),
      claimedCount: number().int().nonnegative(),
      completedCount: number().int().nonnegative(),
      limit: number().int().positive().nullable(),
      earnedCredits: number().int().nonnegative(),
      canEarnMore: boolean(),
      pendingCount: number().int().nonnegative(),
    }),
  ),
  recentGrants: array(getStartedClaimSchema),
});
export type GetStartedStatus = zInfer<typeof getStartedStatusSchema>;

export const dailyCheckinStatusSchema = object({
  utcDay: iso.date(),
  checkedInToday: boolean(),
  streak: number().int().nonnegative(),
});
export type DailyCheckinStatus = zInfer<typeof dailyCheckinStatusSchema>;

export const getStartedContract = c.router({
  progress: {
    method: "GET",
    path: "/api/get-started/progress",
    headers: authHeadersSchema,
    responses: {
      200: progressSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Read the number of completed and visible Get started steps",
  },
  dailyCheckin: {
    method: "GET",
    path: "/api/get-started/check-in",
    headers: authHeadersSchema,
    responses: {
      200: dailyCheckinStatusSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Read the user's daily check-in and UTC streak",
  },
  status: {
    method: "GET",
    path: "/api/get-started",
    headers: authHeadersSchema,
    responses: {
      200: getStartedStatusSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Read Get started rewards and redemption eligibility",
  },
  checkin: {
    method: "POST",
    path: "/api/get-started/check-in",
    headers: authHeadersSchema,
    query: object({ receipt: literal("completion").optional() }),
    body: c.noBody(),
    responses: {
      200: getStartedClaimSchema,
      202: object({
        status: literal("pending"),
        requestId: uuid(),
        checkin: dailyCheckinStatusSchema.optional(),
      }).strict(),
      401: apiErrorSchema,
      403: apiErrorSchema,
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Claim the current UTC day's check-in bonus",
  },
});
