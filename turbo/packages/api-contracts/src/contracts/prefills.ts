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
import { artifactUrlSchema } from "./artifact-references";
import {
  PREFILL_MAX_FILES,
  PREFILL_MAX_FILE_BYTES,
  PREFILL_PROMPT_MAX_CHARS,
} from "../validators/prefill-limits";

const prefillFileSchema = object({
  hash: string().regex(/^[a-f0-9]{64}$/u),
  filename: string()
    .min(1)
    .max(255)
    .refine(
      (filename) => {
        return (
          filename !== "." &&
          filename !== ".." &&
          [...filename].every((character) => {
            return character >= " " && character !== "/" && character !== "\\";
          })
        );
      },
      { message: "Invalid filename" },
    ),
  contentType: string().min(1).max(200),
  size: number().int().min(0).max(PREFILL_MAX_FILE_BYTES),
}).strict();

const importedFileSchema = object({
  id: string(),
  filename: string(),
  contentType: string(),
  size: number(),
  url: artifactUrlSchema,
});

// v1/<uuid>/manifest.json is written last. File N is v1/<uuid>/files/N.
// A fresh UUIDv4 is a bearer capability; there is no guest cookie or grants row.
// Only these fields can reach the review form. Unknown manifest keys are stripped.
export const prefillManifestSchema = object({
  version: literal(1),
  prompt: string().max(PREFILL_PROMPT_MAX_CHARS),
  files: array(prefillFileSchema).max(PREFILL_MAX_FILES),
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
          .max(PREFILL_MAX_FILES - 1),
      )
        .max(PREFILL_MAX_FILES)
        .refine((indices) => {
          return new Set(indices).size === indices.length;
        }),
    }).strict(),
    responses: { 200: object({ files: array(importedFileSchema) }), ...errors },
  },
});
