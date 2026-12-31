import type { McpElicitationOption } from "@okouai/api-contracts/validators/mcp-elicitation";
import type { TFunction } from "i18next";

export function gmailActionName(
  tool: string | undefined,
  t: TFunction<"common">,
) {
  switch (tool) {
    case "create_draft": {
      return t(($) => {
        return $.chat.elicitation.gmail.createDraft;
      });
    }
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
    case "get_draft": {
      return t(($) => {
        return $.chat.elicitation.gmail.readDraft;
      });
    }
    case "trash_message": {
      return t(($) => {
        return $.chat.elicitation.gmail.trashEmail;
      });
    }
    case "trash_thread": {
      return t(($) => {
        return $.chat.elicitation.gmail.trashConversation;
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

/** The same operations, asked as the question a card answers. */
export function gmailActionQuestion(
  tool: string | undefined,
  t: TFunction<"common">,
) {
  switch (tool) {
    case "create_draft": {
      return t(($) => {
        return $.chat.elicitation.gmail.askCreateDraft;
      });
    }
    case "get_thread": {
      return t(($) => {
        return $.chat.elicitation.gmail.askReadConversation;
      });
    }
    case "get_message": {
      return t(($) => {
        return $.chat.elicitation.gmail.askReadEmail;
      });
    }
    case "search_threads": {
      return t(($) => {
        return $.chat.elicitation.gmail.askSearchEmails;
      });
    }
    case "get_draft": {
      return t(($) => {
        return $.chat.elicitation.gmail.askReadDraft;
      });
    }
    case "forward": {
      return t(($) => {
        return $.chat.elicitation.gmail.askForwardEmail;
      });
    }
    case "trash_message": {
      return t(($) => {
        return $.chat.elicitation.gmail.askTrashEmail;
      });
    }
    case "trash_thread": {
      return t(($) => {
        return $.chat.elicitation.gmail.askTrashConversation;
      });
    }
    case "create_label": {
      return t(($) => {
        return $.chat.elicitation.gmail.askCreateLabel;
      });
    }
    case "create_filter": {
      return t(($) => {
        return $.chat.elicitation.gmail.askCreateFilter;
      });
    }
    default: {
      return undefined;
    }
  }
}

// Keep the product name stable throughout a member confirmation.
export function approvalConnectorName(
  slug: string | undefined,
  label: string | undefined,
  remediation: boolean,
) {
  if (remediation && slug === "google-workspace-drive-mcp") {
    return "Google Drive";
  }
  if (remediation && slug === "google-workspace-slides-mcp") {
    return "Google Slides";
  }
  if (remediation && slug === "google-workspace-docs-mcp") {
    return "Google Docs";
  }
  if (remediation && slug === "google-workspace-sheets-mcp") {
    return "Google Sheets";
  }
  if (remediation && slug === "google-workspace-calendar-mcp") {
    return "Google Calendar";
  }
  if (remediation && slug === "google-workspace-people-mcp") {
    return "Google Contacts";
  }
  return label ?? slug;
}

export function isGmail(slug: string) {
  return slug === "google-gmail-mcp" || slug === "gmail";
}

export interface WorkspaceAction {
  readonly toolName: string;
  readonly source: string;
}

// Only the signed-in member form supplies this context. Forwarding uses
// source "gmail" even when its underlying connector is google-gmail-mcp.
export function workspaceAction(
  source: string,
  context: string,
): WorkspaceAction | undefined {
  const parts = context.split(" · ");
  const [slug, toolName] = parts;
  if (parts.length !== 4 || !slug || !toolName || !parts[2] || !parts[3]) {
    return;
  }
  const gmail = isGmail(source) && isGmail(slug);
  if (
    source === slug ||
    (gmail && toolName === "forward" && source === "gmail")
  ) {
    return { source, toolName };
  }
  return;
}

// Localize only known value/label pairs. A provider can supply a narrower
// scope or a policy-specific label even for a recognized operation.
export function workspaceLabel(
  { value, label }: McpElicitationOption,
  action: WorkspaceAction | undefined,
  t: TFunction<"common">,
) {
  if (value === "ALLOW_RESOURCE_ALWAYS") {
    if (label === "Always allow for this email") {
      return t(($) => {
        return $.chat.permissions.allowEmail;
      });
    }
    if (label === "Always allow for this conversation") {
      return t(($) => {
        return $.chat.permissions.allowConversation;
      });
    }
    if (label === "Always allow this file") {
      return t(($) => {
        return $.chat.permissions.allowFile;
      });
    }
  }
  if (value === "ALLOW_TOOL_ALWAYS" && label === "Always allow this tool") {
    return action
      ? persistentLabel(action, t)
      : t(($) => {
          return $.chat.permissions.allowTool;
        });
  }
  if (value === "ALLOW_AUDIENCE_ALWAYS") {
    if (action) {
      return audienceLabel(label, action, t);
    }
    if (label === "Always allow for this recipient") {
      return t(($) => {
        return $.chat.permissions.allowRecipient;
      });
    }
  }
  if (action && readsContent(action.toolName)) {
    return readLabel(value, label, t);
  }
  return label;
}

// A file or owner on a write request must not be described as read access.
function readsContent(toolName: string) {
  return [
    "get_thread",
    "get_message",
    "get_draft",
    "search_threads",
    "get_file",
    "read_file",
    "list_files",
    "search_files",
    "download_file_content",
    "get_file_metadata",
    "get_file_permissions",
    "get_shared_drive_metadata",
    "list_file_revisions",
    "list_recent_files",
    "list_shared_drives",
    "read_file_content",
    "read_presentation",
    "read_slide_page",
    "read_slide_page_thumbnail",
    "get_document",
    "read_doc",
    "get_values",
    "get_spreadsheet",
    "get_presentation",
  ].includes(toolName);
}

function readLabel(value: string, label: string, t: TFunction<"common">) {
  if (value === "ALLOW_RESOURCE_ALWAYS") {
    if (label === "Always allow for this file") {
      return t(($) => {
        return $.chat.elicitation.allowFile;
      });
    }
    if (label === "Always allow for these files") {
      return t(($) => {
        return $.chat.elicitation.allowFiles;
      });
    }
  }
  if (value === "ALLOW_OWNER_ALWAYS") {
    if (label === "Always allow for this owner") {
      return t(($) => {
        return $.chat.elicitation.allowOwner;
      });
    }
    if (label === "Always allow for these owners") {
      return t(($) => {
        return $.chat.elicitation.allowOwners;
      });
    }
  }
  return label;
}

function audienceLabel(
  label: string,
  { toolName, source }: WorkspaceAction,
  t: TFunction<"common">,
) {
  const single = label === "Always allow for this recipient";
  if (!single && label !== "Always allow for these recipients") {
    return label;
  }
  if (isGmail(source) && toolName === "send_message") {
    return single
      ? t(($) => {
          return $.chat.elicitation.gmail.allowRecipient;
        })
      : t(($) => {
          return $.chat.elicitation.gmail.allowRecipients;
        });
  }
  if (isGmail(source) && toolName === "forward") {
    return single
      ? t(($) => {
          return $.chat.elicitation.allowForwardRecipient;
        })
      : t(($) => {
          return $.chat.elicitation.allowForwardRecipients;
        });
  }
  if (
    (source === "google-calendar" ||
      source === "google-workspace-calendar-mcp") &&
    toolName === "create_event"
  ) {
    return single
      ? t(($) => {
          return $.chat.elicitation.allowInviteRecipient;
        })
      : t(($) => {
          return $.chat.elicitation.allowInviteRecipients;
        });
  }
  return label;
}

function persistentLabel(action: WorkspaceAction, t: TFunction<"common">) {
  if (isGmail(action.source)) {
    switch (action.toolName) {
      case "get_draft": {
        return t(($) => {
          return $.chat.elicitation.gmail.allowDraft;
        });
      }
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
      action:
        (isGmail(action.source) && gmailActionName(action.toolName, t)) ||
        action.toolName,
    },
  );
}
