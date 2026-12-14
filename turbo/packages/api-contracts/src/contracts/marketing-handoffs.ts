import {
  array,
  literal,
  number,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { artifactUrlSchema } from "./artifact-references";

import {
  MARKETING_HANDOFF_PROMPT_MAX_CHARS,
  MARKETING_HANDOFF_MAX_FILE_BYTES,
  MARKETING_HANDOFF_MAX_FILES as MAX_FILES,
} from "../validators/marketing-handoffs";
export {
  MARKETING_HANDOFF_PROMPT_MAX_CHARS,
  MARKETING_HANDOFF_MAX_FILE_BYTES,
  MARKETING_HANDOFF_MAX_FILES,
} from "../validators/marketing-handoffs";
const marketingContentHashSchema = string().regex(/^[a-f0-9]{64}$/u);
const marketingHandoffHashSchema = string().regex(
  /^(?:[a-f0-9]{12}|[a-f0-9]{64})$/u,
);
export const marketingHandoffFileSchema = object({
  hash: marketingContentHashSchema,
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
  size: number().int().min(0).max(MARKETING_HANDOFF_MAX_FILE_BYTES),
}).strict();

const marketingHandoffOptionsSchema = object({
  template: string().min(1).max(200).optional(),
  model: string().min(1).max(200).optional(),
  connector: string().min(1).max(200).optional(),
  showcase: string().max(2048).optional(),
}).strict();

export const marketingHandoffManifestSchema = object({
  version: literal(1),
  prompt: string().max(MARKETING_HANDOFF_PROMPT_MAX_CHARS),
  options: marketingHandoffOptionsSchema,
  files: array(marketingHandoffFileSchema).max(MAX_FILES),
})
  .strict()
  .refine(
    (value) => {
      return value.prompt.trim().length > 0 || value.files.length > 0;
    },
    {
      message: "A prompt or file is required",
    },
  );

export type MarketingHandoffManifest = zInfer<
  typeof marketingHandoffManifestSchema
>;
export type MarketingHandoffFile = zInfer<typeof marketingHandoffFileSchema>;

const c = initContract();
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  429: apiErrorSchema,
  500: apiErrorSchema,
  503: apiErrorSchema,
};
export const importedFileSchema = object({
  id: string(),
  filename: string(),
  contentType: string(),
  size: number(),
  url: artifactUrlSchema,
});
export const marketingHandoffsContract = c.router({
  resolve: {
    method: "POST",
    path: "/api/marketing-handoffs/:hash/resolve",
    headers: authHeadersSchema,
    pathParams: object({ hash: marketingHandoffHashSchema }),
    body: object({}),
    responses: { 200: marketingHandoffManifestSchema, ...errors },
  },
  import: {
    method: "POST",
    path: "/api/marketing-handoffs/:hash/import",
    headers: authHeadersSchema,
    pathParams: object({ hash: marketingHandoffHashSchema }),
    body: object({
      intentId: uuid(),
      indices: array(
        number()
          .int()
          .min(0)
          .max(MAX_FILES - 1),
      )
        .max(MAX_FILES)
        .refine((indices) => {
          return new Set(indices).size === indices.length;
        })
        .optional(),
    }).strict(),
    responses: { 200: object({ files: array(importedFileSchema) }), ...errors },
  },
});
