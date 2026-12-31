import { randomUUID } from "node:crypto";
import { createContext, Script } from "node:vm";

import {
  browserUserActionsContract,
  type BrowserUserActionApplyRequest,
  type BrowserUserActionCreateRequest,
  type BrowserUserActionFieldKind,
} from "@okouai/api-contracts/contracts/browser-user-actions";
import {
  DeleteObjectsCommand,
  GetObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { slackEventsContract } from "@okouai/api-contracts/contracts/slack-events";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { HttpResponse, http } from "msw";
import { expect, test } from "vitest";
import { array, object, string, unknown as unknownValue } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { slackEventsRoutes } from "../slack-events";
import { userPreferencesRoutes } from "../user-preferences";
import { browserUserActionRoutes } from "../browser-user-actions";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createBrowserFixtures } from "./helpers/browser-fixture";
import {
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { createRouteMocks } from "./helpers/route-test";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";

const context = testContext();
const browsers = createBrowserFixtures(context);

interface FormOption {
  label: string;
  value: string;
  disabled: boolean;
  selected: boolean;
}

interface Field {
  readonly key: string;
  readonly type: string;
  readonly kind: BrowserUserActionFieldKind;
  readonly value?: string;
  readonly defaultValue?: string;
  readonly min?: string;
  readonly max?: string;
  readonly step?: string;
  readonly required?: boolean;
  readonly checked?: boolean;
  readonly name?: string;
  readonly label?: string;
  readonly disabled?: boolean;
  readonly options?: FormOption[];
  readonly valid?: (value: string) => boolean;
  readonly files?: File[];
}

function installForm(
  provider: ReturnType<typeof browsers.profileProvider>,
  fields: readonly Field[],
) {
  const events: string[] = [];
  const document = {
    querySelectorAll() {
      return [...nodes.values()].filter((control) => {
        return control instanceof Input;
      });
    },
  };
  class Input {
    readonly key: string;
    type: string;
    readonly tagName: string = "INPUT";
    readonly ownerDocument = document;
    isConnected = true;
    mainDocument = true;
    readOnly = false;
    disabled: boolean;
    required: boolean;
    indeterminate = false;
    multiple: boolean;
    accept = ".txt";
    webkitdirectory = false;
    fileSelection: File[];
    minLength = -1;
    maxLength = -1;
    pattern = "";
    min: string;
    max: string;
    step: string;
    innerValue: string;
    defaultValue: string | null;
    innerChecked: boolean;
    readonly name: string;
    form: object | null = null;
    readonly label: string;
    readonly valid?: Field["valid"];
    afterChange?: () => void;

    constructor(field: Field) {
      this.key = field.key;
      this.multiple = field.type === "file";
      this.fileSelection = [...(field.files ?? [])];
      this.type = field.type;
      this.innerValue = field.value ?? "";
      this.defaultValue = field.defaultValue ?? null;
      this.innerChecked = field.checked ?? false;
      this.required = field.required ?? false;
      this.disabled = field.disabled ?? false;
      this.min = field.min ?? "";
      this.max = field.max ?? "";
      this.step = field.step ?? "";
      this.name = field.name ?? "";
      this.label = field.label ?? field.key;
      this.valid = field.valid;
    }

    getRootNode() {
      return this.mainDocument ? this.ownerDocument : {};
    }
    compareDocumentPosition(other: Input): number {
      const inputs = document.querySelectorAll();
      return inputs.indexOf(this) < inputs.indexOf(other) ? 4 : 2;
    }
    matches(selector: string) {
      return selector === ":disabled" && this.disabled;
    }
    hasAttribute() {
      return false;
    }
    getAttribute(name: string) {
      if (name === "aria-label") {
        return this.label;
      }
      if (name === "value") {
        return this.defaultValue;
      }
      return null;
    }
    get files() {
      return this.fileSelection;
    }
    set files(value: File[]) {
      this.fileSelection = value;
    }
    get value() {
      return this.innerValue;
    }
    set value(value: string) {
      this.innerValue = value;
    }
    get checked() {
      return this.innerChecked;
    }
    set checked(value: boolean) {
      if (value && this.type === "radio") {
        for (const other of document.querySelectorAll()) {
          if (other.type === "radio" && other.name === this.name) {
            other.innerChecked = false;
          }
        }
      }
      this.innerChecked = value;
    }
    get validity() {
      return { valid: this.checkValidity() };
    }
    checkValidity() {
      return this.value === ""
        ? !this.required
        : (this.valid?.(this.value) ?? true);
    }
    cloneNode() {
      return new Input({
        key: this.key,
        type: this.type,
        kind: "text",
        defaultValue: this.defaultValue ?? undefined,
        required: this.required,
        valid: this.valid,
      });
    }
    dispatchEvent(event: Event) {
      events.push(`${this.key}:${event.type}`);
      if (event.type === "change") {
        this.afterChange?.();
      }
      return true;
    }
  }
  class Textarea extends Input {
    override readonly tagName = "TEXTAREA";
    override get value() {
      return this.innerValue;
    }
    override set value(value: string) {
      this.innerValue = value;
    }
  }
  class Select extends Input {
    override readonly tagName = "SELECT";
    readonly options: FormOption[];
    constructor(field: Field) {
      super(field);
      this.multiple = field.type === "select-multiple";
      this.options =
        field.options?.map((entry) => {
          return { ...entry };
        }) ?? [];
    }
    set selectedIndex(index: number) {
      for (const [optionIndex, option] of this.options.entries()) {
        option.selected = optionIndex === index;
      }
    }
  }
  class OptGroup {}
  const nodes = new Map(
    fields.map((field, index) => {
      const Control =
        field.type === "textarea" ? Textarea : field.options ? Select : Input;
      return [index + 1, new Control(field)];
    }),
  );
  class Transfer {
    readonly files: File[] = [];
    readonly items = {
      add: (file: File) => {
        this.files.push(file);
      },
    };
  }
  const browserContext: { receiver: unknown; args: unknown[] } & Record<
    string,
    unknown
  > = {
    receiver: undefined,
    args: [],
    document,
    Node: { DOCUMENT_POSITION_FOLLOWING: 4 },
    Event,
    File,
    atob,
    DataTransfer: Transfer,
    HTMLInputElement: Input,
    HTMLTextAreaElement: Textarea,
    HTMLSelectElement: Select,
    HTMLOptGroupElement: OptGroup,
  };
  const sandbox = createContext(browserContext, {
    codeGeneration: { strings: false, wasm: false },
  });
  const functions = new Map<string, Script>();
  const handles = new Map<string, unknown>();
  let sequence = 0;
  function objectId(value: unknown) {
    const found = [...handles].find(([, candidate]) => {
      return candidate === value;
    });
    if (found) {
      return found[0];
    }
    const id = `object-${++sequence}`;
    handles.set(id, value);
    return id;
  }
  const call = object({
    objectId: string(),
    functionDeclaration: string(),
    returnByValue: unknownValue(),
    arguments: array(
      object({
        value: unknownValue().optional(),
        objectId: string().optional(),
      }),
    ).optional(),
  });
  function executePageFunction(params: unknown) {
    const request = call.parse(params);
    const declaration = request.functionDeclaration;
    let script = functions.get(declaration);
    if (!script) {
      script = new Script(`Reflect.apply((${declaration}), receiver, args)`);
      functions.set(declaration, script);
    }
    browserContext.receiver = handles.get(request.objectId);
    browserContext.args =
      request.arguments?.map((arg) => {
        return arg.objectId ? handles.get(arg.objectId) : arg.value;
      }) ?? [];
    const result: unknown = script.runInContext(sandbox);
    return {
      result:
        request.returnByValue === false && result !== null
          ? { objectId: objectId(result) }
          : { value: result },
    };
  }
  provider.native.command = ({ method, params, sessionId }) => {
    switch (method) {
      case "Target.attachToTarget": {
        return { sessionId: `form-${String(params.targetId)}` };
      }
      case "Page.getFrameTree": {
        const page = provider.native.targets.get(sessionId?.slice(5) ?? "");
        return {
          frameTree: {
            frame: { id: "main", loaderId: "document", url: page?.url },
          },
        };
      }
      case "Page.createIsolatedWorld": {
        return { executionContextId: 1 };
      }
      case "DOM.resolveNode": {
        const node = nodes.get(Number(params.backendNodeId));
        if (!node?.isConnected) {
          return new Error("No node with given id found");
        }
        return { object: { objectId: objectId(node) } };
      }
      case "DOM.describeNode": {
        const handle = handles.get(String(params.objectId));
        const entry = [...nodes].find(([, node]) => {
          return node === handle;
        });
        return {
          node: { backendNodeId: entry?.[0], nodeName: entry?.[1].tagName },
        };
      }
      case "Runtime.getProperties": {
        const handle = handles.get(String(params.objectId));
        if (!Array.isArray(handle)) {
          throw new Error("Expected a radio group array from the Browser");
        }
        return {
          result: [
            ...handle.map((entry: unknown, index) => {
              return {
                name: String(index),
                value: { objectId: objectId(entry) },
              };
            }),
            { name: "formOwner", value: { subtype: "null", value: null } },
          ],
        };
      }
      case "Runtime.callFunctionOn": {
        return executePageFunction(params);
      }
      default: {
        throw new Error(`Unexpected form CDP command: ${method}`);
      }
    }
  };

  function byKey(key: string) {
    const node = [...nodes.values()].find((entry) => {
      return entry.key === key;
    });
    if (!node) {
      throw new Error(`Missing Browser page field ${key}`);
    }
    return node;
  }
  return {
    byKey,
    events,
    selected(key: string) {
      const node = byKey(key);
      if (!(node instanceof Select)) {
        throw new Error("Expected a select control");
      }
      return node.options.flatMap((option, index) => {
        return option.selected ? [index] : [];
      });
    },
  };
}

async function runFromSlack(
  owned: Awaited<ReturnType<typeof browsers.fixture>>["owned"],
) {
  const slack = createBddIntegrationApi(context);
  const runners = createRunsApi(context);
  return await owned.run(async () => {
    slack.configureSlackAppMocks();
    const workspace = await slack.installSlackWorkspace(owned.actor);
    createRouteMocks(context).clerk.session(
      owned.actor.userId,
      owned.actor.orgId,
    );
    await accept(
      setupApp({ context, routes: userPreferencesRoutes })(
        userPreferencesContract,
      ).update({
        headers: { authorization: "Bearer clerk-session" },
        body: { cloudBrowserEnabledByDefault: true },
      }),
      [200],
    );
    const body = JSON.stringify({
      type: "event_callback",
      team_id: workspace.teamId,
      event_id: `Ev${randomUUID()}`,
      event: {
        type: "message",
        channel_type: "im",
        user: workspace.installerSlackUserId,
        channel: "D_NATIVE_BROWSER",
        text: "Sign in to the website",
        ts: "1796065400.000001",
      },
    });
    await accept(
      setupApp({ context, routes: slackEventsRoutes })(
        slackEventsContract,
      ).post({
        body,
        extraHeaders: {
          "content-type": "application/json",
          ...slack.signedSlackIngressHeaders(body),
        },
      }),
      [200],
    );
    const execution = await runners.nextReceivedExecution(owned.runnerGroup);
    owned.rememberExecution(execution.runId, execution.sandboxToken);
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the Slack Run to have a Browser chat");
    }
    return { execution, threadId };
  });
}

