# Marketing prefill v1

The App owns the private R2 bucket, retention policy and reader contract. Marketing writes a new entry for each submission. Neither application publishes R2 object URLs, temporary download URLs or credentials.

## Writer

1. Generate a random UUID v4 on the server and use its lowercase representation. Preserve the visitor's prompt as text.
2. Write each attachment to `v1/<uuid>/files/<zero-based-index>` with a create-only PUT. Use the original order. Hash the uploaded bytes with SHA-256. Each file is at most 10 MiB and a request can have up to 10 files.
3. Write `v1/<uuid>/manifest.json` last, using a create-only PUT. The UTF-8 JSON document has integer `version: 1`, a `prompt` of at most 20,000 characters, a `files` array, and optional `model` and `connector` strings. A file has `filename`, `contentType`, byte `size` and its lowercase hex `hash`. Connector selections are comma-separated slugs. Exact validation lives in `packages/api-contracts/src/contracts/prefills.ts` under `turbo`.
4. Redirect to the App's `/onboarding?prefill=<uuid>` after publication. Keep independent redemption navigation outside the manifest. An empty form opens plain onboarding. Configure a lifecycle rule for the entire `v1/` prefix, including incomplete uploads.

## Reader and retention

The UUID is the capability. After sign-in the App resolves it without a guest cookie or a grant lookup. Resolving the document checks file existence and size. The review form exposes only prompt, attachments, model and connectors. A missing or malformed entry opens an empty form with a notice. Sending imports the selected bytes into the signed-in member's private artifact storage and verifies their hashes. Retrying the same import with the same intent preserves artifact identity.

Deploy the App reader first with dedicated read-only credentials. Use a separate bucket and credentials in a paired preview. Require a successful synthetic sign-in and editable restoration before enabling Marketing's producer. Production browser sessions can resolve a UUID before or after selecting a workspace. The App's Marketing Prefill switch controls review and resolution independently of the website entry. Retired hash links show an unavailable-task notice. Keep the original storage intact. Existing private attachments retain their IDs across retries.

For a paired preview, store the dedicated bucket name in the GitHub Actions secret `R2_PREFILL_PREVIEW_BUCKET_NAME` and its read-only credentials in `R2_PREFILL_ACCESS_KEY_ID_DEV` and `R2_PREFILL_SECRET_ACCESS_KEY_DEV`. Set the repository variable `MARKETING_PREFILL_READER_REF` to the App PR's `pr-<number>` and redeploy that PR's API. Use the matching App preview as the Marketing writer's destination. Shared staging and other PRs receive the ordinary API configuration.

To roll back, turn off the Marketing entry first. Allow already open forms to submit and keep the reader and bucket available through the lifetime of issued links. Keep the source objects under the configured lifecycle. Imported private artifacts then follow the recipient's normal retention.
