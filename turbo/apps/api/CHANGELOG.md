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

## [4.11.0](https://github.com/okou-ai/okou/compare/api-v4.10.0...api-v4.11.0) (2027-01-02)


### Features

* **api:** support listing connected connectors in mcp connector_search ([#62318](https://github.com/okou-ai/okou/issues/62318)) ([4a1041b](https://github.com/okou-ai/okou/commit/4a1041bdc01b1a5023c9ec9c812b72cad2d39123))
* enable grok build models for linked accounts ([#62302](https://github.com/okou-ai/okou/issues/62302)) ([14f3ca6](https://github.com/okou-ai/okou/commit/14f3ca6addb8ea8ecd2c3a7c8bb384c7b5e28e0c))
* resume grok sessions across home reuse and cold restore ([#62292](https://github.com/okou-ai/okou/issues/62292)) ([3140c57](https://github.com/okou-ai/okou/commit/3140c572ca758f717c7f909119a7d6bff8d0c15f))
* support grok model selection and recovery on web and in messaging ([#62293](https://github.com/okou-ai/okou/issues/62293)) ([ced9ded](https://github.com/okou-ai/okou/commit/ced9dedc661a529f5709313707cb201545858505))


### Bug Fixes

* **api:** preserve redacted call sites for failed R2 and S3 reads ([#62282](https://github.com/okou-ai/okou/issues/62282)) ([8657377](https://github.com/okou-ai/okou/commit/8657377352e3650f4f72c1c218e6218c5adf5bda))
* **api:** return linked grok models to supported mobile clients ([#62321](https://github.com/okou-ai/okou/issues/62321)) ([76c4f1a](https://github.com/okou-ai/okou/commit/76c4f1a7f05a2509a1f43e27b88238d737e8abf3))
* **api:** skip directory invalidation on route-only host state updates ([#62311](https://github.com/okou-ai/okou/issues/62311)) ([3f3437d](https://github.com/okou-ai/okou/commit/3f3437d05df0c37f9acc5593fde5382f124d5ab9))
* **node,api:** avoid dialer mkdir in sandboxes and clarify remote_setup usage ([#62323](https://github.com/okou-ai/okou/issues/62323)) ([7e5ded0](https://github.com/okou-ai/okou/commit/7e5ded0993a80844bbc9646a981fe67757dc6852))


### Refactoring

* **cli,node:** expose native herdr-core CLI and remove agent restrictions ([#62316](https://github.com/okou-ai/okou/issues/62316)) ([3ca46e9](https://github.com/okou-ai/okou/commit/3ca46e9cf3b23ec80d51dc7af488d97993c9511c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.10.0
    * @okouai/core bumped to 8.1086.0
    * @okouai/db bumped to 3.69.0
    * @okouai/pi-agent-runtime bumped to 1.59.146

## [4.10.0](https://github.com/okou-ai/okou/compare/api-v4.9.1...api-v4.10.0) (2027-01-02)


### Features

* report grok run quota and personal subscription token usage ([#62251](https://github.com/okou-ai/okou/issues/62251)) ([eabe54a](https://github.com/okou-ai/okou/commit/eabe54ad3f9eb557623b1075fd35a26f35efef43))


### Bug Fixes

* **api:** mark mcp connector_request destructive and clarify connector_search ([#62283](https://github.com/okou-ai/okou/issues/62283)) ([720190d](https://github.com/okou-ai/okou/commit/720190d5efe952acd33e571ce00ae627430fdfc5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.9.0
    * @okouai/core bumped to 8.1085.1
    * @okouai/db bumped to 3.68.2
    * @okouai/pi-agent-runtime bumped to 1.59.145

## [4.9.1](https://github.com/okou-ai/okou/compare/api-v4.9.0...api-v4.9.1) (2027-01-02)


### Refactoring

* **api:** retire the artifact upload format switch ([#62277](https://github.com/okou-ai/okou/issues/62277)) ([100210a](https://github.com/okou-ai/okou/commit/100210a9accf8cad05e1bccad84035bc85765a26))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1085.0
    * @okouai/db bumped to 3.68.1
    * @okouai/pi-agent-runtime bumped to 1.59.144

## [4.9.0](https://github.com/okou-ai/okou/compare/api-v4.8.0...api-v4.9.0) (2027-01-02)


### Features

* expire old approvals and add mac desktop approval popup ([#62172](https://github.com/okou-ai/okou/issues/62172)) ([9576dd4](https://github.com/okou-ai/okou/commit/9576dd498acd79d00634582207daa0024def2ac3))
* **runner:** pin grok build and bind direct cli requests to the run account ([#62171](https://github.com/okou-ai/okou/issues/62171)) ([43f31cc](https://github.com/okou-ai/okou/commit/43f31ccf6f15448259e292337cdb149b4d04037f))
* support personal grok subscriptions and models in the cli and mcp ([#62167](https://github.com/okou-ai/okou/issues/62167)) ([39a76fe](https://github.com/okou-ai/okou/commit/39a76fe52cc74825f07e8493fd61ecea3be5eba5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.8.0
    * @okouai/core bumped to 8.1084.0
    * @okouai/db bumped to 3.68.0
    * @okouai/pi-agent-runtime bumped to 1.59.143

## [4.8.0](https://github.com/okou-ai/okou/compare/api-v4.7.3...api-v4.8.0) (2027-01-02)


### Features

* **api:** gate personal grok model routes and bind the active account ([#61908](https://github.com/okou-ai/okou/issues/61908)) ([eb1835a](https://github.com/okou-ai/okou/commit/eb1835a8582f2b570960b626eef4130dd9cab48b))
* **connectors:** add X Ads MCP OAuth auth provider ([#62187](https://github.com/okou-ai/okou/issues/62187)) ([9c563d9](https://github.com/okou-ai/okou/commit/9c563d94c7d7dad521f7956909641639acb745aa))
* **mcp:** add durable remote computer web links ([#62175](https://github.com/okou-ai/okou/issues/62175)) ([763b8ce](https://github.com/okou-ai/okou/commit/763b8cea0dd8eaaef1488a9fad0588ba3f0379cc))


### Refactoring

* **db:** drop retired workflow import columns after api promotion ([#62149](https://github.com/okou-ai/okou/issues/62149)) ([a1da2ba](https://github.com/okou-ai/okou/commit/a1da2ba679c44b9a925551a132f36291488fc7c1))
* remove expired deployment compatibility ([#62155](https://github.com/okou-ai/okou/issues/62155)) ([050282e](https://github.com/okou-ai/okou/commit/050282eb6fb7ba92d19276efb9fb6c40ef13f35b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.7.0
    * @okouai/connectors bumped to 3.44.0
    * @okouai/core bumped to 8.1083.13
    * @okouai/db bumped to 3.67.0
    * @okouai/pi-agent-runtime bumped to 1.59.142

## [4.7.3](https://github.com/okou-ai/okou/compare/api-v4.7.2...api-v4.7.3) (2027-01-01)


### Refactoring

* **api:** simplify subscription refresh and unify the production rollback floor ([#62134](https://github.com/okou-ai/okou/issues/62134)) ([6686759](https://github.com/okou-ai/okou/commit/6686759e335bb40ed584d370c5ad47ca0f78260b))
* remove retired /ideas page, unused api routes, and drained db tables ([#62141](https://github.com/okou-ai/okou/issues/62141)) ([6a03306](https://github.com/okou-ai/okou/commit/6a0330675d9e62293a1e4a56a061dd4878ff6fd7))


### Performance Improvements

* **app:** load sidebar connectors from connected endpoint and remove /ideas ([#62143](https://github.com/okou-ai/okou/issues/62143)) ([be768f0](https://github.com/okou-ai/okou/commit/be768f06b5d56e4d2a87bb98369cb433436a05d6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.3
    * @okouai/core bumped to 8.1083.12
    * @okouai/db bumped to 3.66.24
    * @okouai/pi-agent-runtime bumped to 1.59.141

## [4.7.2](https://github.com/okou-ai/okou/compare/api-v4.7.1...api-v4.7.2) (2027-01-01)


### Refactoring

* **api:** remove subscription ownership from connector metadata ([#62080](https://github.com/okou-ai/okou/issues/62080)) ([b5f5b82](https://github.com/okou-ai/okou/commit/b5f5b82c52730aca93b7d8a9000b4827bb1ac894))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.2
    * @okouai/core bumped to 8.1083.11
    * @okouai/db bumped to 3.66.23
    * @okouai/pi-agent-runtime bumped to 1.59.140

## [4.7.1](https://github.com/okou-ai/okou/compare/api-v4.7.0...api-v4.7.1) (2027-01-01)


### Refactoring

* remove skill import flow across api, app, onboarding, and android ([#62097](https://github.com/okou-ai/okou/issues/62097)) ([70f33b8](https://github.com/okou-ai/okou/commit/70f33b827a062d58e5bbc50f19b17a8851753197))
* retire twelve fully rolled out feature switches ([#62109](https://github.com/okou-ai/okou/issues/62109)) ([df60f03](https://github.com/okou-ai/okou/commit/df60f03026786afec5ab0d2b1db828d4d5bc1c90))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.1
    * @okouai/core bumped to 8.1083.10
    * @okouai/db bumped to 3.66.22
    * @okouai/pi-agent-runtime bumped to 1.59.139

## [4.7.0](https://github.com/okou-ai/okou/compare/api-v4.6.0...api-v4.7.0) (2027-01-01)


### Features

* **api:** store and serve per-account grok plan usage ([#62076](https://github.com/okou-ai/okou/issues/62076)) ([d607cf2](https://github.com/okou-ai/okou/commit/d607cf2410094c7b5979a45f014d1c5cd9cd0e28))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.0
    * @okouai/core bumped to 8.1083.9
    * @okouai/db bumped to 3.66.21
    * @okouai/pi-agent-runtime bumped to 1.59.138

## [4.6.0](https://github.com/okou-ai/okou/compare/api-v4.5.9...api-v4.6.0) (2027-01-01)


### Features

* unify agent session terminology across app, api, and cli ([#62068](https://github.com/okou-ai/okou/issues/62068)) ([ab4d6d2](https://github.com/okou-ai/okou/commit/ab4d6d2a49109dda1db19f667e088d08fea7fcd5))
* unify global event sourcing sync frontier across clients ([#62053](https://github.com/okou-ai/okou/issues/62053)) ([86fba54](https://github.com/okou-ai/okou/commit/86fba54776b878e7df471e1f25a10ab0ef5a6c74))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.5.0
    * @okouai/core bumped to 8.1083.8
    * @okouai/db bumped to 3.66.20
    * @okouai/pi-agent-runtime bumped to 1.59.137

## [4.5.9](https://github.com/okou-ai/okou/compare/api-v4.5.8...api-v4.5.9) (2027-01-01)


### Bug Fixes

* **api:** resolve archived chat read boundaries after retention ([#62057](https://github.com/okou-ai/okou/issues/62057)) ([30fe730](https://github.com/okou-ai/okou/commit/30fe730e2d91dd188d4cc3f3d4f13d8d01f4a3d7)) [#61993](https://github.com/okou-ai/okou/issues/61993)
* **api:** resolve archived chat read boundaries after retention ([#62057](https://github.com/okou-ai/okou/issues/62057)) ([8c2cc15](https://github.com/okou-ai/okou/commit/8c2cc15096574e050152285c8de33d9e33298ced)) [#61993](https://github.com/okou-ai/okou/issues/61993)


### Refactoring

* **api:** keep personal subscriptions out of connector maps ([#62052](https://github.com/okou-ai/okou/issues/62052)) ([77b025b](https://github.com/okou-ai/okou/commit/77b025b38ff5701e31adf8f35364c4191a8ebb40))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.7
    * @okouai/core bumped to 8.1083.7
    * @okouai/db bumped to 3.66.19
    * @okouai/pi-agent-runtime bumped to 1.59.136

## [4.5.8](https://github.com/okou-ai/okou/compare/api-v4.5.7...api-v4.5.8) (2027-01-01)


### Bug Fixes

* **api:** raise the web app minimum version to 1.17.0 ([#62037](https://github.com/okou-ai/okou/issues/62037)) ([c89ed23](https://github.com/okou-ai/okou/commit/c89ed23beb319d6b011085a04155d86835e39415))

## [4.5.7](https://github.com/okou-ai/okou/compare/api-v4.5.6...api-v4.5.7) (2027-01-01)


### Documentation

* rotate api and platform changelogs for 2027-01 ([#62030](https://github.com/okou-ai/okou/issues/62030)) ([7dec48e](https://github.com/okou-ai/okou/commit/7dec48eeda3073a1abb6bdc8d8dabbd43ee67877))


### Refactoring

* **api:** bind personal firewall credentials to the active run ([#61958](https://github.com/okou-ai/okou/issues/61958)) ([56bdf02](https://github.com/okou-ai/okou/commit/56bdf02db64d54300a02d520f362b1af9c7d3428))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.66.18

## [4.5.6](https://github.com/okou-ai/okou/compare/api-v4.5.5...api-v4.5.6) (2027-01-01)


### Bug Fixes

* **api:** log redacted worker request exceptions ([#62031](https://github.com/okou-ai/okou/issues/62031)) ([0ce6c98](https://github.com/okou-ai/okou/commit/0ce6c98639477b32a26a2ac1436cdd3eecb9021a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1083.6
    * @okouai/db bumped to 3.66.17
    * @okouai/pi-agent-runtime bumped to 1.59.135

## [4.5.5](https://github.com/okou-ai/okou/compare/api-v4.5.4...api-v4.5.5) (2027-01-01)


### Refactoring

* **devices:** render owned devices from event sourcing and decouple shared and presence ([#62023](https://github.com/okou-ai/okou/issues/62023)) ([6c65397](https://github.com/okou-ai/okou/commit/6c653972525c9d1730288640c4e3500feff67df2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.6
    * @okouai/core bumped to 8.1083.5
    * @okouai/db bumped to 3.66.16
    * @okouai/pi-agent-runtime bumped to 1.59.134

## [4.5.4](https://github.com/okou-ai/okou/compare/api-v4.5.3...api-v4.5.4) (2027-01-01)


### Bug Fixes

* exclude firebase test lab from android feedback and template analytics ([#62024](https://github.com/okou-ai/okou/issues/62024)) ([e28b4cb](https://github.com/okou-ai/okou/commit/e28b4cb0f2f6e5778af5dc1aa61ed71182176073))


### Performance Improvements

* **api:** isolate worker, bootstrap, admission, and test typecheck boundaries ([#62026](https://github.com/okou-ai/okou/issues/62026)) ([9385816](https://github.com/okou-ai/okou/commit/9385816d6a59585c2755c492b4e228094c53efc6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.5
    * @okouai/connectors bumped to 3.43.1
    * @okouai/core bumped to 8.1083.4
    * @okouai/db bumped to 3.66.15
    * @okouai/pi-agent-runtime bumped to 1.59.133

## [4.5.3](https://github.com/okou-ai/okou/compare/api-v4.5.2...api-v4.5.3) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.4
    * @okouai/core bumped to 8.1083.3
    * @okouai/db bumped to 3.66.14
    * @okouai/pi-agent-runtime bumped to 1.59.132

## [4.5.2](https://github.com/okou-ai/okou/compare/api-v4.5.1...api-v4.5.2) (2027-01-01)


### Refactoring

* **app:** unify device presence and resource stream loops ([#61991](https://github.com/okou-ai/okou/issues/61991)) ([af70e94](https://github.com/okou-ai/okou/commit/af70e945f4511f335e443370606fd274664601ba))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.3
    * @okouai/core bumped to 8.1083.2
    * @okouai/db bumped to 3.66.13
    * @okouai/pi-agent-runtime bumped to 1.59.131

## [4.5.1](https://github.com/okou-ai/okou/compare/api-v4.5.0...api-v4.5.1) (2027-01-01)


### Refactoring

* **api:** drop unused MODEL_PROVIDER_PI_APIS export and restore NormalizedWireRequest typing ([#61982](https://github.com/okou-ai/okou/issues/61982)) ([325115f](https://github.com/okou-ai/okou/commit/325115ff95972e683fed87b5d54955e3d2693543))
* **api:** prune dead m-z service branches, unused inputs, and duplicate predicates ([#61977](https://github.com/okou-ai/okou/issues/61977)) ([48472d2](https://github.com/okou-ai/okou/commit/48472d28fe2fd3812544c92eb24ca2191aa3346a))
* **api:** remove redundant auth and multipart checks in m-z routes ([#61978](https://github.com/okou-ai/okou/issues/61978)) ([5757da4](https://github.com/okou-ai/okou/commit/5757da4b474414b864e15962026bc134250a1997))
* remove expired deployment compatibility ([#61988](https://github.com/okou-ai/okou/issues/61988)) ([274cfec](https://github.com/okou-ai/okou/commit/274cfec84332bcc70f3c7cbf257e88846ff89950))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.2
    * @okouai/core bumped to 8.1083.1
    * @okouai/db bumped to 3.66.12
    * @okouai/pi-agent-runtime bumped to 1.59.130
