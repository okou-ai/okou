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

// The v1 writer materializes both lists. An incomplete cache entry must not
// resolve a notice that was visible after the last successful read.
const cachedSummary = object({
  page: object({ url: literal(serviceStatusPage), status: string().min(1) }),
  activeIncidents: array(notice),
  activeMaintenances: array(notice),
});

// Instatus omits empty collections in the public summary.
export const serviceStatusSummarySchema = cachedSummary.extend({
  activeIncidents: cachedSummary.shape.activeIncidents.default([]),
  activeMaintenances: cachedSummary.shape.activeMaintenances.default([]),
});

export const serviceStatusSnapshotSchema = object({
  checkedAt: number().int().positive(),
  summary: cachedSummary,
});
