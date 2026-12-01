#if DEBUG || STAGING
  // Synthetic route responses for the read-only staging chat preview.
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
        }
      ]
      """#
  }
#endif