async function browserForm(
  fields: readonly Field[],
  source: "web" | "slack" = "web",
) {
  const provider = browsers.profileProvider();
  const page = installForm(provider, fields);
  const { owned, start, runnerIdentity, featureActor } =
    await browsers.fixture(provider);
  const chat = source === "slack" ? await runFromSlack(owned) : await start();
  const runHeaders = {
    authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
  };
  const browser = await browsers.open({
    runId: chat.execution.runId,
    runnerIdentity,
  });
  if (browser.status !== "active") {
    throw new Error("Expected to open the chat's Browser");
  }
  const target = [...provider.native.targets.values()].find((entry) => {
    return entry.windowId === browser.window.primaryWindowId;
  });
  if (!target) {
    throw new Error("The Browser provider has no foreground page");
  }
  target.url = "https://onboarding.example.test/form";
  const { targetId } = target;
  const api = setupApp({ context, routes: browserUserActionRoutes })(
    browserUserActionsContract,
  );
  function member() {
    createRouteMocks(context).clerk.session(
      owned.actor.userId,
      owned.actor.orgId,
      owned.actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }
  function createBody(
    selected: readonly string[] = fields.map(({ key }) => {
      return key;
    }),
    required = false,
  ): BrowserUserActionCreateRequest {
    return {
      kind: "input",
      title: "Confirm form details",
      reason: "Finish the website form",
      callbackPrompt: "Continue with the form",
      pageTargetId: targetId,
      fields: fields.flatMap((field, index) => {
        return selected.includes(field.key)
          ? [
              {
                key: field.key,
                label: field.label ?? field.key,
                fieldKind: field.kind,
                backendNodeId: index + 1,
                required,
              },
            ]
          : [];
      }),
    };
  }
  async function action(
    selected?: readonly string[] | BrowserUserActionCreateRequest,
    required?: boolean,
  ) {
    const body =
      selected && "fields" in selected
        ? selected
        : createBody(selected, required);
    const {
      body: { action: created, actionUrl },
    } = await accept(api.create({ headers: runHeaders, body }), [201]);
    const params = { requestToken: created.requestToken };
    return {
      created,
      actionUrl,
      apply(values: BrowserUserActionApplyRequest["values"]) {
        return api.apply({ headers: member(), params, body: { values } });
      },
      async preflight() {
        return (
          await accept(
            api.preflight({ headers: member(), params, body: {} }),
            [200],
          )
        ).body;
      },
      async get() {
        return (await accept(api.get({ headers: member(), params }), [200]))
          .body;
      },
    };
  }
  return {
    page,
    api,
    featureActor,
    runHeaders,
    member,
    createBody,
    action,
    chat,
    actor: owned.actor,
  };
}

test("fills one code across six exact controls alongside an independent field", async () => {
  const digits = Array.from({ length: 6 }, (_, index) => {
    return {
      key: `digit${index}`,
      type: index === 0 ? "tel" : "number",
      kind: "one_time_code" as const,
    };
  });
  const { action, page, api, runHeaders, createBody, featureActor } =
    await browserForm([...digits, { key: "name", type: "text", kind: "text" }]);
  page.byKey("digit0").maxLength = 1;
  page.byKey("digit0").pattern = "[0-9]";
  page.byKey("digit2").required = true;
  page.byKey("name").maxLength = 40;
  const body = createBody(["name"]);
  body.fields.unshift({
    key: "code",
    label: "Email code",
    required: true,
    fieldKind: "one_time_code",
    backendNodeIds: [1, 2, 3, 4, 5, 6],
  });
  await accept(api.create({ headers: runHeaders, body }), [400]);
  await updateFeatureSwitchesForUser(context, featureActor, {
    browserInputTargets: true,
  });
  const current = await action(body);
  await updateFeatureSwitchesForUser(context, featureActor, {
    browserInputTargets: false,
  });
  expect(current.created.fields).toHaveLength(2);
  expect(current.created.fields[0]).toMatchObject({
    key: "code",
    fieldKind: "one_time_code",
    label: "Email code",
    control: { minLength: 6, maxLength: 6 },
  });
  const verified = await current.preflight();
  expect(verified.fields[0]?.control).toStrictEqual({
    tagName: "INPUT",
    inputType: "text",
    minLength: 6,
    maxLength: 6,
    siteRequired: true,
  });
  expect(verified.fields[1]?.control.maxLength).toBe(40);
  expect(JSON.stringify(verified)).not.toContain("backendNodeId");
  const mismatch = await accept(
    current.apply([{ key: "code", checked: true, observedChecked: false }]),
    [400],
  );
  expect(mismatch.body.error.code).toBe("BROWSER_USER_ACTION_INVALID_VALUES");
  for (const value of ["12345", "1234567"]) {
    const invalid = await accept(
      current.apply([{ key: "code", value }]),
      [409],
    );
    expect(invalid.body.error).toMatchObject({
      code: "BROWSER_USER_ACTION_INVALID_VALUE",
      message: "Enter exactly 6 characters for this field.",
    });
  }
  expect(page.events).toStrictEqual([]);
  const result = await accept(
    current.apply([
      { key: "name", value: "Ada" },
      { key: "code", value: "012034" },
    ]),
    [200],
  );
  expect(result.body.state).toBe("succeeded");
  expect(
    digits.map(({ key }) => {
      return page.byKey(key).value;
    }),
  ).toStrictEqual(["0", "1", "2", "0", "3", "4"]);
  expect(page.byKey("name").value).toBe("Ada");
  expect(JSON.stringify(await current.get())).not.toContain("012034");
});

test.each([
  { after: "name", removed: "last", written: ["name"] },
  { after: "middle", removed: "first", written: ["name", "first", "middle"] },
])(
  "stops filling a split code when changing $after removes $removed",
  async ({ after, removed, written }) => {
    const { action, page, createBody, featureActor } = await browserForm([
      { key: "name", type: "text", kind: "text" },
      { key: "first", type: "tel", kind: "one_time_code" },
      { key: "middle", type: "tel", kind: "one_time_code" },
      { key: "last", type: "tel", kind: "one_time_code" },
    ]);
    await updateFeatureSwitchesForUser(context, featureActor, {
      browserInputTargets: true,
    });
    const body = createBody(["name"]);
    body.fields.push({
      key: "code",
      label: "Code",
      fieldKind: "one_time_code",
      required: true,
      backendNodeIds: [2, 3, 4],
    });
    const current = await action(body);
    page.byKey(after).afterChange = () => {
      page.byKey(removed).isConnected = false;
    };
    const result = await accept(
      current.apply([
        { key: "name", value: "Ada" },
        { key: "code", value: "012" },
      ]),
      [200],
    );
    expect(result.body.state).toBe("uncertain");
    expect(page.events).toStrictEqual(
      written.flatMap((key) => {
        return [`${key}:input`, `${key}:change`];
      }),
    );
  },
);

test("checks the order and identity of grouped text inputs before and during writes", async () => {
  const { action, page, api, runHeaders, createBody, featureActor } =
    await browserForm([
      { key: "left", type: "text", kind: "text" },
      { key: "right", type: "text", kind: "text" },
    ]);
  await updateFeatureSwitchesForUser(context, featureActor, {
    browserInputTargets: true,
  });
  const body = createBody([]);
  const field = {
    key: "pair",
    label: "Pair",
    fieldKind: "text" as const,
    required: true,
  };
  body.fields.push({ ...field, backendNodeIds: [2, 1] });
  await accept(api.create({ headers: runHeaders, body }), [409]);
  body.fields = [{ ...field, backendNodeIds: [1, 2] }];
  const check = await action(body);
  const submit = await action(body);
  const values = [{ key: "pair", value: "AB" }];
  page.byKey("right").form = {};
  expect((await check.preflight()).state).toBe("stale");
  expect((await accept(submit.apply(values), [200])).body.state).toBe("stale");
  expect(page.events).toStrictEqual([]);
  page.byKey("right").form = null;
  const changed = await action(body);
  page.byKey("left").afterChange = () => {
    page.byKey("right").isConnected = false;
  };
  expect((await accept(changed.apply(values), [200])).body.state).toBe(
    "uncertain",
  );
  expect(page.events).toStrictEqual(["left:input", "left:change"]);
});

test(
  "browser-034 (1/2) preserves optional consent and rejects a stale checkbox observation",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { action, page } = await browserForm([
      { key: "consent", type: "checkbox", kind: "checkbox", checked: true },
    ]);
    const noChange = await action();
    expect(noChange.created.fields[0]?.control.checked).toBeUndefined();
    expect((await noChange.preflight()).fields[0]?.control).toMatchObject({
      checked: true,
      siteRequired: false,
    });
    expect((await accept(noChange.apply([]), [200])).body.state).toBe(
      "succeeded",
    );
    expect(page.events).toStrictEqual([]);
    const uncheck = await action();
    const stale = await action();
    expect(
      (
        await accept(
          uncheck.apply([
            { key: "consent", observedChecked: true, checked: false },
          ]),
          [200],
        )
      ).body.state,
    ).toBe("succeeded");
    expect(page.byKey("consent").checked).toBeFalsy();
    expect(
      (
        await accept(
          stale.apply([
            { key: "consent", observedChecked: true, checked: false },
          ]),
          [200],
        )
      ).body.state,
    ).toBe("stale");
    expect(page.events).toStrictEqual(["consent:input", "consent:change"]);
  },
);

