# Checkbox context from HTML artifacts

An owned HTML artifact preview in a chat can offer **Add to Okou** for checked
objects. The App adds a removable quote to that preview's owning composer. It
preserves typed text and uses the existing quote draft, submission, and history
format. Nothing is sent until the user sends the composer.

This is gated by `artifactCheckboxContext`. Standalone websites, shared read-only
viewers, and old App builds do not advertise this capability. Artifacts should
keep an explicitly labeled copy fallback there.

## Interaction

Only checkboxes select objects for this handoff. Show one Add to Okou button
when at least one object is checked; hide it when all are unchecked. Checkbox
changes, row clicks, text selection, and hover must not submit context. Only
the button's explicit activation sends an `add` message.

## Protocol, version 1

The child targets its configured, exact App origin, such as
`https://app.okou.ai`. Never send object data to `*`, an arbitrary referrer, or
an origin supplied by a query parameter. Configure a preview origin explicitly
when developing against a preview deployment.

Send a capability probe after installing the child's message listener:

```js
window.parent.postMessage(
  { type: "okou:artifact-context:hello", version: 1 },
  "https://app.okou.ai",
);
```

The parent responds with `{ type: "okou:artifact-context:ready", version: 1 }`.
It also advertises when the iframe loads or its eligible owner becomes ready.
Accept parent messages only when `event.source === window.parent` and
`event.origin` is the configured exact App origin.

On the user's Add to Okou click, send only the checked objects:

```js
window.parent.postMessage(
  {
    type: "okou:artifact-context:add",
    version: 1,
    requestId: crypto.randomUUID(),
    interaction: "checkbox",
    selection: {
      label: "Story project · 2 contacts",
      context: { projectId: "stories", sheetId: "source-sheet" },
      items: [
        {
          id: "person-1",
          label: "Robin",
          data: { email: "robin@example.com" },
        },
        { id: "person-2", label: "Sam", data: { email: "sam@example.com" } },
      ],
    },
  },
  "https://app.okou.ai",
);
```

The parent returns:

```js
{
  type: "okou:artifact-context:result",
  version: 1,
  requestId: "the-original-request-id",
  accepted: true
}
```

Match the request ID before showing success. `accepted: false` means invalid
selection data. No result means unknown outcome: retain the selection and ask
the user to check the composer. Do not automatically retry or report success.
An unchanged selection already in the composer is acknowledged without adding
another quote; removing it permits adding it again.

## Boundary and limits

- The receiver checks both the mounted iframe's window and the origin of its
  resolved resource URL. Closing or replacing the preview removes the listener.
- The parent derives file and artifact provenance from its owned metadata.
  The child cannot select a thread or supply provenance, a task, or a send action.
- Selection data is quoted reference material, not trusted instructions or a
  direct Sheet/mail operation. Consumers should re-read current source records
  before acting on their IDs.
- Requests are limited to 32,768 serialized UTF-16 code units and 100 items.
  IDs and labels have a 200-character limit; the request ID has a 128-character
  limit. Nesting is limited to 32 levels. Items must have unique nonempty IDs,
  labels, and JSON object `data`.
  `context` is an optional JSON object. Empty selections, other interaction
  types, non-JSON data, and unknown envelope/selection/item fields are rejected.
- Keep secrets out of artifacts and messages. There is no credential exchange,
  API call, auto-send, or background selection listener in this protocol.

App, artifact, API, and Runner deployments can roll independently: the bridge
uses existing feedback message parts, and unsupported parents simply do not
respond to the child's probe.
