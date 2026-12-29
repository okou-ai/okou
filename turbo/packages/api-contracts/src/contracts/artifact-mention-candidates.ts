import { array, object, string, uuid } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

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
});