test(
  "browser-034 (2/2) requires explicit confirmation for a required checkbox",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { page, action } = await browserForm([
      { key: "consent", type: "checkbox", kind: "checkbox" },
    ]);
    const selected = await action(undefined, true);
    const failure = await accept(selected.apply([]), [400]);
    expect(failure.body.error.code).toBe(
      "BROWSER_USER_ACTION_REQUIRED_VALUE_MISSING",
    );
    const denied = await accept(
      selected.apply([
        { key: "consent", observedChecked: false, checked: false },
      ]),
      [400],
    );
    expect(denied.body.error.code).toBe(
      "BROWSER_USER_ACTION_REQUIRED_VALUE_MISSING",
    );
    expect(
      (
        await accept(
          selected.apply([
            { key: "consent", observedChecked: false, checked: true },
          ]),
          [200],
        )
      ).body.state,
    ).toBe("succeeded");
    expect(page.byKey("consent").checked).toBeTruthy();
  },
);

test(
  "browser-035 selects an exact same-value radio member and checks group changes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { action, page } = await browserForm([
      {
        key: "standard",
        label: "Delivery",
        type: "radio",
        kind: "radio",
        name: "shipping",
        value: "private-same-value",
        checked: true,
      },
      {
        key: "other",
        label: "Delivery",
        type: "radio",
        kind: "radio",
        name: "shipping",
        value: "private-same-value",
      },
      {
        key: "disabled",
        type: "radio",
        kind: "radio",
        name: "shipping",
        value: "unavailable",
        disabled: true,
      },
    ]);
    const pending = await action(["standard"]);
    const preflight = await pending.preflight();
    const control = preflight.fields[0]?.control;
    const groupFingerprint = control?.radioGroupFingerprint;
    if (!groupFingerprint) {
      throw new Error("Expected a radio group fingerprint");
    }
    expect(control.radioOptions).toMatchObject([
      { index: 0, selected: true, label: "Delivery" },
      { index: 1, selected: false, label: "Delivery" },
      { index: 2, disabled: true },
    ]);
    expect(JSON.stringify(preflight)).not.toContain("private-same-value");
    const select = {
      key: "standard",
      observedSelectedIndex: 0,
      groupFingerprint,
    };
    const disabled = await accept(
      pending.apply([{ ...select, memberIndex: 2 }]),
      [409],
    );
    expect(disabled.body.error.code).toBe("BROWSER_USER_ACTION_INVALID_VALUE");
    expect(
      (await accept(pending.apply([{ ...select, memberIndex: 1 }]), [200])).body
        .state,
    ).toBe("succeeded");
    expect(page.byKey("standard").checked).toBeFalsy();
    expect(page.byKey("other").checked).toBeTruthy();
    const next = await action(["standard"]);
    expect(
      (await accept(next.apply([{ ...select, memberIndex: -1 }]), [200])).body
        .state,
    ).toBe("stale");
    expect(page.events).toStrictEqual(["other:input", "other:change"]);
  },
);

