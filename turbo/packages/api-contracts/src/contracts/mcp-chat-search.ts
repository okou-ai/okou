import { array, object, string, uuid, type infer as zInfer } from "zod";

import { initContract } from "./base";
import { CHAT_SEARCH_RESULT_LIMIT, chatSearchContract } from "./chat-threads";
import { mcpRunIdSchema, mcpThreadIdSchema } from "./mcp-identifiers";

const c = initContract();
const nativeSearch = chatSearchContract.search;
const nativeResult = nativeSearch.responses[200].shape.results.element;
const nativeRange = nativeResult.shape.matchedRanges.element;

const mcpChatSearchResultSchema = nativeResult
  .omit({ chatThreadId: true })
  .extend({
    threadId: mcpThreadIdSchema,
    matchedRanges: array(
      nativeRange.extend({
        start: nativeRange.shape.start.describe(
          "Inclusive start offset in UTF-16 code units within matchedMessage.content.",
        ),
        end: nativeRange.shape.end.describe(
          "Exclusive end offset in UTF-16 code units within matchedMessage.content.",
        ),
      }),
    ).describe(
      "Highlight [start,end) intervals in matchedMessage.content, measured in UTF-16 code units, not code points, grapheme clusters or UTF-8 bytes. JavaScript can use content.slice(start,end). Example: 中文 in ACK-QA-A1-🧪-中文 has [13,15). For code-point or UTF-8 byte indexing, translate both UTF-16 boundaries before slicing. Ranges can split a displayed grapheme; apply them to the unchanged returned content.",
    ),
    matchedMessage: nativeResult.shape.matchedMessage
      .omit({ chatThreadId: true })
      .extend({
        threadId: mcpThreadIdSchema,
        runId: mcpRunIdSchema.nullable(),
      }),
  });

export const mcpProjectChatSearchContract = c.router({
  search: {
    ...nativeSearch,
    path: "/internal/mcp/chat/search",
    query: nativeSearch.query
      .extend({
        keyword: nativeSearch.query.shape.keyword.describe(
          "Lexical search combines token groups with AND. CJK runs of two or more characters use adjacent bigrams. A single CJK character requires a non-CJK word or number in the query and matches only a standalone CJK token. For example, 新 API matches 新 API but excludes 更新 API. Other letter/number runs match whole words after lowercasing. Emoji and punctuation are ignored. Queries with no indexable tokens return no results. For example, 中文 🧪 searches 中文, and 1️⃣ contributes the digit 1. No Unicode normalization, semantic matching or general substring guarantee.",
        ),
        projectId: uuid().toLowerCase().optional(),
      })
      .strict(),
    responses: {
      ...nativeSearch.responses,
      200: object({
        results: array(
          mcpChatSearchResultSchema.extend({
            projectId: uuid().nullable(),
            projectName: string().nullable(),
          }),
        ).max(CHAT_SEARCH_RESULT_LIMIT),
      }),
    },
    summary: "Search chat messages with current Project membership",
  },
});

export type McpChatSearchQuery = zInfer<
  typeof mcpProjectChatSearchContract.search.query
>;
export type McpChatSearchResult = zInfer<typeof mcpChatSearchResultSchema>;
export type McpChatSearchResponse = zInfer<
  (typeof mcpProjectChatSearchContract.search.responses)[200]
>;
