import {
  array,
  literal,
  number,
  object,
  string,
  uuid,
  uuidv4,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  importedFileSchema,
  marketingHandoffFileSchema,
} from "./marketing-handoffs";
import {
  MARKETING_HANDOFF_MAX_FILES,
  MARKETING_HANDOFF_PROMPT_MAX_CHARS,
} from "../validators/marketing-handoffs";

// v1/<uuid>/manifest.json is written last. File N is v1/<uuid>/files/N.
// A fresh UUIDv4 is a bearer capability; there is no guest cookie or grants row.
// Only these fields can reach the review form. Unknown manifest keys are stripped.
export const prefillManifestSchema = object({
  version: literal(1),
  prompt: string().max(MARKETING_HANDOFF_PROMPT_MAX_CHARS),
  files: array(marketingHandoffFileSchema).max(MARKETING_HANDOFF_MAX_FILES),
  model: string().min(1).max(200).optional(),
  connector: string()
    .max(200)
    .regex(/^[a-z0-9][a-z0-9-]*(?:,[a-z0-9][a-z0-9-]*)*$/u)
    .optional(),
});
export type PrefillManifest = zInfer<typeof prefillManifestSchema>;
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  503: apiErrorSchema,
};
const c = initContract();
export const prefillsContract = c.router({
  resolve: {
    method: "POST",
    path: "/api/prefills/resolve",
    headers: authHeadersSchema,
    body: object({ id: uuidv4() }).strict(),
    responses: { 200: prefillManifestSchema, ...errors },
  },
  importFiles: {
    method: "POST",
    path: "/api/prefills/import",
    headers: authHeadersSchema,
    body: object({
      id: uuidv4(),
      intentId: uuid(),
      indices: array(
        number()
          .int()
          .min(0)
          .max(MARKETING_HANDOFF_MAX_FILES - 1),
      )
        .max(MARKETING_HANDOFF_MAX_FILES)
        .refine((indices) => {
          return new Set(indices).size === indices.length;
        }),
    }).strict(),
    responses: { 200: object({ files: array(importedFileSchema) }), ...errors },
  },
});