test(
  "browser-036 uses option indices without exposing private values and supports clearing",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { action, page } = await browserForm([
      {
        key: "region",
        type: "select-one",
        kind: "select",
        options: [
          {
            label: "Select region",
            value: "",
            disabled: false,
            selected: false,
          },
          {
            label: "Unavailable",
            value: "off",
            disabled: true,
            selected: false,
          },
          {
            label: "North",
            value: "private-same-value",
            disabled: false,
            selected: true,
          },
          {
            label: "South",
            value: "private-same-value",
            disabled: false,
            selected: false,
          },
        ],
      },
    ]);
    const pending = await action();
    const observed = await pending.preflight();
    const optionSetFingerprint =
      observed.fields[0]?.control.optionSetFingerprint;
    if (!optionSetFingerprint) {
      throw new Error("Expected the current option set fingerprint");
    }
    expect(observed.fields[0]?.control.options).toHaveLength(4);
    expect(JSON.stringify(observed)).not.toContain("private-same-value");
    const select = { key: "region", optionSetFingerprint };
    const denied = await accept(
      pending.apply([{ ...select, optionIndexes: [1] }]),
      [409],
    );
    expect(denied.body.error.code).toBe("BROWSER_USER_ACTION_INVALID_VALUE");
    expect(
      (await accept(pending.apply([{ ...select, optionIndexes: [3] }]), [200]))
        .body.state,
    ).toBe("succeeded");
    expect(page.selected("region")).toStrictEqual([3]);
    const clear = await action();
    const ready = await clear.preflight();
    const newFingerprint = ready.fields[0]?.control.optionSetFingerprint;
    if (!newFingerprint) {
      throw new Error("Expected an updated option set fingerprint");
    }
    expect(
      (
        await accept(
          clear.apply([
            {
              ...select,
              optionSetFingerprint: newFingerprint,
              optionIndexes: [],
            },
          ]),
          [200],
        )
      ).body.state,
    ).toBe("succeeded");
    expect(page.selected("region")).toStrictEqual([]);
  },
);

