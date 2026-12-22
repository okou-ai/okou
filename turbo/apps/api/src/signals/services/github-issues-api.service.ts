import { accept } from "@okouai/connectors/accept";
import { GITHUB_REST_HEADERS } from "@okouai/connectors/auth-providers/connectors/github/oauth";

const GITHUB_API_BASE = "https://api.github.com";

export async function postGithubIssueComment(
  args: {
    readonly token: string;
    readonly repo: string;
    readonly issueNumber: number;
    readonly body: string;
  },
  _signal: AbortSignal,
): Promise<string> {
  const response = await accept(
    fetch(
      `${GITHUB_API_BASE}/repos/${args.repo}/issues/${args.issueNumber}/comments`,
      {
        method: "POST",
        headers: {
          ...GITHUB_REST_HEADERS,
          Authorization: `Bearer ${args.token}`,
        },
        body: JSON.stringify({ body: args.body }),
      },
    ),
    [201],
  );

  const data = (await response.json()) as { readonly id: number };
  return String(data.id);
}
