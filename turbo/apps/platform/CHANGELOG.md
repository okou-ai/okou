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

## [1.31.0](https://github.com/okou-ai/okou/compare/app-v1.30.1...app-v1.31.0) (2027-01-02)


### Features

* enable grok build models for linked accounts ([#62302](https://github.com/okou-ai/okou/issues/62302)) ([14f3ca6](https://github.com/okou-ai/okou/commit/14f3ca6addb8ea8ecd2c3a7c8bb384c7b5e28e0c))
* **platform:** add task-based builder onboarding ([#61480](https://github.com/okou-ai/okou/issues/61480)) ([4c720d4](https://github.com/okou-ai/okou/commit/4c720d4cd6fdce5ef5cfe0a2d4a0f579f4225f59))
* **platform:** ask work onboarding for industry and tools on one page ([#62307](https://github.com/okou-ai/okou/issues/62307)) ([22cd83c](https://github.com/okou-ai/okou/commit/22cd83c145c7b9ba07604bed13166c3b0a1a15d0))
* support grok model selection and recovery on web and in messaging ([#62293](https://github.com/okou-ai/okou/issues/62293)) ([ced9ded](https://github.com/okou-ai/okou/commit/ced9dedc661a529f5709313707cb201545858505))


### Bug Fixes

* **app:** add agy mcp command and /mcp guidance for antigravity ([#62312](https://github.com/okou-ai/okou/issues/62312)) ([6fb9234](https://github.com/okou-ai/okou/commit/6fb92341023a37027705b1d216e56bc2b7e17c41))
* **app:** keep device approval receipt name stable during directory refreshes ([#62309](https://github.com/okou-ai/okou/issues/62309)) ([efe88c7](https://github.com/okou-ai/okou/commit/efe88c7682a6cb936a1f9451ad0a5c2f528d76af))
* **app:** shorten main tab titles before the row scrolls ([#62288](https://github.com/okou-ai/okou/issues/62288)) ([c731721](https://github.com/okou-ai/okou/commit/c73172147625d61d11bd6686c56f3dd3516bd6d1))
* **node,app:** restart stale herdr-core and keep failed launches out of history ([#62324](https://github.com/okou-ai/okou/issues/62324)) ([6efe0a9](https://github.com/okou-ai/okou/commit/6efe0a9a331d5d1679c65baa47b7ef2159c13ee5))
* remove query completeness and fragment restrictions on action and auth links ([#62304](https://github.com/okou-ai/okou/issues/62304)) ([fe988f6](https://github.com/okou-ai/okou/commit/fe988f6a7a690c0dc2e654c76c012a1db49110b7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.10.0
    * @okouai/core bumped to 8.1086.0
    * @okouai/ui bumped to 1.44.4

## [1.30.1](https://github.com/okou-ai/okou/compare/app-v1.30.0...app-v1.30.1) (2027-01-02)


### Bug Fixes

* **app:** center image preview with CSS and replace collapsible sidebar panel ([#62279](https://github.com/okou-ai/okou/issues/62279)) ([9f7d5d7](https://github.com/okou-ai/okou/commit/9f7d5d797d690e65ed81e136aaf40be9e330b8e1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.9.0
    * @okouai/core bumped to 8.1085.1
    * @okouai/ui bumped to 1.44.3

## [1.30.0](https://github.com/okou-ai/okou/compare/app-v1.29.0...app-v1.30.0) (2027-01-02)


### Features

* **app:** compact two-line rows for sidebar directories ([#62275](https://github.com/okou-ai/okou/issues/62275)) ([ab14488](https://github.com/okou-ai/okou/commit/ab14488975aff7d40b27a732811df0987bade26a))
* **platform:** add root-scoped voice recording behind beta switch ([#62254](https://github.com/okou-ai/okou/issues/62254)) ([9503e7b](https://github.com/okou-ai/okou/commit/9503e7bf48ef822a8c795ca536efa89c0c9a06ce))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1085.0
    * @okouai/ui bumped to 1.44.2

## [1.29.0](https://github.com/okou-ai/okou/compare/app-v1.28.0...app-v1.29.0) (2027-01-02)


### Features

* **app:** complete grok quota display in shared subscription views ([#62166](https://github.com/okou-ai/okou/issues/62166)) ([4f4dece](https://github.com/okou-ai/okou/commit/4f4dece2776bfd9a0ef0230433f13e1fcf4b3c32))
* **app:** snap workspace divider to 50% and persist ratio widths ([#62201](https://github.com/okou-ai/okou/issues/62201)) ([2d007d2](https://github.com/okou-ai/okou/commit/2d007d2702061041504e010d7845d518ae120643))
* expire old approvals and add mac desktop approval popup ([#62172](https://github.com/okou-ai/okou/issues/62172)) ([9576dd4](https://github.com/okou-ai/okou/commit/9576dd498acd79d00634582207daa0024def2ac3))


### Bug Fixes

* **app:** show tooltip on unconnected sidebar subscription ring ([#62252](https://github.com/okou-ai/okou/issues/62252)) ([f014bb7](https://github.com/okou-ai/okou/commit/f014bb78a2980543d2e048f1328ab6528af87de0))
* **platform:** keep sidebar subscription usage slot mounted to prevent MCP shift ([#62221](https://github.com/okou-ai/okou/issues/62221)) ([a23fc25](https://github.com/okou-ai/okou/commit/a23fc25ffe6baaa7fa2a04fcdd1b9d04c66536e0))
* **platform:** preserve artifact sidebar preview and share menu across refreshes ([#62248](https://github.com/okou-ai/okou/issues/62248)) ([c6c8e7e](https://github.com/okou-ai/okou/commit/c6c8e7e0dc050b808acf624788a03dcab1b213a7))
* **platform:** recover expired artifact sync reads and prune retired android doc tasks ([#62202](https://github.com/okou-ai/okou/issues/62202)) ([d14bbb5](https://github.com/okou-ai/okou/commit/d14bbb567758ad77fe44d590b8cde51a2df34594))
* **ui:** keep inline reference chips within line height across composer and user messages ([#62200](https://github.com/okou-ai/okou/issues/62200)) ([39406d5](https://github.com/okou-ai/okou/commit/39406d5d4b67596865666d54838cb8be8b3257c0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.8.0
    * @okouai/core bumped to 8.1084.0
    * @okouai/ui bumped to 1.44.1

## [1.28.0](https://github.com/okou-ai/okou/compare/app-v1.27.2...app-v1.28.0) (2027-01-02)


### Features

* **api:** gate personal grok model routes and bind the active account ([#61908](https://github.com/okou-ai/okou/issues/61908)) ([eb1835a](https://github.com/okou-ai/okou/commit/eb1835a8582f2b570960b626eef4130dd9cab48b))
* **app:** add connect mcp modal with hero demo video and workspace sidebar entry ([#62176](https://github.com/okou-ai/okou/issues/62176)) ([32f61e9](https://github.com/okou-ai/okou/commit/32f61e9fdf1a8d26b8881c87d7412821b3669d7d))
* **app:** build composer attachments from shared 80px tiles ([#62157](https://github.com/okou-ai/okou/issues/62157)) ([e1d081d](https://github.com/okou-ai/okou/commit/e1d081ddfc4e5eb8318bb130814e6e0ca877e88a))
* **app:** follow a new computer until it connects ([#62158](https://github.com/okou-ai/okou/issues/62158)) ([08aaaaf](https://github.com/okou-ai/okou/commit/08aaaaf0ddb4f7f28ee4c3d92aa28d65c2a4ab3d))
* **app:** redraw the product illustrations as one set ([#62186](https://github.com/okou-ai/okou/issues/62186)) ([f5fc950](https://github.com/okou-ai/okou/commit/f5fc9506e15a8c17c9fe2986bd4be3b9abfbbd31))
* **markdown:** render rich inline captions in image_list blocks ([#62147](https://github.com/okou-ai/okou/issues/62147)) ([e1785f5](https://github.com/okou-ai/okou/commit/e1785f5a2e99013ef258f34fd0395318e55596f4))
* **mcp:** add durable remote computer web links ([#62175](https://github.com/okou-ai/okou/issues/62175)) ([763b8ce](https://github.com/okou-ai/okou/commit/763b8cea0dd8eaaef1488a9fad0588ba3f0379cc))


### Bug Fixes

* **platform:** simplify the mcp consent examples ([#62183](https://github.com/okou-ai/okou/issues/62183)) ([089ac81](https://github.com/okou-ai/okou/commit/089ac810be04cb1bd1d0ae2ee1815aaf77f98fe4))


### Refactoring

* remove expired deployment compatibility ([#62155](https://github.com/okou-ai/okou/issues/62155)) ([050282e](https://github.com/okou-ai/okou/commit/050282eb6fb7ba92d19276efb9fb6c40ef13f35b))


### Performance Improvements

* **app:** split platform type checks at the signals boundary ([#62159](https://github.com/okou-ai/okou/issues/62159)) ([14bab5d](https://github.com/okou-ai/okou/commit/14bab5dfbd34b81804896abfc504d34af096b9ec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.7.0
    * @okouai/connectors bumped to 3.44.0
    * @okouai/core bumped to 8.1083.13
    * @okouai/ui bumped to 1.44.0

## [1.27.2](https://github.com/okou-ai/okou/compare/app-v1.27.1...app-v1.27.2) (2027-01-01)


### Bug Fixes

* **app,node:** explain duplicate agent session names and illustrate unavailable states ([#62127](https://github.com/okou-ai/okou/issues/62127)) ([a463c42](https://github.com/okou-ai/okou/commit/a463c423a375c8411a6e044f1b79b0cdb40b7265))
* **app:** stop sidebar footer gear blink and stabilize row height ([#62135](https://github.com/okou-ai/okou/issues/62135)) ([aef24c1](https://github.com/okou-ai/okou/commit/aef24c1142226d222f601e2a75ebacb35d472f7d))


### Refactoring

* **app:** rely on ably sdk for subscription recovery ([#62125](https://github.com/okou-ai/okou/issues/62125)) ([7558007](https://github.com/okou-ai/okou/commit/755800700fbcb56d143af6c0ff7b463c2404a9be))
* **app:** remove empty right panel guide and disable toggle when empty ([#62138](https://github.com/okou-ai/okou/issues/62138)) ([242ff25](https://github.com/okou-ai/okou/commit/242ff25590b08b5e4802d361f15542690422f4f4))
* **platform:** isolate per-thread signals and window sidebar items ([#62119](https://github.com/okou-ai/okou/issues/62119)) ([4e25a94](https://github.com/okou-ai/okou/commit/4e25a94aad3ae6acfa2038c7a01c453961e843d7))
* remove retired /ideas page, unused api routes, and drained db tables ([#62141](https://github.com/okou-ai/okou/issues/62141)) ([6a03306](https://github.com/okou-ai/okou/commit/6a0330675d9e62293a1e4a56a061dd4878ff6fd7))


### Performance Improvements

* **app:** load sidebar connectors from connected endpoint and remove /ideas ([#62143](https://github.com/okou-ai/okou/issues/62143)) ([be768f0](https://github.com/okou-ai/okou/commit/be768f06b5d56e4d2a87bb98369cb433436a05d6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.3
    * @okouai/core bumped to 8.1083.12
    * @okouai/ui bumped to 1.43.4

## [1.27.1](https://github.com/okou-ai/okou/compare/app-v1.27.0...app-v1.27.1) (2027-01-01)


### Bug Fixes

* **app:** keep composer height stable during voice recording ([#62123](https://github.com/okou-ai/okou/issues/62123)) ([c7d8e43](https://github.com/okou-ai/okou/commit/c7d8e43f2ffc33c1df4a9e7eefb888170150d91b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.2
    * @okouai/core bumped to 8.1083.11
    * @okouai/ui bumped to 1.43.3

## [1.27.0](https://github.com/okou-ai/okou/compare/app-v1.26.0...app-v1.27.0) (2027-01-01)


### Features

* **app:** add Okou scenario illustrations for cloud browser states ([#62107](https://github.com/okou-ai/okou/issues/62107)) ([23fa8ea](https://github.com/okou-ai/okou/commit/23fa8ea61d26aa018f37127e365eedce62ac8c7c))
* unify composer input item chips across web, ios, and android ([#62104](https://github.com/okou-ai/okou/issues/62104)) ([9645c1b](https://github.com/okou-ai/okou/commit/9645c1bc24cb8d7c06a58d60e02ba643992133c2))


### Bug Fixes

* **platform:** skip non-advancing snapshot rebases and debounce realtime drafts ([#62108](https://github.com/okou-ai/okou/issues/62108)) ([fda22e9](https://github.com/okou-ai/okou/commit/fda22e9e0cd8e86713c94f41622693c771d8e611))
* preserve mounted editors and attachments during realtime draft sync ([#62103](https://github.com/okou-ai/okou/issues/62103)) ([e715e5a](https://github.com/okou-ai/okou/commit/e715e5a5d4e1160a44f5c4f377ad141df2d2b292))


### Refactoring

* **platform:** remove frontend expiry refresh timers ([#62106](https://github.com/okou-ai/okou/issues/62106)) ([1ff2579](https://github.com/okou-ai/okou/commit/1ff2579f377077adca708e602de2096958b50b16))
* remove skill import flow across api, app, onboarding, and android ([#62097](https://github.com/okou-ai/okou/issues/62097)) ([70f33b8](https://github.com/okou-ai/okou/commit/70f33b827a062d58e5bbc50f19b17a8851753197))
* retire twelve fully rolled out feature switches ([#62109](https://github.com/okou-ai/okou/issues/62109)) ([df60f03](https://github.com/okou-ai/okou/commit/df60f03026786afec5ab0d2b1db828d4d5bc1c90))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.1
    * @okouai/core bumped to 8.1083.10
    * @okouai/ui bumped to 1.43.2

## [1.26.0](https://github.com/okou-ai/okou/compare/app-v1.25.0...app-v1.26.0) (2027-01-01)


### Features

* **app:** unify local agent setup across sidebar and device panel ([#62073](https://github.com/okou-ai/okou/issues/62073)) ([2f80703](https://github.com/okou-ai/okou/commit/2f8070388a8fbc38f9be35cb67745b5659be4391))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.0
    * @okouai/core bumped to 8.1083.9
    * @okouai/ui bumped to 1.43.1

## [1.25.0](https://github.com/okou-ai/okou/compare/app-v1.24.0...app-v1.25.0) (2027-01-01)


### Features

* **app:** redesign cloud browser panel and unify right-panel controls ([#62066](https://github.com/okou-ai/okou/issues/62066)) ([df3810d](https://github.com/okou-ai/okou/commit/df3810d3d4740ba1266acbd91590f812edf6d5a0))
* **app:** redesign cloud browser panel and unify right-panel controls ([#62066](https://github.com/okou-ai/okou/issues/62066)) ([96c9821](https://github.com/okou-ai/okou/commit/96c9821db3eb4199d29e86d9eca88fa68ad0aaa8))
* unify agent session terminology across app, api, and cli ([#62068](https://github.com/okou-ai/okou/issues/62068)) ([ab4d6d2](https://github.com/okou-ai/okou/commit/ab4d6d2a49109dda1db19f667e088d08fea7fcd5))
* unify global event sourcing sync frontier across clients ([#62053](https://github.com/okou-ai/okou/issues/62053)) ([86fba54](https://github.com/okou-ai/okou/commit/86fba54776b878e7df471e1f25a10ab0ef5a6c74))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.5.0
    * @okouai/core bumped to 8.1083.8
    * @okouai/ui bumped to 1.43.0

## [1.24.0](https://github.com/okou-ai/okou/compare/app-v1.23.4...app-v1.24.0) (2027-01-01)


### Features

* **app:** add grok to subscription shortcuts and settings search ([#61903](https://github.com/okou-ai/okou/issues/61903)) ([6473220](https://github.com/okou-ai/okou/commit/6473220a87a50083abaf10c04ff70324a99e6eab))
* **app:** cycle device sidebar search shortcut and drop session history button ([#62062](https://github.com/okou-ai/okou/issues/62062)) ([951509b](https://github.com/okou-ai/okou/commit/951509b4bc9547830c80be7fe138b75184664b5b))


### Bug Fixes

* **app:** remove undo toast when closing panel tabs ([#62060](https://github.com/okou-ai/okou/issues/62060)) ([e924f0f](https://github.com/okou-ai/okou/commit/e924f0fbd788813aa56034ac281aff95078ca016))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.7
    * @okouai/core bumped to 8.1083.7
    * @okouai/ui bumped to 1.42.10

## [1.23.4](https://github.com/okou-ai/okou/compare/app-v1.23.3...app-v1.23.4) (2027-01-01)


### Performance Improvements

* **app:** isolate connector account search edits from list rendering ([#62043](https://github.com/okou-ai/okou/issues/62043)) ([3a56246](https://github.com/okou-ai/okou/commit/3a5624699208a7cd8c0bf8b7c515a7a860c82df0))

## [1.23.3](https://github.com/okou-ai/okou/compare/app-v1.23.2...app-v1.23.3) (2027-01-01)


### Documentation

* rotate api and platform changelogs for 2027-01 ([#62030](https://github.com/okou-ai/okou/issues/62030)) ([7dec48e](https://github.com/okou-ai/okou/commit/7dec48eeda3073a1abb6bdc8d8dabbd43ee67877))

## [1.23.2](https://github.com/okou-ai/okou/compare/app-v1.23.1...app-v1.23.2) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1083.6
    * @okouai/ui bumped to 1.42.9

## [1.23.1](https://github.com/okou-ai/okou/compare/app-v1.23.0...app-v1.23.1) (2027-01-01)


### Refactoring

* **devices:** render owned devices from event sourcing and decouple shared and presence ([#62023](https://github.com/okou-ai/okou/issues/62023)) ([6c65397](https://github.com/okou-ai/okou/commit/6c653972525c9d1730288640c4e3500feff67df2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.6
    * @okouai/core bumped to 8.1083.5
    * @okouai/ui bumped to 1.42.8

## [1.23.0](https://github.com/okou-ai/okou/compare/app-v1.22.0...app-v1.23.0) (2027-01-01)


### Features

* **app:** simplify chat media actions and copy media links in one click ([#62022](https://github.com/okou-ai/okou/issues/62022)) ([34b8cd0](https://github.com/okou-ai/okou/commit/34b8cd0a11a4dbaf341840e1b6b70c9555a3ab33))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.5
    * @okouai/connectors bumped to 3.43.1
    * @okouai/core bumped to 8.1083.4
    * @okouai/ui bumped to 1.42.7

## [1.22.0](https://github.com/okou-ai/okou/compare/app-v1.21.0...app-v1.22.0) (2027-01-01)


### Features

* **app:** split remote device switcher and header actions ([#62021](https://github.com/okou-ai/okou/issues/62021)) ([8f6079c](https://github.com/okou-ai/okou/commit/8f6079c0ea800488a174d7d1c9282231d7f971ce))


### Performance Improvements

* **app:** isolate platform tests behind production declaration boundary ([#62019](https://github.com/okou-ai/okou/issues/62019)) ([7a482a1](https://github.com/okou-ai/okou/commit/7a482a179a8dbe1954fd0bf50645ece9c5e550de))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.4
    * @okouai/core bumped to 8.1083.3
    * @okouai/ui bumped to 1.42.6

## [1.21.0](https://github.com/okou-ai/okou/compare/app-v1.20.1...app-v1.21.0) (2027-01-01)


### Features

* **app:** add offline device illustration and automatic reconnect copy ([#62014](https://github.com/okou-ai/okou/issues/62014)) ([37f4aa8](https://github.com/okou-ai/okou/commit/37f4aa89d24e32490519e9a462944801b821db99))


### Refactoring

* **app:** unify device presence and resource stream loops ([#61991](https://github.com/okou-ai/okou/issues/61991)) ([af70e94](https://github.com/okou-ai/okou/commit/af70e945f4511f335e443370606fd274664601ba))


### Performance Improvements

* **app:** deduplicate member directory startup syncs ([#62015](https://github.com/okou-ai/okou/issues/62015)) ([eebdaf7](https://github.com/okou-ai/okou/commit/eebdaf776d49a7e681ee475d6e53a3defeeb05d2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.3
    * @okouai/core bumped to 8.1083.2
    * @okouai/ui bumped to 1.42.5

## [1.20.1](https://github.com/okou-ai/okou/compare/app-v1.20.0...app-v1.20.1) (2027-01-01)


### Refactoring

* **app:** prune dead view props, branches, and unused return fields ([#61985](https://github.com/okou-ai/okou/issues/61985)) ([8f46457](https://github.com/okou-ai/okou/commit/8f4645785c0d1cbed5101b1d7bfbf93300a58072))
* **app:** prune unused signal factory members, dead options, and unreachable guards ([#61984](https://github.com/okou-ai/okou/issues/61984)) ([11d3b9c](https://github.com/okou-ai/okou/commit/11d3b9c8b558ea797edb071600a7f178258f06e9))
* **app:** remove unused sentry log context and mock helper inputs ([#61974](https://github.com/okou-ai/okou/issues/61974)) ([86b4dd3](https://github.com/okou-ai/okou/commit/86b4dd3337f32a36611d4ae321b1d7f4b3aff39a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.2
    * @okouai/core bumped to 8.1083.1
    * @okouai/ui bumped to 1.42.4
