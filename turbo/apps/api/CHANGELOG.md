# Changelog

Older releases are archived by month:

- [2026-11](changelog/2026-11/CHANGELOG.md)
- [2026-10](changelog/2026-10/CHANGELOG.md)
- [2026-09](changelog/2026-09/CHANGELOG.md)
- [2026-08](changelog/2026-08/CHANGELOG.md)
- [2026-07](changelog/2026-07/CHANGELOG.md)
- [2026-06](changelog/2026-06/CHANGELOG.md)
- [2026-05](changelog/2026-05/CHANGELOG.md)
- [2026-04](changelog/2026-04/CHANGELOG.md)

## [2.151.4](https://github.com/okou-ai/okou/compare/api-v2.151.3...api-v2.151.4) (2026-12-01)


### Bug Fixes

* **api:** make concurrent run upload completion idempotent ([#52149](https://github.com/okou-ai/okou/issues/52149)) ([774262e](https://github.com/okou-ai/okou/commit/774262e19d6568d27c4e86d598778ebc51c26336))
* **api:** use the app callback for Notion OAuth starts ([#52161](https://github.com/okou-ai/okou/issues/52161)) ([59b1e69](https://github.com/okou-ai/okou/commit/59b1e698454ebfb650f894d60f6309ed854a5003))


### Performance Improvements

* **api:** attribute global model catalog read latency ([#52143](https://github.com/okou-ai/okou/issues/52143)) ([83f9732](https://github.com/okou-ai/okou/commit/83f97323de84807374c98baa782e2f5fcca163d8))
* **api:** sign isolated bundle URL misses locally ([#52146](https://github.com/okou-ai/okou/issues/52146)) ([d587ae6](https://github.com/okou-ai/okou/commit/d587ae60873fa43909538a4521c28b68cd01c408))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.0
    * @okouai/core bumped to 8.892.2
    * @okouai/db bumped to 2.74.17
    * @okouai/pi-agent-runtime bumped to 1.52.126

## [2.151.3](https://github.com/okou-ai/okou/compare/api-v2.151.2...api-v2.151.3) (2026-11-30)


### Bug Fixes

* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))


### Refactoring

* **artifacts:** consolidate favorites under the library switch ([#52119](https://github.com/okou-ai/okou/issues/52119)) ([72c7375](https://github.com/okou-ai/okou/commit/72c73751a150668be57e7b1910183e1f1ddfe6b1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.148.5
    * @okouai/core bumped to 8.892.1
    * @okouai/db bumped to 2.74.16
    * @okouai/pi-agent-runtime bumped to 1.52.125