test(
  "browser-037 checks live number options, writes an exact value and accepts explicit clear",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { action, page } = await browserForm([
      {
        key: "quantity",
        type: "number",
        kind: "number",
        value: "10",
        min: "10",
        max: "20",
        step: "0.5",
        valid(value) {
          const number = Number(value);
          return number >= 10 && number <= 20 && Number.isInteger(number * 2);
        },
      },
    ]);
    const pending = await action();
    expect((await pending.preflight()).fields[0]?.control).toMatchObject({
      min: "10",
      max: "20",
      step: "0.5",
    });
    const denied = await accept(
      pending.apply([{ key: "quantity", value: "12.3" }]),
      [409],
    );
    expect(denied.body.error.code).toBe("BROWSER_USER_ACTION_INVALID_VALUE");
    expect(page.byKey("quantity").value).toBe("10");
    expect(
      (await accept(pending.apply([{ key: "quantity", value: "12.5" }]), [200]))
        .body.state,
    ).toBe("succeeded");
    expect(page.byKey("quantity").value).toBe("12.5");
    const next = await action();
    expect(
      (await accept(next.apply([{ key: "quantity", value: "" }]), [200])).body
        .state,
    ).toBe("succeeded");
    expect(page.byKey("quantity").value).toBe("");
  },
);

test(
  "browser-038 applies an aligned slider value and preserves a changed position",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { action, page } = await browserForm([
      {
        key: "level",
        type: "range",
        kind: "range",
        value: "19",
        min: "10",
        max: "20",
        step: "3",
        valid(value) {
          const numeric = Number(value);
          return numeric >= 10 && numeric <= 20 && (numeric - 10) % 3 === 0;
        },
      },
    ]);
    const current = await action();
    expect(current.created.fields[0]?.control.rangeValue).toBeUndefined();
    expect((await current.preflight()).fields[0]?.control).toMatchObject({
      rangeValue: "19",
      min: "10",
      max: "20",
      step: "3",
    });
    const observations = {
      key: "level",
      observedValue: "19",
      observedMin: "10",
      observedMax: "20",
      observedStep: "3",
    };
    const denied = await accept(
      current.apply([{ ...observations, value: "17" }]),
      [409],
    );
    expect(denied.body.error.code).toBe("BROWSER_USER_ACTION_INVALID_VALUE");
    const previous = await action();
    expect(
      (await accept(current.apply([{ ...observations, value: "16" }]), [200]))
        .body.state,
    ).toBe("succeeded");
    expect(
      (await accept(previous.apply([{ ...observations, value: "19" }]), [200]))
        .body.state,
    ).toBe("stale");
    expect(page.byKey("level").value).toBe("16");
  },
);

