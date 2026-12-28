import { mkdir, readFile, writeFile } from "node:fs/promises";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { renderSkillImportPrompt } from "../client-transforms/skill-import-prompt";
import { isNoBody } from "../contracts/trpc-contract";
import { CURRENT_CHAT_EVENT_SCHEMA_VERSION } from "../contracts/chat-event-schema-version";
import { CHAT_THREAD_USAGE_RUN_LIMIT } from "../contracts/chat-threads";
import { DATA_ROUTER_PROTOCOL_VERSION } from "../contracts/data-router-tools";
import {
  DEFAULT_IMAGE_MODEL,
  IMAGE_MODEL_CONFIGS,
  IMAGE_MODEL_IDS,
  PICKER_VENDORS,
  imageModelPickerOptions,
  currentImageModelId,
} from "../contracts/image-models";
import {
  FREE_IMAGE_MODEL_PLAN_KEY,
  IMAGE_MODEL_PRICE_TIER,
  isImageModelRestrictedForPlan,
} from "../contracts/image-model-price-tiers";
import {
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_HEADER,
  CLIENT_VERSION_HEADER,
  CLIENT_SESSION_ID_HEADER,
  CLIENT_REQUEST_ID_HEADER,
} from "../contracts/client-headers";
import { desktopUpdatesContract } from "../contracts/desktop-updates";
import { webFilesContract } from "../contracts/web-files";
import { connectorNativeCallbackSchema } from "../validators/connectors";
import {
  kotlinRouteBindings,
  kotlinTypeBindings,
  type KotlinApiDomain,
  type KotlinRouteBinding,
  type KotlinTypeBinding,
} from "./bindings";
import {
  defaultKotlinPackage,
  kotlinHeader,
  kotlinIdentifier as identifier,
  kotlinQuote as quote,
  kotlinTypeName as typeName,
} from "./syntax";
import {
  createCanonicalPrimitiveUsage,
  renderKotlinModels,
  type SharedPrimitivesConfig,
} from "./models";
import {
  headerBinding,
  pathBinding,
  queryBinding,
  successResponse,
  type HeaderBinding,
  type QueryBinding,
} from "./routes";
import {
  kotlinHistoryFixtureJson,
  kotlinHistoryFixtureTypes,
} from "./history-fixtures";
import { kotlinTokens } from "./source-tokens";
import { renderKotlinRunFailureReasons } from "./run-failure-reasons";
import { kotlinHistorySemanticsFixtureJson } from "./history-semantics-fixtures";
import { kotlinCommandFixtureJson } from "./command-fixtures";
import { kotlinFixtureJson } from "./fixtures";

export const generatedKotlinArtifactsRelativeDirectory =
  "android/core/api-artifacts/src/main/kotlin/ai/okou/android/api/generated/artifacts";
export const generatedKotlinBankingRelativeDirectory =
  "android/core/api-banking/src/main/kotlin/ai/okou/android/api/generated/banking";
export const generatedKotlinBrowserRelativeDirectory =
  "android/core/api-browser/src/main/kotlin/ai/okou/android/api/generated/browser";
export const generatedKotlinCommonRelativeDirectory =
  "android/core/api-common/src/main/kotlin/ai/okou/android/api/generated";
export const generatedKotlinRelativeDirectory =
  "android/core/api/src/main/kotlin/ai/okou/android/api/generated";
export const generatedKotlinConnectorsRelativeDirectory =
  "android/core/api-connectors/src/main/kotlin/ai/okou/android/api/generated/connectors";
export const generatedKotlinMailRelativeDirectory =
  "android/core/api-mail/src/main/kotlin/ai/okou/android/api/generated/mail";
export const generatedKotlinPushRelativeDirectory =
  "android/core/api-push/src/main/kotlin/ai/okou/android/api/generated/push";
export const generatedKotlinRemoteDevicesRelativeDirectory =
  "android/core/api-remote-devices/src/main/kotlin/ai/okou/android/api/generated/remotedevices";
