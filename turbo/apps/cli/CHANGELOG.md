# Changelog

Older releases are archived by month:

- [2026-12](changelog/2026-12/CHANGELOG.md)
- [2026-11](changelog/2026-11/CHANGELOG.md)
- [2026-10](changelog/2026-10/CHANGELOG.md)
- [2026-09](changelog/2026-09/CHANGELOG.md)
- [2026-08](changelog/2026-08/CHANGELOG.md)
- [2026-07](changelog/2026-07/CHANGELOG.md)
- [2026-06](changelog/2026-06/CHANGELOG.md)
- [2026-05](changelog/2026-05/CHANGELOG.md)
- [2026-04](changelog/2026-04/CHANGELOG.md)
- [2026-03](changelog/2026-03/CHANGELOG.md)
- [2026-02](changelog/2026-02/CHANGELOG.md)
- [2026-01](changelog/2026-01/CHANGELOG.md)
- [2025-12](changelog/2025-12/CHANGELOG.md)
- [2025-11](changelog/2025-11/CHANGELOG.md)
- [2025-08](changelog/2025-08/CHANGELOG.md)

## [11.85.0](https://github.com/okou-ai/okou/compare/cli-v11.84.2...cli-v11.85.0) (2027-01-02)


### Features

* enable grok build models for linked accounts ([#62302](https://github.com/okou-ai/okou/issues/62302)) ([14f3ca6](https://github.com/okou-ai/okou/commit/14f3ca6addb8ea8ecd2c3a7c8bb384c7b5e28e0c))
* resume grok sessions across home reuse and cold restore ([#62292](https://github.com/okou-ai/okou/issues/62292)) ([3140c57](https://github.com/okou-ai/okou/commit/3140c572ca758f717c7f909119a7d6bff8d0c15f))


### Refactoring

* **cli,node:** expose native herdr-core CLI and remove agent restrictions ([#62316](https://github.com/okou-ai/okou/issues/62316)) ([3ca46e9](https://github.com/okou-ai/okou/commit/3ca46e9cf3b23ec80d51dc7af488d97993c9511c))
* **okou-node:** rename svc:fs tree transfer route and protocol to transfer ([#62286](https://github.com/okou-ai/okou/issues/62286)) ([f929438](https://github.com/okou-ai/okou/commit/f9294389fda9dbd3860f29867b4e6cd352418bf1))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.10.0
    * @okouai/core bumped to 8.1086.0
    * @okouai/pi-agent-runtime bumped to 1.59.146

## [11.84.2](https://github.com/okou-ai/okou/compare/cli-v11.84.1...cli-v11.84.2) (2027-01-02)


### Performance Improvements

* **okou-node:** bypass node.js data plane and trim overwrite syscalls in svc:fs ([#62271](https://github.com/okou-ai/okou/issues/62271)) ([5afd797](https://github.com/okou-ai/okou/commit/5afd797d995b7870b3da1d75edc33fa7419d0854))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.9.0
    * @okouai/core bumped to 8.1085.1
    * @okouai/pi-agent-runtime bumped to 1.59.145

## [11.84.1](https://github.com/okou-ai/okou/compare/cli-v11.84.0...cli-v11.84.1) (2027-01-02)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1085.0
    * @okouai/pi-agent-runtime bumped to 1.59.144

## [11.84.0](https://github.com/okou-ai/okou/compare/cli-v11.83.0...cli-v11.84.0) (2027-01-02)


### Features

* support personal grok subscriptions and models in the cli and mcp ([#62167](https://github.com/okou-ai/okou/issues/62167)) ([39a76fe](https://github.com/okou-ai/okou/commit/39a76fe52cc74825f07e8493fd61ecea3be5eba5))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.8.0
    * @okouai/core bumped to 8.1084.0
    * @okouai/pi-agent-runtime bumped to 1.59.143

## [11.83.0](https://github.com/okou-ai/okou/compare/cli-v11.82.4...cli-v11.83.0) (2027-01-02)


### Features

* **markdown:** render rich inline captions in image_list blocks ([#62147](https://github.com/okou-ai/okou/issues/62147)) ([e1785f5](https://github.com/okou-ai/okou/commit/e1785f5a2e99013ef258f34fd0395318e55596f4))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.7.0
    * @okouai/connectors bumped to 3.44.0
    * @okouai/core bumped to 8.1083.13
    * @okouai/pi-agent-runtime bumped to 1.59.142

## [11.82.4](https://github.com/okou-ai/okou/compare/cli-v11.82.3...cli-v11.82.4) (2027-01-01)


### Performance Improvements

* **app:** load sidebar connectors from connected endpoint and remove /ideas ([#62143](https://github.com/okou-ai/okou/issues/62143)) ([be768f0](https://github.com/okou-ai/okou/commit/be768f06b5d56e4d2a87bb98369cb433436a05d6))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.6.3
    * @okouai/core bumped to 8.1083.12
    * @okouai/pi-agent-runtime bumped to 1.59.141

## [11.82.3](https://github.com/okou-ai/okou/compare/cli-v11.82.2...cli-v11.82.3) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.6.2
    * @okouai/core bumped to 8.1083.11
    * @okouai/pi-agent-runtime bumped to 1.59.140

## [11.82.2](https://github.com/okou-ai/okou/compare/cli-v11.82.1...cli-v11.82.2) (2027-01-01)


### Refactoring

* retire twelve fully rolled out feature switches ([#62109](https://github.com/okou-ai/okou/issues/62109)) ([df60f03](https://github.com/okou-ai/okou/commit/df60f03026786afec5ab0d2b1db828d4d5bc1c90))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.6.1
    * @okouai/core bumped to 8.1083.10
    * @okouai/pi-agent-runtime bumped to 1.59.139

## [11.82.1](https://github.com/okou-ai/okou/compare/cli-v11.82.0...cli-v11.82.1) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.6.0
    * @okouai/core bumped to 8.1083.9
    * @okouai/pi-agent-runtime bumped to 1.59.138

## [11.82.0](https://github.com/okou-ai/okou/compare/cli-v11.81.8...cli-v11.82.0) (2027-01-01)


### Features

* unify agent session terminology across app, api, and cli ([#62068](https://github.com/okou-ai/okou/issues/62068)) ([ab4d6d2](https://github.com/okou-ai/okou/commit/ab4d6d2a49109dda1db19f667e088d08fea7fcd5))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.5.0
    * @okouai/core bumped to 8.1083.8
    * @okouai/pi-agent-runtime bumped to 1.59.137

## [11.81.8](https://github.com/okou-ai/okou/compare/cli-v11.81.7...cli-v11.81.8) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.4.7
    * @okouai/core bumped to 8.1083.7
    * @okouai/pi-agent-runtime bumped to 1.59.136

## [11.81.7](https://github.com/okou-ai/okou/compare/cli-v11.81.6...cli-v11.81.7) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/core bumped to 8.1083.6
    * @okouai/pi-agent-runtime bumped to 1.59.135

## [11.81.6](https://github.com/okou-ai/okou/compare/cli-v11.81.5...cli-v11.81.6) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.4.6
    * @okouai/core bumped to 8.1083.5
    * @okouai/pi-agent-runtime bumped to 1.59.134

## [11.81.5](https://github.com/okou-ai/okou/compare/cli-v11.81.4...cli-v11.81.5) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.4.5
    * @okouai/connectors bumped to 3.43.1
    * @okouai/core bumped to 8.1083.4
    * @okouai/pi-agent-runtime bumped to 1.59.133

## [11.81.4](https://github.com/okou-ai/okou/compare/cli-v11.81.3...cli-v11.81.4) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.4.4
    * @okouai/core bumped to 8.1083.3
    * @okouai/pi-agent-runtime bumped to 1.59.132

## [11.81.3](https://github.com/okou-ai/okou/compare/cli-v11.81.2...cli-v11.81.3) (2027-01-01)


### Documentation

* archive completed months of the cli changelog ([#62013](https://github.com/okou-ai/okou/issues/62013)) ([c5be8f5](https://github.com/okou-ai/okou/commit/c5be8f54e916e44622d66649247196dd910c342a))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.4.3
    * @okouai/core bumped to 8.1083.2
    * @okouai/pi-agent-runtime bumped to 1.59.131

## [11.81.2](https://github.com/okou-ai/okou/compare/cli-v11.81.1...cli-v11.81.2) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 4.4.2
    * @okouai/core bumped to 8.1083.1
    * @okouai/pi-agent-runtime bumped to 1.59.130
