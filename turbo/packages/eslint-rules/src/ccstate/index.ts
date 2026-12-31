/**
 * Custom ESLint plugin for ccstate patterns.
 *
 * This plugin enforces architectural patterns for the ccstate-based app:
 * - signal-dollar-suffix: Signal variables must end with $
 * - no-state-return: Keep writable State out of function results
 * - no-export-state: Don't export state() directly
 * - signal-check-await: Check AbortSignal after await in commands
 * - tsx-in-views: TSX files only allowed in views/
 * - no-catch-abort: Enforce throwIfAbort in catch blocks
 * - no-package-variable: Prevent mutable vars at package scope
 * - no-get-signal: Prevent getting AbortSignal from state
 * - no-mutate-computed-input: Keep computed inputs read-only
 * - no-state-in-computed: Keep writable state outside computed reads
 * - no-computed-signal: Prevent computed callbacks from consuming AbortSignal
 * - test-context-in-hooks: Ensure testContext() in test hooks
 * - computed-const-args-package-scope: Enforce package scope for constant functions
 * - no-store-in-params: Prevent Store type in function params
 * - no-create-store: Restrict Store creation to configured entry points
 * - no-side-effect-in-render: Prevent side-effect calls (set, detach) directly in render
 * - no-multi-command-in-handler: Disallow orchestrating multiple sequential ccstate commands in one view handler
 * - command-async-signal: Async commands must accept AbortSignal as last param
 * - no-command-in-command: Prevent runtime command creation inside commands
 * - no-on-rejection: Require review for onRejection error callbacks
 * - no-with-cleanup: Disallow new withCleanup usages
 * - no-settle: Disallow new settle usages
 * - no-single-all-settled: Reserve Promise.allSettled for multiple operations
 * - no-best-effort: Disallow new bestEffort usages
 * - no-getter-setter-params: Functions must not accept ccstate Getter/Setter — use command()
 * - no-accessor-escape: ccstate get/set accessors must only be called directly
 * - no-new-abort-controller: Disallow new AbortController() — use signal hierarchy
 * - no-create-child-abort-controller: Prevent reintroducing imperative child ownership
 * - no-direct-local-storage: Disallow direct localStorage access — use localStorageSignals()
 * - no-direct-session-storage: Disallow direct sessionStorage access — use sessionStorageSignals()
 * - no-direct-fetch: Require typed API clients or the resource transport
 * - no-empty-promise-catch: Disallow .catch(() => {}) — use detach() for proper promise tracking
 * - no-test-delay: Disallow manual delays/timers in tests — use createDeferredPromise + waitFor
 * - no-manual-mock-cleanup: Disallow manual vi.*AllMocks()/unstub cleanup — Vitest config owns it
 * - no-test-after-each: Disallow file-level afterEach cleanup in platform tests
 * - require-accept: Enforce that apiClient$ calls are wrapped in accept()
 * - no-get-by-role-name: Avoid *ByRole(role, { name }) for text-content roles — causes ~300ms/call slowdown in happy-dom
 * - no-react-class-component: Disallow React class components — use function components with hooks
 * - prefer-ui-components: Disallow raw button/input/textarea styled like a @okouai/ui component
 * - icon-button-style: Keep standard action glyphs on shared button styles
 * - menu-row-height: Disallow caller-owned row height on shared menu/select rows
 * - require-anchor-href: Require anchors to carry a real destination instead of simulating a button
 */