export const generatedKotlinSettingsRelativeDirectory =
  "android/core/api-settings/src/main/kotlin/ai/okou/android/api/generated/settings";
export const generatedKotlinWorkflowsRelativeDirectory =
  "android/core/api-workflows/src/main/kotlin/ai/okou/android/api/generated/workflows";

export interface KotlinDomainModuleConfig {
  readonly domain: Exclude<KotlinApiDomain, "common">;
  readonly directory: string;
  readonly packageName: string;
  readonly modelsFile: string;
  readonly apiFile: string;
  readonly interfaceName: string;
}

export const kotlinDomainModules: readonly KotlinDomainModuleConfig[] = [
  {
    domain: "core",
    directory: generatedKotlinRelativeDirectory,
    packageName: defaultKotlinPackage,
    modelsFile: "ApiModels.kt",
    apiFile: "CanonicalApi.kt",
    interfaceName: "CanonicalApi",
  },
  {
    domain: "artifacts",
    directory: generatedKotlinArtifactsRelativeDirectory,
    packageName: `${defaultKotlinPackage}.artifacts`,
    modelsFile: "ArtifactsModels.kt",
    apiFile: "ArtifactsApi.kt",
    interfaceName: "ArtifactsApi",
  },
  {
    domain: "banking",
    directory: generatedKotlinBankingRelativeDirectory,
    packageName: `${defaultKotlinPackage}.banking`,
    modelsFile: "BankingModels.kt",
    apiFile: "BankingApi.kt",
    interfaceName: "BankingApi",
  },
  {
    domain: "browser",
    directory: generatedKotlinBrowserRelativeDirectory,
    packageName: `${defaultKotlinPackage}.browser`,
    modelsFile: "BrowserModels.kt",
    apiFile: "BrowserApi.kt",
    interfaceName: "BrowserApi",
  },
  {
    domain: "connectors",
    directory: generatedKotlinConnectorsRelativeDirectory,
    packageName: `${defaultKotlinPackage}.connectors`,
    modelsFile: "ConnectorsModels.kt",
    apiFile: "ConnectorsApi.kt",
    interfaceName: "ConnectorsApi",
  },
  {
    domain: "mail",
    directory: generatedKotlinMailRelativeDirectory,
    packageName: `${defaultKotlinPackage}.mail`,
    modelsFile: "MailModels.kt",
    apiFile: "MailApi.kt",
    interfaceName: "MailApi",
  },
  {
    domain: "push",
    directory: generatedKotlinPushRelativeDirectory,
    packageName: `${defaultKotlinPackage}.push`,
    modelsFile: "PushModels.kt",
    apiFile: "PushApi.kt",
    interfaceName: "PushApi",
  },
  {
    domain: "remote-devices",
    directory: generatedKotlinRemoteDevicesRelativeDirectory,
    packageName: `${defaultKotlinPackage}.remotedevices`,
    modelsFile: "RemoteDevicesModels.kt",
    apiFile: "RemoteDevicesApi.kt",
    interfaceName: "RemoteDevicesApi",
  },
  {
    domain: "settings",
    directory: generatedKotlinSettingsRelativeDirectory,
    packageName: `${defaultKotlinPackage}.settings`,
    modelsFile: "SettingsModels.kt",
    apiFile: "SettingsApi.kt",
    interfaceName: "SettingsApi",
  },
  {
    domain: "workflows",
    directory: generatedKotlinWorkflowsRelativeDirectory,
    packageName: `${defaultKotlinPackage}.workflows`,
    modelsFile: "WorkflowsModels.kt",
    apiFile: "WorkflowsApi.kt",
    interfaceName: "WorkflowsApi",
  },
];

const validDomains = new Set<KotlinApiDomain>([
  "common",
  ...kotlinDomainModules.map((module) => {
    return module.domain;
  }),
]);

