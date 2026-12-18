import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import rule from "../rules/no-multi-command-in-handler.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const ruleTester = new RuleTester({
  languageOptions: {
    parserOptions: { ecmaFeatures: { jsx: true } },
  },
});

ruleTester.run("no-multi-command-in-handler", rule, {
  valid: [
    // Single command in event handler
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const save = useSet(save$);
          return <button onClick={() => { save(); }}>Save</button>;
        }
      `,
    },
    // Single detached command with local React state setter
    {
      code: `
        import { useState } from "react";
        import { useSet } from "ccstate-react";
        function MyView() {
          const [open, setOpen] = useState(false);
          const save = useSet(save$);
          return (
            <button onClick={() => {
              setOpen(false);
              detach(save(signal), Reason.DomCallback);
            }}>
              Save
            </button>
          );
        }
      `,
    },
    // Mutually exclusive if / else branches
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ isOpen }: { isOpen: boolean }) {
          const open = useSet(open$);
          const close = useSet(close$);
          return (
            <button onClick={() => {
              if (isOpen) {
                close();
              } else {
                open();
              }
            }}>
              Toggle
            </button>
          );
        }
      `,
    },
    // Early return guard clause separates calls onto mutually exclusive paths
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ isPrivate }: { isPrivate: boolean }) {
          const change = useSet(changeVisibility$);
          return (
            <button onClick={() => {
              if (isPrivate) {
                change("private");
                return;
              }
              change("public");
            }}>
              Switch
            </button>
          );
        }
      `,
    },
    // Ternary branch chooses one command
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ mode }: { mode: "a" | "b" }) {
          const runA = useSet(runA$);
          const runB = useSet(runB$);
          return (
            <button onClick={() => {
              detach(mode === "a" ? runA(signal) : runB(signal), Reason.DomCallback);
            }}>
              Run
            </button>
          );
        }
      `,
    },
    // Switch statement with explicit breaks
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const a = useSet(a$);
          const b = useSet(b$);
          const handleKey = (key: string) => {
            switch (key) {
              case "a":
                a();
                break;
              case "b":
                b();
                break;
              default:
                break;
            }
          };
          return <div onKeyDown={() => handleKey("a")} />;
        }
      `,
    },
    // Independent inner callback does not count toward outer callback
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const openDialog = useSet(openDialog$);
          const confirm = useSet(confirm$);
          return (
            <button onClick={() => {
              openDialog({
                onConfirm: () => {
                  confirm();
                },
              });
            }}>
              Open
            </button>
          );
        }
      `,
    },
    // Loop that unconditionally exits on the first matched call
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ items }: { items: string[] }) {
          const select = useSet(select$);
          const handleFind = () => {
            for (const item of items) {
              if (item === "target") {
                select(item);
                return;
              }
            }
          };
          return <button onClick={handleFind}>Find</button>;
        }
      `,
    },
    // Different handlers in the same component each call one command
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const save = useSet(save$);
          const cancel = useSet(cancel$);
          return (
            <div>
              <button onClick={() => { save(); }}>Save</button>
              <button onClick={() => { cancel(); }}>Cancel</button>
            </div>
          );
        }
      `,
    },
    // Non-ccstate useSet import is ignored
    {
      code: `
        import { useSet } from "./custom-set-hook";
        function MyView() {
          const setField = useSet();
          return (
            <button onClick={() => {
              setField("a", "1");
              setField("b", "2");
            }}>
              Go
            </button>
          );
        }
      `,
    },
    // Shadowed parameter inside handler is not treated as outer setter
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const save = useSet(save$);
          const runWith = (save: (x: string) => void) => {
            save("a");
            save("b");
          };
          return <button onClick={() => { save(); runWith(() => {}); }}>Go</button>;
        }
      `,
    },
    // Same-file child component with only a single forwarded prop call
    {
      code: `
        import { useSet } from "ccstate-react";
        function Child({ setField }: { setField: (k: string, v: string) => void }) {
          return <input onChange={(e) => { setField("name", e.target.value); }} />;
        }
        function Parent() {
          const setField = useSet(setField$);
          return <Child setField={setField} />;
        }
      `,
    },
    // Top-level render calls are owned by no-side-effect-in-render, not this rule
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const a = useSet(a$);
          const b = useSet(b$);
          a();
          b();
          return <div />;
        }
      `,
    },
    // Loop whose test calls a setter once and unconditionally breaks on first iteration
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const step = useSet(step$);
          return (
            <button onClick={() => {
              while (step()) {
                break;
              }
            }}>
              Once
            </button>
          );
        }
      `,
    },
    // Switch case fallthrough into a break does not falsely report after the switch when followed by nothing
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ value }: { value: string }) {
          const a = useSet(a$);
          return (
            <button onClick={() => {
              switch (value) {
                case "a":
                  a();
                case "b":
                  break;
              }
            }}>
              Go
            </button>
          );
        }
      `,
    },
    // do..while that unconditionally breaks before evaluating post-test
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const a = useSet(a$);
          const step = useSet(step$);
          return (
            <button onClick={() => {
              do {
                a();
                break;
              } while (step());
            }}>
              Once
            </button>
          );
        }
      `,
    },
    // Exported local useSet without ccstate-react import is ignored
    {
      code: `
        export function useSet() {
          return (_k: string) => {};
        }
        function MyView() {
          const setField = useSet();
          return (
            <button onClick={() => {
              setField("a");
              setField("b");
            }}>
              Go
            </button>
          );
        }
      `,
    },
    // Shadowed parameter inside .map() does not propagate useSet setter to Child
    {
      code: `
        import { useSet } from "ccstate-react";
        function Child({ onSave }: { onSave: () => void }) {
          return (
            <button onClick={() => {
              onSave();
              onSave();
            }}>
              Save
            </button>
          );
        }
        function Parent({ items }: { items: Array<{ save: () => void }> }) {
          const save = useSet(save$);
          return (
            <div>
              <button onClick={() => { save(); }}>Direct</button>
              {items.map(({ save }) => (
                <Child onSave={save} />
              ))}
            </div>
          );
        }
      `,
    },
    // finally return overrides loop continue so command executes at most once
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ items }: { items: string[] }) {
          const select = useSet(select$);
          return (
            <button onClick={() => {
              for (const item of items) {
                try {
                  select(item);
                  continue;
                } finally {
                  return;
                }
              }
            }}>
              First
            </button>
          );
        }
      `,
    },
    // Labeled break out of nested loops executes command at most once
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ rows }: { rows: string[][] }) {
          const select = useSet(select$);
          return (
            <button onClick={() => {
              outer: for (const row of rows) {
                for (const cell of row) {
                  if (cell === "target") {
                    select(cell);
                    break outer;
                  }
                }
              }
            }}>
              Find
            </button>
          );
        }
      `,
    },
    // React.memo comparator second argument is not classified as the component
    {
      code: `
        import { memo } from "react";
        import { useSet } from "ccstate-react";
        const Child = memo(
          function Child({ onSave }: { onSave: () => void }) {
            return <button onClick={() => { onSave(); }}>Save</button>;
          },
          (prev, next) => {
            const check = () => {
              prev.onSave();
              next.onSave();
            };
            return Boolean(check);
          },
        );
        function Parent() {
          const save = useSet(save$);
          return <Child onSave={save} />;
        }
      `,
    },
    // Block-scoped alias in one branch does not leak to an unrelated local binding outside
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ enabled, localFn }: { enabled: boolean; localFn: () => void }) {
          const save = useSet(save$);
          if (enabled) {
            const run = save;
            return <button onClick={() => { run(); }}>Save</button>;
          }
          const run = localFn;
          return (
            <button onClick={() => {
              run();
              run();
            }}>
              Local
            </button>
          );
        }
      `,
    },
    // Component-local const useSet shadows imported ccstate-react useSet
    {
      code: `
        import { useSet } from "ccstate-react";
        function OtherView() {
          const real = useSet(real$);
          return <button onClick={() => { real(); }}>Real</button>;
        }
        function LocalShadowView() {
          const useSet = () => (_k: string) => {};
          const setField = useSet();
          return (
            <button onClick={() => {
              setField("a");
              setField("b");
            }}>
              Local
            </button>
          );
        }
      `,
    },
    // Explicit JSX attribute after {...props} overrides the spread prop
    {
      code: `
        import { useSet } from "ccstate-react";
        function Leaf({ onSave }: { onSave: () => void }) {
          return (
            <button onClick={() => {
              onSave();
              onSave();
            }}>
              Save
            </button>
          );
        }
        function Wrapper(props: { onSave: () => void }) {
          const localNoop = () => {};
          return <Leaf {...props} onSave={localNoop} />;
        }
        function Root() {
          const save = useSet(save$);
          return <Wrapper onSave={save} />;
        }
      `,
    },
    // Hoisted var inside handler shadows outer useSet setter across the handler scope
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ flag }: { flag: boolean }) {
          const save = useSet(save$);
          return (
            <button onClick={() => {
              if (flag) {
                var save = () => {};
              }
              save();
              save();
            }}>
              Save
            </button>
          );
        }
      `,
    },
  ],
  invalid: [
    // Two sequential useSet commands in an inline handler
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const dismiss = useSet(dismiss$);
          const addToChat = useSet(addToChat$);
          return (
            <button onClick={() => {
              dismiss();
              detach(addToChat(id, signal), Reason.DomCallback);
            }}>
              Add
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "dismiss", second: "addToChat" },
        },
      ],
    },
    // Calling the same useSet setter twice sequentially
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const setField = useSet(setField$);
          return (
            <button onClick={() => {
              setField("a", "1");
              setField("b", "2");
            }}>
              Update
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "setField", second: "setField" },
        },
      ],
    },
    // Mixing useSet and useLoadableSet in one handler
    {
      code: `
        import { useSet } from "ccstate-react";
        import { useLoadableSet } from "ccstate-react/experimental";
        function MyView() {
          const close = useSet(close$);
          const [, submit] = useLoadableSet(submit$);
          const handleSubmit = () => {
            close();
            detach(submit(signal), Reason.DomCallback);
          };
          return <button onClick={handleSubmit}>Submit</button>;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "close", second: "submit" },
        },
      ],
    },
    // Conditional follow-up after an unconditional setter call
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const setField = useSet(setField$);
          return (
            <button onClick={(value: string) => {
              setField("auth", value);
              if (value === "none") {
                setField("pkce", "S256");
              }
            }}>
              Select
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "setField", second: "setField" },
        },
      ],
    },
    // PR #57489 regression: multi-hop same-file JSX prop forwarding declared before parent
    {
      code: `
        import { useSet } from "ccstate-react";
        function OAuth2AuthenticationFields({ setField }: { setField: (k: string, v: string) => void }) {
          return (
            <select onChange={(e) => {
              const value = e.target.value;
              setField("oauthClientAuthentication", value);
              if (value === "none") {
                setField("oauthPkceMethod", "S256");
                setField("oauthClientSecret", "");
              }
            }} />
          );
        }
        function AuthenticationFields({ setField }: { setField: (k: string, v: string) => void }) {
          return <OAuth2AuthenticationFields setField={setField} />;
        }
        function CustomConnectorFormBody() {
          const setField = useSet(setCustomConnectorCreateField$);
          return <AuthenticationFields setField={setField} />;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "setField", second: "setField" },
        },
      ],
    },
    // Same-file JSX prop forwarding via props.x and spread
    {
      code: `
        import { useSet } from "ccstate-react";
        function Leaf(props: { onChange: (k: string, v: string) => void }) {
          return (
            <button onClick={() => {
              props.onChange("a", "1");
              props.onChange("b", "2");
            }}>
              Go
            </button>
          );
        }
        function Wrapper(props: { onChange: (k: string, v: string) => void }) {
          return <Leaf {...props} />;
        }
        function Root() {
          const setField = useSet(setField$);
          return <Wrapper onChange={setField} />;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "props.onChange", second: "props.onChange" },
        },
      ],
    },
    // Aliased and namespace imports from ccstate-react
    {
      code: `
        import { useSet as useCommand } from "ccstate-react";
        import * as ccstateExp from "ccstate-react/experimental";
        function MyView() {
          const open = useCommand(open$);
          const [, reload] = ccstateExp.useLoadableSet(reload$);
          return (
            <button onClick={() => {
              open();
              reload(signal);
            }}>
              Open
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "open", second: "reload" },
        },
      ],
    },
    // Switch fallthrough executes two commands on one path
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const a = useSet(a$);
          const b = useSet(b$);
          const handleKey = (key: string) => {
            switch (key) {
              case "a":
                a();
              case "b":
                b();
                break;
            }
          };
          return <div onKeyDown={() => handleKey("a")} />;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Setter invoked inside a loop dispatches multiple Store writes
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ ids }: { ids: string[] }) {
          const select = useSet(select$);
          return (
            <button onClick={() => {
              for (const id of ids) {
                select(id);
              }
            }}>
              Select all
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "commandInLoop",
          data: { name: "select" },
        },
      ],
    },
    // Custom hook building a multi-command handler
    {
      code: `
        import { useSet } from "ccstate-react";
        function useActions() {
          const reset = useSet(reset$);
          const open = useSet(open$);
          const onOpen = () => {
            reset();
            open();
          };
          return { onOpen };
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "reset", second: "open" },
        },
      ],
    },
    // Expression-bodied arrow handler with sequence expression
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const a = useSet(a$);
          const b = useSet(b$);
          return <button onClick={() => (a(), b())}>Go</button>;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Only reports once per violating handler even when 3+ calls occur
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const a = useSet(a$);
          const b = useSet(b$);
          const c = useSet(c$);
          return (
            <button onClick={() => {
              a();
              b();
              c();
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Early return inside try still runs finally command
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ early }: { early: boolean }) {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              try {
                a();
                if (early) {
                  return;
                }
              } finally {
                b();
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Setter invoked in loop condition executes on every iteration
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const step = useSet(step$);
          return (
            <button onClick={() => {
              while (step()) {
                // keep stepping
              }
            }}>
              Run
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "commandInLoop",
          data: { name: "step" },
        },
      ],
    },
    // Second command inside an early-returning branch after an unconditional first command
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ flag }: { flag: boolean }) {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              a();
              if (flag) {
                b();
                return;
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Switch case test calling a setter followed by case body command
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ value }: { value: string }) {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              switch (value) {
                case a():
                  b();
                  break;
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Inner block-scoped shadowing does not hide outer calls in the same handler
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ debug }: { debug: boolean }) {
          const save = useSet(save$);
          const close = useSet(close$);
          return (
            <button onClick={() => {
              save();
              close();
              if (debug) {
                const save = () => {};
                save();
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "save", second: "close" },
        },
      ],
    },
    // Optional chaining calls on forwarded prop setter
    {
      code: `
        import { useSet } from "ccstate-react";
        function Leaf(props: { onChange?: (k: string, v: string) => void }) {
          return (
            <button onClick={() => {
              props.onChange?.("a", "1");
              props.onChange?.("b", "2");
            }}>
              Go
            </button>
          );
        }
        function Root() {
          const setField = useSet(setField$);
          return <Leaf onChange={setField} />;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "props.onChange", second: "props.onChange" },
        },
      ],
    },
    // Block-local alias inside component render if-branch is tracked inside that branch
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ enabled }: { enabled: boolean }) {
          const setField = useSet(setField$);
          if (enabled) {
            const run = setField;
            return (
              <button onClick={() => {
                run("a", "1");
                run("b", "2");
              }}>
                Go
              </button>
            );
          }
          return null;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "run", second: "run" },
        },
      ],
    },
    // Destructuring tracked prop from ...rest parameter
    {
      code: `
        import { useSet } from "ccstate-react";
        function Leaf({ title, ...rest }: { title: string; setField: (k: string, v: string) => void }) {
          const { setField } = rest;
          return (
            <button onClick={() => {
              setField("a", title);
              setField("b", title);
            }}>
              Go
            </button>
          );
        }
        function Root() {
          const setField = useSet(setField$);
          return <Leaf title="x" setField={setField} />;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "setField", second: "setField" },
        },
      ],
    },
    // try command followed by finally break and post-loop command
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              for (let i = 0; i < 1; i++) {
                try {
                  a();
                } finally {
                  break;
                }
              }
              b();
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // try command followed by finally continue repeats on each iteration
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ items }: { items: string[] }) {
          const select = useSet(select$);
          return (
            <button onClick={() => {
              for (const item of items) {
                try {
                  select(item);
                } finally {
                  continue;
                }
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "commandInLoop",
          data: { name: "select" },
        },
      ],
    },
    // Labeled break from block preserves prior call into following statement
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView() {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              outer: {
                a();
                break outer;
              }
              b();
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Labeled continue to outer loop reports commandInLoop
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ rows }: { rows: string[][] }) {
          const select = useSet(select$);
          return (
            <button onClick={() => {
              outer: for (const row of rows) {
                for (const cell of row) {
                  select(cell);
                  continue outer;
                }
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "commandInLoop",
          data: { name: "select" },
        },
      ],
    },
    // Labeled break from nested loops preserves prior call into post-loop command
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ rows }: { rows: string[][] }) {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              outer: for (const row of rows) {
                for (const cell of row) {
                  a(cell);
                  break outer;
                }
              }
              b();
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Switch sequential case tests execute on the same path when earlier case fails
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ value }: { value: string }) {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              switch (value) {
                case a():
                  break;
                case b():
                  break;
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Switch default runs after non-matching case test calls
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ value }: { value: string }) {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              switch (value) {
                case a():
                  break;
                default:
                  b();
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Switch without default preserves case test calls into following statement
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ value }: { value: string }) {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              switch (value) {
                case a():
                  break;
              }
              b();
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Destructuring default value call in variable declaration combines with next command
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ obj }: { obj: { x?: string } }) {
          const a = useSet(a$);
          const b = useSet(b$);
          return (
            <button onClick={() => {
              const { x = a() } = obj;
              b(x);
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "a", second: "b" },
        },
      ],
    },
    // Destructuring default value call in for..of target executes on each iteration
    {
      code: `
        import { useSet } from "ccstate-react";
        function MyView({ rows }: { rows: Array<[string | undefined]> }) {
          const select = useSet(select$);
          return (
            <button onClick={() => {
              for (const [x = select()] of rows) {
                void x;
              }
            }}>
              Go
            </button>
          );
        }
      `,
      errors: [
        {
          messageId: "commandInLoop",
          data: { name: "select" },
        },
      ],
    },
    // Non-overridden prop in {...props} still propagates even when another prop is overridden
    {
      code: `
        import { useSet } from "ccstate-react";
        function Leaf({ onSave, onCancel }: { onSave: () => void; onCancel: () => void }) {
          return (
            <button onClick={() => {
              onCancel();
              onSave();
              onSave();
            }}>
              Save
            </button>
          );
        }
        function Wrapper(props: { onSave: () => void; onCancel: () => void }) {
          const localCancel = () => {};
          return <Leaf {...props} onCancel={localCancel} />;
        }
        function Root() {
          const save = useSet(save$);
          const cancel = useSet(cancel$);
          return <Wrapper onSave={save} onCancel={cancel} />;
        }
      `,
      errors: [
        {
          messageId: "multipleCommandsInHandler",
          data: { first: "onSave", second: "onSave" },
        },
      ],
    },
  ],
});