import signalDollarSuffix from "./rules/signal-dollar-suffix.ts";
import noClientInState from "./rules/no-client-in-state.ts";
import noStateReturn from "./rules/no-state-return.ts";
import noExportState from "./rules/no-export-state.ts";
import signalCheckAwait from "./rules/signal-check-await.ts";
import tsxInViews from "./rules/tsx-in-views.ts";
import noCatchAbort from "./rules/no-catch-abort.ts";
import noPackageVariable from "./rules/no-package-variable.ts";
import noGetSignal from "./rules/no-get-signal.ts";
import noMutateComputedInput from "./rules/no-mutate-computed-input.ts";
import noStateInComputed from "./rules/no-state-in-computed.ts";
import noComputedSignal from "./rules/no-computed-signal.ts";
import testContextInHooks from "./rules/test-context-in-hooks.ts";
import computedConstArgsPackageScope from "./rules/computed-const-args-package-scope.ts";
import noStoreInParams from "./rules/no-store-in-params.ts";
import noCreateStore from "./rules/no-create-store.ts";
import setupPageRender from "./rules/setup-page-render.ts";
import noSideEffectInRender from "./rules/no-side-effect-in-render.ts";
import noMultiCommandInHandler from "./rules/no-multi-command-in-handler.ts";
import commandAsyncSignal from "./rules/command-async-signal.ts";
import noCommandInCommand from "./rules/no-command-in-command.ts";
import noOnRejection from "./rules/no-on-rejection.ts";
import noWithCleanup from "./rules/no-with-cleanup.ts";
import noSettle from "./rules/no-settle.ts";
import noSingleAllSettled from "./rules/no-single-all-settled.ts";
import noBestEffort from "./rules/no-best-effort.ts";
import noGetterSetterParams from "./rules/no-getter-setter-params.ts";
import noAccessorEscape from "./rules/no-accessor-escape.ts";
import noNewAbortController from "./rules/no-new-abort-controller.ts";
import noCreateChildAbortController from "./rules/no-create-child-abort-controller.ts";
import noNewPromise from "./rules/no-new-promise.ts";
import noDirectLocalStorage from "./rules/no-direct-local-storage.ts";
import noDirectSessionStorage from "./rules/no-direct-session-storage.ts";
import noDirectFetch from "./rules/no-direct-fetch.ts";
import noManualPolling from "./rules/no-manual-polling.ts";
import noEmptyPromiseCatch from "./rules/no-empty-promise-catch.ts";
import noTapError from "./rules/no-tap-error.ts";
import noVoidStatement from "./rules/no-void-statement.ts";
import noAbortSwallower from "./rules/no-abort-swallower.ts";
import noTestDelay from "./rules/no-test-delay.ts";
import noManualMockCleanup from "./rules/no-manual-mock-cleanup.ts";
import noTestAfterEach from "./rules/no-test-after-each.ts";
import requireAccept from "./rules/require-accept.ts";
import requireClientSignal from "./rules/require-client-signal.ts";
import noGetByRoleName from "./rules/no-get-by-role-name.ts";
import noUserClearTab from "./rules/no-user-clear-tab.ts";
import noDuplicateRouteParam from "./rules/no-duplicate-route-param.ts";
import noMockApiRawAsync from "./rules/no-mockapi-raw-async.ts";
import noReactClassComponent from "./rules/no-react-class-component.ts";
import preferUiComponents from "./rules/prefer-ui-components.ts";
import iconButtonStyle from "./rules/icon-button-style.ts";
import menuRowHeight from "./rules/menu-row-height.ts";
import requireAnchorHref from "./rules/require-anchor-href.ts";

const plugin = {
  meta: {
    name: "ccstate",
    version: "1.0.0",
  },
  rules: {
    "signal-dollar-suffix": signalDollarSuffix,
    "no-client-in-state": noClientInState,
    "no-state-return": noStateReturn,
    "no-export-state": noExportState,
    "signal-check-await": signalCheckAwait,
    "tsx-in-views": tsxInViews,
    "no-catch-abort": noCatchAbort,
    "no-package-variable": noPackageVariable,
    "no-get-signal": noGetSignal,
    "no-mutate-computed-input": noMutateComputedInput,
    "no-state-in-computed": noStateInComputed,
    "no-computed-signal": noComputedSignal,
    "test-context-in-hooks": testContextInHooks,
    "computed-const-args-package-scope": computedConstArgsPackageScope,
    "no-store-in-params": noStoreInParams,
    "no-create-store": noCreateStore,
    "setup-page-render": setupPageRender,
    "no-side-effect-in-render": noSideEffectInRender,
    "no-multi-command-in-handler": noMultiCommandInHandler,
    "command-async-signal": commandAsyncSignal,
    "no-command-in-command": noCommandInCommand,
    "no-on-rejection": noOnRejection,
    "no-with-cleanup": noWithCleanup,
    "no-settle": noSettle,
    "no-single-all-settled": noSingleAllSettled,
    "no-best-effort": noBestEffort,
    "no-getter-setter-params": noGetterSetterParams,
    "no-accessor-escape": noAccessorEscape,
    "no-new-abort-controller": noNewAbortController,
    "no-create-child-abort-controller": noCreateChildAbortController,
    "no-new-promise": noNewPromise,
    "no-direct-local-storage": noDirectLocalStorage,
    "no-direct-session-storage": noDirectSessionStorage,
    "no-direct-fetch": noDirectFetch,
    "no-manual-polling": noManualPolling,
    "no-empty-promise-catch": noEmptyPromiseCatch,
    "no-tap-error": noTapError,
    "no-void-statement": noVoidStatement,
    "no-abort-swallower": noAbortSwallower,
    "no-test-delay": noTestDelay,
    "no-manual-mock-cleanup": noManualMockCleanup,
    "no-test-after-each": noTestAfterEach,
    "require-accept": requireAccept,
    "require-client-signal": requireClientSignal,
    "no-get-by-role-name": noGetByRoleName,
    "no-user-clear-tab": noUserClearTab,
    "no-duplicate-route-param": noDuplicateRouteParam,
    "no-mockapi-raw-async": noMockApiRawAsync,
    "no-react-class-component": noReactClassComponent,
    "prefer-ui-components": preferUiComponents,
    "icon-button-style": iconButtonStyle,
    "menu-row-height": menuRowHeight,
    "require-anchor-href": requireAnchorHref,
  },
};

export default plugin;