const repositoryRoot = fileURLToPath(
  new URL("../../../../../", import.meta.url),
);
export function renderKotlinTypes(
  bindings: readonly KotlinTypeBinding[] = kotlinTypeBindings,
  packageName = defaultKotlinPackage,
  requestTypes: ReadonlySet<string> = new Set(),
  sharedPrimitives?: SharedPrimitivesConfig,
): string {
  return renderKotlinModels(
    bindings,
    packageName,
    requestTypes,
    sharedPrimitives,
  );
}

function retrofitHttpMethod(method: string, request: string | undefined) {
  return method === "DELETE" && request ? "HTTP" : method;
}

function renderHttpAnnotation(method: string, path: string) {
  return method === "HTTP"
    ? `@HTTP(method = "DELETE", path = ${quote(path)}, hasBody = true)`
    : `@${method}(${quote(path)})`;
}

function isMultipartRoute(route: KotlinRouteBinding["route"]) {
  return (
    route.contentType === "multipart/form-data" &&
    route.method === "POST" &&
    route.body !== undefined &&
    !isNoBody(route.body) &&
    !("safeParse" in route.body)
  );
}

type StreamingMode = "binary" | "ndjson";

function streamingMode(
  success: KotlinRouteBinding["route"]["responses"][number],
): StreamingMode | null {
  if (!("contentType" in success)) return null;
  if (success.contentType === "application/octet-stream") return "binary";
  if (success.contentType === "application/x-ndjson") return "ndjson";
  return null;
}

function validateAlternateResponse(
  { name, route, alternateResponse }: KotlinRouteBinding,
  types: readonly KotlinTypeBinding[],
) {
  if (alternateResponse) {
    const accepted = types.find((type) => {
      return type.name === alternateResponse.type;
    });
    if (
      !route.responses[200] ||
      !accepted ||
      accepted.direction !== "output" ||
      accepted.schema !== route.responses[alternateResponse.status] ||
      route.query
    ) {
      throw new Error(
        `${name}: expected a canonical ${alternateResponse.status} response DTO`,
      );
    }
  }
}

function validateRouteBinding(
  binding: KotlinRouteBinding,
  types: readonly KotlinTypeBinding[],
): StreamingMode | null {
  const { name, response, alternateResponse, request, route } = binding;
  if (!/^(GET|POST|PUT|PATCH|DELETE)$/u.test(route.method)) {
    throw new Error(`${name}: unsupported Retrofit route`);
  }
  if (
    Boolean(request) !== (route.body !== undefined && !isNoBody(route.body))
  ) {
    throw new Error(`${name}: unsupported request/response binding`);
  }
  const requestType = types.find((binding) => {
    return binding.name === request;
  });
  const responseType = types.find((binding) => {
    return binding.name === response;
  });
  validateAlternateResponse(binding, types);
  const success = successResponse(route, alternateResponse?.status);
  const mode = streamingMode(success);
  const validResponse = mode
    ? response === "ResponseBody" &&
      route.method === "GET" &&
      route.query === undefined
    : isNoBody(success)
      ? response === "Unit"
      : responseType?.schema === success && responseType.direction === "output";
  const validRequest =
    !request ||
    (request === "MultipartBody" && isMultipartRoute(route)) ||
    (requestType?.schema === route.body && requestType?.direction === "input");
  if (!validResponse || !validRequest) {
    throw new Error(
      `${name}: DTO binding does not match the canonical route schema`,
    );
  }
  return mode;
}