test(
  "browser-038b inspects distinct range step bases when min is absent and bounds numeric value attributes",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const step = "0.3333333333333333";
    const observed = "0.333333333333333";
    const stopsA = new Set(["0", observed, "0.666666666666667", "1"]);
    const stopsB = new Set([observed, "0.666666666666666", "1"]);
    const { action, api, createBody, page, runHeaders } = await browserForm([
      {
        key: "baseZero",
        type: "range",
        kind: "range",
        value: observed,
        defaultValue: "0",
        max: "1",
        step,
        valid: (value) => {
          return stopsA.has(value);
        },
      },
      {
        key: "baseThird",
        type: "range",
        kind: "range",
        value: observed,
        defaultValue: observed,
        max: "1",
        step,
        valid: (value) => {
          return stopsB.has(value);
        },
      },
      {
        key: "noAttr",
        type: "range",
        kind: "range",
        value: observed,
        max: "1",
        step,
      },
      {
        key: "nonNumericAttr",
        type: "range",
        kind: "range",
        value: observed,
        defaultValue: "not-a-number",
        max: "1",
        step,
      },
      {
        key: "explicitMin",
        type: "range",
        kind: "range",
        value: observed,
        defaultValue: observed,
        min: "0",
        max: "1",
        step,
      },
      {
        key: "unboundedBase",
        type: "range",
        kind: "range",
        value: observed,
        defaultValue: "1e10",
        max: "1",
        step,
      },
      {
        key: "overlongBase",
        type: "range",
        kind: "range",
        value: observed,
        defaultValue: `${"0".repeat(128)}1`,
        max: "1",
        step,
      },
    ]);

    const inspected = await action([
      "baseZero",
      "baseThird",
      "noAttr",
      "nonNumericAttr",
      "explicitMin",
    ]);
    const preflight = await inspected.preflight();
    const byKey = new Map(
      preflight.fields.map((field) => {
        return [field.key, field.control];
      }),
    );
    expect(byKey.get("baseZero")).toMatchObject({
      rangeValue: observed,
      rangeStepBase: "0",
      max: "1",
      step,
    });
    expect(byKey.get("baseThird")).toMatchObject({
      rangeValue: observed,
      rangeStepBase: observed,
      max: "1",
      step,
    });
    expect(byKey.get("noAttr")?.rangeStepBase).toBeUndefined();
    expect(byKey.get("nonNumericAttr")?.rangeStepBase).toBeUndefined();
    expect(byKey.get("explicitMin")?.rangeStepBase).toBeUndefined();

    for (const key of ["unboundedBase", "overlongBase"]) {
      const rejected = await accept(
        api.create({ headers: runHeaders, body: createBody([key]) }),
        [409],
      );
      expect(rejected.body.error.code).toBe(
        "BROWSER_USER_ACTION_UNSUPPORTED_CONTROL",
      );
    }

    const base = {
      observedValue: observed,
      observedMax: "1",
      observedStep: step,
    };
    const invalidA = await accept(
      inspected.apply([
        { key: "baseZero", ...base, value: "0.666666666666666" },
      ]),
      [409],
    );
    expect(invalidA.body.error.code).toBe("BROWSER_USER_ACTION_INVALID_VALUE");

    const invalidB = await accept(
      inspected.apply([{ key: "baseThird", ...base, value: "0" }]),
      [409],
    );
    expect(invalidB.body.error.code).toBe("BROWSER_USER_ACTION_INVALID_VALUE");

    // A page handler syncing the HTML value attribute on change must not fail post-write verification.
    page.byKey("baseThird").afterChange = () => {
      page.byKey("baseThird").defaultValue = page.byKey("baseThird").value;
    };
    const applied = await accept(
      inspected.apply([
        { key: "baseZero", ...base, value: "0" },
        { key: "baseThird", ...base, value: "0.666666666666666" },
      ]),
      [200],
    );
    expect(applied.body.state).toBe("succeeded");
    expect(page.byKey("baseZero").value).toBe("0");
    expect(page.byKey("baseThird").value).toBe("0.666666666666666");

    const confirm = await action(["baseThird"], true);
    expect(
      (
        await accept(
          confirm.apply([
            {
              key: "baseThird",
              observedValue: "0.666666666666666",
              observedMax: "1",
              observedStep: step,
              value: "0.666666666666666",
            },
          ]),
          [200],
        )
      ).body.state,
    ).toBe("succeeded");
  },
);

test(
  "browser-039 accepts an observed sRGB color and refuses to overwrite a newer selection",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { action, page } = await browserForm([
      { key: "swatch", type: "color", kind: "color", value: "#123abc" },
    ]);
    const current = await action();
    const previous = await action();
    expect(current.created.fields[0]?.control.colorValue).toBeUndefined();
    expect((await current.preflight()).fields[0]?.control).toMatchObject({
      colorValue: "#123abc",
      colorMode: "opaque-srgb",
    });
    const value = { key: "swatch", value: "#00ff00", observedColor: "#123abc" };
    expect((await accept(current.apply([value]), [200])).body.state).toBe(
      "succeeded",
    );
    expect((await accept(previous.apply([value]), [200])).body.state).toBe(
      "stale",
    );
    expect(page.byKey("swatch").value).toBe("#00ff00");
    expect(page.events).toStrictEqual(["swatch:input", "swatch:change"]);
  },
);

test(
  "browser-040 applies canonical values to all five date and time input types",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const values = [
      ["date", "2026-09-25"],
      ["time", "09:30"],
      ["datetime-local", "2026-09-25T09:30"],
      ["month", "2026-09"],
      ["week", "2026-W39"],
    ] as const;
    const { action, page } = await browserForm(
      values.map(([type, example]) => {
        return {
          key: type,
          type,
          kind: "date_time",
          valid: (value) => {
            return value === example;
          },
        };
      }),
    );
    const current = await action();
    expect(
      (await current.preflight()).fields.map(({ control }) => {
        return control.inputType;
      }),
    ).toStrictEqual(
      values.map(([type]) => {
        return type;
      }),
    );
    const invalid = await accept(
      current.apply([{ key: "date", value: "not-a-date" }]),
      [409],
    );
    expect(invalid.body.error.code).toBe("BROWSER_USER_ACTION_INVALID_VALUE");
    expect(
      (
        await accept(
          current.apply(
            values.map(([key, value]) => {
              return { key, value };
            }),
          ),
          [200],
        )
      ).body.state,
    ).toBe("succeeded");
    expect(
      values.map(([key]) => {
        return page.byKey(key).value;
      }),
    ).toStrictEqual(
      values.map(([, value]) => {
        return value;
      }),
    );
  },
);

test(
  "browser-042 reports partial application when the website disables a later input",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { action, page } = await browserForm([
      { key: "first", type: "text", kind: "username", value: "original" },
      {
        key: "later",
        type: "password",
        kind: "password",
        value: "initial-later",
      },
    ]);
    const current = await action();
    page.byKey("first").afterChange = () => {
      page.byKey("later").disabled = true;
    };
    const values = [
      { key: "first", value: "synthetic-first" },
      { key: "later", value: "synthetic-later" },
    ];
    expect((await accept(current.apply(values), [200])).body.state).toBe(
      "uncertain",
    );
    expect(page.byKey("first").value).toBe("synthetic-first");
    expect(page.byKey("later").value).toBe("initial-later");
    const read = await current.get();
    expect(read.state).toBe("uncertain");
    expect(read.callbackDelivered).toBeFalsy();
    expect(JSON.stringify(read)).not.toContain("synthetic-first");
    expect(JSON.stringify(read)).not.toContain("synthetic-later");
    await accept(current.apply(values), [409]);
    expect(page.events).toStrictEqual(["first:input", "first:change"]);
  },
);

