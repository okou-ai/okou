import { array, literal, number, object, string } from "zod";

export const serviceStatusPage = "https://status.okou.ai";
export const serviceStatusSummaryUrl = `${serviceStatusPage}/summary.json`;
export const serviceStatusCacheKey = "service-status/v1.json";
export const serviceStatusChannel = "service-status";
export const serviceStatusChangedTopic = "serviceStatusChanged";

const notice = object({
  id: string().min(1),
  name: string().min(1),
  status: string().min(1),
});

// Instatus omits empty collections. Keep the page identity mandatory so a
// provider error object can never resolve an existing incident.
export const serviceStatusSummarySchema = object({
  page: object({ url: literal(serviceStatusPage), status: string().min(1) }),
  activeIncidents: array(notice).default([]),
  activeMaintenances: array(notice).default([]),
});

export const serviceStatusSnapshotSchema = object({
  checkedAt: number().int().positive(),
  summary: serviceStatusSummarySchema,
});