export function renderKotlinApiHeaders(
  packageName = defaultKotlinPackage,
): string {
  const header = kotlinHeader(packageName);
  const constants = {
    CLIENT_TYPE: CLIENT_TYPE_ANDROID,
    TYPE_HEADER: CLIENT_TYPE_HEADER,
    VERSION_HEADER: CLIENT_VERSION_HEADER,
    SESSION_HEADER: CLIENT_SESSION_ID_HEADER,
    REQUEST_HEADER: CLIENT_REQUEST_ID_HEADER,
    NATIVE_CONNECTOR_CALLBACK_ANDROID:
      connectorNativeCallbackSchema.enum["android-https"],
    CHAT_UPLOADED_FILE_PATH: webFilesContract.fileUrl.path,
    // Android copies this link for the Mac. The phone never requests the installer.
    DESKTOP_DMG_PATH: desktopUpdatesContract.dmgDownload.path
      .replace(":channel", "stable")
      .replace(":platform", "darwin")
      .replace(":arch", "arm64"),
  };
  return `${header}\nobject ApiHeaders {\n${Object.entries(constants)
    .map(([name, value]) => {
      return `    const val ${name} = ${quote(value)}`;
    })
    .join(
      "\n",
    )}\n    const val CHAT_EVENT_SCHEMA_VERSION = ${CURRENT_CHAT_EVENT_SCHEMA_VERSION}\n    const val CHAT_THREAD_USAGE_RUN_LIMIT = ${CHAT_THREAD_USAGE_RUN_LIMIT}\n}\n`;
}

function collectRouteImports(
  routes: readonly KotlinRouteBinding[],
  headers: readonly HeaderBinding[],
  queries: readonly QueryBinding[],
  helpers: readonly string[],
): string {
  const imports = new Set<string>();
  if (
    routes.some(({ response }) => {
      return response !== "ResponseBody";
    })
  ) {
    imports.add("retrofit2.Response");
  }
  if (
    routes.some(({ authenticated }, index) => {
      return authenticated !== false || headers[index]!.parameters.length > 0;
    })
  ) {
    imports.add("retrofit2.http.Header");
  }
  for (const [index, { route, request, response }] of routes.entries()) {
    if (routes[index]!.alternateResponse)
      imports.add("kotlinx.serialization.json.JsonObject");
    imports.add(`retrofit2.http.${retrofitHttpMethod(route.method, request)}`);
    if (response === "ResponseBody") {
      imports.add("okhttp3.ResponseBody");
      imports.add("retrofit2.Call");
      imports.add("retrofit2.http.Streaming");
      if (streamingMode(successResponse(route)) === "ndjson") {
        imports.add("retrofit2.http.Headers");
      }
    }
    if (request === "MultipartBody") imports.add("okhttp3.MultipartBody");
    if (request) imports.add("retrofit2.http.Body");
    if (route.pathParams) imports.add("retrofit2.http.Path");
    const query = queries[index]!;
    if (query.parameters.length > 0) {
      imports.add(
        query.type ? "retrofit2.http.QueryMap" : "retrofit2.http.Query",
      );
    }
  }
  if (helpers.length > 0) {
    for (const item of ["Json", "JsonObject", "JsonPrimitive"]) {
      imports.add(`kotlinx.serialization.json.${item}`);
    }
    for (const extension of ["doubleOrNull", "booleanOrNull"]) {
      if (
        helpers.some((helper) => {
          return helper.includes(`.${extension}`);
        })
      ) {
        imports.add(`kotlinx.serialization.json.${extension}`);
      }
    }
  }
  return [...imports]
    .sort()
    .map((value) => {
      return `import ${value}`;
    })
    .join("\n");
}

