import type { FormEvent, ReactNode } from "react";

import { ChevronRight, Plus, Trash2 } from "lucide-react";
import type {
  CreateCustomConnectorBody,
  UpdateCustomConnectorBody,
  CustomConnectorResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";
import {
  Button,
  CopyButton,
  Dialog,
  DialogContent,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Textarea,
} from "@okouai/ui";
import { Input } from "@okouai/ui/components/ui/input";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";

import { resolveApiBaseForTarget } from "../../../../signals/api-base.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import {
  addCustomConnectorInjection$,
  removeCustomConnectorInjection$,
  selectCustomConnectorIcon$,
  selectCustomConnectorAuthMethod$,
  closeCustomConnectorEditConfirmationDialog$,
  closeCustomConnectorDialog$,
  createCustomConnector$,
  customConnectorCreateForm$,
  customConnectorInvalidPrefix$,
  customConnectorEditConfirmation$,
  openCustomConnectorEditConfirmationDialog$,
  setCustomConnectorCreateField$,
  setCustomConnectorCreateKind$,
  updateCustomConnectorInjection$,
  type CustomConnectorAuthMethodType,
  type CustomConnectorCreateForm,
  type CustomConnectorInjectionDraft,
  type CustomConnectorInjectionTarget,
  updateCustomConnector$,
} from "../../../../signals/okou-page/settings/custom-connectors.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { CustomConnectorUpdateConfirm } from "./custom-connector-update-confirm.tsx";
import { CustomConnectorIconField } from "./custom-connector-icon-field.tsx";

type CreateField = Exclude<
  keyof CustomConnectorCreateForm,
  "authMethodType" | "kind" | "injections"
>;

interface CreateFormFieldProps {
  readonly form: CustomConnectorCreateForm;
  readonly setField: (field: CreateField, value: string) => void;
}

function splitNonEmpty(raw: string, pattern: string | RegExp): string[] {
  return raw
    .split(pattern)
    .map((entry) => {
      return entry.trim();
    })
    .filter((entry) => {
      return entry.length > 0;
    });
}

const AUTH_MODE_BY_METHOD_TYPE = {
  none: "none",
  automatic: "automatic",
  oauth2: "oauth",
  api: "manual",
} as const satisfies Record<
  CustomConnectorAuthMethodType,
  CustomConnectorResponse["authMode"]
>;

const OAUTH_AUTHORIZATION_PARAM_FIELDS = [
  {
    field: "oauthResource",
    placeholder: "https://api.provider.example",
  },
  {
    field: "oauthAudience",
    placeholder: "https://api.provider.example",
  },
  {
    field: "oauthAccessType",
    placeholder: "offline",
  },
  {
    field: "oauthPrompt",
    placeholder: "consent",
  },
] as const satisfies readonly {
  readonly field: CreateField;
  readonly placeholder: string;
}[];

function ConnectorField({
  id,
  field,
  form,
  setField,
  label,
  hint,
  placeholder,
  type,
  multiline = false,
  error,
}: CreateFormFieldProps & {
  readonly id: string;
  readonly field: CreateField;
  readonly label: ReactNode;
  readonly hint?: ReactNode;
  readonly placeholder?: string;
  readonly type?: string;
  readonly multiline?: boolean;
  readonly error?: string;
}) {
  return (
    <div className="flex flex-col gap-2">
      <label htmlFor={id} className="text-sm font-medium text-foreground">
        {label}
        {hint !== undefined && (
          <span className="text-muted-foreground font-normal ml-1">{hint}</span>
        )}
      </label>
      {multiline ? (
        <Textarea
          id={id}
          aria-invalid={error ? true : undefined}
          aria-describedby={error ? `${id}-error` : undefined}
          value={form[field]}
          onChange={(event) => {
            setField(field, event.target.value);
          }}
          placeholder={placeholder}
          rows={3}
          className="min-h-[72px] resize-y font-mono"
        />
      ) : (
        <Input
          id={id}
          type={type}
          value={form[field]}
          onChange={(event) => {
            setField(field, event.target.value);
          }}
          placeholder={placeholder}
        />
      )}
      {error && (
        <p id={`${id}-error`} role="alert" className="text-sm text-destructive">
          {error}
        </p>
      )}
    </div>
  );
}