async function scalarFlow(type: "text" | "password" | "textarea") {
  const { action, page } = await browserForm([
    { key: "first", type: "text", kind: "username", value: "former-account" },
    {
      key: "later",
      type,
      kind: type === "password" ? "password" : "text",
      value: "former-value",
    },
  ]);
  const both = await action();
  expect(
    (
      await accept(
        both.apply([
          { key: "first", value: "account" },
          { key: "later", value: "filled" },
        ]),
        [200],
      )
    ).body.state,
  ).toBe("succeeded");
  const later = await action();
  expect(
    (await accept(later.apply([{ key: "later", value: "updated" }]), [200]))
      .body.state,
  ).toBe("succeeded");
  const empty = await action();
  expect((await accept(empty.apply([]), [200])).body.state).toBe("succeeded");
  expect((await empty.get()).state).toBe("succeeded");
  return page.events;
}

test(
  "browser-059 applies text controls in page order while leaving omitted fields untouched",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(scalarFlow("text")).resolves.toStrictEqual([
      "first:input",
      "first:change",
      "later:input",
      "later:change",
      "later:input",
      "later:change",
    ]);
  },
);

test(
  "browser-060 applies password controls in page order while leaving omitted fields untouched",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(scalarFlow("password")).resolves.toStrictEqual([
      "first:input",
      "first:change",
      "later:input",
      "later:change",
      "later:input",
      "later:change",
    ]);
  },
);

test(
  "browser-061 applies textarea controls in page order while leaving omitted fields untouched",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(scalarFlow("textarea")).resolves.toStrictEqual([
      "first:input",
      "first:change",
      "later:input",
      "later:change",
      "later:input",
      "later:change",
    ]);
  },
);

test(
  "browser-063 keeps exact Browser input targets and submitted values out of public responses",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { action, page, api, runHeaders, createBody } = await browserForm([
      {
        key: "user",
        type: "email",
        kind: "username",
        value: "previous@example.test",
      },
      { key: "password", type: "password", kind: "password", value: "" },
    ]);
    page.byKey("password").readOnly = true;
    await accept(
      api.create({ headers: runHeaders, body: createBody() }),
      [409],
    );
    page.byKey("password").readOnly = false;
    page.byKey("password").minLength = 6;
    const current = await action(undefined, true);
    expect(current.created.siteOrigin).toBe("https://onboarding.example.test");
    expect(JSON.stringify(current.created)).not.toContain("backendNodeId");
    expect(JSON.stringify(current.created)).not.toContain("pageTargetId");
    await accept(current.apply([]), [400]);
    const value = "sample-password-70";
    const input = [
      { key: "user", value: "member@example.test" },
      { key: "password", value },
    ];
    expect((await accept(current.apply(input), [200])).body.state).toBe(
      "succeeded",
    );
    expect(page.byKey("password").value).toBe(value);
    expect(JSON.stringify(await current.get())).not.toContain(value);
    await accept(current.apply(input), [409]);
  },
);

const uploadOrigin = "https://form-storage.example.test";

function stagedFiles() {
  const objects = new Map<string, Buffer>();
  const previousSign = context.mocks.s3.getSignedUrl.getMockImplementation();
  const previousSend = context.mocks.s3.send.getMockImplementation();
  context.mocks.s3.getSignedUrl.mockImplementation(
    (client, command, options) => {
      if (
        command instanceof PutObjectCommand &&
        command.input.Key?.startsWith("browser-native-input/")
      ) {
        return Promise.resolve(
          `${uploadOrigin}/${encodeURIComponent(command.input.Key)}`,
        );
      }
      return (
        previousSign?.(client, command, options) ??
        Promise.resolve(`${uploadOrigin}/other`)
      );
    },
  );
  context.mocks.s3.send.mockImplementation(
    (command: unknown, options?: unknown) => {
      if (
        command instanceof GetObjectCommand &&
        command.input.Key?.startsWith("browser-native-input/")
      ) {
        const body = objects.get(command.input.Key);
        if (!body) {
          return Promise.reject(
            Object.assign(new Error("Missing staged upload"), {
              name: "NoSuchKey",
            }),
          );
        }
        return Promise.resolve({
          ContentLength: body.length,
          Body: {
            async *[Symbol.asyncIterator]() {
              yield body;
            },
          },
        });
      }
      if (command instanceof DeleteObjectsCommand) {
        const keys =
          command.input.Delete?.Objects?.flatMap(({ Key }) => {
            return Key?.startsWith("browser-native-input/") ? [Key] : [];
          }) ?? [];
        if (keys.length) {
          for (const key of keys) {
            objects.delete(key);
          }
          return Promise.resolve({ Deleted: [] });
        }
      }
      return previousSend?.(command, options) ?? Promise.resolve({});
    },
  );
  server.use(
    http.put(`${uploadOrigin}/:key`, async ({ params, request }) => {
      objects.set(
        decodeURIComponent(String(params.key)),
        Buffer.from(await request.arrayBuffer()),
      );
      return new HttpResponse(null, { status: 200 });
    }),
  );
  return objects;
}

async function uploadForm(initial?: File) {
  const scenario = await browserForm([
    {
      key: "note",
      type: "file",
      kind: "file",
      files: initial ? [initial] : [],
    },
  ]);
  const objects = stagedFiles();
  async function requestFile() {
    const request = await scenario.action();
    const ready = await request.preflight();
    const observedFingerprint = ready.fields[0]?.control.fileSetFingerprint;
    if (!observedFingerprint) {
      throw new Error("Expected a file fingerprint from the Browser");
    }
    const params = { requestToken: request.created.requestToken };
    return {
      request,
      ready,
      async stage(content: string, index = 0) {
        const prepared = await accept(
          scenario.api.prepareFileUpload({
            headers: scenario.member(),
            params,
            body: { key: "note", size: Buffer.byteLength(content), index },
          }),
          [200],
        );
        expect(Object.keys(prepared.body)).toStrictEqual(["uploadUrl"]);
        const response = await fetch(prepared.body.uploadUrl, {
          method: "PUT",
          body: content,
        });
        expect(response.status).toBe(200);
        return decodeURIComponent(
          new URL(prepared.body.uploadUrl).pathname.slice(1),
        );
      },
      replace(files: { name: string; type: string; size: number }[]) {
        return request.apply([
          { key: "note", observedFingerprint, operation: "replace", files },
        ]);
      },
      cancel() {
        return scenario.api.cancel({
          headers: scenario.member(),
          params,
          body: {},
        });
      },
    };
  }
  return { ...scenario, objects, requestFile };
}