export function renderKotlinFiles(
  config: {
    readonly types?: readonly KotlinTypeBinding[];
    readonly routes?: readonly KotlinRouteBinding[];
    readonly packageName?: string;
    readonly interfaceName?: string;
    readonly modelsFile?: string;
    readonly apiFile?: string;
    readonly includeHeaders?: boolean;
    readonly sharedPrimitives?: SharedPrimitivesConfig;
  } = {},
): ReadonlyMap<string, string> {
  const {
    types = kotlinTypeBindings,
    routes = kotlinRouteBindings,
    packageName = defaultKotlinPackage,
    interfaceName = "CanonicalApi",
    modelsFile = "ApiModels.kt",
    apiFile = "CanonicalApi.kt",
    includeHeaders = true,
    sharedPrimitives,
  } = config;
  const serviceName = typeName(interfaceName);
  const header = kotlinHeader(packageName);
  const routeHeaders = routes.map(({ route }) => {
    return headerBinding(route);
  });
  const queries = routes.map(({ name, querySchema, route }) => {
    return queryBinding(name, route, querySchema);
  });
  const helpers: string[] = [];
  const modelTypes = [
    ...types,
    ...queries.flatMap((query) => {
      return query.type ? [query.type] : [];
    }),
  ];
  const names = routes.flatMap(({ name }, index) => {
    return queries[index]!.type ? [name, `${name}Wire`] : [name];
  });
  if (new Set(names).size !== names.length)
    throw new Error("Duplicate Retrofit method");
  const methods = routes.map((binding, index) => {
    const { name, response, request, route, authenticated } = binding;
    const mode = validateRouteBinding(binding, types);
    const path = pathBinding(route);
    const customHeaders = routeHeaders[index]!;
    const query = queries[index]!;
    const parameters = [
      ...(authenticated === false
        ? []
        : ['@Header("Authorization") token: String']),
      ...path.parameters,
      ...(request ? [`@Body body: ${typeName(request)}`] : []),
      ...query.parameters,
      ...customHeaders.parameters,
    ];
    if (query.type) {
      helpers.push(`suspend fun ${serviceName}.${identifier(name)}(${[
        ...(authenticated === false ? [] : ["token: String"]),
        ...path.arguments.map((argument) => {
          return `${argument}: String`;
        }),
        ...(request ? [`body: ${typeName(request)}`] : []),
        `query: ${typeName(query.type.name)}`,
        ...customHeaders.helperParameters,
      ].join(", ")}): Response<${typeName(response)}> =
    ${identifier(`${name}Wire`)}(${[...(authenticated === false ? [] : ["token"]), ...path.arguments, ...(request ? ["body"] : []), "query.toQueryParameters()", ...customHeaders.arguments].join(", ")})`);
      helpers.push(query.helper!);
    }
    const annotation = renderHttpAnnotation(
      retrofitHttpMethod(route.method, request),
      path.path,
    );
    const signature = `fun ${identifier(query.type ? `${name}Wire` : name)}(${parameters.join(", ")})`;
    if (mode === "ndjson") {
      return `    @Streaming\n    @Headers("Accept: application/x-ndjson")\n    ${annotation}\n    ${signature}: Call<ResponseBody>`;
    }
    if (mode === "binary") {
      return `    @Streaming\n    ${annotation}\n    ${signature}: Call<ResponseBody>`;
    }
    const body = binding.alternateResponse ? "JsonObject" : typeName(response);
    return `    ${annotation}\n    suspend ${signature}: Response<${body}>`;
  });
  const routeImports = collectRouteImports(
    routes,
    routeHeaders,
    queries,
    helpers,
  );
  const files = new Map<string, string>([
    [
      modelsFile,
      renderKotlinTypes(
        modelTypes,
        packageName,
        new Set(
          routes.flatMap(({ request }) => {
            return request ? [request] : [];
          }),
        ),
        sharedPrimitives,
      ),
    ],
    [
      apiFile,
      `${header}\n${routeImports}\n\ninterface ${serviceName} {\n${methods.join("\n\n")}\n}\n${helpers.length ? `\n${helpers.join("\n\n")}\n` : ""}`,
    ],
  ]);
  if (includeHeaders) {
    files.set("ApiHeaders.kt", renderKotlinApiHeaders(packageName));
  }
  return files;
}

export function renderKotlinTestFiles(): ReadonlyMap<string, string> {
  const files = new Map<string, string>();
  files.set(
    "android/core/api/src/test/resources/api-bindings/chat-list.json",
    kotlinFixtureJson(),
  );
  files.set(
    "android/core/api/src/test/kotlin/ai/okou/android/api/historyfixtures/ApiModels.kt",
    renderKotlinTypes(
      kotlinHistoryFixtureTypes,
      "ai.okou.android.api.historyfixtures",
    ),
  );
  files.set(
    "android/core/api/src/test/resources/api-bindings/chat-history.json",
    kotlinHistoryFixtureJson(),
  );
  files.set(
    "android/feature/conversation/src/test/resources/api-bindings/chat-history-semantics.json",
    kotlinHistorySemanticsFixtureJson(),
  );
  files.set(
    "android/core/api/src/test/resources/api-bindings/chat-commands.json",
    kotlinCommandFixtureJson(),
  );
  return files;
}

