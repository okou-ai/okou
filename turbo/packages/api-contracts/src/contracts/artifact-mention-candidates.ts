import {
  array,
  coerce,
  object,
  string,
  uuid,
  enum as zEnum,
  type ZodType,
} from "zod";
import {
  ARTIFACT_CATALOG_KINDS,
  type ArtifactCatalogKind,
} from "./artifact-catalog";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

interface ArtifactMentionCandidate {
  id: string;
  title: string;
  kind: ArtifactCatalogKind;
  sourceChatThread: { id: string; title: string | null };
}

interface ArtifactMentionCandidatesResponse {
  projectId: string | null;
  artifacts: ArtifactMentionCandidate[];
  nextCursor: string | null;
}

const candidatesResponseSchema = object({
  projectId: uuid().nullable(),
  artifacts: array(
    object({
      id: uuid(),
      title: string(),
      kind: zEnum(ARTIFACT_CATALOG_KINDS),
      sourceChatThread: object({
        id: uuid(),
        title: string().nullable(),
      }),
    }),
  ),
  nextCursor: string().nullable(),
}) satisfies ZodType<ArtifactMentionCandidatesResponse>;

export const artifactMentionCandidatesContract = initContract().router({
  search: {
    method: "GET",
    path: "/api/artifact-mention-candidates",
    headers: authHeadersSchema,
    query: object({ keyword: string().max(500).optional() }),
    responses: {
      200: object({
        artifacts: array(
          object({
            id: uuid(),
            title: string(),
            sourceChatThread: object({
              id: uuid(),
              title: string().nullable(),
            }),
          }),
        ),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "Suggest the current user's artifacts by title across the workspace",
  },
  list: {
    method: "GET",
    path: "/api/chat-threads/:id/artifact-mention-candidates",
    headers: authHeadersSchema,
    pathParams: object({ id: string() }),
    query: object({
      keyword: string().max(500).optional(),
      cursor: string().max(2000).optional(),
      limit: coerce.number().int().min(1).max(200).default(100),
    }),
    responses: {
      200: candidatesResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Return an empty candidate list for older chat composers",
  },
});
