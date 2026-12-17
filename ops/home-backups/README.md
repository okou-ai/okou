# Private Home backups

Before enabling Runner writes, verify that the API's `R2_USER_STORAGES_BUCKET_NAME`
is private in each environment. Keep public domains and public development URLs
disabled. Only the API needs storage credentials. Runner hosts use individual
signed PUT and GET requests over HTTPS. R2 encrypts objects at rest.

## Retention

Add [this rule](lifecycle-rule.json) to the existing S3 lifecycle rules of
the user storage bucket. The file contains **one rule**. Replacing the whole
configuration would remove unrelated rules on this shared bucket. With
[Cloudflare's dashboard](https://developers.cloudflare.com/r2/buckets/object-lifecycles/),
select the bucket, open Settings → Object lifecycle rules, and add the rule
with the same ID, prefix and age. Preserve multipart cleanup and other prefixes.

Read the rules back and check that the enabled rule expires `home-backups/`
after 90 days. The trailing slash covers all archive versions without matching
neighboring prefixes. Confirm that no other rule shortens the lifetime. The API
has no retention clock. R2 may remove a manifest and its archive at different
times. Either object missing makes a restore unavailable.

## Rollout and recovery

Exercise a create-only signed PUT against a test bucket with the required
headers and confirm that changed bytes and a second PUT fail. Verify the
metadata and ETag through HEAD, a conflicting manifest write, a private GET
and Thread deletion before enabling any production writers. Deploy readers
before writers. Older Runners make no backup requests.

Stop new uploads before rolling back. Keep Thread deletion cleanup available
and leave the lifecycle rule in place. Already issued URLs remain bearer
capabilities until expiry. A late PUT can leave a private object, but cannot
publish a manifest. If a purge fails, retry cleanup only for the deleted
Thread's exact prefix after checking its ownership and deletion. The lifecycle
rule also collects uncommitted attempts and superseded generations.