function imageToolVendorSymbol(vendor: string): string {
  const symbol = vendor
    .replaceAll(/([a-z0-9])([A-Z])/gu, "$1_$2")
    .replaceAll(/[^A-Za-z0-9]+/gu, "_")
    .replaceAll(/^_+|_+$/gu, "")
    .toUpperCase();
  if (!symbol || !/^[A-Z][A-Z0-9_]*$/u.test(symbol))
    throw new Error(`ImageToolVendor: invalid enum name for ${vendor}`);
  return symbol;
}

function resolveBindingDomain(
  domain: KotlinApiDomain | undefined,
  bindingName: string,
): KotlinApiDomain {
  const resolved = domain ?? "core";
  if (!validDomains.has(resolved)) {
    throw new Error(
      `${bindingName}: unsupported Kotlin API domain ${resolved}`,
    );
  }
  return resolved;
}

export function renderKotlinDomainFiles(
  config: {
    readonly types?: readonly KotlinTypeBinding[];
    readonly routes?: readonly KotlinRouteBinding[];
  } = {},
): ReadonlyMap<string, string> {
  const { types = kotlinTypeBindings, routes = kotlinRouteBindings } = config;
  const routeNames = new Set<string>();
  const typeNames = new Set<string>();
  const typesByDomain = new Map<KotlinApiDomain, KotlinTypeBinding[]>(
    [...validDomains].map((domain) => {
      return [domain, []];
    }),
  );
  const routesByDomain = new Map<
    Exclude<KotlinApiDomain, "common">,
    KotlinRouteBinding[]
  >(
    kotlinDomainModules.map(({ domain }) => {
      return [domain, []];
    }),
  );
  for (const binding of types) {
    if (typeNames.has(binding.name)) {
      throw new Error(`Duplicate Kotlin type binding: ${binding.name}`);
    }
    typeNames.add(binding.name);
    const domain = resolveBindingDomain(binding.domain, binding.name);
    if (
      domain === "common" &&
      (binding.reusableInput ||
        binding.reusableOutput ||
        binding.representation === "raw-object")
    ) {
      throw new Error(
        `${binding.name}: common domain bindings cannot use reusable or raw-object modifiers`,
      );
    }
    typesByDomain.get(domain)!.push(binding);
  }
  for (const binding of routes) {
    if (routeNames.has(binding.name)) {
      throw new Error(`Duplicate Kotlin route binding: ${binding.name}`);
    }
    routeNames.add(binding.name);
    const domain = resolveBindingDomain(binding.domain, binding.name);
    if (domain === "common") {
      throw new Error(
        `${binding.name}: routes cannot belong to the common domain`,
      );
    }
    routesByDomain.get(domain)!.push(binding);
  }

  const primitiveUsage = createCanonicalPrimitiveUsage();
  const files = new Map<string, string>();
  const domainOutputs: [string, string][] = [];
  for (const module of kotlinDomainModules) {
    const rendered = renderKotlinFiles({
      types: typesByDomain.get(module.domain)!,
      routes: routesByDomain.get(module.domain)!,
      packageName: module.packageName,
      interfaceName: module.interfaceName,
      modelsFile: module.modelsFile,
      apiFile: module.apiFile,
      includeHeaders: false,
      sharedPrimitives: {
        packageName: defaultKotlinPackage,
        mode: "reference",
        usage: primitiveUsage,
      },
    });
    for (const [file, source] of rendered) {
      domainOutputs.push([join(module.directory, file), source]);
    }
  }

  files.set(
    join(generatedKotlinCommonRelativeDirectory, "CommonModels.kt"),
    renderKotlinTypes(
      typesByDomain.get("common")!,
      defaultKotlinPackage,
      new Set(),
      {
        packageName: defaultKotlinPackage,
        mode: "emit",
        usage: primitiveUsage,
      },
    ),
  );
  files.set(
    join(generatedKotlinCommonRelativeDirectory, "ApiHeaders.kt"),
    renderKotlinApiHeaders(defaultKotlinPackage),
  );
  for (const [path, source] of domainOutputs) {
    files.set(path, source);
  }
  return files;
}

