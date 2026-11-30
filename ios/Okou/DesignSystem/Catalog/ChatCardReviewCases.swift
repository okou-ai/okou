#if DEBUG || STAGING
  import Foundation

  // Recorded, synthetic route responses for the read-only staging chat preview.
  enum ChatCardReviewCases {
    static let json = #"""
      [
        {
          "key": "mail",
          "title": "Email · sent",
          "threadID": "74000000-0000-4000-8000-000000000001",
          "link": "/mail/drafts/73d13ba5-6f77-40c4-8a3d-978a47ab1101",
          "replies": [
            {
              "path": "/api/mail/drafts/73d13ba5-6f77-40c4-8a3d-978a47ab1101",
              "body": {
                "mailDraftId": "73d13ba5-6f77-40c4-8a3d-978a47ab1101",
                "mailDraftUrl": "https://app.okou.ai/mail/drafts/73d13ba5-6f77-40c4-8a3d-978a47ab1101",
                "mailDraft": {
                  "provider": "gmail",
                  "version": 3,
                  "gmailDraftId": "qa-draft",
                  "gmailThreadId": "qa-thread",
                  "gmailMessageId": "qa-message",
                  "status": "sent",
                  "subject": "Design review follow-up",
                  "body": "Hi Alex,\n\nThe email summary remains in the chat. Open the details to read this design review follow-up.\n\nThanks,\nThe QA team",
                  "detailAvailable": true,
                  "createdAt": "2026-12-01T10:00:00Z",
                  "updatedAt": "2026-12-01T10:00:00Z",
                  "attachments": [],
                  "references": [],
                  "cc": [],
                  "bcc": [],
                  "from": "team@example.com",
                  "to": [
                    "alex@example.com"
                  ],
                  "sentAt": "2026-12-01T10:00:00Z",
                  "sentGmailMessageId": "qa-sent"
                }
              },
              "status": 200
            }
          ]
        },
        {
          "key": "mail-draft",
          "title": "Email · draft",
          "threadID": "74000000-0000-4000-8000-000000000002",
          "link": "/mail/drafts/73d13ba5-6f77-40c4-8a3d-978a47ab1101",
          "replies": [
            {
              "path": "/api/mail/drafts/73d13ba5-6f77-40c4-8a3d-978a47ab1101",
              "body": {
                "mailDraftId": "73d13ba5-6f77-40c4-8a3d-978a47ab1101",
                "mailDraftUrl": "https://app.okou.ai/mail/drafts/73d13ba5-6f77-40c4-8a3d-978a47ab1101",
                "mailDraft": {
                  "provider": "gmail",
                  "version": 3,
                  "gmailDraftId": "qa-draft",
                  "gmailThreadId": "qa-thread",
                  "gmailMessageId": "qa-message",
                  "status": "draft",
                  "subject": "Design review follow-up",
                  "body": "Hi Alex,\n\nThe email summary remains in the chat. Open the details to read this design review follow-up.\n\nThanks,\nThe QA team",
                  "detailAvailable": true,
                  "createdAt": "2026-12-01T10:00:00Z",
                  "updatedAt": "2026-12-01T10:00:00Z",
                  "attachments": [],
                  "references": [],
                  "cc": [],
                  "bcc": [],
                  "from": "team@example.com",
                  "to": [
                    "alex@example.com"
                  ]
                }
              },
              "status": 200
            }
          ]
        },
        {
          "key": "mail-error",
          "title": "Email · read failed",
          "threadID": "74000000-0000-4000-8000-000000000003",
          "link": "/mail/drafts/73d13ba5-6f77-40c4-8a3d-978a47ab1101",
          "replies": [
            {
              "path": "/api/mail/drafts/73d13ba5-6f77-40c4-8a3d-978a47ab1101",
              "body": {
                "error": {
                  "code": "SERVICE_UNAVAILABLE",
                  "message": "Could not load the preview email"
                }
              },
              "status": 503
            }
          ]
        },
        {
          "key": "connector",
          "title": "Connector · connect",
          "threadID": "74000000-0000-4000-8000-000000000004",
          "link": "/connectors/slack/connect",
          "replies": [
            {
              "path": "/api/connector-catalog/slack",
              "body": {
                "connector": {
                  "slug": "slack",
                  "label": "Slack",
                  "name": "Slack",
                  "description": "Workspace messaging",
                  "authMethods": [
                    {
                      "id": "oauth",
                      "type": "oauth",
                      "label": "OAuth",
                      "grantKind": "user",
                      "manualFields": [],
                      "startOptions": [],
                      "description": "Sign in to connect Slack"
                    }
                  ],
                  "categories": [],
                  "icon": "slack"
                }
              },
              "status": 200
            },
            {
              "path": "/api/connector-accounts/connections",
              "body": {
                "connections": [],
                "defaultConnection": null,
                "nextCursor": null
              },
              "status": 200
            },
            {
              "path": "/api/connector-accounts/74000000-0000-4000-8000-000000000100",
              "body": {
                "id": "74000000-0000-4000-8000-000000000100",
                "target": {
                  "kind": "builtin",
                  "connectorSlug": "slack"
                },
                "authMethod": "oauth",
                "ready": true,
                "connectionStatus": "connected",
                "authStatus": "connected",
                "externalEmail": "qa@example.com",
                "externalUsername": "QA account",
                "label": "QA account",
                "createdAt": "2026-12-01T10:00:00Z",
                "updatedAt": "2026-12-01T10:00:00Z"
              },
              "status": 200
            },
            {
              "path": "/api/chat-threads/74000000-0000-4000-8000-000000000004/connector-access",
              "body": {
                "currentConnectionId": null,
                "enabledConnectionIds": [],
                "accounts": [],
                "available": true,
                "target": {
                  "kind": "builtin",
                  "connectorSlug": "slack"
                }
              },
              "status": 200
            }
          ]
        },
        {
          "key": "connector-account",
          "title": "Connector account · choose",
          "threadID": "74000000-0000-4000-8000-000000000005",
          "link": "/connectors/accounts/74000000-0000-4000-8000-000000000100/select?threadId=74000000-0000-4000-8000-000000000005&callbackPrompt=Continue%20the%20review&kind=builtin&connectorSlug=slack",
          "replies": [
            {
              "path": "/api/connector-catalog/slack",
              "body": {
                "connector": {
                  "slug": "slack",
                  "label": "Slack",
                  "name": "Slack",
                  "description": "Workspace messaging",
                  "authMethods": [
                    {
                      "id": "oauth",
                      "type": "oauth",
                      "label": "OAuth",
                      "grantKind": "user",
                      "manualFields": [],
                      "startOptions": [],
                      "description": "Sign in to connect Slack"
                    }
                  ],
                  "categories": [],
                  "icon": "slack"
                }
              },
              "status": 200
            },
            {
              "path": "/api/connector-accounts/connections",
              "body": {
                "connections": [],
                "defaultConnection": null,
                "nextCursor": null
              },
              "status": 200
            },
            {
              "path": "/api/connector-accounts/74000000-0000-4000-8000-000000000100",
              "body": {
                "id": "74000000-0000-4000-8000-000000000100",
                "target": {
                  "kind": "builtin",
                  "connectorSlug": "slack"
                },
                "authMethod": "oauth",
                "ready": true,
                "connectionStatus": "connected",
                "authStatus": "connected",
                "externalEmail": "qa@example.com",
                "externalUsername": "QA account",
                "label": "QA account",
                "createdAt": "2026-12-01T10:00:00Z",
                "updatedAt": "2026-12-01T10:00:00Z"
              },
              "status": 200
            },
            {
              "path": "/api/chat-threads/74000000-0000-4000-8000-000000000005/connector-access",
              "body": {
                "currentConnectionId": null,
                "enabledConnectionIds": [],
                "accounts": [],
                "available": true,
                "target": {
                  "kind": "builtin",
                  "connectorSlug": "slack"
                }
              },
              "status": 200
            }
          ]
        },
        {
          "key": "permission",
          "title": "Single permission · requested",
          "threadID": "74000000-0000-4000-8000-000000000006",
          "link": "/connectors/permissions?orgId=org_card_preview&userId=user_card_preview&action=allow&expiresIn=1h&connectorSlug=gmail&permission=mail.read",
          "replies": [
            {
              "path": "/api/connector-catalog/gmail/permissions",
              "body": {
                "permissions": {
                  "connectorSlug": "gmail",
                  "label": "Gmail",
                  "permissions": [
                    {
                      "name": "mail.read",
                      "description": "Review email access"
                    },
                    {
                      "name": "mail.send",
                      "description": "Review email access"
                    }
                  ],
                  "defaultPolicy": {
                    "permissionDefault": "ask",
                    "unknownPolicy": "ask"
                  }
                }
              },
              "status": 200
            },
            {
              "path": "/api/connector-permissions",
              "body": {
                "target": {
                  "kind": "builtin",
                  "connectorSlug": "gmail"
                },
                "grants": []
              },
              "status": 200
            }
          ]
        },
        {
          "key": "permission-done",
          "title": "Single permission · allowed",
          "threadID": "74000000-0000-4000-8000-000000000007",
          "link": "/connectors/permissions?orgId=org_card_preview&userId=user_card_preview&action=allow&expiresIn=1h&connectorSlug=gmail&permission=mail.read",
          "replies": [
            {
              "path": "/api/connector-catalog/gmail/permissions",
              "body": {
                "permissions": {
                  "connectorSlug": "gmail",
                  "label": "Gmail",
                  "permissions": [
                    {
                      "name": "mail.read",
                      "description": "Review email access"
                    },
                    {
                      "name": "mail.send",
                      "description": "Review email access"
                    }
                  ],
                  "defaultPolicy": {
                    "permissionDefault": "ask",
                    "unknownPolicy": "ask"
                  }
                }
              },
              "status": 200
            },
            {
              "path": "/api/connector-permissions",
              "body": {
                "target": {
                  "kind": "builtin",
                  "connectorSlug": "gmail"
                },
                "grants": [
                  {
                    "permission": "mail.read",
                    "action": "allow",
                    "expiresAt": "2099-01-01T00:00:00Z"
                  },
                  {
                    "permission": "mail.send",
                    "action": "allow",
                    "expiresAt": "2099-01-01T00:00:00Z"
                  }
                ]
              },
              "status": 200
            }
          ]
        },
        {
          "key": "permission-batch",
          "title": "Batch permissions · requested",
          "threadID": "74000000-0000-4000-8000-000000000008",
          "link": "/connectors/permissions/batch?orgId=org_card_preview&userId=user_card_preview&action=allow&expiresIn=1h&items=%5B%7B%22connectorSlug%22%3A%22gmail%22%2C%22permission%22%3A%22mail.read%22%7D%2C%7B%22connectorSlug%22%3A%22gmail%22%2C%22permission%22%3A%22mail.send%22%7D%5D",
          "replies": [
            {
              "path": "/api/connector-catalog/gmail/permissions",
              "body": {
                "permissions": {
                  "connectorSlug": "gmail",
                  "label": "Gmail",
                  "permissions": [
                    {
                      "name": "mail.read",
                      "description": "Review email access"
                    },
                    {
                      "name": "mail.send",
                      "description": "Review email access"
                    }
                  ],
                  "defaultPolicy": {
                    "permissionDefault": "ask",
                    "unknownPolicy": "ask"
                  }
                }
              },
              "status": 200
            },
            {
              "path": "/api/connector-permissions",
              "body": {
                "target": {
                  "kind": "builtin",
                  "connectorSlug": "gmail"
                },
                "grants": []
              },
              "status": 200
            }
          ]
        },
        {
          "key": "permission-batch-done",
          "title": "Batch permissions · allowed",
          "threadID": "74000000-0000-4000-8000-000000000009",
          "link": "/connectors/permissions/batch?orgId=org_card_preview&userId=user_card_preview&action=allow&expiresIn=1h&items=%5B%7B%22connectorSlug%22%3A%22gmail%22%2C%22permission%22%3A%22mail.read%22%7D%2C%7B%22connectorSlug%22%3A%22gmail%22%2C%22permission%22%3A%22mail.send%22%7D%5D",
          "replies": [
            {
              "path": "/api/connector-catalog/gmail/permissions",
              "body": {
                "permissions": {
                  "connectorSlug": "gmail",
                  "label": "Gmail",
                  "permissions": [
                    {
                      "name": "mail.read",
                      "description": "Review email access"
                    },
                    {
                      "name": "mail.send",
                      "description": "Review email access"
                    }
                  ],
                  "defaultPolicy": {
                    "permissionDefault": "ask",
                    "unknownPolicy": "ask"
                  }
                }
              },
              "status": 200
            },
            {
              "path": "/api/connector-permissions",
              "body": {
                "target": {
                  "kind": "builtin",
                  "connectorSlug": "gmail"
                },
                "grants": [
                  {
                    "permission": "mail.read",
                    "action": "allow",
                    "expiresAt": "2099-01-01T00:00:00Z"
                  },
                  {
                    "permission": "mail.send",
                    "action": "allow",
                    "expiresAt": "2099-01-01T00:00:00Z"
                  }
                ]
              },
              "status": 200
            }
          ]
        },
        {
          "key": "computer",
          "title": "Computer Use · requested",
          "threadID": "74000000-0000-4000-8000-000000000010",
          "link": "/computer-use/authorize/cu-card-request-931",
          "replies": [
            {
              "path": "/api/computer-use/authorization-requests/cu-card-request-931",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000010",
                "source": "chat",
                "expiresAt": "2099-01-01T00:00:00Z",
                "completedAt": null,
                "computerUseHostId": "74000000-0000-4000-8000-000000000102",
                "hosts": [
                  {
                    "id": "74000000-0000-4000-8000-000000000102",
                    "displayName": "Preview Mac",
                    "status": "online"
                  }
                ]
              },
              "status": 200
            }
          ]
        },
        {
          "key": "computer-done",
          "title": "Computer Use · approved",
          "threadID": "74000000-0000-4000-8000-000000000011",
          "link": "/computer-use/authorize/cu-card-request-931",
          "replies": [
            {
              "path": "/api/computer-use/authorization-requests/cu-card-request-931",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000011",
                "source": "chat",
                "expiresAt": "2099-01-01T00:00:00Z",
                "completedAt": "2026-12-01T10:00:00Z",
                "computerUseHostId": "74000000-0000-4000-8000-000000000102",
                "hosts": [
                  {
                    "id": "74000000-0000-4000-8000-000000000102",
                    "displayName": "Preview Mac",
                    "status": "online"
                  }
                ]
              },
              "status": 200
            }
          ]
        },
        {
          "key": "browser-auth",
          "title": "Cloud Browser authorization · requested",
          "threadID": "74000000-0000-4000-8000-000000000012",
          "link": "/browser/authorize/vm0_browser_authorization_request_test",
          "replies": [
            {
              "path": "/api/browser/authorization-requests/vm0_browser_authorization_request_test",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000012",
                "expiresAt": "2099-01-01T00:00:00Z",
                "completedAt": null,
                "cloudBrowserEnabled": false
              },
              "status": 200
            }
          ]
        },
        {
          "key": "browser-auth-done",
          "title": "Cloud Browser authorization · approved",
          "threadID": "74000000-0000-4000-8000-000000000013",
          "link": "/browser/authorize/vm0_browser_authorization_request_test",
          "replies": [
            {
              "path": "/api/browser/authorization-requests/vm0_browser_authorization_request_test",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000013",
                "expiresAt": "2099-01-01T00:00:00Z",
                "completedAt": "2026-12-01T10:00:00Z",
                "cloudBrowserEnabled": true
              },
              "status": 200
            }
          ]
        },
        {
          "key": "shell",
          "title": "Desktop Shell · requested",
          "threadID": "74000000-0000-4000-8000-000000000014",
          "link": "/computer-use/shell/authorize/74000000-0000-4000-8000-000000000101",
          "replies": [
            {
              "path": "/api/computer-use/shell/authorizations/74000000-0000-4000-8000-000000000101",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000014",
                "computerUseHostId": "74000000-0000-4000-8000-000000000102",
                "computerName": "Preview Mac",
                "reason": "Review a file in the test workspace.",
                "status": "pending",
                "approvalBlockedReason": null,
                "requestExpiresAt": "2099-01-01T00:00:00Z",
                "grantExpiresAt": "2099-01-01T00:00:00Z"
              },
              "status": 200
            }
          ]
        },
        {
          "key": "shell-done",
          "title": "Desktop Shell · approved",
          "threadID": "74000000-0000-4000-8000-000000000015",
          "link": "/computer-use/shell/authorize/74000000-0000-4000-8000-000000000101",
          "replies": [
            {
              "path": "/api/computer-use/shell/authorizations/74000000-0000-4000-8000-000000000101",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000015",
                "computerUseHostId": "74000000-0000-4000-8000-000000000102",
                "computerName": "Preview Mac",
                "reason": "Review a file in the test workspace.",
                "status": "approved",
                "approvalBlockedReason": null,
                "requestExpiresAt": "2099-01-01T00:00:00Z",
                "grantExpiresAt": "2099-01-01T00:00:00Z"
              },
              "status": 200
            }
          ]
        },
        {
          "key": "ssh",
          "title": "SSH · requested",
          "threadID": "74000000-0000-4000-8000-000000000016",
          "link": "/ssh/authorize/74000000-0000-4000-8000-000000000101",
          "replies": [
            {
              "path": "/api/ssh/authorizations/74000000-0000-4000-8000-000000000101",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000016",
                "connectionId": "74000000-0000-4000-8000-000000000102",
                "requestedByRunId": "74000000-0000-4000-8000-000000000110",
                "requiredSshHosts": [],
                "displayName": "Preview Mac",
                "username": "preview",
                "host": "mac.example.test",
                "port": 22,
                "reason": "Review a file in the test workspace.",
                "status": "pending",
                "requestExpiresAt": "2099-01-01T00:00:00Z",
                "grantExpiresAt": "2099-01-01T00:00:00Z",
                "enabled": false,
                "continuationPending": false,
                "approvalBlockedReason": null,
                "requiredPermissions": [],
                "authorizationUrl": "https://app.okou.ai/ssh/authorize/74000000-0000-4000-8000-000000000101"
              },
              "status": 200
            }
          ]
        },
        {
          "key": "ssh-done",
          "title": "SSH · approved",
          "threadID": "74000000-0000-4000-8000-000000000017",
          "link": "/ssh/authorize/74000000-0000-4000-8000-000000000101",
          "replies": [
            {
              "path": "/api/ssh/authorizations/74000000-0000-4000-8000-000000000101",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000017",
                "connectionId": "74000000-0000-4000-8000-000000000102",
                "requestedByRunId": "74000000-0000-4000-8000-000000000110",
                "requiredSshHosts": [],
                "displayName": "Preview Mac",
                "username": "preview",
                "host": "mac.example.test",
                "port": 22,
                "reason": "Review a file in the test workspace.",
                "status": "approved",
                "requestExpiresAt": "2099-01-01T00:00:00Z",
                "grantExpiresAt": "2099-01-01T00:00:00Z",
                "enabled": true,
                "continuationPending": false,
                "approvalBlockedReason": null,
                "requiredPermissions": [],
                "authorizationUrl": "https://app.okou.ai/ssh/authorize/74000000-0000-4000-8000-000000000101"
              },
              "status": 200
            }
          ]
        },
        {
          "key": "vnc",
          "title": "VNC · requested",
          "threadID": "74000000-0000-4000-8000-000000000018",
          "link": "/vnc/authorize/74000000-0000-4000-8000-000000000101",
          "replies": [
            {
              "path": "/api/vnc/authorizations/74000000-0000-4000-8000-000000000101",
              "body": {
                "id": "74000000-0000-4000-8000-000000000101",
                "chatThreadId": "74000000-0000-4000-8000-000000000018",
                "connectionId": "74000000-0000-4000-8000-000000000102",
                "requestedByRunId": "74000000-0000-4000-8000-000000000110",
                "requiredSshHosts": [],
                "displayName": "Preview Mac",
                "username": "preview",
                "host": "mac.example.test",
                "port": 5900,
                "reason": "Review a file in the test workspace.",
                "status": "pending",
                "requestExpiresAt": "2099-01-01T00:00:00Z",
                "grantExpiresAt": "2099-01-01T00:00:00Z",
                "enabled": false,
                "continuationPending": false,
                "approvalBlockedReason": null,
                "requiredPermissions": [],
                "authorizationUrl": "https://app.okou.ai/vnc/authorize/74000000-0000-4000-8000-000000000101"
              },
              "status": 200
            }
          ]
        },
        {
          "key": "remote",
          "title": "Remote Device · requested",
          "threadID": "74000000-0000-4000-8000-000000000019",
          "link": "/chats/74000000-0000-4000-8000-000000000019?remoteDeviceApproval=74000000-0000-4000-8000-000000000102&actionId=74000000-0000-4000-8000-000000000101&reason=Review%20a%20file%20in%20the%20test%20workspace.",
          "replies": [
            {
              "path": "/api/remote-devices/directory",
              "body": {
                "devices": [
                  {
                    "id": "74000000-0000-4000-8000-000000000102",
                    "displayName": "Preview Mac",
                    "accessAllowed": false,
                    "accessExpiresAt": null,
                    "connections": []
                  }
                ]
              },
              "status": 200
            }
          ]
        },
        {
          "key": "remote-done",
          "title": "Remote Device · allowed",
          "threadID": "74000000-0000-4000-8000-000000000020",
          "link": "/chats/74000000-0000-4000-8000-000000000020?remoteDeviceApproval=74000000-0000-4000-8000-000000000102&actionId=74000000-0000-4000-8000-000000000101&reason=Review%20a%20file%20in%20the%20test%20workspace.",
          "replies": [
            {
              "path": "/api/remote-devices/directory",
              "body": {
                "devices": [
                  {
                    "id": "74000000-0000-4000-8000-000000000102",
                    "displayName": "Preview Mac",
                    "accessAllowed": true,
                    "accessExpiresAt": "2099-01-01T00:00:00Z",
                    "connections": []
                  }
                ]
              },
              "status": 200
            }
          ]
        },
        {
          "key": "artifact",
          "title": "Artifact · text file",
          "threadID": "74000000-0000-4000-8000-000000000021",
          "link": "/artifacts/74000000000040008000000000000001",
          "replies": [
            {
              "path": "/api/artifacts/by-url",
              "body": {
                "filename": "review.txt",
                "contentType": "text/plain",
                "size": 64,
                "preview": {
                  "kind": "text"
                }
              },
              "status": 200
            },
            {
              "path": "/api/artifact-references/74000000000040008000000000000001",
              "body": {
                "url": "https://assets.chat-card-preview.invalid/review.txt",
                "downloadUrl": "https://assets.chat-card-preview.invalid/review.txt",
                "filename": "review.txt",
                "contentType": "text/plain"
              },
              "status": 200
            },
            {
              "path": "/review.txt",
              "body": "Chat card preview notes.\nTreat this as synthetic fixture content.",
              "status": 200,
              "mime": "text/plain"
            }
          ]
        },
        {
          "key": "browser-session",
          "title": "Browser Session · unavailable",
          "threadID": "74000000-0000-4000-8000-000000000022",
          "link": "/browsers/74000000-0000-4000-8000-000000000022",
          "replies": [
            {
              "path": "/api/chat-threads/{thread}/browser",
              "body": {
                "error": {
                  "code": "NOT_FOUND",
                  "message": "Browser session unavailable"
                }
              },
              "status": 404
            }
          ]
        },
        {
          "key": "browser-input",
          "title": "Browser user action · unavailable",
          "threadID": "74000000-0000-4000-8000-000000000023",
          "link": "/browser/actions/vm0_browser_user_action_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa?threadId=74000000-0000-4000-8000-000000000023&callbackPrompt=Continue%20the%20review",
          "replies": [
            {
              "path": "/api/browser/user-actions/vm0_browser_user_action_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
              "body": {
                "error": {
                  "code": "NOT_FOUND",
                  "message": "Input request unavailable"
                }
              },
              "status": 404
            }
          ]
        },
        {
          "key": "banking",
          "title": "Banking · disconnected",
          "threadID": "74000000-0000-4000-8000-000000000024",
          "link": "/banking/access?threadId=74000000-0000-4000-8000-000000000024&callbackPrompt=Continue%20the%20review&reason=Review%20the%20test%20balances.",
          "replies": [
            {
              "path": "/api/banking/access-requests/current",
              "body": {
                "connection": null,
                "grant": null,
                "session": null
              },
              "status": 200
            }
          ]
        },
        {
          "key": "wallet",
          "title": "Link Wallet · authorization",
          "threadID": "74000000-0000-4000-8000-000000000025",
          "link": "https://login.link.com/auth?scope=userinfo%3Aread&state=demodemodemodemodemodemodemodemodemodemodemodemo",
          "replies": [
            {
              "path": "/api/wallet/connect/status",
              "body": {
                "status": "unavailable"
              },
              "status": 200
            }
          ]
        },
        {
          "key": "subscription",
          "title": "Subscription reset · unavailable",
          "threadID": "74000000-0000-4000-8000-000000000026",
          "link": "/subscriptions/74000000-0000-4000-8000-000000000103/reset?idempotencyKey=74000000-0000-4000-8000-000000000104",
          "replies": []
        },
        {
          "key": "upgrade",
          "title": "Plan upgrade · available",
          "threadID": "74000000-0000-4000-8000-000000000027",
          "link": "/?settings=billing&billingView=plans",
          "replies": []
        },
        {
          "key": "unavailable",
          "title": "Unavailable action · invalid link",
          "threadID": "74000000-0000-4000-8000-000000000028",
          "link": "/banking/access?reason=Missing%20chat%20context",
          "replies": []
        },
        {
          "key": "failure",
          "title": "Run failure · time limit",
          "threadID": "74000000-0000-4000-8000-000000000029",
          "link": "",
          "replies": []
        },
        {
          "key": "work",
          "title": "Work history · collapsed",
          "threadID": "74000000-0000-4000-8000-000000000030",
          "link": "",
          "replies": []
        }
      ]
      """#
  }
#endif
