import type { McpElicitationOption } from "@okouai/api-contracts/validators/mcp-elicitation";
import type { TFunction } from "i18next";

export function gmailActionName(
  tool: string | undefined,
  t: TFunction<"common">,
) {
  switch (tool) {
    case "get_thread": {
      return t(($) => {
        return $.chat.elicitation.gmail.readConversation;
      });
    }
    case "get_message": {
      return t(($) => {
        return $.chat.elicitation.gmail.readEmail;
      });
    }
    case "search_threads": {
      return t(($) => {
        return $.chat.elicitation.gmail.searchEmails;
      });
    }
    case "create_label": {
      return t(($) => {
        return $.chat.elicitation.gmail.createLabel;
      });
    }
    case "create_filter": {
      return t(($) => {
        return $.chat.elicitation.gmail.createFilter;
      });
    }
    default: {
      return undefined;
    }
  }
}

export function isGmail(slug: string) {
  return slug === "google-gmail-mcp" || slug === "gmail";
}

// Only the signed-in member form supplies this context. Forwarding uses
// source "gmail" even when its underlying connector is google-gmail-mcp.
export function workspaceAction(source: string, context: string) {
  const parts = context.split(" · ");
  const [slug, name] = parts;
  if (parts.length !== 4 || !slug || !name || !parts[2] || !parts[3]) {
    return;
  }
  const gmail = isGmail(source) && isGmail(slug);
  if (source === slug || (gmail && name === "forward" && source === "gmail")) {
    return { gmail, name };
  }
  return;
}

// Localize only known value/label pairs. A provider can supply a narrower
// scope or a policy-specific label even for a recognized operation.
export function workspaceLabel(
  { value, label }: McpElicitationOption,
  action: ReturnType<typeof workspaceAction>,
  t: TFunction<"common">,
) {
  if (!action) {
    return label;
  }
  if (value === "ALLOW_ONCE" && label === "Allow once") {
    return t(($) => {
      return $.chat.elicitation.gmail.allowOnce;
    });
  }
  if (value === "DENY_ONCE" && label === "Don't allow") {
    return t(($) => {
      return $.chat.elicitation.gmail.denySend;
    });
  }
  if (value !== "ALLOW_TOOL_ALWAYS" || label !== "Always allow this tool") {
    return label;
  }
  if (action.gmail) {
    switch (action.name) {
      case "get_thread": {
        return t(($) => {
          return $.chat.elicitation.gmail.allowConversation;
        });
      }
      case "get_message": {
        return t(($) => {
          return $.chat.elicitation.gmail.allowEmail;
        });
      }
      case "search_threads": {
        return t(($) => {
          return $.chat.elicitation.gmail.allowSearch;
        });
      }
      case "forward": {
        return t(($) => {
          return $.chat.elicitation.gmail.allowForward;
        });
      }
      case "send_message": {
        return t(($) => {
          return $.chat.elicitation.gmail.allowAnyRecipient;
        });
      }
    }
  }
  return t(
    ($) => {
      return $.chat.elicitation.allowAction;
    },
    {
      action: (action.gmail && gmailActionName(action.name, t)) || action.name,
    },
  );
}