function kotlinImportPrompt(provider: "codex" | "claudeCode"): string {
  const prompt = renderSkillImportPrompt({
    provider,
    uploadUrl: "{{uploadUrl}}",
    token: "{{token}}",
    limits: {
      maxSkillsPerSession: "{{limits.maxSkillsPerSession}}",
      maxInstructionBytes: "{{limits.maxInstructionBytes}}",
      maxFilesPerSkill: "{{limits.maxFilesPerSkill}}",
      maxFileBytes: "{{limits.maxFileBytes}}",
      maxTotalFileBytes: "{{limits.maxTotalFileBytes}}",
      maxRequestBytes: "{{limits.maxRequestBytes}}",
    },
  });
  // Quote all desktop shell syntax before inserting Kotlin references.
  return prompt
    .split(/(?<=\n\n)/u)
    .map((part) => {
      return quote(part).replaceAll(/\{\{([a-zA-Z.]+)\}\}/gu, "${$1}");
    })
    .join(" +\n");
}

export function renderKotlinProductionFiles(): ReadonlyMap<string, string> {
  const pickerIds = new Set(
    imageModelPickerOptions(null).map(({ value }) => {
      return value;
    }),
  );
  const vendorSymbols = new Map<string, string>(
    PICKER_VENDORS.map((vendor) => {
      return [vendor, imageToolVendorSymbol(vendor)] as const;
    }),
  );
  if (new Set(vendorSymbols.values()).size !== PICKER_VENDORS.length)
    throw new Error("ImageToolVendor: enum name collision");
  return new Map([
    ...renderKotlinDomainFiles(),
    [
      join(generatedKotlinWorkflowsRelativeDirectory, "SkillImportPrompt.kt"),
      kotlinHeader(`${defaultKotlinPackage}.workflows`) +
        [
          "",
          "fun SkillImportSession.importPrompt(provider: CreateSkillImportSessionRequestProvider): String =",
          "    when (provider) {",
          "        CreateSkillImportSessionRequestProvider.CODEX -> " +
            kotlinImportPrompt("codex"),
          "        CreateSkillImportSessionRequestProvider.CLAUDECODE -> " +
            kotlinImportPrompt("claudeCode"),
          "    }",
          "",
        ].join("\n"),
    ],
    [
      join(generatedKotlinRelativeDirectory, "KnownRunFailureReason.kt"),
      renderKotlinRunFailureReasons(),
    ],
    [
      join(generatedKotlinSettingsRelativeDirectory, "BuiltInToolCatalog.kt"),
      kotlinHeader(`${defaultKotlinPackage}.settings`) +
        [
          "",
          "enum class ImageToolVendor {",
          ...PICKER_VENDORS.map((vendor) => {
            return `    ${vendorSymbols.get(vendor)},`;
          }),
          "}",
          "",
          "data class ImageToolOption(",
          "    val id: String,",
          "    val title: String,",
          "    val price: String,",
          "    val requiresPaidPlan: Boolean,",
          "    val showWhenSaved: Boolean,",
          "    val vendor: ImageToolVendor?,",
          ")",
          "",
          "const val dataRouterProtocolVersion = " +
            quote(DATA_ROUTER_PROTOCOL_VERSION),
          "const val defaultImageToolModel = " + quote(DEFAULT_IMAGE_MODEL),
          "",
          "fun currentImageToolModel(id: String?): String? = when (id) {",
          ...IMAGE_MODEL_IDS.flatMap((id) => {
            const current = currentImageModelId(id);
            return current && current !== id
              ? [`    ${quote(id)} -> ${quote(current)}`]
              : [];
          }),
          "    else -> id",
          "}",
          "",
          "fun imageToolPaidModelsAllowed(planKey: String?): Boolean =",
          "    planKey != null && planKey != " +
            quote(FREE_IMAGE_MODEL_PLAN_KEY),
          "",
          "val imageToolOptions = listOf(",
          ...[
            ...pickerIds,
            ...IMAGE_MODEL_IDS.filter((id) => {
              return !pickerIds.has(id);
            }),
          ].map((id) => {
            const showWhenSaved = imageModelPickerOptions(id).some((item) => {
              return item.value === id;
            });
            const vendorSymbol = vendorSymbols.get(
              IMAGE_MODEL_CONFIGS[id].vendor,
            );
            if (showWhenSaved && !vendorSymbol) {
              throw new Error(
                `ImageToolOption(${id}): missing ImageToolVendor for ${IMAGE_MODEL_CONFIGS[id].vendor}`,
              );
            }
            const vendorExpression = vendorSymbol
              ? `ImageToolVendor.${vendorSymbol}`
              : "null";
            return (
              "    ImageToolOption(" +
              [
                ...[
                  id,
                  IMAGE_MODEL_CONFIGS[id].label,
                  IMAGE_MODEL_PRICE_TIER[id],
                ].map(quote),
                String(isImageModelRestrictedForPlan(id, null)),
                String(showWhenSaved),
                vendorExpression,
              ].join(", ") +
              "),"
            );
          }),
          ")",
          "",
          "val publicImageToolOptions = imageToolOptions.take(" +
            String(pickerIds.size) +
            ")",
          "",
        ].join("\n"),
    ],
  ]);
}