test(
  "browser-006 (1/2) refuses an uploaded file after the site changes its accepted format",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const form = await uploadForm();
    const pending = await form.requestFile();
    expect(
      pending.request.created.fields[0]?.control.fileSetFingerprint,
    ).toBeUndefined();
    expect(pending.ready.fields[0]?.control).toMatchObject({
      accept: ".txt",
      multiple: true,
      files: [],
    });
    await pending.stage("note");
    form.page.byKey("note").accept = ".pdf";
    const response = await accept(
      pending.replace([{ name: "note.txt", type: "text/plain", size: 4 }]),
      [200],
    );
    expect(response.body.state).toBe("stale");
    expect(form.page.byKey("note").files).toStrictEqual([]);
  },
);

test(
  "browser-006 (2/2) places a staged file in the live Browser and removes the upload",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const form = await uploadForm();
    const open = await form.requestFile();
    const key = await open.stage("note");
    const response = await accept(
      open.replace([{ name: "note.txt", type: "text/plain", size: 4 }]),
      [200],
    );
    expect(response.body.state).toBe("succeeded");
    expect(JSON.stringify(response.body)).not.toContain("note.txt");
    const [file] = form.page.byKey("note").files;
    expect(file).toMatchObject({
      name: "note.txt",
      type: "text/plain",
      size: 4,
    });
    await expect(file?.text()).resolves.toBe("note");
    expect(form.objects.has(key)).toBeFalsy();
  },
);

test(
  "browser-007 (1/2) preserves the selected file after the target moves out of the main document",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const initial = new File(["note"], "note.txt", { type: "text/plain" });
    const form = await uploadForm(initial);
    const node = form.page.byKey("note");
    node.readOnly = true;
    await accept(
      form.api.create({ headers: form.runHeaders, body: form.createBody() }),
      [409],
    );
    node.readOnly = false;
    const pending = await form.requestFile();
    await pending.stage("new");
    node.mainDocument = false;
    const moved = await accept(
      pending.replace([{ name: "next.txt", type: "text/plain", size: 3 }]),
      [200],
    );
    expect(moved.body.state).toBe("stale");
    expect(node.files).toStrictEqual([initial]);
    await accept(
      form.api.create({ headers: form.runHeaders, body: form.createBody() }),
      [409],
    );
  },
);

test(
  "browser-007 (2/2) reports uncertain after the website prevents file selection readback",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const form = await uploadForm();
    const pending = await form.requestFile();
    await pending.stage("new");
    const node = form.page.byKey("note");
    node.afterChange = () => {
      node.files = [];
    };
    const response = await accept(
      pending.replace([{ name: "next.txt", type: "text/plain", size: 3 }]),
      [200],
    );
    expect(response.body.state).toBe("uncertain");
    expect((await pending.request.get()).state).toBe("uncertain");
    expect(node.files).toStrictEqual([]);
  },
);

test(
  "browser-008 (1/2) rejects deleted staged files and removes pending uploads on cancellation",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const form = await uploadForm();
    const pending = await form.requestFile();
    const lost = await pending.stage("note");
    form.objects.delete(lost);
    await accept(
      pending.replace([{ name: "note.txt", type: "text/plain", size: 4 }]),
      [409],
    );
    expect(form.page.byKey("note").files).toStrictEqual([]);
    const key = await pending.stage("next");
    expect((await accept(pending.cancel(), [200])).body.state).toBe(
      "cancelled",
    );
    expect(form.objects.has(key)).toBeFalsy();
  },
);

test(
  "browser-008 (2/2) applies three staged files in order and removes their upload objects",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const form = await uploadForm();
    const pending = await form.requestFile();
    const keys: string[] = [];
    const files = ["first.txt", "second.txt", "third.txt"].map((name) => {
      return { name, type: "text/plain", size: 4 };
    });
    for (let index = 0; index < files.length; index += 1) {
      keys.push(await pending.stage("note", index));
    }
    expect((await accept(pending.replace(files), [200])).body.state).toBe(
      "succeeded",
    );
    expect(
      form.page.byKey("note").files.map(({ name }) => {
        return name;
      }),
    ).toStrictEqual(
      files.map(({ name }) => {
        return name;
      }),
    );
    expect(
      keys.filter((key) => {
        return form.objects.has(key);
      }),
    ).toStrictEqual([]);
  },
);

test(
  "browser-001 routes a Slack-origin Browser input callback to the same chat",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scenario = await browserForm(
      [{ key: "password", type: "password", kind: "password" }],
      "slack",
    );
    const request = await scenario.action();
    const url = new URL(request.actionUrl);
    expect(url.origin).toBe("https://app.okou.test");
    expect(url.pathname).toBe(
      `/browser/actions/${request.created.requestToken}`,
    );
    expect(request.created.threadId).toBe(scenario.chat.threadId);
    expect([...url.searchParams.values()]).toStrictEqual(
      expect.arrayContaining([
        scenario.chat.threadId,
        "Continue with the form",
      ]),
    );
    const result = await accept(
      request.apply([{ key: "password", value: "synthetic-browser-password" }]),
      [200],
    );
    expect(result.body.state).toBe("succeeded");
    const success = result.body.callbackIds.success;
    await createChatFilesBddApi(context).requestSendEvent(
      scenario.actor,
      {
        threadId: scenario.chat.threadId,
        prompt: "Continue with the form",
        ...success,
      },
      [201],
    );
    expect((await request.get()).callbackDelivered).toBeTruthy();
    const { runId, sandboxToken } = scenario.chat.execution;
    const runners = createRunsApi(context);
    const { input } = await runners.nextSteerableInput(sandboxToken, runId);
    if (input) {
      await runners.declareSteeredInput(sandboxToken, runId, input.eventId);
    }
    await createWebhookCallbackApi(context).requestAgentComplete(
      {
        runId,
        exitCode: 0,
        completion: {},
      },
      { authorization: `Bearer ${sandboxToken}` },
      [200],
    );
  },
);
