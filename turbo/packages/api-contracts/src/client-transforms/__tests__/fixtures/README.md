# Artifact mention compatibility schemas

These immutable fixtures contain the exact `responses["200"].schema` values for the native draft/feed routes affected by #53066. Only route identity, owner, document metadata, and the success response snapshot are retained. They do not import or regenerate the previous contract from current source.

- `artifact-mentions-production.json.gz`: 11 iOS/Android route snapshots from `current.json` in the `okou-ai/okou` release `runtime-api-schema-prod`, downloaded on 2026-12-03. The source was generated at `2026-12-03T05:38:57.008Z`, package version `2.160.0`; source SHA-256: `f71e8b9b13e1f451add069b86b7acd4d98a4d3fe678c85263ea482708f125e03`.
- `artifact-mentions-submitted-ios-0.73.0-252.json.gz` contains six iOS route snapshots from the [original iOS 0.73.0 (252) submission](https://github.com/okou-ai/okou/blob/f3929ef400b7a82c582f02a407193e44f71449ce/turbo/packages/api-contracts/ios-submission/c6788573ec245e639e3b195b6b9829e03a4d1a7b.json.gz). The source SHA-256 is `a8aefcc0cbba4030cc2c235936398361f5d69e0d8bdda13498151b7ba5125617`.

The selected paths are the three composer draft GET routes, feed list, feed summary, and suggestion consume. Android does not consume the thread-scoped `/composer-draft` GET route. The fixtures use compact, sorted JSON compressed with gzip (`mtime=0`), matching the existing submitted-schema storage convention.

Retire these fixtures with the transforms after published supporting readers and enforced native client floors exclude the last incompatible installed builds.