function ConnectorSelectField<Value extends string>({
  id,
  label,
  ariaLabel,
  items,
  value,
  placeholder,
  variant,
  onSelect,
}: {
  readonly id?: string;
  readonly label: string;
  readonly ariaLabel?: string;
  readonly items: readonly { readonly value: Value; readonly label: string }[];
  readonly value: Value | null;
  readonly placeholder?: string;
  readonly variant?: "neutral";
  readonly onSelect: (value: Value) => void;
}) {
  return (
    <div className="flex flex-col gap-2">
      <label htmlFor={id} className="text-sm font-medium text-foreground">
        {label}
      </label>
      <Select
        items={items}
        value={value}
        onValueChange={(next, details) => {
          if (
            next === null ||
            !items.some((item) => {
              return item.value === next;
            })
          ) {
            details.cancel();
            return;
          }
          onSelect(next);
        }}
      >
        <SelectTrigger id={id} aria-label={ariaLabel} variant={variant}>
          <SelectValue placeholder={placeholder} />
        </SelectTrigger>
        <SelectContent>
          {items.map((item) => {
            return (
              <SelectItem key={item.value} value={item.value}>
                {item.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
    </div>
  );
}

function BaseFields({
  form,
  setField,
  editing,
  setKind,
  identityField,
}: CreateFormFieldProps & {
  readonly identityField: ReactNode;
  readonly editing: boolean;
  readonly setKind: (kind: CustomConnectorResponse["kind"]) => void;
}) {
  const { t } = useTranslation();
  const invalidPrefix = useGet(customConnectorInvalidPrefix$);
  const connectorTypeLabel = t(($) => {
    return $.connectors.custom.create.connectorType;
  });
  const kindItems = [
    {
      value: "http" as const,
      label: t(($) => {
        return $.connectors.custom.create.httpType;
      }),
    },
    {
      value: "mcp" as const,
      label: t(($) => {
        return $.connectors.custom.mcpStreamableHttp;
      }),
    },
  ];
  return (
    <>
      {!editing && (
        <ConnectorSelectField
          label={connectorTypeLabel}
          ariaLabel={connectorTypeLabel}
          items={kindItems}
          value={form.kind}
          onSelect={(value) => {
            if (value !== form.kind) {
              setKind(value);
            }
          }}
        />
      )}
      {identityField}
      {form.kind === "http" ? (
        <ConnectorField
          id="cc-prefixes"
          field="prefixesRaw"
          error={
            invalidPrefix
              ? t(($) => {
                  return $.connectors.custom.create.invalidPrefix;
                })
              : undefined
          }
          form={form}
          setField={setField}
          label={t(($) => {
            return $.connectors.custom.create.prefixes;
          })}
          hint={t(($) => {
            return $.connectors.custom.create.prefixesHint;
          })}
          placeholder="https://api.acme.com/v1/"
          multiline
        />
      ) : (
        <ConnectorField
          id="cc-mcp-endpoint"
          field="mcpEndpoint"
          form={form}
          setField={setField}
          label={t(($) => {
            return $.connectors.custom.create.mcpEndpoint;
          })}
          hint={t(($) => {
            return $.connectors.custom.create.mcpEndpointHint;
          })}
          placeholder={t(($) => {
            return $.connectors.custom.create.mcpEndpointPlaceholder;
          })}
        />
      )}
    </>
  );
}

function hasDuplicateInjections(
  injections: readonly CustomConnectorInjectionDraft[],
): boolean {
  const headers = new Set<string>();
  const queries = new Set<string>();
  for (const injection of injections) {
    const name = injection.name.trim();
    if (name.length === 0) {
      continue;
    }
    if (injection.target === "header") {
      const key = name.toLowerCase();
      if (headers.has(key)) {
        return true;
      }
      headers.add(key);
    } else {
      if (queries.has(name)) {
        return true;
      }
      queries.add(name);
    }
  }
  return false;
}

interface ApiInjectionRowProps {
  readonly injection: CustomConnectorInjectionDraft;
  readonly index: number;
  readonly canRemove: boolean;
  readonly locationLabel: string;
  readonly locationItems: readonly {
    readonly value: CustomConnectorInjectionTarget;
    readonly label: string;
  }[];
  readonly updateInjection: (args: {
    readonly id: string;
    readonly patch: Partial<
      Pick<CustomConnectorInjectionDraft, "target" | "name" | "valueTemplate">
    >;
  }) => void;
  readonly removeInjection: (id: string) => void;
}

function ApiInjectionRow({
  injection,
  index,
  canRemove,
  locationLabel,
  locationItems,
  updateInjection,
  removeInjection,
}: ApiInjectionRowProps) {
  const { t } = useTranslation();
  const nameId = `cc-injection-name-${index}`;
  const templateId = `cc-injection-template-${index}`;
  const isHeader = injection.target === "header";
  return (
    <div className="flex flex-col gap-3 rounded-lg border border-border p-3">
      <div className="flex items-end gap-2">
        <div className="w-40 shrink-0">
          <ConnectorSelectField
            label={locationLabel}
            ariaLabel={`${locationLabel} ${index + 1}`}
            items={locationItems}
            value={injection.target}
            onSelect={(target) => {
              updateInjection({
                id: injection.id,
                patch: { target },
              });
            }}
          />
        </div>
        <div className="flex flex-1 flex-col gap-2">
          <label
            htmlFor={nameId}
            className="text-sm font-medium text-foreground"
          >
            {isHeader
              ? t(($) => {
                  return $.connectors.custom.create.headerName;
                })
              : t(($) => {
                  return $.connectors.custom.create.queryParamName;
                })}
          </label>
          <Input
            id={nameId}
            value={injection.name}
            onChange={(event) => {
              updateInjection({
                id: injection.id,
                patch: { name: event.target.value },
              });
            }}
            placeholder={isHeader ? "Authorization" : "api_key"}
          />
        </div>
        {canRemove && (
          <Button
            type="button"
            variant="ghost"
            size="icon"
            aria-label={t(($) => {
              return $.connectors.custom.create.removeInjection;
            })}
            onClick={() => {
              removeInjection(injection.id);
            }}
          >
            <Trash2 size={16} />
          </Button>
        )}
      </div>
      <div className="flex flex-col gap-2">
        <label
          htmlFor={templateId}
          className="text-sm font-medium text-foreground"
        >
          {isHeader
            ? t(($) => {
                return $.connectors.custom.create.headerTemplate;
              })
            : t(($) => {
                return $.connectors.custom.create.queryParamTemplate;
              })}
        </label>
        <Input
          id={templateId}
          value={injection.valueTemplate}
          onChange={(event) => {
            updateInjection({
              id: injection.id,
              patch: { valueTemplate: event.target.value },
            });
          }}
          placeholder={isHeader ? "Bearer {{secret}}" : "{{secret}}"}
        />
      </div>
    </div>
  );
}

function ApiAuthenticationFields({
  form,
  editable = true,
  addInjection,
  updateInjection,
  removeInjection,
}: {
  readonly form: CustomConnectorCreateForm;
  readonly editable?: boolean;
  readonly addInjection: () => void;
  readonly updateInjection: (args: {
    readonly id: string;
    readonly patch: Partial<
      Pick<CustomConnectorInjectionDraft, "target" | "name" | "valueTemplate">
    >;
  }) => void;
  readonly removeInjection: (id: string) => void;
}) {
  const { t } = useTranslation();
  const locationLabel = t(($) => {
    return $.connectors.custom.create.injectionLocation;
  });
  const locationItems: readonly {
    readonly value: CustomConnectorInjectionTarget;
    readonly label: string;
  }[] = [
    {
      value: "header",
      label: t(($) => {
        return $.connectors.custom.create.injectionLocationHeader;
      }),
    },
    {
      value: "query",
      label: t(($) => {
        return $.connectors.custom.create.injectionLocationQuery;
      }),
    },
  ];
  const duplicateNames = editable && hasDuplicateInjections(form.injections);

  return (
    <div className="flex flex-col gap-4">
      <p className="text-xs text-muted-foreground">
        {t(($) => {
          return $.connectors.custom.create.apiAuthenticationDescription;
        })}
      </p>
      {editable ? (
        <>
          <div className="flex flex-col gap-3">
            {form.injections.map((injection, index) => {
              return (
                <ApiInjectionRow
                  key={injection.id}
                  injection={injection}
                  index={index}
                  canRemove={form.injections.length > 1}
                  locationLabel={locationLabel}
                  locationItems={locationItems}
                  updateInjection={updateInjection}
                  removeInjection={removeInjection}
                />
              );
            })}
          </div>
          <p className="text-xs text-muted-foreground">
            {t(
              ($) => {
                return $.connectors.custom.create.injectionSecretHint;
              },
              { placeholder: "{{secret}}", basicExample: "Basic {{secret}}" },
            )}
          </p>
          {duplicateNames && (
            <p role="alert" className="text-xs text-destructive">
              {t(($) => {
                return $.connectors.custom.create.injectionDuplicateError;
              })}
            </p>
          )}
          <div>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={addInjection}
            >
              <Plus size={14} />
              <span>
                {t(($) => {
                  return $.connectors.custom.create.addInjection;
                })}
              </span>
            </Button>
          </div>
        </>
      ) : (
        <p className="text-xs text-muted-foreground">
          {t(($) => {
            return $.connectors.custom.create.advancedApiPreserved;
          })}
        </p>
      )}
    </div>
  );
}

function customConnectorOAuthCallbackUrl(): string {
  return new URL(
    "/connectors/custom/callback",
    resolveApiBaseForTarget("app"),
  ).toString();
}

function OAuth2ClientFields({
  form,
  setField,
  hasStoredClientSecret,
}: CreateFormFieldProps & { readonly hasStoredClientSecret: boolean }) {
  const { t } = useTranslation();
  const publicClient = form.oauthClientAuthentication === "none";
  return (
    <>
      <ConnectorField
        id="cc-oauth-client-id"
        field="oauthClientId"
        form={form}
        setField={setField}
        label={t(($) => {
          return $.connectors.custom.create.clientId;
        })}
      />
      {!publicClient && (
        <>
          <ConnectorField
            id="cc-oauth-client-secret"
            field="oauthClientSecret"
            form={form}
            setField={setField}
            type="password"
            label={
              hasStoredClientSecret
                ? t(($) => {
                    return $.connectors.custom.create.newClientSecret;
                  })
                : t(($) => {
                    return $.connectors.custom.create.clientSecret;
                  })
            }
            placeholder={
              hasStoredClientSecret
                ? t(($) => {
                    return $.connectors.custom.create
                      .keepClientSecretPlaceholder;
                  })
                : undefined
            }
          />
          {hasStoredClientSecret && (
            <p className="text-xs text-muted-foreground">
              {t(($) => {
                return $.connectors.custom.create.keepClientSecret;
              })}
            </p>
          )}
        </>
      )}
    </>
  );
}

function OAuth2RedirectUrlField() {
  const { t } = useTranslation();
  const redirectUrl = customConnectorOAuthCallbackUrl();
  return (
    <div className="flex flex-col gap-2">
      <label
        htmlFor="cc-oauth-callback-url"
        className="text-sm font-medium text-foreground"
      >
        {t(($) => {
          return $.connectors.custom.create.redirectUrl;
        })}
        <span className="ml-1 font-normal text-amber-600 dark:text-amber-400">
          {t(($) => {
            return $.connectors.custom.create.redirectHint;
          })}
        </span>
      </label>
      <div className="relative">
        <Input
          id="cc-oauth-callback-url"
          value={redirectUrl}
          readOnly
          className="pr-10 font-mono text-xs"
        />
        <CopyButton
          type="button"
          text={redirectUrl}
          aria-label={t(($) => {
            return $.connectors.custom.create.redirectCopy;
          })}
          className="absolute top-1/2 right-1 -translate-y-1/2 p-1.5 hover:bg-state-hover"
        />
      </div>
    </div>
  );
}

function OAuth2AdvancedFields({ form, setField }: CreateFormFieldProps) {
  const { t } = useTranslation();
  const pkceItems =
    form.oauthClientAuthentication === "none"
      ? [{ value: "S256" as const, label: "S256" }]
      : [
          {
            value: "none" as const,
            label: t(($) => {
              return $.connectors.custom.create.none;
            }),
          },
          { value: "S256" as const, label: "S256" },
        ];
  return (
    <details className="group">
      <summary className="flex cursor-default list-none items-center gap-2 rounded-lg py-2.5 text-sm font-medium text-foreground hover:bg-state-hover">
        <ChevronRight
          size={16}
          className="shrink-0 transition-transform group-open:rotate-90"
        />
        <span>
          {t(($) => {
            return $.connectors.custom.create.oauthOptions;
          })}
        </span>
      </summary>
      <div className="mt-2 flex flex-col gap-4">
        <ConnectorSelectField
          label="PKCE"
          ariaLabel="PKCE"
          items={pkceItems}
          value={form.oauthPkceMethod}
          onSelect={(value) => {
            setField("oauthPkceMethod", value);
          }}
        />
        <div className="flex flex-col gap-2">
          <div>
            <p className="text-sm font-medium text-foreground">
              {t(($) => {
                return $.connectors.custom.create.authorizationParameters;
              })}
            </p>
            <p className="text-xs text-muted-foreground">
              {t(($) => {
                return $.connectors.custom.create
                  .authorizationParametersDescription;
              })}
            </p>
          </div>
          <div className="grid gap-3 sm:grid-cols-2">
            {OAUTH_AUTHORIZATION_PARAM_FIELDS.map((parameter) => {
              return (
                <ConnectorField
                  key={parameter.field}
                  id={`cc-${parameter.field}`}
                  field={parameter.field}
                  form={form}
                  setField={setField}
                  label={
                    parameter.field === "oauthResource"
                      ? t(($) => {
                          return $.connectors.custom.create.parameters.resource;
                        })
                      : parameter.field === "oauthAudience"
                        ? t(($) => {
                            return $.connectors.custom.create.parameters
                              .audience;
                          })
                        : parameter.field === "oauthAccessType"
                          ? t(($) => {
                              return $.connectors.custom.create.parameters
                                .accessType;
                            })
                          : t(($) => {
                              return $.connectors.custom.create.parameters
                                .prompt;
                            })
                  }
                  hint={t(($) => {
                    return $.connectors.custom.create.optional;
                  })}
                  placeholder={parameter.placeholder}
                />
              );
            })}
          </div>
        </div>
      </div>
    </details>
  );
}

function OAuth2AuthenticationFields({
  form,
  setField,
  editing,
  hasStoredClientSecret,
}: CreateFormFieldProps & {
  readonly editing: boolean;
  readonly hasStoredClientSecret: boolean;
}) {
  const { t } = useTranslation();
  const tokenEndpointAuthLabel = t(($) => {
    return $.connectors.custom.create.tokenEndpointAuthentication;
  });
  const authenticationItems = [
    {
      value: "client_secret_post" as const,
      label: t(($) => {
        return $.connectors.custom.create.secretInRequestBody;
      }),
    },
    {
      value: "client_secret_basic" as const,
      label: t(($) => {
        return $.connectors.custom.create.httpBasicAuthentication;
      }),
    },
    {
      value: "none" as const,
      label: t(($) => {
        return $.connectors.custom.create.publicClientNoSecret;
      }),
    },
  ];

  return (
    <div className="flex flex-col gap-4">
      <p className="text-xs text-muted-foreground">
        {t(($) => {
          return $.connectors.custom.create.oauthDescription;
        })}
      </p>
      <ConnectorField
        id="cc-oauth-authorization-url"
        field="oauthAuthorizationUrl"
        form={form}
        setField={setField}
        label={t(($) => {
          return $.connectors.custom.create.authorizationUrl;
        })}
        placeholder="https://provider.example.com/oauth/authorize"
      />
      <ConnectorField
        id="cc-oauth-token-url"
        field="oauthTokenUrl"
        form={form}
        setField={setField}
        label={t(($) => {
          return $.connectors.custom.create.tokenUrl;
        })}
        placeholder="https://provider.example.com/oauth/token"
      />
      <OAuth2ClientFields
        form={form}
        setField={setField}
        hasStoredClientSecret={hasStoredClientSecret}
      />
      <ConnectorField
        id="cc-oauth-scopes"
        field="oauthScopesRaw"
        form={form}
        setField={setField}
        label={t(($) => {
          return $.connectors.custom.create.scopes;
        })}
        hint={t(($) => {
          return $.connectors.custom.create.scopesHint;
        })}
        placeholder={"read\nwrite"}
        multiline
      />
      <ConnectorSelectField
        label={tokenEndpointAuthLabel}
        ariaLabel={tokenEndpointAuthLabel}
        items={authenticationItems}
        value={form.oauthClientAuthentication}
        onSelect={(value) => {
          setField("oauthClientAuthentication", value);
          if (value === "none") {
            setField("oauthPkceMethod", "S256");
            setField("oauthClientSecret", "");
          }
        }}
      />
      <OAuth2RedirectUrlField />
      <OAuth2AdvancedFields form={form} setField={setField} />
      {editing && (
        <p className="text-xs text-muted-foreground">
          {t(($) => {
            return $.connectors.custom.create.oauthChangesDisconnect;
          })}
        </p>
      )}
    </div>
  );
}

const SECRET_FIELD_TEMPLATE_RE = /\{\{\s*secrets\.secret\s*\}\}/u;

function connectorHasEditableApiDefinition(
  connector: CustomConnectorResponse,
): boolean {
  const field = connector.fields[0];
  const allInjections = [
    ...connector.headerInjections,
    ...connector.queryInjections,
  ];
  return (
    connector.authMode === "manual" &&
    connector.fields.length === 1 &&
    field?.key === "secret" &&
    field.kind === "secret" &&
    field.required &&
    allInjections.some((injection) => {
      return SECRET_FIELD_TEMPLATE_RE.test(injection.valueTemplate);
    })
  );
}

function connectorHasAdvancedApiDefinition(
  connector: CustomConnectorResponse | undefined,
): boolean {
  return (
    connector?.authMode === "manual" &&
    !connectorHasEditableApiDefinition(connector)
  );
}

interface CustomConnectorDefinitionParts {
  readonly fields: CustomConnectorResponse["fields"];
  readonly headerInjections: CustomConnectorResponse["headerInjections"];
  readonly queryInjections: CustomConnectorResponse["queryInjections"];
}

function manualDefinitionFromForm(
  form: CustomConnectorCreateForm,
  connector?: CustomConnectorResponse,
): CustomConnectorDefinitionParts {
  if (connector && connectorHasAdvancedApiDefinition(connector)) {
    return {
      fields: connector.fields,
      headerInjections: connector.headerInjections,
      queryInjections: connector.queryInjections,
    };
  }
  const fields =
    connector && connectorHasEditableApiDefinition(connector)
      ? connector.fields
      : [
          {
            key: "secret",
            label: "Secret",
            kind: "secret" as const,
            required: true,
            description: "API credential",
          },
        ];
  const headerInjections: {
    readonly name: string;
    readonly valueTemplate: string;
  }[] = [];
  const queryInjections: {
    readonly name: string;
    readonly valueTemplate: string;
  }[] = [];
  for (const injection of form.injections) {
    const entry = {
      name: injection.name.trim(),
      valueTemplate: injection.valueTemplate.replaceAll(
        "{{secret}}",
        "{{secrets.secret}}",
      ),
    };
    if (injection.target === "header") {
      headerInjections.push(entry);
    } else {
      queryInjections.push(entry);
    }
  }
  return {
    fields,
    headerInjections,
    queryInjections,
  };
}

function oauthDefinitionFromConnector(
  connector?: CustomConnectorResponse,
): CustomConnectorDefinitionParts {
  if (connector?.authMode === "oauth") {
    return {
      fields: connector.fields,
      headerInjections: connector.headerInjections,
      queryInjections: connector.queryInjections,
    };
  }
  return {
    fields: [],
    headerInjections: [
      {
        name: "Authorization",
        valueTemplate: "Bearer {{oauth.access_token}}",
      },
    ],
    queryInjections: [],
  };
}

function oauthAuthorizationParamsFromForm(
  form: CustomConnectorCreateForm,
  connector?: CustomConnectorResponse,
): Readonly<Record<string, string>> {
  const knownParamNames = new Set([
    "access_type",
    "audience",
    "prompt",
    "resource",
  ]);
  const authorizationParams: Record<string, string> = {};
  for (const [name, value] of Object.entries(
    connector?.oauthConfig?.authorizationParams ?? {},
  )) {
    if (!knownParamNames.has(name)) {
      authorizationParams[name] = value;
    }
  }
  const formParams = [
    ["access_type", form.oauthAccessType],
    ["audience", form.oauthAudience],
    ["prompt", form.oauthPrompt],
    ["resource", form.oauthResource],
  ] as const;
  for (const [name, rawValue] of formParams) {
    const value = rawValue.trim();
    if (value) {
      authorizationParams[name] = value;
    }
  }
  return authorizationParams;
}

function oauthConfigFromForm(
  form: CustomConnectorCreateForm,
  connector?: CustomConnectorResponse,
): NonNullable<UpdateCustomConnectorBody["oauthConfig"]> {
  return {
    providerAdapter: connector?.oauthConfig?.providerAdapter ?? "standard",
    clientId: form.oauthClientId.trim(),
    authorizationUrl: form.oauthAuthorizationUrl.trim(),
    tokenUrl: form.oauthTokenUrl.trim(),
    tokenEndpointAuthMethod: form.oauthClientAuthentication,
    pkceMethod: form.oauthPkceMethod,
    scopes: splitNonEmpty(form.oauthScopesRaw, /\s+/u),
    authorizationParams: oauthAuthorizationParamsFromForm(form, connector),
    ...(form.oauthClientAuthentication !== "none" &&
    form.oauthClientSecret.trim().length > 0
      ? { clientSecret: form.oauthClientSecret }
      : {}),
  };
}

interface CustomConnectorSharedDefinition extends CustomConnectorDefinitionParts {
  readonly displayName: string;
  readonly iconDataUrl?: string | null;
  readonly authMode: "none" | "manual" | "oauth" | "automatic";
  readonly oauthConfig?: NonNullable<UpdateCustomConnectorBody["oauthConfig"]>;
}

function sharedDefinitionFromForm(
  form: CustomConnectorCreateForm,
  connector?: CustomConnectorResponse,
): CustomConnectorSharedDefinition {
  const authMode = form.authMethodType
    ? AUTH_MODE_BY_METHOD_TYPE[form.authMethodType]
    : ("manual" as const);
  const definition: CustomConnectorDefinitionParts =
    authMode === "none"
      ? {
          fields: connector?.authMode === "none" ? connector.fields : [],
          headerInjections: [],
          queryInjections: [],
        }
      : authMode === "automatic"
        ? { fields: [], headerInjections: [], queryInjections: [] }
        : authMode === "manual"
          ? manualDefinitionFromForm(form, connector)
          : oauthDefinitionFromConnector(connector);
  return {
    displayName: form.displayName.trim(),
    ...(form.iconDataUrl !== (connector?.iconDataUrl ?? "")
      ? { iconDataUrl: form.iconDataUrl || null }
      : {}),
    ...definition,
    authMode,
    ...(authMode === "oauth"
      ? { oauthConfig: oauthConfigFromForm(form, connector) }
      : {}),
  };
}

function buildConnectorBody(
  form: CustomConnectorCreateForm,
  connector?: CustomConnectorResponse,
): UpdateCustomConnectorBody {
  const shared = sharedDefinitionFromForm(form, connector);
  const kind = connector?.kind ?? form.kind;
  return kind === "mcp"
    ? {
        ...shared,
        kind: "mcp",
        endpoint: form.mcpEndpoint.trim(),
        transport: "streamable-http",
      }
    : {
        ...shared,
        prefixTemplates: splitNonEmpty(form.prefixesRaw, "\n"),
      };
}

function buildCreateBody(
  form: CustomConnectorCreateForm,
): CreateCustomConnectorBody {
  return {
    ...buildConnectorBody(form),
    storageVersion: 1,
  };
}

function stringArraysEqual(
  left: readonly string[],
  right: readonly string[],
): boolean {
  return (
    left.length === right.length &&
    left.every((item, index) => {
      return item === right[index];
    })
  );
}

function stringRecordsEqual(
  left: Readonly<Record<string, string>>,
  right: Readonly<Record<string, string>>,
): boolean {
  const leftKeys = Object.keys(left);
  if (leftKeys.length !== Object.keys(right).length) {
    return false;
  }
  return leftKeys.every((key) => {
    return Object.hasOwn(right, key) && left[key] === right[key];
  });
}

function oauthConfigChanged(
  current: CustomConnectorResponse["oauthConfig"],
  next: UpdateCustomConnectorBody["oauthConfig"],
): boolean {
  return (
    !current ||
    !next ||
    next.clientSecret !== undefined ||
    current.providerAdapter !== next.providerAdapter ||
    current.clientId !== next.clientId ||
    current.authorizationUrl !== next.authorizationUrl ||
    current.tokenUrl !== next.tokenUrl ||
    current.tokenEndpointAuthMethod !== next.tokenEndpointAuthMethod ||
    current.pkceMethod !== next.pkceMethod ||
    !stringArraysEqual(current.scopes, next.scopes) ||
    !stringRecordsEqual(current.authorizationParams, next.authorizationParams)
  );
}

function updateDisconnectsOAuthConnections(
  connector: CustomConnectorResponse,
  body: UpdateCustomConnectorBody,
): boolean {
  if (connector.authMode !== "oauth") {
    return false;
  }
  const routingChanged =
    connector.kind === "mcp"
      ? body.kind !== "mcp" || connector.endpoint !== body.endpoint
      : body.kind === "mcp" ||
        !stringArraysEqual(connector.prefixTemplates, body.prefixTemplates);
  return (
    body.authMode !== "oauth" ||
    routingChanged ||
    oauthConfigChanged(connector.oauthConfig, body.oauthConfig)
  );
}

function canKeepStoredClientSecret(
  form: CustomConnectorCreateForm,
  connector: CustomConnectorResponse | undefined,
): boolean {
  const current = connector?.oauthConfig;
  return (
    current !== undefined &&
    current.tokenEndpointAuthMethod !== "none" &&
    form.oauthClientAuthentication !== "none" &&
    current.clientId === form.oauthClientId.trim() &&
    current.authorizationUrl === form.oauthAuthorizationUrl.trim() &&
    current.tokenUrl === form.oauthTokenUrl.trim() &&
    current.tokenEndpointAuthMethod === form.oauthClientAuthentication
  );
}

function formCanSubmit(
  form: CustomConnectorCreateForm,
  connector: CustomConnectorResponse | undefined,
): boolean {
  const connectorKind = connector?.kind ?? form.kind;
  if (
    form.displayName.trim().length === 0 ||
    (connectorKind === "http"
      ? splitNonEmpty(form.prefixesRaw, "\n").length === 0
      : form.mcpEndpoint.trim().length === 0) ||
    form.authMethodType === null
  ) {
    return false;
  }
  if (form.authMethodType === "none") {
    return true;
  }
  if (form.authMethodType === "automatic") {
    return connectorKind === "mcp";
  }
  if (form.authMethodType === "api") {
    return (
      connectorHasAdvancedApiDefinition(connector) ||
      (form.injections.every((injection) => {
        return (
          injection.name.trim().length > 0 &&
          injection.valueTemplate.trim().length > 0
        );
      }) &&
        form.injections.some((injection) => {
          return injection.valueTemplate.includes("{{secret}}");
        }) &&
        !hasDuplicateInjections(form.injections))
    );
  }
  const hasStoredClientSecret = canKeepStoredClientSecret(form, connector);
  return (
    form.oauthAuthorizationUrl.trim().length > 0 &&
    form.oauthTokenUrl.trim().length > 0 &&
    form.oauthClientId.trim().length > 0 &&
    (form.oauthClientAuthentication === "none" ||
      hasStoredClientSecret ||
      form.oauthClientSecret.trim().length > 0)
  );
}

interface AuthenticationFieldsProps extends CreateFormFieldProps {
  readonly editing: boolean;
  readonly hasStoredClientSecret: boolean;
  readonly advancedApiDefinition: boolean;
  readonly selectAuthMethod: (type: CustomConnectorAuthMethodType) => void;
  readonly addInjection: () => void;
  readonly updateInjection: (args: {
    readonly id: string;
    readonly patch: Partial<
      Pick<CustomConnectorInjectionDraft, "target" | "name" | "valueTemplate">
    >;
  }) => void;
  readonly removeInjection: (id: string) => void;
}

function AuthenticationFields({
  form,
  setField,
  editing,
  hasStoredClientSecret,
  advancedApiDefinition,
  selectAuthMethod,
  addInjection,
  updateInjection,
  removeInjection,
}: AuthenticationFieldsProps) {
  const { t } = useTranslation();
  const items = [
    {
      value: "none" as const,
      label: t(($) => {
        return $.connectors.custom.create.noAuthentication;
      }),
    },
    {
      value: "api" as const,
      label: t(($) => {
        return $.connectors.custom.create.apiAuthentication;
      }),
    },
    ...(form.kind === "mcp"
      ? [
          {
            value: "automatic" as const,
            label: t(($) => {
              return $.connectors.custom.create.automatic;
            }),
          },
        ]
      : []),
    {
      value: "oauth2" as const,
      label: t(($) => {
        return $.connectors.custom.create.customOauthApp;
      }),
    },
  ];
  return (
    <>
      <ConnectorSelectField
        id="cc-authentication"
        label={t(($) => {
          return $.connectors.custom.create.authentication;
        })}
        items={items}
        value={form.authMethodType}
        placeholder={t(($) => {
          return $.connectors.custom.create.selectAuthentication;
        })}
        variant="neutral"
        onSelect={selectAuthMethod}
      />
      {form.authMethodType === "api" && (
        <ApiAuthenticationFields
          form={form}
          editable={!advancedApiDefinition}
          addInjection={addInjection}
          updateInjection={updateInjection}
          removeInjection={removeInjection}
        />
      )}
      {form.authMethodType === "automatic" && (
        <p className="text-xs text-muted-foreground">
          <span>
            {t(($) => {
              return $.connectors.custom.create.recommended;
            })}
          </span>{" "}
          <span>
            {t(($) => {
              return $.connectors.custom.create.automaticDescription;
            })}
          </span>
        </p>
      )}
      {form.authMethodType === "oauth2" && (
        <OAuth2AuthenticationFields
          form={form}
          setField={setField}
          editing={editing}
          hasStoredClientSecret={hasStoredClientSecret}
        />
      )}
    </>
  );
}

function CustomConnectorFormBody({
  connector,
  form,
  submitting,
  canSubmit,
  onClose,
  onSubmit,
}: {
  readonly connector?: CustomConnectorResponse;
  readonly form: CustomConnectorCreateForm;
  readonly submitting: boolean;
  readonly canSubmit: boolean;
  readonly onClose: () => void;
  readonly onSubmit: (event: FormEvent<HTMLFormElement>) => void;
}) {
  const { t } = useTranslation();
  const setField = useSet(setCustomConnectorCreateField$);
  const setKind = useSet(setCustomConnectorCreateKind$);
  const selectAuthMethod = useSet(selectCustomConnectorAuthMethod$);
  const addInjection = useSet(addCustomConnectorInjection$);
  const updateInjection = useSet(updateCustomConnectorInjection$);
  const removeInjection = useSet(removeCustomConnectorInjection$);
  const [iconLoadable, selectIcon] = useLoadableSet(selectCustomConnectorIcon$);
  const signal = useGet(pageSignal$);
  const editing = connector !== undefined;

  return (
    <form className="flex flex-col gap-4" onSubmit={onSubmit}>
      <BaseFields
        identityField={
          <CustomConnectorIconField
            disabled={submitting}
            pending={iconLoadable.state === "loading"}
            error={iconLoadable.state === "hasData" ? iconLoadable.data : null}
            onSelect={(file) => {
              detach(selectIcon(file, signal), Reason.DomCallback);
            }}
          >
            <ConnectorField
              id="cc-display-name"
              field="displayName"
              form={form}
              setField={setField}
              label={t(($) => {
                return $.connectors.custom.create.displayName;
              })}
              placeholder="Acme API"
            />
          </CustomConnectorIconField>
        }
        form={form}
        setField={setField}
        setKind={setKind}
        editing={editing}
      />
      <AuthenticationFields
        form={form}
        setField={setField}
        editing={editing}
        hasStoredClientSecret={canKeepStoredClientSecret(form, connector)}
        advancedApiDefinition={connectorHasAdvancedApiDefinition(connector)}
        selectAuthMethod={selectAuthMethod}
        addInjection={addInjection}
        updateInjection={updateInjection}
        removeInjection={removeInjection}
      />
      <DialogFooter>
        <Button
          type="button"
          variant="outline"
          onClick={onClose}
          disabled={submitting}
        >
          {t(($) => {
            return $.connectors.actions.cancel;
          })}
        </Button>
        <Button
          type="submit"
          disabled={!canSubmit || iconLoadable.state === "loading"}
        >
          {submitting
            ? t(($) => {
                return editing
                  ? $.connectors.actions.savingEllipsis
                  : $.connectors.actions.creating;
              })
            : t(($) => {
                return editing
                  ? $.connectors.actions.save
                  : $.connectors.actions.create;
              })}
        </Button>
      </DialogFooter>
    </form>
  );
}

export function CustomConnectorCreateDialog({
  connector,
}: {
  readonly connector?: CustomConnectorResponse;
}) {
  const { t } = useTranslation();
  const form = useGet(customConnectorCreateForm$);
  const openEditConfirmation = useSet(
    openCustomConnectorEditConfirmationDialog$,
  );
  const closeEditConfirmation = useSet(
    closeCustomConnectorEditConfirmationDialog$,
  );
  const closeDialog = useSet(closeCustomConnectorDialog$);
  const [createLoadable, createConnector] = useLoadableSet(
    createCustomConnector$,
  );
  const [updateLoadable, updateConnector] = useLoadableSet(
    updateCustomConnector$,
  );
  const signal = useGet(pageSignal$);
  const pendingUpdate = useGet(customConnectorEditConfirmation$);

  const editing = connector !== undefined;
  const submitting = editing
    ? updateLoadable.state === "loading"
    : createLoadable.state === "loading";
  const canSubmit = !submitting && formCanSubmit(form, connector);

  const saveUpdate = (body: UpdateCustomConnectorBody) => {
    if (connector) {
      detach(
        updateConnector({ id: connector.id, body }, signal),
        Reason.DomCallback,
      );
    }
  };

  const onSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!canSubmit) {
      return;
    }
    if (connector) {
      const body = buildConnectorBody(form, connector);
      if (updateDisconnectsOAuthConnections(connector, body)) {
        openEditConfirmation({ connector, body });
        return;
      }
      saveUpdate(body);
      return;
    }
    detach(createConnector(buildCreateBody(form), signal), Reason.DomCallback);
  };

  return (
    <>
      <Dialog
        open
        onOpenChange={(open) => {
          return !open && closeDialog();
        }}
      >
        <DialogContent
          maxWidth="2xl"
          contentClassName="overflow-y-auto"
          aria-describedby={undefined}
          closeLabel={t(($) => {
            return $.connectors.actions.close;
          })}
        >
          <DialogHeader>
            <DialogTitle>
              {editing
                ? t(($) => {
                    return $.connectors.custom.edit.title;
                  })
                : t(($) => {
                    return $.connectors.custom.create.title;
                  })}
            </DialogTitle>
          </DialogHeader>
          <CustomConnectorFormBody
            connector={connector}
            form={form}
            submitting={submitting}
            canSubmit={canSubmit}
            onClose={closeDialog}
            onSubmit={onSubmit}
          />
        </DialogContent>
      </Dialog>
      {connector && pendingUpdate?.connector.id === connector.id && (
        <CustomConnectorUpdateConfirm
          submitting={submitting}
          onCancel={closeEditConfirmation}
          onConfirm={() => {
            saveUpdate(pendingUpdate.body);
          }}
        />
      )}
    </>
  );
}