function outputFiles(testFixtures: boolean): ReadonlyMap<string, string> {
  const production = renderKotlinProductionFiles();
  return testFixtures
    ? new Map([...production, ...renderKotlinTestFiles()])
    : production;
}

export async function checkGeneratedKotlin(
  root = repositoryRoot,
  { testFixtures = false }: { readonly testFixtures?: boolean } = {},
): Promise<string[]> {
  const findings: string[] = [];
  for (const [path, expected] of outputFiles(testFixtures)) {
    let actual: string;
    try {
      actual = await readFile(join(root, path), "utf8");
    } catch (error) {
      if (
        !(error instanceof Error) ||
        !("code" in error) ||
        error.code !== "ENOENT"
      )
        throw error;
      findings.push(`${path}: missing generated file`);
      continue;
    }
    const tokens = (source: string) => {
      const parts = kotlinTokens(source);
      return JSON.stringify(
        parts
          .filter((token, index) => {
            return (
              token.text !== "," ||
              ![")", "]", "}", ">"].includes(parts[index + 1]?.text ?? "")
            );
          })
          .map((token) => {
            return token.text;
          }),
      );
    };
    if (
      path.endsWith(".kt")
        ? tokens(actual) !== tokens(expected)
        : actual !== expected
    )
      findings.push(
        `${path}: generated API drift; run generate:kotlin and Android spotlessApply`,
      );
  }
  return findings;
}

async function main() {
  if (
    process.argv.slice(2).some((arg) => {
      return arg !== "--check";
    })
  )
    throw new Error("Usage: generate.ts [--check]");
  if (process.argv.includes("--check")) {
    const findings = await checkGeneratedKotlin(repositoryRoot, {
      testFixtures: true,
    });
    if (findings.length > 0) throw new Error(findings.join("\n"));
    return;
  }
  for (const [file, content] of outputFiles(true)) {
    const path = join(repositoryRoot, file);
    await mkdir(dirname(path), { recursive: true });
    await writeFile(path, content);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href)
  await main();
