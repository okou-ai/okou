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
- [2026-03](changelog/2026-03/CHANGELOG.md)
- [2026-02](changelog/2026-02/CHANGELOG.md)
- [2026-01](changelog/2026-01/CHANGELOG.md)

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

## [1.20.0](https://github.com/okou-ai/okou/compare/app-v1.19.0...app-v1.20.0) (2026-12-31)


### Features

* **core:** release realtime drafts and sandbox peer services ([#61949](https://github.com/okou-ai/okou/issues/61949)) ([d4563f2](https://github.com/okou-ai/okou/commit/d4563f2b59e481131094c1f6387bf40017394b62))


### Bug Fixes

* **app:** align mac fullscreen panel header and add panel fullscreen shortcut ([#61925](https://github.com/okou-ai/okou/issues/61925)) ([60a825c](https://github.com/okou-ai/okou/commit/60a825c4ccea85eb213cd05f863f5d082752db4d))
* **app:** fill dashboard desktop preview card with cover framing ([#61933](https://github.com/okou-ai/okou/issues/61933)) ([bb8315a](https://github.com/okou-ai/okou/commit/bb8315a850903c825a65c105619811a355f68dfa))


### Refactoring

* **api:** remove unused telegram link status service inputs ([#61936](https://github.com/okou-ai/okou/issues/61936)) ([8187c88](https://github.com/okou-ai/okou/commit/8187c88bbac30cd61180288f0812e9e8699562c7))
* **app:** follow device presence for agent list subscriptions ([#61909](https://github.com/okou-ai/okou/issues/61909)) ([43f8fa4](https://github.com/okou-ai/okou/commit/43f8fa4350c0d82e299d0932298ecc4ba3ebc6e1))
* **app:** keep file-local view helpers and types private ([#61914](https://github.com/okou-ai/okou/issues/61914)) ([2d8c1cc](https://github.com/okou-ai/okou/commit/2d8c1ccc859fd3dbba2f806bd437ece92f752be2))
* **app:** narrow platform internal exports and preview bypass helpers ([#61939](https://github.com/okou-ai/okou/issues/61939)) ([ff11cf6](https://github.com/okou-ai/okou/commit/ff11cf63c1b5630bea0e600f5657ef8f375c5779))
* **app:** prune dead signal branches, unused factory members, and expired 404 fallback ([#61964](https://github.com/okou-ai/okou/issues/61964)) ([490a114](https://github.com/okou-ai/okou/commit/490a114494db08e155d5fcc9c3e1696919f2d018))
* **app:** prune dead view props, unused replay fixtures, and tombstone assertions ([#61971](https://github.com/okou-ai/okou/issues/61971)) ([27739f8](https://github.com/okou-ai/okou/commit/27739f8bb004dc122acc653d0a1c958d23bd9b51))
* **app:** remove retired firewall-allow guard and keep file-local signals private ([#61952](https://github.com/okou-ai/okou/issues/61952)) ([7d0a034](https://github.com/okou-ai/okou/commit/7d0a034c419d8a6672f9aaaaae6e69a39059d8da))
* **app:** remove unused Ably mock helpers and stale ESLint ignore ([#61960](https://github.com/okou-ai/okou/issues/61960)) ([eb8a8fe](https://github.com/okou-ai/okou/commit/eb8a8fea8dccbaafacdf9249105920988145d352))
* **app:** remove unused i18n copy keys and dead extract patterns ([#61941](https://github.com/okou-ai/okou/issues/61941)) ([f321d6d](https://github.com/okou-ai/okou/commit/f321d6d0c9107e938223af5b228f4f68809c2922))
* **app:** remove unused signal client options and connector lookups ([#61932](https://github.com/okou-ai/okou/issues/61932)) ([bd5d404](https://github.com/okou-ai/okou/commit/bd5d4041cfb41581a8c5093e5811619c0e5458cd))
* **app:** remove unused view component variants and dead props ([#61935](https://github.com/okou-ai/okou/issues/61935)) ([d1fc249](https://github.com/okou-ai/okou/commit/d1fc24909c1ffe1c4073e844c4ffb8692a902cd6))
* **app:** remove unused Window.__vitest_index__ declaration from env.ts ([#61954](https://github.com/okou-ai/okou/issues/61954)) ([f93e41d](https://github.com/okou-ai/okou/commit/f93e41dccc8042e8205fa8e9e8ec30d9e1081b33))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.1
    * @okouai/connectors bumped to 3.43.0
    * @okouai/core bumped to 8.1083.0
    * @okouai/ui bumped to 1.42.3

## [1.19.0](https://github.com/okou-ai/okou/compare/app-v1.18.1...app-v1.19.0) (2026-12-31)


### Features

* **app:** show running and unread indicators on workspace chat tabs ([#61907](https://github.com/okou-ai/okou/issues/61907)) ([a6e62c7](https://github.com/okou-ai/okou/commit/a6e62c738e33a7eb25e21145c9375916ce718921))


### Bug Fixes

* **app:** restore device sessions with the panel lifecycle ([#61898](https://github.com/okou-ai/okou/issues/61898)) ([0d51c19](https://github.com/okou-ai/okou/commit/0d51c19aa536679a5e7379c508f72d7b9b39751d))
* **app:** simplify agent sidebar rows and add device actions ([#61883](https://github.com/okou-ai/okou/issues/61883)) ([59c02c8](https://github.com/okou-ai/okou/commit/59c02c8740533dec1e01f8799709c3ff73e9fcc4))


### Refactoring

* remove retired api routes and obsolete assertions ([#61902](https://github.com/okou-ai/okou/issues/61902)) ([e982ab9](https://github.com/okou-ai/okou/commit/e982ab914e227fa29834893482de63451a985723))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.0
    * @okouai/core bumped to 8.1082.0
    * @okouai/ui bumped to 1.42.2

## [1.18.1](https://github.com/okou-ai/okou/compare/app-v1.18.0...app-v1.18.1) (2026-12-31)


### Bug Fixes

* **app:** keep panel tabs stable when opening and switching resources ([#61882](https://github.com/okou-ai/okou/issues/61882)) ([de777cf](https://github.com/okou-ai/okou/commit/de777cfae1e38482b0d4f675dcc43345498decb4))

## [1.18.0](https://github.com/okou-ai/okou/compare/app-v1.17.0...app-v1.18.0) (2026-12-31)


### Features

* connect personal grok accounts with oauth device code behind a feature switch ([#61793](https://github.com/okou-ai/okou/issues/61793)) ([58d06c4](https://github.com/okou-ai/okou/commit/58d06c4930808b5e17f67f1f769a9d280c829b93))


### Bug Fixes

* **app:** explain why devices may stay offline for a few minutes during updates ([#61878](https://github.com/okou-ai/okou/issues/61878)) ([8bd2f97](https://github.com/okou-ai/okou/commit/8bd2f970e8e0e82dddf6038007c293e495154136))
* clarify chat approval status and connector permissions across clients ([#61871](https://github.com/okou-ai/okou/issues/61871)) ([f60ccbf](https://github.com/okou-ai/okou/commit/f60ccbf1090771d357804a9c5a07c4094693f65c))
* open chat links without retired approval routing rules ([#61873](https://github.com/okou-ai/okou/issues/61873)) ([3448363](https://github.com/okou-ai/okou/commit/344836325344fd9a236d563e6ef10ffb3f6d373c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.3.0
    * @okouai/core bumped to 8.1081.0
    * @okouai/ui bumped to 1.42.1

## [1.17.0](https://github.com/okou-ai/okou/compare/app-v1.16.0...app-v1.17.0) (2026-12-31)


### Features

* **app:** switch and close workspace panel tabs from the keyboard ([#61868](https://github.com/okou-ai/okou/issues/61868)) ([54afea4](https://github.com/okou-ai/okou/commit/54afea4f5398a7f35a99af28325817d58df0cba0))
* **app:** unify every settings page on one layout ([#61722](https://github.com/okou-ai/okou/issues/61722)) ([966e1ef](https://github.com/okou-ai/okou/commit/966e1ef9ef7f4a279ad30e3428d570f4b582adb5))
* review batch drive uploads in a chat card ([#61759](https://github.com/okou-ai/okou/issues/61759)) ([ab2eb95](https://github.com/okou-ai/okou/commit/ab2eb958d5c7852b996990d5468f13384c4910d2))


### Bug Fixes

* **app:** keep streaming voice recordings past the wav limit ([#61857](https://github.com/okou-ai/okou/issues/61857)) ([2b8a33e](https://github.com/okou-ai/okou/commit/2b8a33ea137bb1548a7404be4e49dc9b961b6a2f))
* **app:** open the workspace device switcher on the first click ([#61866](https://github.com/okou-ai/okou/issues/61866)) ([34ec097](https://github.com/okou-ai/okou/commit/34ec097a446ec92c7e1c534d4cd5f4df50150259))
* **app:** show device access and controls on local agent mentions ([#61815](https://github.com/okou-ai/okou/issues/61815)) ([ff9d980](https://github.com/okou-ai/okou/commit/ff9d980232942511d5a6c7ddc85cb77d98d38bd3))
* **chat:** keep action links in new windows and route approvals through the server ([#61813](https://github.com/okou-ai/okou/issues/61813)) ([c150b77](https://github.com/okou-ai/okou/commit/c150b773ec8ee170b1e045b05048939ccdc2b4fe))


### Refactoring

* identify local agent sessions by device and name ([#61851](https://github.com/okou-ai/okou/issues/61851)) ([8c8c797](https://github.com/okou-ai/okou/commit/8c8c79759c0b9751524ccfa8c491043885cce801))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.2.0
    * @okouai/core bumped to 8.1080.0
    * @okouai/ui bumped to 1.42.0

## [1.16.0](https://github.com/okou-ai/okou/compare/app-v1.15.1...app-v1.16.0) (2026-12-31)


### Features

* **app:** move the right panel tabs into a row on top ([#61825](https://github.com/okou-ai/okou/issues/61825)) ([ae44c54](https://github.com/okou-ai/okou/commit/ae44c5400b21ed3d3ca3e33c99028ff4f7df0be9))
* **app:** start and resume local agent sessions from the sidebar ([#61791](https://github.com/okou-ai/okou/issues/61791)) ([58d7386](https://github.com/okou-ai/okou/commit/58d73865c084e5ea763a3bcd76b60dc4d065f595))
* review google workspace actions missing from official mcp tools ([#61810](https://github.com/okou-ai/okou/issues/61810)) ([4ab3a19](https://github.com/okou-ai/okou/commit/4ab3a19c0f374afcddc3c5a9f2825731c662e4ac))


### Bug Fixes

* **app:** align device dashboard rows with the workspace header ([#61804](https://github.com/okou-ai/okou/issues/61804)) ([01dcaaa](https://github.com/okou-ai/okou/commit/01dcaaa1126c21d069ec8a6d607c7b068862697f))
* **app:** keep device dashboard terminals readable at the cursor ([#61805](https://github.com/okou-ai/okou/issues/61805)) ([1ebc158](https://github.com/okou-ai/okou/commit/1ebc1583a1651ac801362459b4fc568d080d6e2f))
* **app:** keep workspace tabs stable across page and chat switches ([#61782](https://github.com/okou-ai/okou/issues/61782)) ([0a3e998](https://github.com/okou-ai/okou/commit/0a3e9983d6156e3b093934ccd7cbd4b1586654ed))
* **app:** preserve panel tab undo and chat header tooltips ([#61756](https://github.com/okou-ai/okou/issues/61756)) ([56b0156](https://github.com/okou-ai/okou/commit/56b01568567d4f917d823e2fabda96173f64dbc6))
* **chat:** release voice composers on optimistic send ([#61794](https://github.com/okou-ai/okou/issues/61794)) ([d5ba074](https://github.com/okou-ai/okou/commit/d5ba074da61fe194733ec433ead7094b24999168))
* close the retired device approval path and remove stale approval clients ([#61795](https://github.com/okou-ai/okou/issues/61795)) ([32ca78b](https://github.com/okou-ai/okou/commit/32ca78b87265bb639538d14666381d52c758339c))
* scope platform actions and drafts to their owners ([#61144](https://github.com/okou-ai/okou/issues/61144)) ([6be973c](https://github.com/okou-ai/okou/commit/6be973c1bdbe56b74e27cf7cc641fb96a720b00b))


### Refactoring

* retire the built-in connector sync feature switch ([#61811](https://github.com/okou-ai/okou/issues/61811)) ([8d694bb](https://github.com/okou-ai/okou/commit/8d694bb63d65a36580516d3064a6f910cebabd1d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.1.0
    * @okouai/core bumped to 8.1079.2
    * @okouai/ui bumped to 1.41.0

## [1.15.1](https://github.com/okou-ai/okou/compare/app-v1.15.0...app-v1.15.1) (2026-12-31)


### Bug Fixes

* **app:** let members return to chat throughout connector setup ([#61712](https://github.com/okou-ai/okou/issues/61712)) ([f63154f](https://github.com/okou-ai/okou/commit/f63154fd688ac8b25d1cd0fc21ad8376e890b521))
* **app:** reveal linked chats in the sidebar ([#61788](https://github.com/okou-ai/okou/issues/61788)) ([c93d17a](https://github.com/okou-ai/okou/commit/c93d17a7337ddc8f1a714b020bf578fb428830a9))


### Refactoring

* retire the personal device sync feature switch ([#61796](https://github.com/okou-ai/okou/issues/61796)) ([96ea30a](https://github.com/okou-ai/okou/commit/96ea30ad8e96457e3e8025944427d1cb6e56209b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.0.0
    * @okouai/core bumped to 8.1079.1
    * @okouai/ui bumped to 1.40.18

## [1.15.0](https://github.com/okou-ai/okou/compare/app-v1.14.1...app-v1.15.0) (2026-12-31)


### Features

* enable built-in connector sync and notify members after account changes ([#61773](https://github.com/okou-ai/okou/issues/61773)) ([4c656a0](https://github.com/okou-ai/okou/commit/4c656a025a90e96cf08668c6613b54f8d2992a07))


### Bug Fixes

* **app:** apply image preview preferences when opening chat images ([#61770](https://github.com/okou-ai/okou/issues/61770)) ([6ee250a](https://github.com/okou-ai/okou/commit/6ee250a54cb22416f8d178a61dfd08346f2f8af5))
* **app:** keep feishu and lark bot settings in workspace channels ([#61780](https://github.com/okou-ai/okou/issues/61780)) ([b7f8318](https://github.com/okou-ai/okou/commit/b7f83188894fea7fc4e7622933968359551a345a))
* **app:** keep sidebar tab labels whole at the default width ([#61784](https://github.com/okou-ai/okou/issues/61784)) ([18e747d](https://github.com/okou-ai/okou/commit/18e747d97ffbd2512500baa9d5016a0aad392663))
* show verified approval scope and decision receipts across chat clients ([#61772](https://github.com/okou-ai/okou/issues/61772)) ([42acb04](https://github.com/okou-ai/okou/commit/42acb0434cc15fb177bab3254b8b29422fae1859))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.2
    * @okouai/core bumped to 8.1079.0
    * @okouai/ui bumped to 1.40.17

## [1.14.1](https://github.com/okou-ai/okou/compare/app-v1.14.0...app-v1.14.1) (2026-12-31)


### Bug Fixes

* **app:** keep web approval cards stable as email reviews load ([#61774](https://github.com/okou-ai/okou/issues/61774)) ([87df6fc](https://github.com/okou-ai/okou/commit/87df6fc7ed4715b40648863891bb1023339e9a27))
* **app:** show device approval receipts in chat ([#61778](https://github.com/okou-ai/okou/issues/61778)) ([271e10a](https://github.com/okou-ai/okou/commit/271e10a7812f7356e465b99f05c67073eb091037))
* keep personal artifact favorite reads on the local directory ([#61766](https://github.com/okou-ai/okou/issues/61766)) ([210d564](https://github.com/okou-ai/okou/commit/210d56460e30b8c7d164a9f87f7c4b46338ff53b))


### Refactoring

* **chat:** roll out media galleries and retire the feature switch ([#61182](https://github.com/okou-ai/okou/issues/61182)) ([35b4f98](https://github.com/okou-ai/okou/commit/35b4f98260e577dc490ff593c7a21dd7583213aa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.1
    * @okouai/core bumped to 8.1078.1
    * @okouai/ui bumped to 1.40.16

## [1.14.0](https://github.com/okou-ai/okou/compare/app-v1.13.0...app-v1.14.0) (2026-12-31)


### Features

* **api:** proxy permitted http requests for connected accounts ([#61501](https://github.com/okou-ai/okou/issues/61501)) ([ed81a9a](https://github.com/okou-ai/okou/commit/ed81a9a46334fc77d0dee144196ad43b22612957))


### Bug Fixes

* **app:** keep home offers and rewards below workspace tabs ([#61758](https://github.com/okou-ai/okou/issues/61758)) ([b2bccc4](https://github.com/okou-ai/okou/commit/b2bccc484f3f590742c871dd43082cd7ad4e944e))
* **app:** preserve workspace edits and synchronize actions across views ([#61737](https://github.com/okou-ai/okou/issues/61737)) ([eabce83](https://github.com/okou-ai/okou/commit/eabce832b0911884441e2344ac1b2a56e6b241ab))
* **app:** show the model icon only once in chat replies ([#61765](https://github.com/okou-ai/okou/issues/61765)) ([d4099bd](https://github.com/okou-ai/okou/commit/d4099bdbfe0ce1527b965420d152dbc644edabd1))
* **app:** switch main workspace tabs with command-shift-brackets ([#61762](https://github.com/okou-ai/okou/issues/61762)) ([a5ef9ec](https://github.com/okou-ai/okou/commit/a5ef9ec9b0cc92fb4234346d90a1b310a5d7cc76))


### Refactoring

* retire legacy approval flows in favor of chat actions ([#61628](https://github.com/okou-ai/okou/issues/61628)) ([482cb96](https://github.com/okou-ai/okou/commit/482cb967bcc5e6df3d4bd22bfeffc509d0551153))
* use the existing iroh agent stream for session discovery ([#61761](https://github.com/okou-ai/okou/issues/61761)) ([095cc82](https://github.com/okou-ai/okou/commit/095cc8285d8d01d916e69d12e47948bd16c04568))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.0
    * @okouai/connectors bumped to 3.42.0
    * @okouai/core bumped to 8.1078.0
    * @okouai/ui bumped to 1.40.15

## [1.13.0](https://github.com/okou-ai/okou/compare/app-v1.12.1...app-v1.13.0) (2026-12-31)


### Features

* enable personal device sync and rank shared computers alongside owned devices ([#61764](https://github.com/okou-ai/okou/issues/61764)) ([169b5c6](https://github.com/okou-ai/okou/commit/169b5c62b75c13fdaa2acea934c7587154af1e2c))


### Bug Fixes

* **desktop:** close the active main tab with command-w ([#61760](https://github.com/okou-ai/okou/issues/61760)) ([8b6c3d5](https://github.com/okou-ai/okou/commit/8b6c3d55f8dc52005d1cc393afd3011a0e8afbc4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1077.0
    * @okouai/ui bumped to 1.40.14

## [1.12.1](https://github.com/okou-ai/okou/compare/app-v1.12.0...app-v1.12.1) (2026-12-31)


### Bug Fixes

* **app:** recover web push registration on token expiry and stop on sign-out ([#61749](https://github.com/okou-ai/okou/issues/61749)) ([5857b1c](https://github.com/okou-ai/okou/commit/5857b1c8c8fffd739511af9745cebd73a6a74f7f))

## [1.12.0](https://github.com/okou-ai/okou/compare/app-v1.11.0...app-v1.12.0) (2026-12-31)


### Features

* gate google calendar and contacts agent access on official mcp ([#61735](https://github.com/okou-ai/okou/issues/61735)) ([8aeabe1](https://github.com/okou-ai/okou/commit/8aeabe122e82aa32ebbd5dc917229cc155d0ba63))


### Bug Fixes

* **app:** handle interrupted artifact checkpoint writes ([#61744](https://github.com/okou-ai/okou/issues/61744)) ([726ecd0](https://github.com/okou-ai/okou/commit/726ecd0ca23a92c7c0572040c32a04458db556e4))
* **app:** recover connector sync after interrupted storage ([#61741](https://github.com/okou-ai/okou/issues/61741)) ([ba50650](https://github.com/okou-ai/okou/commit/ba50650baefc7002015960cd50554607c9e9c90e))
* **desktop:** keep mac window controls in place during reload ([#61742](https://github.com/okou-ai/okou/issues/61742)) ([4686186](https://github.com/okou-ai/okou/commit/46861861e826a160af404c99077892d565419985))
* **platform:** filter injected iabjs errors from sentry ([#61748](https://github.com/okou-ai/okou/issues/61748)) ([08190c0](https://github.com/okou-ai/okou/commit/08190c0a9b9cf2a0de75df86e1512253823f6a8d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.137.0
    * @okouai/connectors bumped to 3.41.0
    * @okouai/core bumped to 8.1076.0
    * @okouai/ui bumped to 1.40.13

## [1.11.0](https://github.com/okou-ai/okou/compare/app-v1.10.0...app-v1.11.0) (2026-12-31)


### Features

* **app:** add workspace tabs for home, projects and chats ([#61725](https://github.com/okou-ai/okou/issues/61725)) ([fa50ae6](https://github.com/okou-ai/okou/commit/fa50ae69a72ea7d41465f786b1446cf6783316b8))
* **app:** unify device tools in one workspace panel ([#61715](https://github.com/okou-ai/okou/issues/61715)) ([7947dc8](https://github.com/okou-ai/okou/commit/7947dc88a045aa86c0a91d5d1b322aa9cd8b72ad))
* sync artifact favorites per workspace member across clients ([#61671](https://github.com/okou-ai/okou/issues/61671)) ([45be131](https://github.com/okou-ai/okou/commit/45be1318d1806d53b12d9dc61618cd4080b5f9b6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.136.0
    * @okouai/core bumped to 8.1075.0
    * @okouai/ui bumped to 1.40.12

## [1.10.0](https://github.com/okou-ai/okou/compare/app-v1.9.0...app-v1.10.0) (2026-12-31)


### Features

* **app:** keep workspace panels in a vertical tab list ([#61700](https://github.com/okou-ai/okou/issues/61700)) ([13cc253](https://github.com/okou-ai/okou/commit/13cc25374c7c433dd78f488f4a7ead3963d97444))
* **app:** show live local agent sessions in the workspace sidebar ([#61698](https://github.com/okou-ai/okou/issues/61698)) ([add1344](https://github.com/okou-ai/okou/commit/add13443c75efa5810d1e5f532dbb950e46d99f2))
* attribute new signups to the first authorized mcp client ([#61720](https://github.com/okou-ai/okou/issues/61720)) ([89088d2](https://github.com/okou-ai/okou/commit/89088d2074385d83f79a442f6d1effafc1654925))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.135.0
    * @okouai/core bumped to 8.1074.1
    * @okouai/ui bumped to 1.40.11

## [1.9.0](https://github.com/okou-ai/okou/compare/app-v1.8.0...app-v1.9.0) (2026-12-31)


### Features

* **app:** enable the campaign category in create by default ([#61719](https://github.com/okou-ai/okou/issues/61719)) ([0170896](https://github.com/okou-ai/okou/commit/0170896273a2615a03731757da2aefe902f86a82))
* rank local artifact mentions by chat, project and recent edits ([#61708](https://github.com/okou-ai/okou/issues/61708)) ([3ad9622](https://github.com/okou-ai/okou/commit/3ad96220b33e4d2f3808f65b5607941ecc7f6606))


### Bug Fixes

* **app:** align the chat and panel headers ([#61711](https://github.com/okou-ai/okou/issues/61711)) ([2753340](https://github.com/okou-ai/okou/commit/27533402e4aed99330d34a185be331c595fba152))
* **app:** open skill details in the workspace panel ([#61702](https://github.com/okou-ai/okou/issues/61702)) ([0c06e3c](https://github.com/okou-ai/okou/commit/0c06e3c2ff30637ea74018d4ca5bedc37038f7aa))
* **app:** show skills and channels inside settings ([#61689](https://github.com/okou-ai/okou/issues/61689)) ([06b6701](https://github.com/okou-ai/okou/commit/06b670122def21698d36dc99a87e0aa28842befe))
* **app:** wait for pending ably attachments before detaching run output ([#61701](https://github.com/okou-ai/okou/issues/61701)) ([15ee325](https://github.com/okou-ai/okou/commit/15ee325d8a754cf15ceb0d3d16d739bd371f6610))


### Refactoring

* join personal device checkpoints with live access across clients ([#61655](https://github.com/okou-ai/okou/issues/61655)) ([d7aca89](https://github.com/okou-ai/okou/commit/d7aca89889e1e930afed6d9643517201852e736a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.134.1
    * @okouai/core bumped to 8.1074.0
    * @okouai/ui bumped to 1.40.10

## [1.8.0](https://github.com/okou-ai/okou/compare/app-v1.7.0...app-v1.8.0) (2026-12-31)


### Features

* **app:** select adjacent items in the active workspace sidebar ([#61675](https://github.com/okou-ai/okou/issues/61675)) ([66e0a46](https://github.com/okou-ai/okou/commit/66e0a460888044e4fcc4a1aa51422101bb0a1f85))
* **app:** switch workspace panel tabs with keyboard shortcuts ([#61680](https://github.com/okou-ai/okou/issues/61680)) ([70187cc](https://github.com/okou-ai/okou/commit/70187cc7f1a9f9edd8cbfef886acc67058e1a584))
* group approval details and submit approvals inline across clients ([#61666](https://github.com/okou-ai/okou/issues/61666)) ([eded9de](https://github.com/okou-ai/okou/commit/eded9de5d29251b107090e995306eaff4792d149))


### Bug Fixes

* **app:** avoid cross-tab delays when re-enabling image generation ([#61661](https://github.com/okou-ai/okou/issues/61661)) ([e7e7391](https://github.com/okou-ai/okou/commit/e7e7391fdf74bbe77e8a21e54aa1235ede1892c3))
* **app:** balance the space on both sides of an open sidebar tab ([#61664](https://github.com/okou-ai/okou/issues/61664)) ([f5d2294](https://github.com/okou-ai/okou/commit/f5d229455950fd0c15b450ad39f4ed60048c8c49))
* **app:** cancel pending browser reads on viewer shutdown ([#61650](https://github.com/okou-ai/okou/issues/61650)) ([0c01ab5](https://github.com/okou-ai/okou/commit/0c01ab552981cfac0b81dc56f87fcea1715fbe10))
* **app:** handle microphone permission denials without error reports ([#61699](https://github.com/okou-ai/okou/issues/61699)) ([fe1da08](https://github.com/okou-ai/okou/commit/fe1da08c41cf3bbacb60fd560578f1482e5c0871))
* **app:** keep panel tabs clickable in the mac window ([#61658](https://github.com/okou-ai/okou/issues/61658)) ([5bb766a](https://github.com/okou-ai/okou/commit/5bb766a31b4847513e66ca5b5ce5ba0cd1f74f07))
* **app:** keep the right panel open when a new chat starts ([#61678](https://github.com/okou-ai/okou/issues/61678)) ([b6449f9](https://github.com/okou-ai/okou/commit/b6449f91ba2e2e01acd31899913fe7b1609070dc))
* **app:** keep the workspace sidebar toggle in place as the sidebar folds ([#61663](https://github.com/okou-ai/okou/issues/61663)) ([ba1ebf5](https://github.com/okou-ai/okou/commit/ba1ebf55bbae4312af98418a28f25ffb4dfb40e7))
* **app:** open artifact images in the dialog from the first frame ([#61659](https://github.com/okou-ai/okou/issues/61659)) ([e190f68](https://github.com/okou-ai/okou/commit/e190f6841bc44a840a1d309550261503e96d5b15))
* **app:** pause live run diagnostics quietly on streaming timeouts ([#61649](https://github.com/okou-ai/okou/issues/61649)) ([bd551c5](https://github.com/okou-ai/okou/commit/bd551c588bffd14f867e0a96ff885d41ca3d157c))
* **cli:** put slide design guidance in presentation help ([#61444](https://github.com/okou-ai/okou/issues/61444)) ([6cd91e9](https://github.com/okou-ai/okou/commit/6cd91e99346fce461a03d4d61609c72142ce6ad8))
* **ui:** dismiss menus and popovers on mac title bar clicks ([#61665](https://github.com/okou-ai/okou/issues/61665)) ([ad3c613](https://github.com/okou-ai/okou/commit/ad3c613e4fb594ff78a43e912b6eaef2083f1a52))


### Refactoring

* **app:** require registered actions for global shortcuts ([#61697](https://github.com/okou-ai/okou/issues/61697)) ([6f8c8b4](https://github.com/okou-ai/okou/commit/6f8c8b41fa612df692b39971c17c400fc53355a8))
* unify the google rollout for gmail, drive and slides ([#61150](https://github.com/okou-ai/okou/issues/61150)) ([9eb6acb](https://github.com/okou-ai/okou/commit/9eb6acbb4c9427d21adfff0459774e1763c38a42))
* use the personal artifact directory on all clients ([#61629](https://github.com/okou-ai/okou/issues/61629)) ([9d49d67](https://github.com/okou-ai/okou/commit/9d49d67de77a5aa1ce5fc9dc359b849b55c46572))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.134.0
    * @okouai/core bumped to 8.1073.0
    * @okouai/ui bumped to 1.40.9

## [1.7.0](https://github.com/okou-ai/okou/compare/app-v1.6.0...app-v1.7.0) (2026-12-31)


### Features

* **image:** enable qwen image 3.5 for everyone ([#61642](https://github.com/okou-ai/okou/issues/61642)) ([3a70d67](https://github.com/okou-ai/okou/commit/3a70d678babacf32961d29732671a8842d21bc4b))
* sync built-in connector accounts and permissions from member event streams ([#61589](https://github.com/okou-ai/okou/issues/61589)) ([25308cb](https://github.com/okou-ai/okou/commit/25308cbed82a46608e0c0706d9b74cd867c3f120))
* sync personal remote devices across web, ios and android ([#61588](https://github.com/okou-ai/okou/issues/61588)) ([ae3fb69](https://github.com/okou-ai/okou/commit/ae3fb69504b780083d6b20b0b43502ddaf4e7ebe))


### Bug Fixes

* **app:** make panel tabs respond to edge clicks and rapid switches ([#61654](https://github.com/okou-ai/okou/issues/61654)) ([c33d445](https://github.com/okou-ai/okou/commit/c33d44520416e90ec0f52b7eb5933d3210047f09))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.133.0
    * @okouai/connectors bumped to 3.40.1
    * @okouai/core bumped to 8.1072.0
    * @okouai/ui bumped to 1.40.8

## [1.6.0](https://github.com/okou-ai/okou/compare/app-v1.5.1...app-v1.6.0) (2026-12-31)


### Features

* **app:** split the workspace sidebar into its own sheet ([#61591](https://github.com/okou-ai/okou/issues/61591)) ([d65e220](https://github.com/okou-ai/okou/commit/d65e220f694b74f9e5644cbcc57b1e423e5295f4))


### Bug Fixes

* **app:** show model icons in the existing chat reply avatar ([#61586](https://github.com/okou-ai/okou/issues/61586)) ([bf1a7d1](https://github.com/okou-ai/okou/commit/bf1a7d17bfce4133424288caaf6b3927a48c22a4))
* **i18n:** clarify gmail attachment access and chat recovery actions ([#61626](https://github.com/okou-ai/okou/issues/61626)) ([b2e336f](https://github.com/okou-ai/okou/commit/b2e336f44946f859a1eb193cd8e4f6d30f829a6e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.132.1
    * @okouai/core bumped to 8.1071.1
    * @okouai/ui bumped to 1.40.7

## [1.5.1](https://github.com/okou-ai/okou/compare/app-v1.5.0...app-v1.5.1) (2026-12-31)


### Bug Fixes

* **app:** show computer sharing status in the workspace sidebar menu ([#61583](https://github.com/okou-ai/okou/issues/61583)) ([9464189](https://github.com/okou-ai/okou/commit/94641895604f509955a29e716fd5f8cde67bf307))
* **app:** use the standard new chat header for forwards ([#61582](https://github.com/okou-ai/okou/issues/61582)) ([b76662f](https://github.com/okou-ai/okou/commit/b76662f069a080e01ee09b49ee7a50f0745f72a4))

## [1.5.0](https://github.com/okou-ai/okou/compare/app-v1.4.0...app-v1.5.0) (2026-12-30)


### Features

* **app:** give workspace views independent lifetimes and add panel tabs ([#61556](https://github.com/okou-ai/okou/issues/61556)) ([c362b58](https://github.com/okou-ai/okou/commit/c362b586dcafc203510135f2e9a5c982329a5d3b))
* sync personal artifact lists across web, ios and android ([#61505](https://github.com/okou-ai/okou/issues/61505)) ([83eb526](https://github.com/okou-ai/okou/commit/83eb5260fae09f5cf79828e34debcd25bca24fa0))
* unify chat approval requests across clients ([#61503](https://github.com/okou-ai/okou/issues/61503)) ([f296456](https://github.com/okou-ai/okou/commit/f296456cdace080f9b03033093639b647bd74c79))
* use skill commands in agent instructions and clients with new web links ([#61540](https://github.com/okou-ai/okou/issues/61540)) ([304c674](https://github.com/okou-ai/okou/commit/304c674374192f4d1949373a20f61ddf94785276))


### Bug Fixes

* **app:** align workspace sidebar rows with chat threads and local projects ([#61570](https://github.com/okou-ai/okou/issues/61570)) ([1a59588](https://github.com/okou-ai/okou/commit/1a59588bd7c634b8437edebea07e5f9cc35da0c0))
* **app:** keep mac window controls stable as the sidebar folds ([#61559](https://github.com/okou-ai/okou/issues/61559)) ([1dc724e](https://github.com/okou-ai/okou/commit/1dc724efb1cc0fd8beda8676eb15ce1f2bed692b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.132.0
    * @okouai/core bumped to 8.1071.0
    * @okouai/ui bumped to 1.40.6

## [1.4.0](https://github.com/okou-ai/okou/compare/app-v1.3.0...app-v1.4.0) (2026-12-30)


### Features

* **app:** add image preview mode to chat settings ([#61527](https://github.com/okou-ai/okou/issues/61527)) ([0f33d3f](https://github.com/okou-ai/okou/commit/0f33d3f383256bf678fffe106473a475801c11db))


### Bug Fixes

* **app:** keep sidebar directory headings stable when updates appear ([#61542](https://github.com/okou-ai/okou/issues/61542)) ([de2d9d1](https://github.com/okou-ai/okou/commit/de2d9d10161f61c23c7f3e3b21fe5dcc6a5c8917))
* **app:** keep the for you header readable over cover artwork ([#61554](https://github.com/okou-ai/okou/issues/61554)) ([15eb8a5](https://github.com/okou-ai/okou/commit/15eb8a524d684f28ed5a87bf5b54e26d3c353b65))
* **app:** restore workspace sidebar switch animations ([#61544](https://github.com/okou-ai/okou/issues/61544)) ([a57e558](https://github.com/okou-ai/okou/commit/a57e5581f99b3475af38cf29146dc7dcca1ea79e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1070.1
    * @okouai/ui bumped to 1.40.5

## [1.3.0](https://github.com/okou-ai/okou/compare/app-v1.2.0...app-v1.3.0) (2026-12-30)


### Features

* **app:** save image preview mode in workspace member preferences ([#61510](https://github.com/okou-ai/okou/issues/61510)) ([917753d](https://github.com/okou-ai/okou/commit/917753d828cd5513775680fa40919ec4d49e3e02))
* **app:** switch devices from the workspace dashboard header ([#61515](https://github.com/okou-ai/okou/issues/61515)) ([14dc4c8](https://github.com/okou-ai/okou/commit/14dc4c87399a5a30026231dfe69595a12b830635))
* **browser:** fill multiple single-character inputs from one field ([#61500](https://github.com/okou-ai/okou/issues/61500)) ([ea4bfc6](https://github.com/okou-ai/okou/commit/ea4bfc6bf55d34036bbb80f1aa661384fe062a9f))


### Bug Fixes

* **app:** explain subscription use in model sign-in dialogs ([#61520](https://github.com/okou-ai/okou/issues/61520)) ([bf053ca](https://github.com/okou-ai/okou/commit/bf053caddf75a4a90ea91439b4e8a417e37a7edd))
* **app:** share chat sidebar row spacing across recents and navigation ([#61521](https://github.com/okou-ai/okou/issues/61521)) ([7915d0c](https://github.com/okou-ai/okou/commit/7915d0c3913b0c5872114866565041bf360669d9))
* **desktop:** remove the extra frame and tighten the mac workspace title bar ([#61509](https://github.com/okou-ai/okou/issues/61509)) ([c88e1f4](https://github.com/okou-ai/okou/commit/c88e1f433d5b8fdeb80ca1ce3c0a0f55050b5751))
* **platform:** retire withdrawn run diagnostics through session handoff ([#61479](https://github.com/okou-ai/okou/issues/61479)) ([6c4ed24](https://github.com/okou-ai/okou/commit/6c4ed242f151e7fce9f9304b675a69d212d1b123))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.131.0
    * @okouai/core bumped to 8.1070.0
    * @okouai/ui bumped to 1.40.4

## [1.2.0](https://github.com/okou-ai/okou/compare/app-v1.1.2...app-v1.2.0) (2026-12-30)


### Features

* update selected devices from the workspace sidebar ([#61514](https://github.com/okou-ai/okou/issues/61514)) ([e0636f5](https://github.com/okou-ai/okou/commit/e0636f5e2e21f51c76ec3854d033f2b6f59db97b))


### Bug Fixes

* **app:** make the mac titlebar create buttons transparent at rest ([#61518](https://github.com/okou-ai/okou/issues/61518)) ([d50e985](https://github.com/okou-ai/okou/commit/d50e985bbad311ac4a74d84a8607125424cc2423))
* **app:** match workspace loading skeletons to directory rows ([#61508](https://github.com/okou-ai/okou/issues/61508)) ([c5ef9c1](https://github.com/okou-ai/okou/commit/c5ef9c15e288d9beeb5fa361fef5921d10c7d1b7))
* **app:** preserve spacing around the selected sidebar label ([#61512](https://github.com/okou-ai/okou/issues/61512)) ([67a519e](https://github.com/okou-ai/okou/commit/67a519edb270fe95ad8576b6b668d772f10d49a4))
* **app:** remove footer notices from model sign-in dialogs ([#61513](https://github.com/okou-ai/okou/issues/61513)) ([52fff6c](https://github.com/okou-ai/okou/commit/52fff6c38701aef366ec039409a0209a9c01e4a5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.130.0
    * @okouai/core bumped to 8.1069.0
    * @okouai/ui bumped to 1.40.3

## [1.1.2](https://github.com/okou-ai/okou/compare/app-v1.1.1...app-v1.1.2) (2026-12-30)


### Refactoring

* **app:** redesign mcp consent showcase and mobile-first flow ([#61481](https://github.com/okou-ai/okou/issues/61481)) ([46d0a78](https://github.com/okou-ai/okou/commit/46d0a78b94d86f11ddca4f5011b3a7f50c7bb261))

## [1.1.1](https://github.com/okou-ai/okou/compare/app-v1.1.0...app-v1.1.1) (2026-12-30)


### Bug Fixes

* **app:** align workspace sidebar rows and stabilize section switching ([#61466](https://github.com/okou-ai/okou/issues/61466)) ([649e47d](https://github.com/okou-ai/okou/commit/649e47d933590b8e63e3229ec23c83cefea385ca))
* **app:** keep the me page available across viewport changes ([#61498](https://github.com/okou-ai/okou/issues/61498)) ([3f60078](https://github.com/okou-ai/okou/commit/3f60078953431d81c78ee51c6b1587c1a01d1124))
* **platform:** classify failures while opening live run diagnostics ([#61413](https://github.com/okou-ai/okou/issues/61413)) ([244242b](https://github.com/okou-ai/okou/commit/244242b834c937f133a4f908bf728e09a658b8f4))


### Refactoring

* **app:** remove redundant settle calls from platform failure paths ([#61496](https://github.com/okou-ai/okou/issues/61496)) ([4ef3c18](https://github.com/okou-ai/okou/commit/4ef3c1846b6daa79f071c75a7a8eec75c7782a41))
* retire nine fully rolled out feature switches ([#61433](https://github.com/okou-ai/okou/issues/61433)) ([7fbaef3](https://github.com/okou-ai/okou/commit/7fbaef3009b8f13a1f52335e321a19936b413709))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1068.1
    * @okouai/ui bumped to 1.40.2

## [1.1.0](https://github.com/okou-ai/okou/compare/app-v1.0.0...app-v1.1.0) (2026-12-30)


### Features

* **app:** reuse workspace directories across desktop and mobile ([#61453](https://github.com/okou-ai/okou/issues/61453)) ([274f9f6](https://github.com/okou-ai/okou/commit/274f9f6eaa4078386b3937d987cfd4b353ca5e3b))
* **image:** replace qwen image 3 with qwen image 3.5 on fal ([#61445](https://github.com/okou-ai/okou/issues/61445)) ([450bdcc](https://github.com/okou-ai/okou/commit/450bdccfc660841f4a4b2be0884b4c9047a9ef7e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.129.0
    * @okouai/core bumped to 8.1068.0
    * @okouai/ui bumped to 1.40.1

## [1.0.0](https://github.com/okou-ai/okou/compare/app-v0.1399.0...app-v1.0.0) (2026-12-30)


### ⚠ BREAKING CHANGES

* **app:** replace the local Git panel and its git-prefixed query fields with the connection-scoped project route.

### Features

* **app:** bring connector, device and artifact actions to the workspace sidebar ([#61447](https://github.com/okou-ai/okou/issues/61447)) ([1a80c64](https://github.com/okou-ai/okou/commit/1a80c64d24b9dbcc45365368967682dd411221cd))
* **app:** customize keyboard shortcuts by installed desktop platform ([#61462](https://github.com/okou-ai/okou/issues/61462)) ([996c324](https://github.com/okou-ai/okou/commit/996c32476607f306c38cd0ac1267b3c997c6cb7f))
* **app:** gate the client rename from workflows to skills ([#61451](https://github.com/okou-ai/okou/issues/61451)) ([8e36cb0](https://github.com/okou-ai/okou/commit/8e36cb04f6dd1d7f5770033d13fc060f240cae02))
* **app:** show client-specific examples alongside mcp consent ([#61426](https://github.com/okou-ai/okou/issues/61426)) ([1568725](https://github.com/okou-ai/okou/commit/156872549d7e14c58472172e3fa5fb88bf5c8670))
* **app:** unify local project review with the device panel ([#61459](https://github.com/okou-ai/okou/issues/61459)) ([c7cff2e](https://github.com/okou-ai/okou/commit/c7cff2e14e69d90a31915d5dd0bc609cbfc3c62b))
* **platform:** toggle right panel pinning with a keyboard shortcut ([#61434](https://github.com/okou-ai/okou/issues/61434)) ([44f5b20](https://github.com/okou-ai/okou/commit/44f5b205494907d1bdbbe39ecbb66989628e9f5b))


### Bug Fixes

* **app:** restore sidebar switch feedback and use the arrow cursor on threads ([#61465](https://github.com/okou-ai/okou/issues/61465)) ([0db9b1f](https://github.com/okou-ai/okou/commit/0db9b1f112249653caaeea26ef36440de407f38f))
* **desktop:** check for updates every 24 hours and place the reminder beside usage ([#61477](https://github.com/okou-ai/okou/issues/61477)) ([b3006eb](https://github.com/okou-ai/okou/commit/b3006ebf100138894273fadc8a7d3d452dccbe0f))


### Refactoring

* **app:** read chat event projections synchronously ([#61478](https://github.com/okou-ai/okou/issues/61478)) ([93236d4](https://github.com/okou-ai/okou/commit/93236d4d3456805287c63a63e26fb292fc9ce2c2))


### Performance Improvements

* **app:** isolate composer notice subscriptions ([#61475](https://github.com/okou-ai/okou/issues/61475)) ([9e14166](https://github.com/okou-ai/okou/commit/9e14166f2c841227ccdeb03d5cbb5a3ed32749b6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.128.0
    * @okouai/core bumped to 8.1067.0
    * @okouai/ui bumped to 1.40.0

## [0.1399.0](https://github.com/okou-ai/okou/compare/app-v0.1398.0...app-v0.1399.0) (2026-12-30)


### Features

* **app:** show settings tools in one grouped list ([#61442](https://github.com/okou-ai/okou/issues/61442)) ([6e991f1](https://github.com/okou-ai/okou/commit/6e991f13460dff31e31eb396914c938cd5616961))
* **app:** unify workspace mode and move subscription token usage to alpha ([#61443](https://github.com/okou-ai/okou/issues/61443)) ([c9a7ca8](https://github.com/okou-ai/okou/commit/c9a7ca8580e6506ffe5cd8dad00cc5348a53da5c))
* **core:** release unified home, google postmaster and image preview modes ([#61452](https://github.com/okou-ai/okou/issues/61452)) ([c207f56](https://github.com/okou-ai/okou/commit/c207f56cec0ad52e3b85778f4dedbf6a3311b92d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1066.0
    * @okouai/ui bumped to 1.39.4

## [0.1398.0](https://github.com/okou-ai/okou/compare/app-v0.1397.0...app-v0.1398.0) (2026-12-30)


### Features

* **app:** animate workspace sidebar switches ([#61427](https://github.com/okou-ai/okou/issues/61427)) ([3aaf024](https://github.com/okou-ai/okou/commit/3aaf0241dd19a7eacd8e02ed6fe3ffdccad8c526))
* **app:** keep workspace context on new chat and add desktop and pwa shortcuts ([#61429](https://github.com/okou-ai/okou/issues/61429)) ([a0d1aa8](https://github.com/okou-ai/okou/commit/a0d1aa87a98449d8d0bb690ddf15094633eabd16))
* **desktop:** move Mac window buttons into the workspace sidebar ([#61405](https://github.com/okou-ai/okou/issues/61405)) ([fc5ecf4](https://github.com/okou-ai/okou/commit/fc5ecf4d867f028c4bee40df423401149a553dbe))
* render subscription sign-in with ghostty and release google ai ([#61400](https://github.com/okou-ai/okou/issues/61400)) ([17c4182](https://github.com/okou-ai/okou/commit/17c41824e801514dede69be069af40104d004720))


### Bug Fixes

* **app:** label the quote action on chat images and site cards ([#61436](https://github.com/okou-ai/okou/issues/61436)) ([49c0d34](https://github.com/okou-ai/okou/commit/49c0d34f60a55f5a1fb39652ca92305056cc47b0))
* **app:** stop reporting live run diagnostics peer refusals to sentry ([#61409](https://github.com/okou-ai/okou/issues/61409)) ([80b9990](https://github.com/okou-ai/okou/commit/80b9990b3327a7d2d27bc870560164479847a6c0))
* **app:** use cmd+k or ctrl+k for search in the workspace sidebar ([#61423](https://github.com/okou-ai/okou/issues/61423)) ([c7ceb79](https://github.com/okou-ai/okou/commit/c7ceb79539130570f9fd601417ed3a1989d70c3d))
* **node-tunnel:** correlate live diagnostics dial failures with sandbox relay state ([#61424](https://github.com/okou-ai/okou/issues/61424)) ([0e55aba](https://github.com/okou-ai/okou/commit/0e55aba3b047f9e31cb2ce1580ed63217b378ee9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.127.0
    * @okouai/core bumped to 8.1065.0
    * @okouai/ui bumped to 1.39.3

## [0.1397.0](https://github.com/okou-ai/okou/compare/app-v0.1396.0...app-v0.1397.0) (2026-12-30)


### Features

* **desktop:** surface sign-up and offer local Mac setup during onboarding ([#61394](https://github.com/okou-ai/okou/issues/61394)) ([637016e](https://github.com/okou-ai/okou/commit/637016e149d607402c783319aaa9aefc3a441719))


### Bug Fixes

* **app:** keep workspace directory shortcuts in the unified sidebar ([#61398](https://github.com/okou-ai/okou/issues/61398)) ([37d657d](https://github.com/okou-ai/okou/commit/37d657dc625716157378a765e849d62ecc0b5c87))
* **app:** stop agent directory checks when the connection ends ([#61399](https://github.com/okou-ai/okou/issues/61399)) ([bba5ba0](https://github.com/okou-ai/okou/commit/bba5ba03e31c083802f9ed413fb810bac37061c1))


### Refactoring

* **app:** retire the composer website categories switch ([#61416](https://github.com/okou-ai/okou/issues/61416)) ([574ded2](https://github.com/okou-ai/okou/commit/574ded20f3ac3d8a3f757130265cf0a5475baee2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.126.0
    * @okouai/core bumped to 8.1064.1
    * @okouai/ui bumped to 1.39.2

## [0.1396.0](https://github.com/okou-ai/okou/compare/app-v0.1395.0...app-v0.1396.0) (2026-12-30)


### Features

* **app:** match terminal and agent colors to the workspace theme ([#61370](https://github.com/okou-ai/okou/issues/61370)) ([386347e](https://github.com/okou-ai/okou/commit/386347e71ed13b4d356756d06a4d4a7f540184c1))
* **chat:** roll out voice-only recording to all workspaces ([#61362](https://github.com/okou-ai/okou/issues/61362)) ([8b87128](https://github.com/okou-ai/okou/commit/8b871287671ede5f8df101dd2f99f6115ec00c96))


### Bug Fixes

* **app:** keep the mention menu stable while artifacts load ([#61348](https://github.com/okou-ai/okou/issues/61348)) ([f895900](https://github.com/okou-ai/okou/commit/f895900d87fbf28c5a55603dc6860beec53b42ff))
* **app:** wait for chat creation before saving the latest pin ([#61304](https://github.com/okou-ai/okou/issues/61304)) ([adda814](https://github.com/okou-ai/okou/commit/adda814bae37942cf0c214494d6564b800a90d95))
* **desktop:** retire blocking chat confirmations ([#61343](https://github.com/okou-ai/okou/issues/61343)) ([08fd6d9](https://github.com/okou-ai/okou/commit/08fd6d980d8d08dc37f7f19060cad3b0dfbe3aef))


### Refactoring

* remove imagePanelThumbnails feature switch ([#61385](https://github.com/okou-ai/okou/issues/61385)) ([a350009](https://github.com/okou-ai/okou/commit/a350009a0742b6129ddb9e2dd62e644d2d3d05fe))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1064.0
    * @okouai/ui bumped to 1.39.1

## [0.1395.0](https://github.com/okou-ai/okou/compare/app-v0.1394.1...app-v0.1395.0) (2026-12-30)


### Features

* **app:** add a unified workspace sidebar behind a beta switch ([#61329](https://github.com/okou-ai/okou/issues/61329)) ([f1074a7](https://github.com/okou-ai/okou/commit/f1074a779cdea1725c3dcc11486991e8fcb74a1c))


### Bug Fixes

* explain regional restrictions when linking a codex subscription ([#61340](https://github.com/okou-ai/okou/issues/61340)) ([460ca13](https://github.com/okou-ai/okou/commit/460ca13c2f1818cd9ecee64a7250e463e2715a03))


### Refactoring

* remove presentationTemplatePage feature switch ([#61346](https://github.com/okou-ai/okou/issues/61346)) ([f0b566f](https://github.com/okou-ai/okou/commit/f0b566fb9de2390a55637b63331ab98ea63b38d6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.2
    * @okouai/core bumped to 8.1063.0
    * @okouai/ui bumped to 1.39.0

## [0.1394.1](https://github.com/okou-ai/okou/compare/app-v0.1394.0...app-v0.1394.1) (2026-12-30)


### Bug Fixes

* **app:** open and copy complete links in remote terminals ([#61322](https://github.com/okou-ai/okou/issues/61322)) ([f59d09a](https://github.com/okou-ai/okou/commit/f59d09a031b3737e85631cee644c00dd4a4d0835))
* **app:** retire ticket sign-in and redirect legacy links ([#61295](https://github.com/okou-ai/okou/issues/61295)) ([f74b423](https://github.com/okou-ai/okou/commit/f74b4235a81811434d8c4dfb900fb8f18d51d4ae))
* **desktop:** connect automatically and remove manual offline controls ([#61328](https://github.com/okou-ai/okou/issues/61328)) ([0e36b98](https://github.com/okou-ai/okou/commit/0e36b9890a03a7abe93a5c4a97127800f7edac4b))
* **desktop:** open supported app links on trusted clicks ([#61330](https://github.com/okou-ai/okou/issues/61330)) ([a025d16](https://github.com/okou-ai/okou/commit/a025d16bd2525385a0953c461ac279a85cf4ca69))
* ignore hidden dialogs for chat shortcuts and desktop refresh ([#61324](https://github.com/okou-ai/okou/issues/61324)) ([af64ba9](https://github.com/okou-ai/okou/commit/af64ba911910b12591a141a359e4d9084f3b6285))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.1
    * @okouai/core bumped to 8.1062.2
    * @okouai/ui bumped to 1.38.37

## [0.1394.0](https://github.com/okou-ai/okou/compare/app-v0.1393.0...app-v0.1394.0) (2026-12-30)


### Features

* **app:** remember sidebar recents per workspace member ([#61296](https://github.com/okou-ai/okou/issues/61296)) ([32a7a7e](https://github.com/okou-ai/okou/commit/32a7a7e4f2c0703da55fd4221cda83a4c2f2edd7))


### Bug Fixes

* **app:** unify panel controls and use solarized terminal colors ([#61294](https://github.com/okou-ai/okou/issues/61294)) ([c34f989](https://github.com/okou-ai/okou/commit/c34f9896af5770b9ab5bd89c52469ea851937ae8))


### Refactoring

* consolidate production rollback checks and retire historical migration and test scripts ([#61323](https://github.com/okou-ai/okou/issues/61323)) ([8cf1fd6](https://github.com/okou-ai/okou/commit/8cf1fd6b7bd528b4ee021938ccec5f177520faea))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.0
    * @okouai/core bumped to 8.1062.1
    * @okouai/ui bumped to 1.38.36

## [0.1393.0](https://github.com/okou-ai/okou/compare/app-v0.1392.0...app-v0.1393.0) (2026-12-30)


### Features

* **app:** pin the right panel across chats and pages ([#61257](https://github.com/okou-ai/okou/issues/61257)) ([6f2f393](https://github.com/okou-ai/okou/commit/6f2f393ca3a5b3c8d3236c9d2a660beae381f91e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1062.0
    * @okouai/ui bumped to 1.38.35

## [0.1392.0](https://github.com/okou-ai/okou/compare/app-v0.1391.3...app-v0.1392.0) (2026-12-30)


### Features

* **app:** add ten website templates with motion previews ([#61193](https://github.com/okou-ai/okou/issues/61193)) ([2c7252f](https://github.com/okou-ai/okou/commit/2c7252f8fa8cacb4a66c1900c1d679c78fe2c390))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1061.0
    * @okouai/ui bumped to 1.38.34

## [0.1391.3](https://github.com/okou-ai/okou/compare/app-v0.1391.2...app-v0.1391.3) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.124.0
    * @okouai/core bumped to 8.1060.0
    * @okouai/ui bumped to 1.38.33

## [0.1391.2](https://github.com/okou-ai/okou/compare/app-v0.1391.1...app-v0.1391.2) (2026-12-30)


### Bug Fixes

* **app:** close the mac title bar drag gap at the workspace border ([#61251](https://github.com/okou-ai/okou/issues/61251)) ([a27d55d](https://github.com/okou-ai/okou/commit/a27d55dc79c929e337df139f67cd7e2bac3bad22))

## [0.1391.1](https://github.com/okou-ai/okou/compare/app-v0.1391.0...app-v0.1391.1) (2026-12-29)


### Bug Fixes

* **app:** hide check again when all coding agents are installed ([#61198](https://github.com/okou-ai/okou/issues/61198)) ([d2c0167](https://github.com/okou-ai/okou/commit/d2c0167b63f4d1826d149090df808671d26cf7db))

## [0.1391.0](https://github.com/okou-ai/okou/compare/app-v0.1390.0...app-v0.1391.0) (2026-12-29)


### Features

* **app:** show paired agent sessions above the home composer ([#60981](https://github.com/okou-ai/okou/issues/60981)) ([00c6802](https://github.com/okou-ai/okou/commit/00c6802eb88d2f0ee6152eb3c98d5777a3e38b1d))
* **app:** unify remote device controls in a compact toolbar ([#61139](https://github.com/okou-ai/okou/issues/61139)) ([2b4e7d1](https://github.com/okou-ai/okou/commit/2b4e7d13b8ee3c2ff92b3cc3f77e887fb0d87f99))
* install local coding agents from the computer panel ([#61163](https://github.com/okou-ai/okou/issues/61163)) ([70143cc](https://github.com/okou-ai/okou/commit/70143ccf273a643b39c88bf01798fc6905dc9462))
* order sidebar recents by latest run end ([#61181](https://github.com/okou-ai/okou/issues/61181)) ([2fdb528](https://github.com/okou-ai/okou/commit/2fdb5286c94423eeba848659ef570202288962a9))


### Bug Fixes

* **app:** keep fullscreen computer headers clear of Mac window controls ([#61133](https://github.com/okou-ai/okou/issues/61133)) ([80dc66c](https://github.com/okou-ai/okou/commit/80dc66c26bc9f84e3542382563c459fb2263adc4))
* **app:** keep the right panel toggle aligned across chat headers ([#61188](https://github.com/okou-ai/okou/issues/61188)) ([f05b136](https://github.com/okou-ai/okou/commit/f05b136a6764ea564ebb6f1f891d398ebd5057ab))
* **app:** remove the image counter from the chat preview header ([#61155](https://github.com/okou-ai/okou/issues/61155)) ([8686ebe](https://github.com/okou-ai/okou/commit/8686ebe1e6b29beed0488f299f578bb5d32b0ffe))
* **app:** show the project plus on row hover or its own keyboard focus ([#61175](https://github.com/okou-ai/okou/issues/61175)) ([4634a86](https://github.com/okou-ai/okou/commit/4634a86bd05b2eb4178f9bc0adf6a2159c589615))
* **app:** stop the microphone when voice draft writes fail ([#61154](https://github.com/okou-ai/okou/issues/61154)) ([1eeaf86](https://github.com/okou-ai/okou/commit/1eeaf86c1a548e18b536633b547291c2b013860c))
* **app:** stop voice recording when Mac chat closes or minimizes ([#61131](https://github.com/okou-ai/okou/issues/61131)) ([dc26409](https://github.com/okou-ai/okou/commit/dc264095b38c723121cc03e2e44de141407878d4))
* **app:** treat retired remote desktop sessions as local cancellation ([#60831](https://github.com/okou-ai/okou/issues/60831)) ([f1187d4](https://github.com/okou-ai/okou/commit/f1187d4791def3ebb90651f19c5d9cd73857a148))
* **desktop:** keep mac settings interactions in the chat window ([#61146](https://github.com/okou-ai/okou/issues/61146)) ([0d40205](https://github.com/okou-ai/okou/commit/0d402053e09641e5df09a77a8462cdcc98ea3afa))
* **desktop:** keep replies unread while chat is hidden ([#61117](https://github.com/okou-ai/okou/issues/61117)) ([306dac9](https://github.com/okou-ai/okou/commit/306dac983f130350a6380b42f352766dbef3af45))


### Refactoring

* **desktop:** remove local antigravity subscription sync ([#61137](https://github.com/okou-ai/okou/issues/61137)) ([5ed35a0](https://github.com/okou-ai/okou/commit/5ed35a0917625206619044af3713fc2343612fbc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.123.0
    * @okouai/connectors bumped to 3.40.0
    * @okouai/core bumped to 8.1059.0
    * @okouai/ui bumped to 1.38.32

## [0.1390.0](https://github.com/okou-ai/okou/compare/app-v0.1389.0...app-v0.1390.0) (2026-12-29)


### Features

* **app:** offer okou credits in developer onboarding ([#61097](https://github.com/okou-ai/okou/issues/61097)) ([1a1e2b2](https://github.com/okou-ai/okou/commit/1a1e2b20cbdcdcc579c9a35f596633152792aaf1))
* **app:** toggle the right panel from desktop chat headers ([#61094](https://github.com/okou-ai/okou/issues/61094)) ([da07d7f](https://github.com/okou-ai/okou/commit/da07d7fd0a45b3d19ede669aa3f8bcdc0937c1c4))
* **mcp:** guide new hosts through okou-node login and install ([#61010](https://github.com/okou-ai/okou/issues/61010)) ([9824bba](https://github.com/okou-ai/okou/commit/9824bba0abd3b281dbc08f1642353c1693eb7dab))
* **platform:** strengthen build capability card on home ([#61116](https://github.com/okou-ai/okou/issues/61116)) ([b7c399f](https://github.com/okou-ai/okou/commit/b7c399febecb5040cb3d69f1d206821a4faa9070))


### Bug Fixes

* **app:** cancel phone link, desktop share and handoff timers when finished ([#61101](https://github.com/okou-ai/okou/issues/61101)) ([8c5de5d](https://github.com/okou-ai/okou/commit/8c5de5dd1e45f38492a3248ad80a6dbaac865b9d))
* **app:** group narrow composer settings under the active task ([#60906](https://github.com/okou-ai/okou/issues/60906)) ([3a3e943](https://github.com/okou-ai/okou/commit/3a3e9431eb775e53bd5a5d8e25a75727a860239d))
* **app:** keep reply avatars inside narrow chat panes ([#61096](https://github.com/okou-ai/okou/issues/61096)) ([682ea4e](https://github.com/okou-ai/okou/commit/682ea4e6fc8995b2502ee7a69b06793c7bec9d47))
* **app:** localize built-in template names, descriptions and search ([#61088](https://github.com/okou-ai/okou/issues/61088)) ([e6c3c3e](https://github.com/okou-ai/okou/commit/e6c3c3ef98fd65d937f377f3d9c676b803ce6e95))
* **app:** reflect codex quota resets and available subscription actions in models ([#61118](https://github.com/okou-ai/okou/issues/61118)) ([85ab10f](https://github.com/okou-ai/okou/commit/85ab10fbcf2869a4829e8174d19d185dd698d4aa))
* **app:** scope the copy link shortcut to the active chat ([#61098](https://github.com/okou-ai/okou/issues/61098)) ([f77b600](https://github.com/okou-ai/okou/commit/f77b6008592f950b692b6aea5d66873ef2228e17))
* **app:** skip existing names when suggesting a new agent session name ([#61140](https://github.com/okou-ai/okou/issues/61140)) ([53f7369](https://github.com/okou-ai/okou/commit/53f736987dcf29a54e35387fd06af1caf90822de))
* **app:** skip unknown quests in the get started menu ([#61145](https://github.com/okou-ai/okou/issues/61145)) ([c17ec64](https://github.com/okou-ai/okou/commit/c17ec64c9ef98891e8e29308cc85c5432c0d4961))
* **desktop:** open connector oauth in the default browser ([#61006](https://github.com/okou-ai/okou/issues/61006)) ([9156a00](https://github.com/okou-ai/okou/commit/9156a003ab1d4441936b07dcda431404f64ee3cd))
* **desktop:** show the native mac menu bar in chat ([#61095](https://github.com/okou-ai/okou/issues/61095)) ([a653e90](https://github.com/okou-ai/okou/commit/a653e900919ac7f4dac36ecaaf869270b6f4a8ef))
* **desktop:** switch workspaces and sign out from chat menus ([#61052](https://github.com/okou-ai/okou/issues/61052)) ([ae3f3a7](https://github.com/okou-ai/okou/commit/ae3f3a702f2e3dc6eb631b9b39d07f5282305e3c))
* **platform:** keep automation enable confirmation when reminder dismissal fails ([#61110](https://github.com/okou-ai/okou/issues/61110)) ([7be8a82](https://github.com/okou-ai/okou/commit/7be8a822fec48f21a1ab047bc92c709cf64b0efa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.122.0
    * @okouai/core bumped to 8.1058.0
    * @okouai/ui bumped to 1.38.31

## [0.1389.0](https://github.com/okou-ai/okou/compare/app-v0.1388.0...app-v0.1389.0) (2026-12-29)


### Features

* **app:** remove the built-in tools step from onboarding ([#61003](https://github.com/okou-ai/okou/issues/61003)) ([d485c37](https://github.com/okou-ai/okou/commit/d485c37ec4d0244149cb8ea55ab144f240bf8cb2))


### Bug Fixes

* **app:** allow text selection on mac reading surfaces ([#61087](https://github.com/okou-ai/okou/issues/61087)) ([6a33c98](https://github.com/okou-ai/okou/commit/6a33c98932c22d7f21465bee81c285979c4d25de))
* **app:** dismiss the chat resource list when opening an artifact preview ([#61090](https://github.com/okou-ai/okou/issues/61090)) ([e522786](https://github.com/okou-ai/okou/commit/e522786513c2d75bedfb785fdcfe9ef77cf91ce7))
* open uploaded artifacts in google drive from the download menu ([#61061](https://github.com/okou-ai/okou/issues/61061)) ([b3de2c1](https://github.com/okou-ai/okou/commit/b3de2c1c192bdaa38bdc59ced7f39505cce81c52))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.121.1
    * @okouai/core bumped to 8.1057.1
    * @okouai/ui bumped to 1.38.30

## [0.1388.0](https://github.com/okou-ai/okou/compare/app-v0.1387.0...app-v0.1388.0) (2026-12-29)


### Features

* connect messaging integrations from chat and resume the task ([#60833](https://github.com/okou-ai/okou/issues/60833)) ([80a755c](https://github.com/okou-ai/okou/commit/80a755cb1485bf0af1d502fe17f8865caf23d8fe))
* reward users for creating presentations and websites ([#60896](https://github.com/okou-ai/okou/issues/60896)) ([4cdef8c](https://github.com/okou-ai/okou/commit/4cdef8c8c457116d29a559255b93f6558e7c3105))


### Bug Fixes

* align connector authorization and permission reviews across clients ([#60909](https://github.com/okou-ai/okou/issues/60909)) ([b6abcf7](https://github.com/okou-ai/okou/commit/b6abcf7da3239482d52b58840d1fc6b561c26e36)) [#60754](https://github.com/okou-ai/okou/issues/60754)
* **app:** show a skeleton while the for you letter loads ([#61045](https://github.com/okou-ai/okou/issues/61045)) ([f72f497](https://github.com/okou-ai/okou/commit/f72f49723b8faada313eed149d1521f4af7b5674))


### Refactoring

* **app:** retire the hosted site account switching flag ([#61049](https://github.com/okou-ai/okou/issues/61049)) ([b564605](https://github.com/okou-ai/okou/commit/b564605a173428211bbaba4878acc992b5aa9fb1))
* remove the for you reflection feature switch ([#61004](https://github.com/okou-ai/okou/issues/61004)) ([f15eaaa](https://github.com/okou-ai/okou/commit/f15eaaa1718aa20e40c50f4d8b09c84c1c36ea35))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.121.0
    * @okouai/core bumped to 8.1057.0
    * @okouai/ui bumped to 1.38.29

## [0.1387.0](https://github.com/okou-ai/okou/compare/app-v0.1386.0...app-v0.1387.0) (2026-12-29)


### Features

* **app:** add a resizable recents panel below the chat list ([#60963](https://github.com/okou-ai/okou/issues/60963)) ([07b9f02](https://github.com/okou-ai/okou/commit/07b9f02d0a6277169a6c22b1a3b11ac04c9d6b03))
* **desktop:** show available mac updates in the chat sidebar ([#60999](https://github.com/okou-ai/okou/issues/60999)) ([2122c7a](https://github.com/okou-ai/okou/commit/2122c7af7c2440ec9249050fd0d47a99fd7e9c76))


### Bug Fixes

* **app:** keep chat review cards clear and stable after decisions ([#60898](https://github.com/okou-ai/okou/issues/60898)) ([8cb6bc0](https://github.com/okou-ai/okou/commit/8cb6bc0df885d629ab0b1e169501ccd143f2ec2c))
* **app:** standardize web action icons and enforce shared sizing ([#60993](https://github.com/okou-ai/okou/issues/60993)) ([7668ba7](https://github.com/okou-ai/okou/commit/7668ba76ea46f81df00111c587b80b309db09eac))
* **app:** upgrade template cover previews to 2x single-pass resolution ([#60970](https://github.com/okou-ai/okou/issues/60970)) ([13a38f1](https://github.com/okou-ai/okou/commit/13a38f139feb7a8e5be7e2293d47cee7f53a7609))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1056.0
    * @okouai/ui bumped to 1.38.28

## [0.1386.0](https://github.com/okou-ai/okou/compare/app-v0.1385.0...app-v0.1386.0) (2026-12-29)


### Features

* **app:** follow the composer model in the new chat greeting ([#60964](https://github.com/okou-ai/okou/issues/60964)) ([e62cf60](https://github.com/okou-ai/okou/commit/e62cf6025b927e8eb9d18123cde8727a899d52ef))
* **app:** gate the unified build home behind a lab switch ([#60860](https://github.com/okou-ai/okou/issues/60860)) ([98f3a59](https://github.com/okou-ai/okou/commit/98f3a5957b1aaa74fe2a00a141ee8f5f21de3b53))
* **desktop:** unify mac settings in the chat window ([#60894](https://github.com/okou-ai/okou/issues/60894)) ([d112837](https://github.com/okou-ai/okou/commit/d1128372af35a70c4fa1d8d1e2568ea37ae0e50d))
* remove remote device and workspace member caps ([#60969](https://github.com/okou-ai/okou/issues/60969)) ([9d64d60](https://github.com/okou-ai/okou/commit/9d64d600f022debed7a1abd5cd7713f43419b0bb))
* show for you reflections as open letters on web and mobile ([#60936](https://github.com/okou-ai/okou/issues/60936)) ([697568e](https://github.com/okou-ai/okou/commit/697568e1ff0c9b251e5202dd10d7d677d663c173))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.120.0
    * @okouai/core bumped to 8.1055.0
    * @okouai/ui bumped to 1.38.27

## [0.1385.0](https://github.com/okou-ai/okou/compare/app-v0.1384.2...app-v0.1385.0) (2026-12-29)


### Features

* **app:** group chat permission actions and keep cancelled requests visible ([#60907](https://github.com/okou-ai/okou/issues/60907)) ([d20650b](https://github.com/okou-ai/okou/commit/d20650bc1fca077281a24f3e739e9db34e012a59))


### Bug Fixes

* **app:** add tooltip to media quote button ([#60892](https://github.com/okou-ai/okou/issues/60892)) ([60a4cb6](https://github.com/okou-ai/okou/commit/60a4cb682dd2345e1ee97d8066de2a8e7c660adf))
* **app:** keep mail preview errors inline with a retry action ([#60877](https://github.com/okou-ai/okou/issues/60877)) ([f0c46a4](https://github.com/okou-ai/okou/commit/f0c46a4d9ef588f3ecbdad6f49f30b8c60037de2))
* **app:** match response feedback icons to toolbar button tone ([#60908](https://github.com/okou-ai/okou/issues/60908)) ([ccbc6fc](https://github.com/okou-ai/okou/commit/ccbc6fc00a7fee6e6fe544ebe2c5024c9217ea1f))
* **core:** distinguish node shutdown during tunnel handshake and renewal ([#60873](https://github.com/okou-ai/okou/issues/60873)) ([8459dc5](https://github.com/okou-ai/okou/commit/8459dc5a1c428c3edbb84fd63f01795a5cadd57c))
* **platform:** preserve the cause of interrupted node subscription reads ([#60878](https://github.com/okou-ai/okou/issues/60878)) ([4c71c70](https://github.com/okou-ai/okou/commit/4c71c70b70aed35472e1ca071ea2b43a5c6d743d))


### Refactoring

* **app:** unify workspace panel layout and controls ([#60885](https://github.com/okou-ai/okou/issues/60885)) ([9023b7d](https://github.com/okou-ai/okou/commit/9023b7d1ca409a2b579340eda35d3642a83c2860))
* **app:** use one switch for image model guidance and native image tool copy ([#60901](https://github.com/okou-ai/okou/issues/60901)) ([065e592](https://github.com/okou-ai/okou/commit/065e592e94114ac76a74abadad04ae9166edbdfb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1054.0
    * @okouai/ui bumped to 1.38.26

## [0.1384.2](https://github.com/okou-ai/okou/compare/app-v0.1384.1...app-v0.1384.2) (2026-12-29)


### Bug Fixes

* **desktop:** reuse the sidebar chat menu on right-click ([#60866](https://github.com/okou-ai/okou/issues/60866)) ([dc988c5](https://github.com/okou-ai/okou/commit/dc988c5dd577e48f19e5afed0ee342da06a419f2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.3
    * @okouai/core bumped to 8.1053.1
    * @okouai/ui bumped to 1.38.25

## [0.1384.1](https://github.com/okou-ai/okou/compare/app-v0.1384.0...app-v0.1384.1) (2026-12-29)


### Bug Fixes

* **app:** combine remote input mode and control in the desktop toolbar ([#60853](https://github.com/okou-ai/okou/issues/60853)) ([0ec6830](https://github.com/okou-ai/okou/commit/0ec6830ffa6c94afcef209ec3d8d3f2d55023b5f))
* **app:** restore mac window dragging and keep ui text out of selections ([#60868](https://github.com/okou-ai/okou/issues/60868)) ([256f086](https://github.com/okou-ai/okou/commit/256f086dbd997c9b453334a55b35e39f963e04c4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1053.0
    * @okouai/ui bumped to 1.38.24

## [0.1384.0](https://github.com/okou-ai/okou/compare/app-v0.1383.1...app-v0.1384.0) (2026-12-29)


### Features

* **core:** enable presentation color themes for everyone ([#60859](https://github.com/okou-ai/okou/issues/60859)) ([52b77bc](https://github.com/okou-ai/okou/commit/52b77bc06647a14944def29bd08226ef3dfa9560))


### Bug Fixes

* **app:** keep device panel tabs compact and left-aligned ([#60835](https://github.com/okou-ai/okou/issues/60835)) ([107d0b3](https://github.com/okou-ai/okou/commit/107d0b362ecfd13329849528eea351515b1b622c))
* separate drive mcp file actions from member oauth ([#60689](https://github.com/okou-ai/okou/issues/60689)) ([bbdab9f](https://github.com/okou-ai/okou/commit/bbdab9f5b30ebc12748d33c4359167f9c7735d2a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.2
    * @okouai/core bumped to 8.1052.0
    * @okouai/ui bumped to 1.38.23

## [0.1383.1](https://github.com/okou-ai/okou/compare/app-v0.1383.0...app-v0.1383.1) (2026-12-29)


### Bug Fixes

* **app:** enable the copy link shortcut in desktop chat ([#60832](https://github.com/okou-ai/okou/issues/60832)) ([923f50c](https://github.com/okou-ai/okou/commit/923f50c28cd84c825ba64baea70d0ac0ef773c2d))
* **billing:** correct unpaid, late and unreadable invoices ([#60799](https://github.com/okou-ai/okou/issues/60799)) ([e48c6d3](https://github.com/okou-ai/okou/commit/e48c6d31b9de430a9980a837c4db739cea89bead))
* keep the privacy screen active during remote desktop handoff ([#60541](https://github.com/okou-ai/okou/issues/60541)) ([c57cca3](https://github.com/okou-ai/okou/commit/c57cca3188b6d281d6c75a80a2efc3ca3f2daa03))
* **ui:** unify loading skeletons and polish invoice and wallet rows ([#60713](https://github.com/okou-ai/okou/issues/60713)) ([025617f](https://github.com/okou-ai/okou/commit/025617f3051d72a010de9d887a9345e34dea8e85))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.1
    * @okouai/core bumped to 8.1051.1
    * @okouai/ui bumped to 1.38.22

## [0.1383.0](https://github.com/okou-ai/okou/compare/app-v0.1382.1...app-v0.1383.0) (2026-12-29)


### Features

* **app:** add challenge templates to create behind a feature switch ([#60505](https://github.com/okou-ai/okou/issues/60505)) ([7223b79](https://github.com/okou-ai/okou/commit/7223b7937a568f746ae71807d681bdd6f6195a78))
* **app:** share the folder picker and default agent session names to the working folder ([#60752](https://github.com/okou-ai/okou/issues/60752)) ([20b14c1](https://github.com/okou-ai/okou/commit/20b14c1db2e4df9be0518d0e2aca3a38aa76e981))
* **desktop:** open the active coding agent in a native window ([#60760](https://github.com/okou-ai/okou/issues/60760)) ([a721222](https://github.com/okou-ai/okou/commit/a721222906820ab454ec0b2930bac1afd7194982))


### Bug Fixes

* **app:** open terminal and desktop in the electron device panel ([#60755](https://github.com/okou-ai/okou/issues/60755)) ([e866633](https://github.com/okou-ai/okou/commit/e866633fd5d943d0664b03bc86224e1de34c64bb))
* **app:** separate in-window fullscreen from opening a new window ([#60759](https://github.com/okou-ai/okou/issues/60759)) ([894405d](https://github.com/okou-ai/okou/commit/894405d995e5e22fb07b74a1720a491bb954c122))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1051.0
    * @okouai/ui bumped to 1.38.21

## [0.1382.1](https://github.com/okou-ai/okou/compare/app-v0.1382.0...app-v0.1382.1) (2026-12-28)


### Bug Fixes

* **desktop:** integrate mac window controls into the chat sidebar ([#60732](https://github.com/okou-ai/okou/issues/60732)) ([35cd676](https://github.com/okou-ai/okou/commit/35cd676d3949a474d1c46bdf09c7be4e395e2e55))

## [0.1382.0](https://github.com/okou-ai/okou/compare/app-v0.1381.0...app-v0.1382.0) (2026-12-28)


### Features

* connect mcp agents to approved devices and connector apis ([#60711](https://github.com/okou-ai/okou/issues/60711)) ([1db3620](https://github.com/okou-ai/okou/commit/1db3620bb67fb2f8c3689cdef587913e809c7d80))
* decouple remote agent access from chat runs ([#60703](https://github.com/okou-ai/okou/issues/60703)) ([f033bb2](https://github.com/okou-ai/okou/commit/f033bb2904aac3c4b4a8a3da3acb551dbbe102cd))


### Bug Fixes

* **app:** keep optional client work from blocking uploads and chat actions ([#60715](https://github.com/okou-ai/okou/issues/60715)) ([7aca701](https://github.com/okou-ai/okou/commit/7aca70109cbb61012592d2d7ade2e8f866706d87))
* **app:** keep voice quota plans open across chat navigation ([#60629](https://github.com/okou-ai/okou/issues/60629)) ([140969f](https://github.com/okou-ai/okou/commit/140969f893d9098ae504efde926ea624d25e66d6))
* **app:** preserve route cancellation in chrome profile tunnel reads ([#60706](https://github.com/okou-ai/okou/issues/60706)) ([56d1020](https://github.com/okou-ai/okou/commit/56d10205cde78c4dca9a47160519dfe0e288aa5a))
* **app:** respect the panel setting when cmd+shift+o opens a new chat ([#60723](https://github.com/okou-ai/okou/issues/60723)) ([2bdb100](https://github.com/okou-ai/okou/commit/2bdb10093b443fee927ec776a28dce0a087da7b7))
* avoid unnecessary reconnects on agent exit and mac capture interruptions ([#60728](https://github.com/okou-ai/okou/issues/60728)) ([f7943c5](https://github.com/okou-ai/okou/commit/f7943c527b3451071052b205f4c41f664802fbda))
* **chat:** align photo and video frames in mixed galleries ([#60640](https://github.com/okou-ai/okou/issues/60640)) ([91bf760](https://github.com/okou-ai/okou/commit/91bf76023fd399d755130feb2e8f54dcbaa65747))
* **desktop:** add native context menus to chat ([#60690](https://github.com/okou-ai/okou/issues/60690)) ([7aa23cf](https://github.com/okou-ai/okou/commit/7aa23cf34f3c4479aeae9ac295bb5ae7b8b9d904))
* **desktop:** allow terminal sessions on this mac ([#60724](https://github.com/okou-ai/okou/issues/60724)) ([1f9857b](https://github.com/okou-ai/okou/commit/1f9857b5a65718ffb1ebc5c8247861d0ee59e162))
* **ui:** raise muted text contrast and expand coarse-pointer button hit targets ([#60695](https://github.com/okou-ai/okou/issues/60695)) ([4e8f007](https://github.com/okou-ai/okou/commit/4e8f007cde990765ae4fbcc8fdef5913cdc8280e))


### Refactoring

* **app:** retire four released chat and workspace switches ([#60707](https://github.com/okou-ai/okou/issues/60707)) ([dc75aa1](https://github.com/okou-ai/okou/commit/dc75aa14999a4ea81caf9c5f0e613312ce1ecea6))
* **platform:** remove 30 withcleanup calls and document the frontend ban ([#60714](https://github.com/okou-ai/okou/issues/60714)) ([76c396a](https://github.com/okou-ai/okou/commit/76c396a79879a2c4bfa8295a987fb3a56aa84cee))


### Performance Improvements

* **app:** eliminate default-theme flash in presentation template previews ([#60726](https://github.com/okou-ai/okou/issues/60726)) ([ecab30b](https://github.com/okou-ai/okou/commit/ecab30b8b3b7029f208392e328f4e2b1627faeb6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.0
    * @okouai/core bumped to 8.1050.0
    * @okouai/ui bumped to 1.38.20

## [0.1381.0](https://github.com/okou-ai/okou/compare/app-v0.1380.0...app-v0.1381.0) (2026-12-28)


### Features

* **app:** lead developer onboarding home with a build card ([#60626](https://github.com/okou-ai/okou/issues/60626)) ([4b985fe](https://github.com/okou-ai/okou/commit/4b985fe8d68916e00f9de566ca906905200958a2))


### Bug Fixes

* **app:** group gallery image actions on the fitted preview ([#60660](https://github.com/okou-ai/okou/issues/60660)) ([6444a9e](https://github.com/okou-ai/okou/commit/6444a9e8cdf3fa112b03b3c12c2b7d5972dc0a7e))
* **app:** isolate ably channel denials and recover on token changes ([#60666](https://github.com/okou-ai/okou/issues/60666)) ([1bd7b84](https://github.com/okou-ai/okou/commit/1bd7b8415e5cb1778a423f5058825afe6493012b))
* **app:** recover from blocked connector authorization windows in safari ([#60684](https://github.com/okou-ai/okou/issues/60684)) ([ce58dc3](https://github.com/okou-ai/okou/commit/ce58dc37e5bea44d5b1aa158f25db3616af2b86a))
* **mail:** refresh stale gmail send reviews without resending ([#60687](https://github.com/okou-ai/okou/issues/60687)) ([bd0effe](https://github.com/okou-ai/okou/commit/bd0effe19734378cab90fd6ba14bd53eaa2647f6))


### Refactoring

* **app:** require a publication epoch for browser run diagnostics ([#60647](https://github.com/okou-ai/okou/issues/60647)) ([e9fef26](https://github.com/okou-ai/okou/commit/e9fef26e2f09a53c6204ddbb310e696edac7dc37))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/ui bumped to 1.38.19

## [0.1380.0](https://github.com/okou-ai/okou/compare/app-v0.1379.0...app-v0.1380.0) (2026-12-28)


### Features

* **app:** open device dashboards and connector accounts from run activity ([#60553](https://github.com/okou-ai/okou/issues/60553)) ([f2a95c8](https://github.com/okou-ai/okou/commit/f2a95c874549ee0ac3e889aa4709abc4e7a9dcdd))
* **app:** unify standalone agent and terminal headers and enable direct terminal input ([#60552](https://github.com/okou-ai/okou/issues/60552)) ([3f68d01](https://github.com/okou-ai/okou/commit/3f68d01a089ab348dca3cbad22899567cc298569))


### Bug Fixes

* **app:** cancel the multipart cleanup timer when the request settles ([#60631](https://github.com/okou-ai/okou/issues/60631)) ([c081abc](https://github.com/okou-ai/okou/commit/c081abc73d1f8ffc6ff013fea028d24a2cbef0bb))
* **app:** handle view transitions skipped after a viewport resize ([#60635](https://github.com/okou-ai/okou/issues/60635)) ([687ecd9](https://github.com/okou-ai/okou/commit/687ecd9a2b10aa90edfc425fff6ac89227958f5a))
* **app:** restore left-side model logos when chat avatars are hidden ([#60642](https://github.com/okou-ai/okou/issues/60642)) ([be3224b](https://github.com/okou-ai/okou/commit/be3224ba194ea17bb565263076df656e48ec0903))
* **app:** show a fixed 16–35 seconds per slide for auto presentations ([#60624](https://github.com/okou-ai/okou/issues/60624)) ([714317c](https://github.com/okou-ai/okou/commit/714317c96de766dff1cbf2879d7e1de45e099701))
* **mail:** show how to recover a blocked gmail trash review ([#60639](https://github.com/okou-ai/okou/issues/60639)) ([f3a540f](https://github.com/okou-ai/okou/commit/f3a540f7176ca3c4587bb2f1a4859f4ba18e5117))
* **platform:** simplify sharing, For You and Skill Import signals ([#60632](https://github.com/okou-ai/okou/issues/60632)) ([7b501fc](https://github.com/okou-ai/okou/commit/7b501fc178f5f856d826b2a0ae4303a620e9039f)) [#60443](https://github.com/okou-ai/okou/issues/60443)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.118.0
    * @okouai/core bumped to 8.1049.1
    * @okouai/ui bumped to 1.38.18

## [0.1379.0](https://github.com/okou-ai/okou/compare/app-v0.1378.0...app-v0.1379.0) (2026-12-28)


### Features

* **app:** add holiday category to website templates ([#60588](https://github.com/okou-ai/okou/issues/60588)) ([892a24a](https://github.com/okou-ai/okou/commit/892a24a709664fb31031e54c91bef4cbd58e4bdd))
* **connectors:** isolate drive and slides rollouts and unify gmail access ([#60518](https://github.com/okou-ai/okou/issues/60518)) ([72c9d23](https://github.com/okou-ai/okou/commit/72c9d23481fb71cbb3b9308486483fea1ba70080))


### Bug Fixes

* **app:** center agent and terminal canvases on a black background ([#60548](https://github.com/okou-ai/okou/issues/60548)) ([e2c3909](https://github.com/okou-ai/okou/commit/e2c39092636ecc187cf67dfc58ffd324a1fd91dd))
* **app:** show the requested messaging identity before connecting ([#60593](https://github.com/okou-ai/okou/issues/60593)) ([9780be7](https://github.com/okou-ai/okou/commit/9780be742ce902576d37d6abfb799a35a2aae341))
* **platform:** identify onboarding prefill network failures in sentry ([#60628](https://github.com/okou-ai/okou/issues/60628)) ([a5e71f0](https://github.com/okou-ai/okou/commit/a5e71f018f4c960052fb7404fd42a6156c8645ac))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.117.0
    * @okouai/connectors bumped to 3.39.0
    * @okouai/core bumped to 8.1049.0
    * @okouai/ui bumped to 1.38.17

## [0.1378.0](https://github.com/okou-ai/okou/compare/app-v0.1377.1...app-v0.1378.0) (2026-12-28)


### Features

* **core:** enable composer image categories for everyone ([#60579](https://github.com/okou-ai/okou/issues/60579)) ([16226e0](https://github.com/okou-ai/okou/commit/16226e0a04ccd75e0c5f88b1bc19a45973583f0d))
* **core:** enable composer website categories for everyone ([#60590](https://github.com/okou-ai/okou/issues/60590)) ([4643732](https://github.com/okou-ai/okou/commit/46437327ed07e886a2b17c0599ecc62a8b89ab93))


### Bug Fixes

* **app:** recover foreground presence after ably channel attach timeouts ([#60607](https://github.com/okou-ai/okou/issues/60607)) ([b924679](https://github.com/okou-ai/okou/commit/b924679d175131cec196383c57480a398cd02be7)) [#60432](https://github.com/okou-ai/okou/issues/60432)
* **app:** show sharing scope beside device access in both lists ([#60554](https://github.com/okou-ai/okou/issues/60554)) ([895d86d](https://github.com/okou-ai/okou/commit/895d86d65cb1853f04dfe639ad66fa8fdbf5d7f8))
* **chat:** restart attachment uploads on the last transfer attempt ([#60531](https://github.com/okou-ai/okou/issues/60531)) ([eb5e753](https://github.com/okou-ai/okou/commit/eb5e7537d7f121fb1ff7d5b85db4b487c24b6ee2)) [#60445](https://github.com/okou-ai/okou/issues/60445)
* restore private video posters for chat uploads and agent files ([#60514](https://github.com/okou-ai/okou/issues/60514)) ([6f483e9](https://github.com/okou-ai/okou/commit/6f483e94b1b9937cd565e852cb6cd5f8257bb26f))


### Refactoring

* **app:** merge presentation color feature switches ([#60573](https://github.com/okou-ai/okou/issues/60573)) ([c029eb1](https://github.com/okou-ai/okou/commit/c029eb1de41af6b9f94db5ca9f90c037233ad53e))
* remove markdown html preview feature switch ([#60592](https://github.com/okou-ai/okou/issues/60592)) ([bd29e06](https://github.com/okou-ai/okou/commit/bd29e06a95a07e232beb11d91da97ab305778fa1))


### Performance Improvements

* **app:** render single controlled tab panel in image category gallery ([#60496](https://github.com/okou-ai/okou/issues/60496)) ([cb53ac9](https://github.com/okou-ai/okou/commit/cb53ac934250ae142445f4fa0e716f038ce83ecf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.116.1
    * @okouai/core bumped to 8.1048.0
    * @okouai/ui bumped to 1.38.16

## [0.1377.1](https://github.com/okou-ai/okou/compare/app-v0.1377.0...app-v0.1377.1) (2026-12-28)


### Bug Fixes

* **app:** restore hosted site access after switching accounts ([#59793](https://github.com/okou-ai/okou/issues/59793)) ([0bc7747](https://github.com/okou-ai/okou/commit/0bc7747fe9da0e6a4cb0ac32266c5e3596a93c06))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1047.1
    * @okouai/ui bumped to 1.38.15

## [0.1377.0](https://github.com/okou-ai/okou/compare/app-v0.1376.0...app-v0.1377.0) (2026-12-28)


### Features

* **app:** correlate browser tab crash diagnostics with manual reload outcomes ([#60490](https://github.com/okou-ai/okou/issues/60490)) ([7fd2e73](https://github.com/okou-ai/okou/commit/7fd2e73c689857d829ea6f319d92cd3e77052fb0))
* **presentation:** lock html-only built-in templates to web slides and verify pptx conversion ([#60543](https://github.com/okou-ai/okou/issues/60543)) ([b6b923f](https://github.com/okou-ai/okou/commit/b6b923fadb97823c87702dc8d25ea59cbcb4f0eb))


### Bug Fixes

* **app:** open approval card details from the info mark on hover ([#60546](https://github.com/okou-ai/okou/issues/60546)) ([b78f36f](https://github.com/okou-ai/okou/commit/b78f36ffaad8dd3060d5508be2ab3e89ccdacc9a))
* **platform:** distinguish node subscription loss from deliberate teardown ([#60478](https://github.com/okou-ai/okou/issues/60478)) ([fd376ec](https://github.com/okou-ai/okou/commit/fd376ec3b287d90c28f6050c45b44f3b48f80d2f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.116.0
    * @okouai/core bumped to 8.1047.0
    * @okouai/ui bumped to 1.38.14

## [0.1376.0](https://github.com/okou-ai/okou/compare/app-v0.1375.0...app-v0.1376.0) (2026-12-28)


### Features

* **app:** move the holiday studio entry into the greeting line ([#60524](https://github.com/okou-ai/okou/issues/60524)) ([fec5b04](https://github.com/okou-ai/okou/commit/fec5b049dbe178607bfea71118f828070720def2))
* **core:** enable presentation template page for everyone ([#60526](https://github.com/okou-ai/okou/issues/60526)) ([8e90059](https://github.com/okou-ai/okou/commit/8e9005948f71d0cb3ce39034ad38b156c98ed485))


### Bug Fixes

* **api:** recover google drive chat uploads after lost responses ([#60517](https://github.com/okou-ai/okou/issues/60517)) ([7a7d4de](https://github.com/okou-ai/okou/commit/7a7d4ded65a7b237068835f8f89c7453673c1c75))
* **app:** correct stale state in mail, chat, projects and models ([#60507](https://github.com/okou-ai/okou/issues/60507)) ([ee315ba](https://github.com/okou-ai/okou/commit/ee315ba01f0a99102b000e4c5e069c75dcaba05a))
* **app:** keep the agent session menu open and remove the extra status bar ([#60547](https://github.com/okou-ai/okou/issues/60547)) ([805148d](https://github.com/okou-ai/okou/commit/805148d95bba915c0b59b928051a5b7efc666d8d))
* **app:** match the avatar hover to the artwork corners ([#60542](https://github.com/okou-ai/okou/issues/60542)) ([9ed252a](https://github.com/okou-ai/okou/commit/9ed252a8ff19fbce87bd22ab91972a650734657e))
* **app:** prevent stale gmail previews, stalled git panels and blocked mac refreshes ([#60504](https://github.com/okou-ai/okou/issues/60504)) ([81f32dd](https://github.com/okou-ai/okou/commit/81f32dd662157f4eb035480e8625c082ee5a9444))
* **node:** refresh stale run diagnostics publications once ([#60489](https://github.com/okou-ai/okou/issues/60489)) ([6e0c406](https://github.com/okou-ai/okou/commit/6e0c4062c2101a9eab2b9a8ec20531dc4abff619))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.115.0
    * @okouai/core bumped to 8.1046.0
    * @okouai/ui bumped to 1.38.13

## [0.1375.0](https://github.com/okou-ai/okou/compare/app-v0.1374.0...app-v0.1375.0) (2026-12-28)


### Features

* **app:** clarify native fallback and off copy for image generation ([#60520](https://github.com/okou-ai/okou/issues/60520)) ([5f678ca](https://github.com/okou-ai/okou/commit/5f678ca4c40464327748716a49e872dad2ddc4a3))
* **app:** fill presentation preview area behind staff feature switch ([#59716](https://github.com/okou-ai/okou/issues/59716)) ([4811662](https://github.com/okou-ai/okou/commit/4811662ce13ccc05fe1e35679a31dac3f5abb089))
* **app:** show copy hover card for same-origin links in chat replies ([#60521](https://github.com/okou-ai/okou/issues/60521)) ([78b1370](https://github.com/okou-ai/okou/commit/78b1370ad91639d18234d702cc0fd913725ada0c))


### Bug Fixes

* **app:** stop retrying live run diagnostics after a quic dial timeout ([#60471](https://github.com/okou-ai/okou/issues/60471)) ([059927f](https://github.com/okou-ai/okou/commit/059927f46f8a7876b0209dddf507a813ee6738d1))
* **platform:** stop automatic redials after a bad local bridge reply ([#60476](https://github.com/okou-ai/okou/issues/60476)) ([d282363](https://github.com/okou-ai/okou/commit/d282363bbd2dba7178f8f62d86cb70f45a647e40))


### Refactoring

* **platform:** clean up batch mail signals and compat docs ([#60519](https://github.com/okou-ai/okou/issues/60519)) ([949828a](https://github.com/okou-ai/okou/commit/949828a501a4b0b67f60fbeb154085dcc5051780))
* **platform:** unify website preview by artifact id and simplify panel ownership ([#60461](https://github.com/okou-ai/okou/issues/60461)) ([d427405](https://github.com/okou-ai/okou/commit/d4274050fa88af27abd8c30b390ac245a7ae491b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.2
    * @okouai/core bumped to 8.1045.0
    * @okouai/ui bumped to 1.38.12

## [0.1374.0](https://github.com/okou-ai/okou/compare/app-v0.1373.1...app-v0.1374.0) (2026-12-28)


### Features

* **desktop:** start in chat and manage this mac from computer ([#60337](https://github.com/okou-ai/okou/issues/60337)) ([fec324a](https://github.com/okou-ai/okou/commit/fec324ac2fa7971654fa652dd573d1802ef06710))
* **preview:** use the shared api gateway for pull requests and staging ([#60395](https://github.com/okou-ai/okou/issues/60395)) ([561fd48](https://github.com/okou-ai/okou/commit/561fd4824d95173e72d2218f9da847bf3f84b985))


### Bug Fixes

* **app:** keep image size picker visible when image generation is off ([#60495](https://github.com/okou-ai/okou/issues/60495)) ([3747af7](https://github.com/okou-ai/okou/commit/3747af723af904d2493f18071342b197d019b287))
* **core:** preserve cancellation during node tunnel handshakes ([#60487](https://github.com/okou-ai/okou/issues/60487)) ([dc6ba9a](https://github.com/okou-ai/okou/commit/dc6ba9afb3dcb829c537e0cfc5a576c4bfe7186d))


### Performance Improvements

* **app:** defer gallery tooltips, hover videos, and off-stage slide iframes ([#59654](https://github.com/okou-ai/okou/issues/59654)) ([cdc91a2](https://github.com/okou-ai/okou/commit/cdc91a2eb4dadd5239565e1331412ad8a9c66145))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.1
    * @okouai/connectors bumped to 3.38.4
    * @okouai/core bumped to 8.1044.0
    * @okouai/ui bumped to 1.38.11

## [0.1373.1](https://github.com/okou-ai/okou/compare/app-v0.1373.0...app-v0.1373.1) (2026-12-28)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1043.0
    * @okouai/ui bumped to 1.38.10

## [0.1373.0](https://github.com/okou-ai/okou/compare/app-v0.1372.0...app-v0.1373.0) (2026-12-28)


### Features

* **core:** enable workspace computers by default for everyone ([#60343](https://github.com/okou-ai/okou/issues/60343)) ([971e3e1](https://github.com/okou-ai/okou/commit/971e3e138f19275dcbbdedd6734519042ef30859))
* open local coding agents from the device panel ([#60333](https://github.com/okou-ai/okou/issues/60333)) ([8e37dba](https://github.com/okou-ai/okou/commit/8e37dba992b3cd4fcf68e9ee0478399b7d7dc1f5))
* **platform:** enforce computed ownership and review reload scope ([#60396](https://github.com/okou-ai/okou/issues/60396)) ([d33cdd4](https://github.com/okou-ai/okou/commit/d33cdd4ad2d1504b4a1250264d0c097988df6840))


### Refactoring

* **platform:** simplify artifact reads, sharing and import sessions ([#60327](https://github.com/okou-ai/okou/issues/60327)) ([e42da46](https://github.com/okou-ai/okou/commit/e42da466f4f1be5d6d075ef0e72284014570ecb9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.0
    * @okouai/core bumped to 8.1042.0
    * @okouai/ui bumped to 1.38.9

## [0.1372.0](https://github.com/okou-ai/okou/compare/app-v0.1371.0...app-v0.1372.0) (2026-12-27)


### Features

* **chat:** upload compressed voice messages while recording ([#60277](https://github.com/okou-ai/okou/issues/60277)) ([00a714c](https://github.com/okou-ai/okou/commit/00a714c487b0d290b92b5b7e359d322972c73905))


### Bug Fixes

* **connectors:** finish oauth in the originating browser or app ([#60311](https://github.com/okou-ai/okou/issues/60311)) ([0ad2f66](https://github.com/okou-ai/okou/commit/0ad2f6680222a2503a8936e14724eb17749ba383))
* isolate hosted site delivery for each preview environment ([#60328](https://github.com/okou-ai/okou/issues/60328)) ([54dcc83](https://github.com/okou-ai/okou/commit/54dcc836b21e60fbf78228278e47167b4072ddd0))


### Refactoring

* **platform:** keep api clients out of query state ([#60216](https://github.com/okou-ai/okou/issues/60216)) ([eb82d92](https://github.com/okou-ai/okou/commit/eb82d92ec14c0226780586176cea88afbf57fd10))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.113.0
    * @okouai/connectors bumped to 3.38.3
    * @okouai/core bumped to 8.1041.1
    * @okouai/ui bumped to 1.38.8

## [0.1371.0](https://github.com/okou-ai/okou/compare/app-v0.1370.0...app-v0.1371.0) (2026-12-27)


### Features

* add a voice-only recording option to chat composers ([#60237](https://github.com/okou-ai/okou/issues/60237)) ([96e09b5](https://github.com/okou-ai/okou/commit/96e09b510e3365f090bf8213d47c04e85680c2b4))
* **app:** hide okou avatars in chat replies behind an alpha switch ([#60221](https://github.com/okou-ai/okou/issues/60221)) ([21ac5b0](https://github.com/okou-ai/okou/commit/21ac5b01d01267ca478af2db5518563e8e1ada75))
* **app:** separate remote devices from workspace cloud computers ([#60238](https://github.com/okou-ai/okou/issues/60238)) ([d5f6e7a](https://github.com/okou-ai/okou/commit/d5f6e7a1a3a9b98bc7bc05a80c6712f43df97d30))


### Bug Fixes

* **app:** remove manage plans from the composer model picker ([#60241](https://github.com/okou-ai/okou/issues/60241)) ([84a524b](https://github.com/okou-ai/okou/commit/84a524baaebcae4c3e72f8c8ad657ad51f02cfea))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1041.0
    * @okouai/ui bumped to 1.38.7

## [0.1370.0](https://github.com/okou-ai/okou/compare/app-v0.1369.0...app-v0.1370.0) (2026-12-27)


### Features

* **desktop:** open a signed-in web window from the mac status page ([#59648](https://github.com/okou-ai/okou/issues/59648)) ([3e6fac8](https://github.com/okou-ai/okou/commit/3e6fac8b80c286f9df3cab94668e508f4ca83da2))
* show sandbox cli versions in the model picker on web, ios and android ([#60217](https://github.com/okou-ai/okou/issues/60217)) ([8c1cfcd](https://github.com/okou-ai/okou/commit/8c1cfcd2a2d807fb2dd1fc5ee5943fc66d7a36df))


### Refactoring

* **android:** read ordered for you reminders directly on android and web ([#60165](https://github.com/okou-ai/okou/issues/60165)) ([cc4069c](https://github.com/okou-ai/okou/commit/cc4069c3904a9635ff4c7d7636df8095bfda6e26))
* **platform:** remove the demand reader queue from all lazy reads ([#60121](https://github.com/okou-ai/okou/issues/60121)) ([0b116a3](https://github.com/okou-ai/okou/commit/0b116a3fd1c5f7fc9e5de4ee2cf27cf3adfef862))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.112.0
    * @okouai/core bumped to 8.1040.0
    * @okouai/ui bumped to 1.38.6

## [0.1369.0](https://github.com/okou-ai/okou/compare/app-v0.1368.1...app-v0.1369.0) (2026-12-26)


### Features

* **app:** track capability card impressions and clicks in posthog ([#60126](https://github.com/okou-ai/okou/issues/60126)) ([0ecb31a](https://github.com/okou-ai/okou/commit/0ecb31a6bd066b727b70ea98c6121c7408868720))


### Bug Fixes

* **app:** show 100% remaining after a subscription window resets ([#59997](https://github.com/okou-ai/okou/issues/59997)) ([8293698](https://github.com/okou-ai/okou/commit/8293698d4c6f48805ad3d68f15140fb244d65dd6))
* **app:** strip prompt text from posthog events and flag requests ([#60154](https://github.com/okou-ai/okou/issues/60154)) ([2967158](https://github.com/okou-ai/okou/commit/2967158f6f23a2c61428d958d20b55b47a2c8ff0))


### Refactoring

* **api:** serve ordered credit expiry cards in for you ([#60110](https://github.com/okou-ai/okou/issues/60110)) ([2b88603](https://github.com/okou-ai/okou/commit/2b8860310118af6bc50a6fa2e1ec85afeee71218))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.3
    * @okouai/core bumped to 8.1039.2
    * @okouai/ui bumped to 1.38.5

## [0.1368.1](https://github.com/okou-ai/okou/compare/app-v0.1368.0...app-v0.1368.1) (2026-12-26)


### Refactoring

* **local-agent:** remove legacy hook-based local-agent stack ([#59744](https://github.com/okou-ai/okou/issues/59744)) ([585b8cd](https://github.com/okou-ai/okou/commit/585b8cd4b28e52eb8fa80f13b2d99f548057ac44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.2
    * @okouai/core bumped to 8.1039.1
    * @okouai/ui bumped to 1.38.4

## [0.1368.0](https://github.com/okou-ai/okou/compare/app-v0.1367.0...app-v0.1368.0) (2026-12-26)


### Features

* **app:** collapse long sent user messages behind staff switch ([#59719](https://github.com/okou-ai/okou/issues/59719)) ([651bb15](https://github.com/okou-ai/okou/commit/651bb15a4b6defb23011131f40ffd9ec78da2d68))


### Bug Fixes

* **app:** move folder picker breadcrumbs into an inline editable address bar ([#59914](https://github.com/okou-ai/okou/issues/59914)) ([4df29ab](https://github.com/okou-ai/okou/commit/4df29aba780b916d184d3cbc8e51079e4fa4eb67))
* **platform:** move sentry custom inbound filters to client config ([#59910](https://github.com/okou-ai/okou/issues/59910)) ([0d9886f](https://github.com/okou-ai/okou/commit/0d9886f69672ba7aaf22d8ec54a31642cee7ed71))


### Performance Improvements

* **platform:** lazy load css-tree on first html-preview render ([#59889](https://github.com/okou-ai/okou/issues/59889)) ([88661c1](https://github.com/okou-ai/okou/commit/88661c1d270edd4e89cdcec47985ed45cd2c4309))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1039.0
    * @okouai/ui bumped to 1.38.3

## [0.1367.0](https://github.com/okou-ai/okou/compare/app-v0.1366.0...app-v0.1367.0) (2026-12-26)


### Features

* enable uniform capability-driven android host support across clients ([#59855](https://github.com/okou-ai/okou/issues/59855)) ([8a5ea73](https://github.com/okou-ai/okou/commit/8a5ea73ea3656ddcc836e17a4b477f76ff900e38))


### Bug Fixes

* **app:** guide members through connecting a gemini plan ([#59854](https://github.com/okou-ai/okou/issues/59854)) ([4cb569c](https://github.com/okou-ai/okou/commit/4cb569c9119820424125b1203f2935d8aeb07e3b))

## [0.1366.0](https://github.com/okou-ai/okou/compare/app-v0.1365.1...app-v0.1366.0) (2026-12-25)


### Features

* **app:** remember the choice between image dialog and sidebar ([#59829](https://github.com/okou-ai/okou/issues/59829)) ([d71442a](https://github.com/okou-ai/okou/commit/d71442a735b33bc67415d59e972c849508fbac0d))


### Bug Fixes

* request enabled feishu minutes scopes and allow read endpoints ([#59692](https://github.com/okou-ai/okou/issues/59692)) ([cad8c3d](https://github.com/okou-ai/okou/commit/cad8c3d8d3f4f50f9f7de65baba1f5f0e2a0f9ff))


### Refactoring

* **app:** finish explicit lifetimes for routing and shared resources ([#59811](https://github.com/okou-ai/okou/issues/59811)) ([14ef8d8](https://github.com/okou-ai/okou/commit/14ef8d846fa076e76ffc8993c9a25b0bc12958ce))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.1
    * @okouai/core bumped to 8.1038.0
    * @okouai/ui bumped to 1.38.2

## [0.1365.1](https://github.com/okou-ai/okou/compare/app-v0.1365.0...app-v0.1365.1) (2026-12-25)


### Bug Fixes

* **app:** restore clerk's default sign-in dialog width ([#59788](https://github.com/okou-ai/okou/issues/59788)) ([7657ad0](https://github.com/okou-ai/okou/commit/7657ad0f00beccdfb16a189da7c95c95b891a0ec))
* **connectors:** route managed feishu/lark reconnects to custom connector landing pages ([#59686](https://github.com/okou-ai/okou/issues/59686)) ([6667fac](https://github.com/okou-ai/okou/commit/6667faca215cd2198f6d46a6f15f40d44ce4a7bf))
* **eslint-rules:** block clock-driven busy waits and real-time test clock mocks ([#59624](https://github.com/okou-ai/okou/issues/59624)) ([1a567db](https://github.com/okou-ai/okou/commit/1a567dbad2253b5805dc92f5a92ccc07f8249165))


### Refactoring

* **app:** bind onboarding and voice plans to explicit lifetimes ([#59658](https://github.com/okou-ai/okou/issues/59658)) ([d192dfe](https://github.com/okou-ai/okou/commit/d192dfebe05c4cc34eb53810a3903aa659fa286d))
* **app:** propagate requests and isolate platform protocol errors ([#59651](https://github.com/okou-ai/okou/issues/59651)) ([1313264](https://github.com/okou-ai/okou/commit/13132646965167e9a429d6c032fe75878219de85))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.0
    * @okouai/core bumped to 8.1037.0
    * @okouai/ui bumped to 1.38.1

## [0.1365.0](https://github.com/okou-ai/okou/compare/app-v0.1364.0...app-v0.1365.0) (2026-12-25)


### Features

* **platform:** add holiday 20% off promo modal, flat gold pill, and fold referral entry ([#59565](https://github.com/okou-ai/okou/issues/59565)) ([5e9abae](https://github.com/okou-ai/okou/commit/5e9abae00e61e70e374ad84f9b95aa81b0aa1359))

## [0.1364.0](https://github.com/okou-ai/okou/compare/app-v0.1363.0...app-v0.1364.0) (2026-12-25)


### Features

* **app:** give every chat approval card one frame and one control ([#59679](https://github.com/okou-ai/okou/issues/59679)) ([70d2ca5](https://github.com/okou-ai/okou/commit/70d2ca5eb3faf0317b64cc58d957b9673265ffa0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/ui bumped to 1.38.0

## [0.1363.0](https://github.com/okou-ai/okou/compare/app-v0.1362.0...app-v0.1363.0) (2026-12-25)


### Features

* **app:** support quoting chat images and website cards ([#59732](https://github.com/okou-ai/okou/issues/59732)) ([cffc115](https://github.com/okou-ai/okou/commit/cffc115d48235501eb455918fc7c3e800e50ba3f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1036.0
    * @okouai/ui bumped to 1.37.1

## [0.1362.0](https://github.com/okou-ai/okou/compare/app-v0.1361.1...app-v0.1362.0) (2026-12-25)


### Features

* **app:** add color swatch preview trigger on presentation templates ([#59715](https://github.com/okou-ai/okou/issues/59715)) ([5002b22](https://github.com/okou-ai/okou/commit/5002b2254977f3601f4476ca634c885e8dc44c75))
* **app:** add thumbnail strip to chat image preview panel ([#59720](https://github.com/okou-ai/okou/issues/59720)) ([c362894](https://github.com/okou-ai/okou/commit/c362894a0536a27a9591cc871e8cb60677dfad5e))
* **platform:** add hover copy card for external links in chat replies ([#59731](https://github.com/okou-ai/okou/issues/59731)) ([402f84c](https://github.com/okou-ai/okou/commit/402f84c09a5521a68327c663fa5a6a33318401be))


### Bug Fixes

* **app:** show only the project icon in narrow chat composers ([#59699](https://github.com/okou-ai/okou/issues/59699)) ([3844b4f](https://github.com/okou-ai/okou/commit/3844b4ff937e83d91548b6490af2045ee2d64ca1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1035.0
    * @okouai/ui bumped to 1.37.0

## [0.1361.1](https://github.com/okou-ai/okou/compare/app-v0.1361.0...app-v0.1361.1) (2026-12-25)


### Performance Improvements

* **app:** defer composer workflow reads until slash suggestions or token use ([#59479](https://github.com/okou-ai/okou/issues/59479)) ([83c636a](https://github.com/okou-ai/okou/commit/83c636a94a5fe2b5390d9a21bba51eeabc10e8fd))

## [0.1361.0](https://github.com/okou-ai/okou/compare/app-v0.1360.2...app-v0.1361.0) (2026-12-25)


### Features

* **app:** add a split button and use it for google approvals ([#59665](https://github.com/okou-ai/okou/issues/59665)) ([b68eb3e](https://github.com/okou-ai/okou/commit/b68eb3e0efab4accc98c8dd922648f855c5f0d62))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/ui bumped to 1.36.0

## [0.1360.2](https://github.com/okou-ai/okou/compare/app-v0.1360.1...app-v0.1360.2) (2026-12-25)


### Bug Fixes

* align multilingual greeting segmentation, typography, and entrance performance ([#59610](https://github.com/okou-ai/okou/issues/59610)) ([4b81183](https://github.com/okou-ai/okou/commit/4b8118332269424d31cdb449d4e8ab9e73d2cf78))

## [0.1360.1](https://github.com/okou-ai/okou/compare/app-v0.1360.0...app-v0.1360.1) (2026-12-25)


### Bug Fixes

* **chat:** simplify gmail approval cards across clients ([#59544](https://github.com/okou-ai/okou/issues/59544)) ([fb8ae1e](https://github.com/okou-ai/okou/commit/fb8ae1e5ec5bcf6d80fccebdd19ee20649d616b0))


### Refactoring

* **app:** pass explicit lifetimes to workspace and chat actions ([#59642](https://github.com/okou-ai/okou/issues/59642)) ([cec3317](https://github.com/okou-ai/okou/commit/cec331763addba8c2e5b51bbaff8ecd2d5f76a73))
* **app:** propagate chat and composer failures to their owners ([#59639](https://github.com/okou-ai/okou/issues/59639)) ([9938812](https://github.com/okou-ai/okou/commit/993881254db6635a631defe89655279695d8d1dc))
* **app:** store reply ratings locally and report feedback changes to posthog ([#59645](https://github.com/okou-ai/okou/issues/59645)) ([3d42b47](https://github.com/okou-ai/okou/commit/3d42b47a55386a8db11c93921c3fab36250a6dc3))

## [0.1360.0](https://github.com/okou-ai/okou/compare/app-v0.1359.7...app-v0.1360.0) (2026-12-25)


### Features

* roll out git panel to everyone and gate local coding agents behind beta switch ([#59636](https://github.com/okou-ai/okou/issues/59636)) ([b12b0d9](https://github.com/okou-ai/okou/commit/b12b0d9e8fb1d2c7e4605b4394b564d9e41385e8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1034.0
    * @okouai/ui bumped to 1.35.5

## [0.1359.7](https://github.com/okou-ai/okou/compare/app-v0.1359.6...app-v0.1359.7) (2026-12-25)


### Bug Fixes

* **api:** distinguish loop triggers from actual runs ([#59614](https://github.com/okou-ai/okou/issues/59614)) ([a95f3ad](https://github.com/okou-ai/okou/commit/a95f3ada148e43f459db07c339bcd08bb77a79bd))
* **platform:** reject single-operation promise.allsettled calls ([#59619](https://github.com/okou-ai/okou/issues/59619)) ([0b3e091](https://github.com/okou-ai/okou/commit/0b3e091e8c169c5a9e09d9db1a190d9c2f558cd0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.3
    * @okouai/core bumped to 8.1033.5
    * @okouai/ui bumped to 1.35.4

## [0.1359.6](https://github.com/okou-ai/okou/compare/app-v0.1359.5...app-v0.1359.6) (2026-12-25)


### Bug Fixes

* **platform:** open local panel in place from sidebar git summary ([#59585](https://github.com/okou-ai/okou/issues/59585)) ([3d099d6](https://github.com/okou-ai/okou/commit/3d099d6a81b05258785a7f0312e1edb54584ecf6))

## [0.1359.5](https://github.com/okou-ai/okou/compare/app-v0.1359.4...app-v0.1359.5) (2026-12-25)


### Bug Fixes

* **app:** surface image model save failures and capture gallery thumbnail loads ([#59589](https://github.com/okou-ai/okou/issues/59589)) ([3ecff20](https://github.com/okou-ai/okou/commit/3ecff2081df7c8da0aee2ff4f71220ed5a1f38ff))

## [0.1359.4](https://github.com/okou-ai/okou/compare/app-v0.1359.3...app-v0.1359.4) (2026-12-25)


### Performance Improvements

* **platform:** lazy load mermaid-lite on first diagram render ([#59566](https://github.com/okou-ai/okou/issues/59566)) ([2eee7b0](https://github.com/okou-ai/okou/commit/2eee7b0f00360c96fcda286172929f00527729cb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.2
    * @okouai/core bumped to 8.1033.4
    * @okouai/ui bumped to 1.35.3

## [0.1359.3](https://github.com/okou-ai/okou/compare/app-v0.1359.2...app-v0.1359.3) (2026-12-25)


### Bug Fixes

* **platform:** refine local panel agent lifecycle, subscriptions, and ui primitives ([#59468](https://github.com/okou-ai/okou/issues/59468)) ([8c43267](https://github.com/okou-ai/okou/commit/8c4326756c2ae5c5e90367e6c1c9c13aad624254))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1033.3
    * @okouai/ui bumped to 1.35.2

## [0.1359.2](https://github.com/okou-ai/okou/compare/app-v0.1359.1...app-v0.1359.2) (2026-12-25)


### Bug Fixes

* **local-agent:** fix claude, codex and antigravity hooks, status and approvals ([#59512](https://github.com/okou-ai/okou/issues/59512)) ([ec40150](https://github.com/okou-ai/okou/commit/ec4015036d21f2ecf7d1dba4dec064411f671c6e))


### Performance Improvements

* **app:** rebalance test-app shards with weighted lpt and file balance ([#59517](https://github.com/okou-ai/okou/issues/59517)) ([6bfd298](https://github.com/okou-ai/okou/commit/6bfd298c05e914b63ea1fac99075e046d912200c))

## [0.1359.1](https://github.com/okou-ai/okou/compare/app-v0.1359.0...app-v0.1359.1) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1033.2
    * @okouai/ui bumped to 1.35.1

## [0.1359.0](https://github.com/okou-ai/okou/compare/app-v0.1358.0...app-v0.1359.0) (2026-12-24)


### Features

* **node,desktop,app:** manage local coding agent hooks in desktop and tailor web hints ([#59508](https://github.com/okou-ai/okou/issues/59508)) ([5f02c23](https://github.com/okou-ai/okou/commit/5f02c2340188bfff37b5519c27d8301f77653419))
* **platform:** document, review and lint recurring frontend mistakes ([#59454](https://github.com/okou-ai/okou/issues/59454)) ([4ff20e5](https://github.com/okou-ai/okou/commit/4ff20e5df64d5e72f5147e6c0d29a9d183c50b50))


### Refactoring

* **app:** keep browser controller and selected session state private ([#59441](https://github.com/okou-ai/okou/issues/59441)) ([d56e91d](https://github.com/okou-ai/okou/commit/d56e91d516b66b1a167512ca1e00415d2059db67)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep image size choices and chat selections private ([#59452](https://github.com/okou-ai/okou/issues/59452)) ([fc5380b](https://github.com/okou-ai/okou/commit/fc5380b57cf209e131366404f3767da344a7c864)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep response feedback drafts private to each chat thread ([#59514](https://github.com/okou-ai/okou/issues/59514)) ([68a653c](https://github.com/okou-ai/okou/commit/68a653cb88b02cc853bc76b3bb2b429b7b6e7801)) [#59208](https://github.com/okou-ai/okou/issues/59208)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.1
    * @okouai/core bumped to 8.1033.1
    * @okouai/ui bumped to 1.35.0

## [0.1358.0](https://github.com/okou-ai/okou/compare/app-v0.1357.4...app-v0.1358.0) (2026-12-24)


### Features

* add svc:local-agent and local panel coding agent status and approvals ([#59411](https://github.com/okou-ai/okou/issues/59411)) ([945e959](https://github.com/okou-ai/okou/commit/945e959145ee75cf48a445d5e6e954ea2ecb4b11))
* **app:** add new year templates and a shared holiday studio ([#59174](https://github.com/okou-ai/okou/issues/59174)) ([3059573](https://github.com/okou-ai/okou/commit/3059573704622c1942a2e56df749a31b22070354))
* **core:** enable google oauth remediation by default for staff ([#59299](https://github.com/okou-ai/okou/issues/59299)) ([7ab5544](https://github.com/okou-ai/okou/commit/7ab55443324af910f55a8d68db618a5f49c02faa))
* **core:** enable reply model logos and the workspace panel shortcut for everyone ([#59316](https://github.com/okou-ai/okou/issues/59316)) ([6e09d7d](https://github.com/okou-ai/okou/commit/6e09d7d7a1107126377750e2f968234bb08f61dc))
* sort computers by recent personal access on web, ios and android ([#59347](https://github.com/okou-ai/okou/issues/59347)) ([f9b2694](https://github.com/okou-ai/okou/commit/f9b2694aa01582d64884694ea2eba8fd04e4841d))


### Bug Fixes

* **app:** bind mail actions to the draft shown in the panel ([#59333](https://github.com/okou-ai/okou/issues/59333)) ([abb9f92](https://github.com/okou-ai/okou/commit/abb9f921481eab4698cd652cc16c15e725f71995))
* **app:** navigate directly to chat from workflow create button ([#59346](https://github.com/okou-ai/okou/issues/59346)) ([2042212](https://github.com/okou-ai/okou/commit/204221235f1bfbb8260d28add2a3a220a71a7a9f))
* **app:** preserve gmail batch selections across reloads ([#59288](https://github.com/okou-ai/okou/issues/59288)) ([b4f4f0a](https://github.com/okou-ai/okou/commit/b4f4f0a4203675536434d116d51fcad673a1acfd))
* **app:** retry standalone email reviews after a workspace switch ([#59282](https://github.com/okou-ai/okou/issues/59282)) ([6ec7a63](https://github.com/okou-ai/okou/commit/6ec7a63355a3775f84b4822f045768745b25e211))
* **app:** separate gmail approval details from forwarding results ([#59292](https://github.com/okou-ai/okou/issues/59292)) ([13dadbd](https://github.com/okou-ai/okou/commit/13dadbd006a507761afe9dd98e91c8d8f38b780a))
* **app:** show holiday website templates in a responsive grid ([#59398](https://github.com/okou-ai/okou/issues/59398)) ([36ca475](https://github.com/okou-ai/okou/commit/36ca475125c964a8f498aaca26f8c059ec641332))
* **app:** unblock composer send during active IME composition ([#59345](https://github.com/okou-ai/okou/issues/59345)) ([0c82b82](https://github.com/okou-ai/okou/commit/0c82b828207e7c115ec68fc591721ea21fa59e2c))
* **ccstate:** bind lazy reads to their owners and restrict api store creation ([#59332](https://github.com/okou-ai/okou/issues/59332)) ([1687e06](https://github.com/okou-ai/okou/commit/1687e06b1be43eb4a96f6d5e81f59a223fb18643))
* **chat:** fit tall phone screenshots in inline galleries ([#59338](https://github.com/okou-ai/okou/issues/59338)) ([c4d8495](https://github.com/okou-ai/okou/commit/c4d8495aa536e9c223c95bc51d68a2b46cd32040))
* **chat:** preserve inline media and render explicit image layouts across clients ([#59410](https://github.com/okou-ai/okou/issues/59410)) ([bb203e0](https://github.com/okou-ai/okou/commit/bb203e0165408d7dc0d673be68bbc73ed2d1cc78))
* **chat:** reuse full-size previews when switching gallery images ([#59400](https://github.com/okou-ai/okou/issues/59400)) ([5bd3628](https://github.com/okou-ai/okou/commit/5bd3628d01ac76d0be6840950e1bf640fea95127))
* **mail:** offer gmail access for remaining recipients after a partial bounce ([#59280](https://github.com/okou-ai/okou/issues/59280)) ([88bae31](https://github.com/okou-ai/okou/commit/88bae319a8fa4d00de0f157f01d3b1a2d0ae6165))
* **platform:** isolate project state and ignore stale refreshes ([#59438](https://github.com/okou-ai/okou/issues/59438)) ([63710fa](https://github.com/okou-ai/okou/commit/63710faa2f49d2e61693e4642658c6aa3b01cee3)) [#59208](https://github.com/okou-ai/okou/issues/59208)


### Refactoring

* **app:** keep browser input state private to each owner ([#59432](https://github.com/okou-ai/okou/issues/59432)) ([2de81d0](https://github.com/okou-ai/okou/commit/2de81d08e8fab84ea4af0dc31200f8673722cfc0)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep chat connector state private to each card and target ([#59413](https://github.com/okou-ai/okou/issues/59413)) ([439bf8f](https://github.com/okou-ai/okou/commit/439bf8fb7142a3c8c40408a1e9da51f88269adbe))
* **app:** keep chat history, usage, drafts and project fold state private ([#59422](https://github.com/okou-ai/okou/issues/59422)) ([e5d8e71](https://github.com/okou-ai/okou/commit/e5d8e71efcfdc29c67ce37a75a7d5550d2035558)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep composer options and template preview state private ([#59350](https://github.com/okou-ai/okou/issues/59350)) ([5608dc3](https://github.com/okou-ai/okou/commit/5608dc3de0f85656d835457e7c20425ce9acdb3d)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep gmail previews and draft selection state private ([#59414](https://github.com/okou-ai/okou/issues/59414)) ([c5f9355](https://github.com/okou-ai/okou/commit/c5f9355d03db63dc54710540f64891924c42a6d9)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep transcript row models and page measurements private ([#59421](https://github.com/okou-ai/okou/issues/59421)) ([9dd07ec](https://github.com/okou-ai/okou/commit/9dd07ec2776ca0a29c86b70b917ff60dff03c8f2)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep workflow gmail mailbox state private ([#59434](https://github.com/okou-ai/okou/issues/59434)) ([d912c35](https://github.com/okou-ai/okou/commit/d912c35851ade6794afd52d102380454954c2aef)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* omit placeholder rows for empty expanded projects on web, ios, and android ([#59275](https://github.com/okou-ai/okou/issues/59275)) ([1b3cf34](https://github.com/okou-ai/okou/commit/1b3cf34125ccd1247da498cd500d12f23f35f849))
* **platform:** keep artifact sharing state private to each preview ([#59419](https://github.com/okou-ai/okou/issues/59419)) ([c7fe1dd](https://github.com/okou-ai/okou/commit/c7fe1ddd6783d769aa38ebcc0d8bc6f0303d54cb)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **platform:** keep attachment download progress private per transfer ([#59423](https://github.com/okou-ai/okou/issues/59423)) ([0ecda7a](https://github.com/okou-ai/okou/commit/0ecda7a1f0a53318c4e30bbbc3ad2618f58480ef)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **platform:** keep browser runtime and frame state private ([#59440](https://github.com/okou-ai/okou/issues/59440)) ([9991931](https://github.com/okou-ai/okou/commit/99919317cb807a40533e0b78728b3f885ccb8d44)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **platform:** keep chat browser card state private ([#59436](https://github.com/okou-ai/okou/issues/59436)) ([28546ea](https://github.com/okou-ai/okou/commit/28546ead4bb833e15f37b64f4be264ea61a627ea))
* **platform:** keep chat resource and preview state private ([#59416](https://github.com/okou-ai/okou/issues/59416)) ([e0bef57](https://github.com/okou-ai/okou/commit/e0bef5746642d9145431437f973d781403d10ad9)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **platform:** keep elicitation grant and validation state private ([#59294](https://github.com/okou-ai/okou/issues/59294)) ([8c56a26](https://github.com/okou-ai/okou/commit/8c56a26f633276ef350fb113c0e6aaae559c7eca)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **platform:** keep page and dialog state private to each owner ([#59437](https://github.com/okou-ai/okou/issues/59437)) ([0052d89](https://github.com/okou-ai/okou/commit/0052d89a8a432cf335c70d89809730c2cc691a16)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **platform:** replace shared request deadlines with owner cancellation ([#59370](https://github.com/okou-ai/okou/issues/59370)) ([f926c5b](https://github.com/okou-ai/okou/commit/f926c5b49edaa0f64fa8117b92278aa6a74ccd35)) [#59357](https://github.com/okou-ai/okou/issues/59357)


### Performance Improvements

* **platform:** refresh run estimates and data exports over ably ([#59354](https://github.com/okou-ai/okou/issues/59354)) ([0b0efec](https://github.com/okou-ai/okou/commit/0b0efecbecb2f771e2f27a583cc1bb65fb039646))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.0
    * @okouai/core bumped to 8.1033.0
    * @okouai/ui bumped to 1.34.12

## [0.1357.4](https://github.com/okou-ai/okou/compare/app-v0.1357.3...app-v0.1357.4) (2026-12-24)


### Bug Fixes

* **app:** clarify which gmail inbox a workflow will watch ([#59290](https://github.com/okou-ai/okou/issues/59290)) ([fa334a6](https://github.com/okou-ai/okou/commit/fa334a6aea6f9c8cc19d09226733b84de63b6964))
* **mail:** distinguish empty and unknown gmail attachments per message ([#59281](https://github.com/okou-ai/okou/issues/59281)) ([1b0156e](https://github.com/okou-ai/okou/commit/1b0156e63732eb1a75e6af0a49bdfd84ae02ef4f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.4
    * @okouai/core bumped to 8.1032.5
    * @okouai/ui bumped to 1.34.11

## [0.1357.3](https://github.com/okou-ai/okou/compare/app-v0.1357.2...app-v0.1357.3) (2026-12-24)


### Bug Fixes

* **app:** keep quote actions anchored while scrolling a chat ([#59296](https://github.com/okou-ai/okou/issues/59296)) ([785f1eb](https://github.com/okou-ai/okou/commit/785f1eb66c32e4eafff709899408d1f444656c14))
* **app:** measure email draft details before expanding batch rows ([#59272](https://github.com/okou-ai/okou/issues/59272)) ([7b4e8a2](https://github.com/okou-ai/okou/commit/7b4e8a2dc1f7e583b241d1576689531ccf977f4b))
* **app:** renew stale slack permissions before account linking in onboarding ([#59297](https://github.com/okou-ai/okou/issues/59297)) ([6fa9b51](https://github.com/okou-ai/okou/commit/6fa9b512259bb2b293934598c91ced0b3d8a976f))
* **platform:** refresh service notices over ably without browser polling ([#59181](https://github.com/okou-ai/okou/issues/59181)) ([d6ef0ca](https://github.com/okou-ai/okou/commit/d6ef0ca9e4d61669bbff75b1cf02494dfd378c79))


### Refactoring

* **api:** retire network capture storage and obsolete preference fields ([#59279](https://github.com/okou-ai/okou/issues/59279)) ([9585cc4](https://github.com/okou-ai/okou/commit/9585cc4ee6bce7a36872d1b66145d8639df3f48b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.3
    * @okouai/core bumped to 8.1032.4
    * @okouai/ui bumped to 1.34.10

## [0.1357.2](https://github.com/okou-ai/okou/compare/app-v0.1357.1...app-v0.1357.2) (2026-12-24)


### Bug Fixes

* **app:** attribute artifact referrals in plausible ([#59248](https://github.com/okou-ai/okou/issues/59248)) ([bb38702](https://github.com/okou-ai/okou/commit/bb387024c640d614c73b843487b56b06abc7c431))


### Refactoring

* **app:** keep composer draft and voice state private ([#59271](https://github.com/okou-ai/okou/issues/59271)) ([b5495f5](https://github.com/okou-ai/okou/commit/b5495f5be92ff693d5ce568a5bceb34cb6ef68a4)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep permission batch and device approval state private ([#59251](https://github.com/okou-ai/okou/issues/59251)) ([b886387](https://github.com/okou-ai/okou/commit/b8863873fd293df7bdf325e82176c4419dd74d98)) [#59208](https://github.com/okou-ai/okou/issues/59208)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.2
    * @okouai/core bumped to 8.1032.3
    * @okouai/ui bumped to 1.34.9

## [0.1357.1](https://github.com/okou-ai/okou/compare/app-v0.1357.0...app-v0.1357.1) (2026-12-24)


### Bug Fixes

* **app:** show the active harness version in technical run stats ([#59231](https://github.com/okou-ai/okou/issues/59231)) ([580bdae](https://github.com/okou-ai/okou/commit/580bdaed248a90f10587552b13af731cbb42f057))


### Refactoring

* **app:** keep browser display state private to its owners ([#59247](https://github.com/okou-ai/okou/issues/59247)) ([a017b9e](https://github.com/okou-ai/okou/commit/a017b9e8ef5d9304af36345c07cebb12c14c1e3d)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep voice playback state private ([#59244](https://github.com/okou-ai/okou/issues/59244)) ([7cec940](https://github.com/okou-ai/okou/commit/7cec940ffe59711d75b71f59afbc5149ce41b1dc)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **app:** keep workspace approval scope private to each request ([#59241](https://github.com/okou-ai/okou/issues/59241)) ([e8f8b30](https://github.com/okou-ai/okou/commit/e8f8b30bb6011d1f3e9fab9365abb6f5b6b99134)) [#59208](https://github.com/okou-ai/okou/issues/59208)
* **platform:** keep artifact catalog activation and reload state private ([#59245](https://github.com/okou-ai/okou/issues/59245)) ([bc47f7f](https://github.com/okou-ai/okou/commit/bc47f7f1304afc5a1e07def123a92af8a45bb294))
* **platform:** keep for you card and session state private ([#59249](https://github.com/okou-ai/okou/issues/59249)) ([c68bb10](https://github.com/okou-ai/okou/commit/c68bb109f712760d3c63be30c378596bc1114ed6)) [#59208](https://github.com/okou-ai/okou/issues/59208)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.1
    * @okouai/core bumped to 8.1032.2
    * @okouai/ui bumped to 1.34.8

## [0.1357.0](https://github.com/okou-ai/okou/compare/app-v0.1356.0...app-v0.1357.0) (2026-12-24)


### Features

* **app:** move christmas studio entry to centered top pill ([#59182](https://github.com/okou-ai/okou/issues/59182)) ([e2015b5](https://github.com/okou-ai/okou/commit/e2015b5f7c7bb639c773d2d796d563614e22db85))
* **app:** show model logos beside reply timers and keep the Okou portrait ([#59222](https://github.com/okou-ai/okou/issues/59222)) ([59c8ad3](https://github.com/okou-ai/okou/commit/59c8ad378f60fecdecb542bb7b01e3a664d62e14))


### Bug Fixes

* **app:** keep the right panel width stable when switching tools ([#59221](https://github.com/okou-ai/okou/issues/59221)) ([5e8d3c0](https://github.com/okou-ai/okou/commit/5e8d3c04f765dab9a5f6f50951a8b91f26d53fb3))
* **app:** wrap git and markdown patches with pierre diffs ([#59092](https://github.com/okou-ai/okou/issues/59092)) ([8fce3c6](https://github.com/okou-ai/okou/commit/8fce3c68e9a25b9ebcb6ff74954dc6d867f2a1fa))
* **chat:** fit gallery previews to images and group similar heights ([#59157](https://github.com/okou-ai/okou/issues/59157)) ([4fb3e38](https://github.com/okou-ai/okou/commit/4fb3e38c1bdf2cd4bbde781689a8fb27ca857e2c))


### Refactoring

* **platform:** keep image model upgrade state private to each picker ([#59239](https://github.com/okou-ai/okou/issues/59239)) ([ec1d71f](https://github.com/okou-ai/okou/commit/ec1d71f8efbfafff8a876b59dbafec43beadb02b)) [#59208](https://github.com/okou-ai/okou/issues/59208)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.0
    * @okouai/core bumped to 8.1032.1
    * @okouai/ui bumped to 1.34.7

## [0.1356.0](https://github.com/okou-ai/okou/compare/app-v0.1355.0...app-v0.1356.0) (2026-12-24)


### Features

* **app:** toggle the workspace panel with a keyboard shortcut ([#59197](https://github.com/okou-ai/okou/issues/59197)) ([fdf4144](https://github.com/okou-ai/okou/commit/fdf41446eb8258e3d2d92f0dcac3507f8f3e19d4))
* **lint:** prevent writable ccstate from escaping through return values ([#59202](https://github.com/okou-ai/okou/issues/59202)) ([bc37507](https://github.com/okou-ai/okou/commit/bc37507e0de42ce890f8d4b9adb38c8f4933cb74))


### Bug Fixes

* **app:** keep pinned previews running and remove page version invalidation ([#59184](https://github.com/okou-ai/okou/issues/59184)) ([3811391](https://github.com/okou-ai/okou/commit/381139112477e1f0c69c17c848c61069fe03a86a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.108.1
    * @okouai/core bumped to 8.1032.0
    * @okouai/ui bumped to 1.34.6

## [0.1355.0](https://github.com/okou-ai/okou/compare/app-v0.1354.3...app-v0.1355.0) (2026-12-24)


### Features

* **app:** shorten onboarding for developer landing page visitors ([#58962](https://github.com/okou-ai/okou/issues/58962)) ([26c5ed0](https://github.com/okou-ai/okou/commit/26c5ed026e621d97d10e69d384db63d7c4125e62))
* **mail:** offer optional gmail bounce checks after sending ([#58823](https://github.com/okou-ai/okou/issues/58823)) ([304a1b6](https://github.com/okou-ai/okou/commit/304a1b6395448cf3d3ad041cf643946676bfe3fa))


### Bug Fixes

* **app:** derive device task continuation from access and chat receipts ([#59162](https://github.com/okou-ai/okou/issues/59162)) ([bc79463](https://github.com/okou-ai/okou/commit/bc7946326a8fb22c9e791740493d6831d7dca5c6))
* **app:** keep the reply avatar blank while model details load ([#59177](https://github.com/okou-ai/okou/issues/59177)) ([8b24938](https://github.com/okou-ai/okou/commit/8b24938f9b01ab1b2ca5e6fba4d36f2b0c7bc1e1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.108.0
    * @okouai/core bumped to 8.1031.0
    * @okouai/ui bumped to 1.34.5

## [0.1354.3](https://github.com/okou-ai/okou/compare/app-v0.1354.2...app-v0.1354.3) (2026-12-24)


### Bug Fixes

* **app:** open an email from contact sales on the enterprise plan ([#59147](https://github.com/okou-ai/okou/issues/59147)) ([8641abf](https://github.com/okou-ai/okou/commit/8641abfaa1754c830aa6c3a0b9666445b545a976))
* **app:** reconcile device approval errors with live access and chat receipts ([#59144](https://github.com/okou-ai/okou/issues/59144)) ([37d7bc6](https://github.com/okou-ai/okou/commit/37d7bc665ca5773a0dbe1ae066439a89847d3d0c))
* **app:** unify workspace panel sizing and headers ([#59145](https://github.com/okou-ai/okou/issues/59145)) ([8871c57](https://github.com/okou-ai/okou/commit/8871c57e0809b05fe56148f40a14706892bc5386))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.107.0
    * @okouai/core bumped to 8.1030.2
    * @okouai/ui bumped to 1.34.4

## [0.1354.2](https://github.com/okou-ai/okou/compare/app-v0.1354.1...app-v0.1354.2) (2026-12-24)


### Bug Fixes

* **app:** align mobile composer tags with the send button ([#59027](https://github.com/okou-ai/okou/issues/59027)) ([6ecf37d](https://github.com/okou-ai/okou/commit/6ecf37dd768a764c5941a31fd3d0e0c0190921b7))
* **app:** show the 60-minute verification window in workspace settings ([#58979](https://github.com/okou-ai/okou/issues/58979)) ([c27ed25](https://github.com/okou-ai/okou/commit/c27ed257915ec278461224f8db3878025cf26b92))

## [0.1354.1](https://github.com/okou-ai/okou/compare/app-v0.1354.0...app-v0.1354.1) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.106.1
    * @okouai/core bumped to 8.1030.1
    * @okouai/ui bumped to 1.34.3

## [0.1354.0](https://github.com/okou-ai/okou/compare/app-v0.1353.0...app-v0.1354.0) (2026-12-23)


### Features

* **app:** promote reply model avatars to beta and label active runs ([#59069](https://github.com/okou-ai/okou/issues/59069)) ([5557696](https://github.com/okou-ai/okou/commit/555769660cc2d1d4154391752c2ad15c94aaf576))
* **platform:** reuse markdown syntax highlighting for git previews ([#59074](https://github.com/okou-ai/okou/issues/59074)) ([7f22fa5](https://github.com/okou-ai/okou/commit/7f22fa597f11d95ca37b824c35195ccde01e3973))
* show git line changes in project sidebar rows ([#59081](https://github.com/okou-ai/okou/issues/59081)) ([b2ffcd1](https://github.com/okou-ai/okou/commit/b2ffcd10dd4400a6ee4534e1aff9a763f1f9e403))


### Bug Fixes

* **android:** count draft reference names and paths in unicode code points ([#59058](https://github.com/okou-ai/okou/issues/59058)) ([032b8b0](https://github.com/okou-ai/okou/commit/032b8b0144176d9fe04be79b6261b14e399d72d4))
* **app:** let the canvas show through the template page header ([#59072](https://github.com/okou-ai/okou/issues/59072)) ([ba992d8](https://github.com/okou-ai/okou/commit/ba992d84a7336495637364437dddcf651e20a54c))
* **app:** retry failed built-in templates without losing the active draft ([#58975](https://github.com/okou-ai/okou/issues/58975)) ([b4df5e4](https://github.com/okou-ai/okou/commit/b4df5e4af3722b17b61e9d7393117b118985e945))
* **chat:** refresh git and cached events when a run finishes ([#59073](https://github.com/okou-ai/okou/issues/59073)) ([126f7ef](https://github.com/okou-ai/okou/commit/126f7ef6ecf6f1bf611615112dfb6177bf2994a6))


### Refactoring

* retire the vm6.ai preview domain ([#59067](https://github.com/okou-ai/okou/issues/59067)) ([525723d](https://github.com/okou-ai/okou/commit/525723d518938fcd6b2bdefaa4a9bf374f9f8358))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.106.0
    * @okouai/connectors bumped to 3.38.2
    * @okouai/core bumped to 8.1030.0
    * @okouai/ui bumped to 1.34.2

## [0.1353.0](https://github.com/okou-ai/okou/compare/app-v0.1352.0...app-v0.1353.0) (2026-12-23)


### Features

* **app:** clarify git status and file review in the project sidebar ([#59050](https://github.com/okou-ai/okou/issues/59050)) ([648a8ae](https://github.com/okou-ai/okou/commit/648a8aebc20aeac087e0b4d5561d57fb4a770091))
* **app:** play visible christmas studio covers from matching first frames ([#59028](https://github.com/okou-ai/okou/issues/59028)) ([dd260dd](https://github.com/okou-ai/okou/commit/dd260dd19615c3c40935e8a0943369deb5ada61f))
* **app:** warm chat history when a thread becomes active ([#59003](https://github.com/okou-ai/okou/issues/59003)) ([d9608d5](https://github.com/okou-ai/okou/commit/d9608d5b87ce1ab17e6a0e06c498d25ee615b7bc))


### Bug Fixes

* **app:** coordinate navigation and menu actions with their originating surfaces ([#58972](https://github.com/okou-ai/okou/issues/58972)) ([50b3aec](https://github.com/okou-ai/okou/commit/50b3aecadbac4b9c80d8e08b03a5d73b6dd36355))
* **app:** gate panel persistence across page navigation behind a beta switch ([#59056](https://github.com/okou-ai/okou/issues/59056)) ([abefb2e](https://github.com/okou-ai/okou/commit/abefb2e1165e6cd9b5d295ecc87cead0853867e2))
* **app:** keep mail batch previews and review snapshots with their owners ([#58961](https://github.com/okou-ai/okou/issues/58961)) ([d60dec4](https://github.com/okou-ai/okou/commit/d60dec405b4a3500f973870c0644e9922b75b696))
* **app:** release desktop tunnels and artifact library data on session replacement ([#58974](https://github.com/okou-ai/okou/issues/58974)) ([c035b96](https://github.com/okou-ai/okou/commit/c035b966fde6318d18dc88b67bce24c9e158951c))
* keep the selected git preview visible during refresh ([#59041](https://github.com/okou-ai/okou/issues/59041)) ([f2c1434](https://github.com/okou-ai/okou/commit/f2c143443335a27913bfdec4097f3521b1f9b370))


### Refactoring

* **api:** return actual host kinds in remote device directories ([#59009](https://github.com/okou-ai/okou/issues/59009)) ([1788b50](https://github.com/okou-ai/okou/commit/1788b50f1092d35d6ef9ba37b002e96d32056943))
* **runner:** remove http header and body capture from network logs ([#58978](https://github.com/okou-ai/okou/issues/58978)) ([371bd82](https://github.com/okou-ai/okou/commit/371bd82682bd6faf4f44267b83af02f34b3250d6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.105.1
    * @okouai/core bumped to 8.1029.1
    * @okouai/ui bumped to 1.34.1

## [0.1352.0](https://github.com/okou-ai/okou/compare/app-v0.1351.0...app-v0.1352.0) (2026-12-23)


### Features

* **app:** align christmas studio cards with the website and add customization ([#59019](https://github.com/okou-ai/okou/issues/59019)) ([d27a104](https://github.com/okou-ai/okou/commit/d27a104e1a97a4034fd0cd3d4a362eec0e46a189))


### Bug Fixes

* **app:** open chat emails independently of the current panel ([#59005](https://github.com/okou-ai/okou/issues/59005)) ([f8fcf00](https://github.com/okou-ai/okou/commit/f8fcf00eb0d4582ab7b4f80dc6dc2c3fafebe8d4))
* **chat:** keep media galleries stable while previews load ([#59007](https://github.com/okou-ai/okou/issues/59007)) ([ffaed2b](https://github.com/okou-ai/okou/commit/ffaed2b381f91064e22fa18d7108de56d3e823a6))

## [0.1351.0](https://github.com/okou-ai/okou/compare/app-v0.1350.0...app-v0.1351.0) (2026-12-23)


### Features

* review local project git changes over the node filesystem ([#58816](https://github.com/okou-ai/okou/issues/58816)) ([b3c9e6a](https://github.com/okou-ai/okou/commit/b3c9e6a4d6cef3a53cfcd215710d1a8f9fc3bbf3))


### Bug Fixes

* **app:** allow sending in image mode when image generation is off ([#58996](https://github.com/okou-ai/okou/issues/58996)) ([f30202f](https://github.com/okou-ai/okou/commit/f30202f65d73defd87e40da68d50f8087e1cbe43))
* **app:** own model changes and composer draft actions in commands ([#58958](https://github.com/okou-ai/okou/issues/58958)) ([b8a26e0](https://github.com/okou-ai/okou/commit/b8a26e07212a93c38d79b7918f4beaa921c8077f))
* **app:** preserve pending settings edits and scope dialog cleanup to each session ([#58951](https://github.com/okou-ai/okou/issues/58951)) ([bb39c6a](https://github.com/okou-ai/okou/commit/bb39c6a08cc7942bc85fc00977e93489530565d9))


### Refactoring

* **chat:** remove composer image annotation ([#58964](https://github.com/okou-ai/okou/issues/58964)) ([1f729c5](https://github.com/okou-ai/okou/commit/1f729c59278a9bb25692cf4e91a583c41b36e720))


### Performance Improvements

* **platform:** isolate chat reply content from run status and usage updates ([#58873](https://github.com/okou-ai/okou/issues/58873)) ([31a28de](https://github.com/okou-ai/okou/commit/31a28de1e061322e7a87f9111fae789108e83e6a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.105.0
    * @okouai/core bumped to 8.1029.0
    * @okouai/ui bumped to 1.34.0

## [0.1350.0](https://github.com/okou-ai/okou/compare/app-v0.1349.0...app-v0.1350.0) (2026-12-23)


### Features

* **app:** show model logos on chat replies behind an alpha switch ([#58966](https://github.com/okou-ai/okou/issues/58966)) ([089eb59](https://github.com/okou-ai/okou/commit/089eb5906c0aebe3a03633bc3be5ea9e859f4f57))
* **chat:** show inline images and videos in responsive galleries ([#58781](https://github.com/okou-ai/okou/issues/58781)) ([4eaa644](https://github.com/okou-ai/okou/commit/4eaa6445e343b636a4ead5a5991ceccdb2a2bcb5))


### Bug Fixes

* **app:** scope conversation drafts, read marks and thread actions to their owners ([#58946](https://github.com/okou-ai/okou/issues/58946)) ([c6ac7cf](https://github.com/okou-ai/okou/commit/c6ac7cfd5e5f633baefe1ff7c07f9a91290aa6d7))
* **app:** simplify new chat actions on the computer page ([#58952](https://github.com/okou-ai/okou/issues/58952)) ([5f0bfc8](https://github.com/okou-ai/okou/commit/5f0bfc8bbe8b50158179e5132a5ee683e662dd25))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.104.0
    * @okouai/core bumped to 8.1028.0
    * @okouai/ui bumped to 1.33.29

## [0.1349.0](https://github.com/okou-ai/okou/compare/app-v0.1348.0...app-v0.1349.0) (2026-12-23)


### Features

* **app:** add interactive websites and greeting cards to christmas studio ([#58925](https://github.com/okou-ai/okou/issues/58925)) ([d0ad42a](https://github.com/okou-ai/okou/commit/d0ad42aaed9fc151bd8eaacaa1e858e5a5e54edf))


### Bug Fixes

* **app:** bound passkey and ably requests and cancel gmail card reads on unmount ([#58938](https://github.com/okou-ai/okou/issues/58938)) ([f14d7cd](https://github.com/okou-ai/okou/commit/f14d7cd627c0d04622dad4e69358d9ba0ccb8f9a))
* **app:** recover expired session reads without replaying mutations ([#58923](https://github.com/okou-ai/okou/issues/58923)) ([8f0d904](https://github.com/okou-ai/okou/commit/8f0d9046a5d9508cff224c9a8663af2e9c48421b))
* **platform:** give billing and model reads the app lifetime ([#58948](https://github.com/okou-ai/okou/issues/58948)) ([a75be00](https://github.com/okou-ai/okou/commit/a75be0088785e6b5a0608a373f95aba4dc64c447))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.103.1
    * @okouai/core bumped to 8.1027.1
    * @okouai/ui bumped to 1.33.28

## [0.1348.0](https://github.com/okou-ai/okou/compare/app-v0.1347.2...app-v0.1348.0) (2026-12-23)


### Features

* support both remote device kind formats across clients ([#58877](https://github.com/okou-ai/okou/issues/58877)) ([dd2aafc](https://github.com/okou-ai/okou/commit/dd2aafc0a6287cf153965e2fda3db78d192781a4))


### Bug Fixes

* explain rejected workspace logo uploads in a localized toast ([#58919](https://github.com/okou-ai/okou/issues/58919)) ([06dae09](https://github.com/okou-ai/okou/commit/06dae0931d475ae4e2e106359f729813f9f7ecfd))
* limit batch chat history sync to web startup and mobile foreground entry ([#58889](https://github.com/okou-ai/okou/issues/58889)) ([eec6b2d](https://github.com/okou-ai/okou/commit/eec6b2dce7d5fb5b11bd5f9ff87a9db393085b9c))
* **workflows:** confirm the gmail mailbox before activating triggers ([#58821](https://github.com/okou-ai/okou/issues/58821)) ([4399804](https://github.com/okou-ai/okou/commit/43998043b0735c0a3bb562db5a2b58aec3d931ce))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.103.0
    * @okouai/core bumped to 8.1027.0
    * @okouai/ui bumped to 1.33.27

## [0.1347.2](https://github.com/okou-ai/okou/compare/app-v0.1347.1...app-v0.1347.2) (2026-12-23)


### Bug Fixes

* **app:** give model account rows more vertical space ([#58906](https://github.com/okou-ai/okou/issues/58906)) ([fe190e4](https://github.com/okou-ai/okou/commit/fe190e4794bdef184c07c3c677b70f1a1161f939))
* **platform:** identify failed startup reads in sentry ([#58898](https://github.com/okou-ai/okou/issues/58898)) ([827f3f9](https://github.com/okou-ai/okou/commit/827f3f9ae3e747b3837846749bd84b12c6cdbc2c))
* **platform:** treat telegram link conflicts as expected ([#58910](https://github.com/okou-ai/okou/issues/58910)) ([23607bf](https://github.com/okou-ai/okou/commit/23607bf2f3db00ee9bde8cea4fcb0f7a2e8c5185))

## [0.1347.1](https://github.com/okou-ai/okou/compare/app-v0.1347.0...app-v0.1347.1) (2026-12-23)


### Bug Fixes

* **platform:** cancel pending billing and model reads on forced upgrade ([#58881](https://github.com/okou-ai/okou/issues/58881)) ([2832ac3](https://github.com/okou-ai/okou/commit/2832ac3c40304c37dc737685178bff077c03af5f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.102.0
    * @okouai/core bumped to 8.1026.1
    * @okouai/ui bumped to 1.33.26

## [0.1347.0](https://github.com/okou-ai/okou/compare/app-v0.1346.4...app-v0.1347.0) (2026-12-23)


### Features

* **app:** add usage hints to the image model picker ([#58858](https://github.com/okou-ai/okou/issues/58858)) ([2d01ca7](https://github.com/okou-ai/okou/commit/2d01ca7b03b543c97d08e3ff1779bc80d8d8faed))


### Bug Fixes

* **app:** keep the latest reply in view after consecutive chat retries ([#58859](https://github.com/okou-ai/okou/issues/58859)) ([5f502be](https://github.com/okou-ai/okou/commit/5f502be94c66cf2cefb4ddbdd194591507a81110))
* **app:** reconcile late stop requests with chat run history ([#58870](https://github.com/okou-ai/okou/issues/58870)) ([e9fe228](https://github.com/okou-ai/okou/commit/e9fe22861ddb8cbf1cc2c5e42420a94bdeb089f3)) [#58757](https://github.com/okou-ai/okou/issues/58757)
* open presentation upgrade plans only on user click in web chat ([#58791](https://github.com/okou-ai/okou/issues/58791)) ([253be98](https://github.com/okou-ai/okou/commit/253be9889eb14b4e03e4553a5771c9fbe7a530d9))
* **platform:** share overlapping Ably token requests per connection ([#58865](https://github.com/okou-ai/okou/issues/58865)) ([b1f6e6d](https://github.com/okou-ai/okou/commit/b1f6e6d7f8d5aad5b2a9e1e1ec1d7d2cf5a5f551)) [#58756](https://github.com/okou-ai/okou/issues/58756)


### Refactoring

* retire the lark official bot integration ([#58868](https://github.com/okou-ai/okou/issues/58868)) ([f04f452](https://github.com/okou-ai/okou/commit/f04f452fe25e64725afaf908bc87daf33023f939))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.101.1
    * @okouai/core bumped to 8.1026.0
    * @okouai/ui bumped to 1.33.25

## [0.1346.4](https://github.com/okou-ai/okou/compare/app-v0.1346.3...app-v0.1346.4) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.101.0
    * @okouai/core bumped to 8.1025.3
    * @okouai/ui bumped to 1.33.24

## [0.1346.3](https://github.com/okou-ai/okou/compare/app-v0.1346.2...app-v0.1346.3) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.100.0
    * @okouai/core bumped to 8.1025.2
    * @okouai/ui bumped to 1.33.23

## [0.1346.2](https://github.com/okou-ai/okou/compare/app-v0.1346.1...app-v0.1346.2) (2026-12-23)


### Bug Fixes

* **app:** align model account quotas and simplify usage details ([#58803](https://github.com/okou-ai/okou/issues/58803)) ([bf7a73b](https://github.com/okou-ai/okou/commit/bf7a73bf620a3d16d3f4fcf61288186183522650))
* **i18n:** clarify work tool setup and skill imports across app locales ([#58805](https://github.com/okou-ai/okou/issues/58805)) ([7dad5bf](https://github.com/okou-ai/okou/commit/7dad5bf3fd1be819f58b17d3b15d022e33bce938))

## [0.1346.1](https://github.com/okou-ai/okou/compare/app-v0.1346.0...app-v0.1346.1) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1025.1
    * @okouai/ui bumped to 1.33.22

## [0.1346.0](https://github.com/okou-ai/okou/compare/app-v0.1345.0...app-v0.1346.0) (2026-12-22)


### Features

* **subscriptions:** collect usage during runs and report codex credit expiry ([#58597](https://github.com/okou-ai/okou/issues/58597)) ([fdb6294](https://github.com/okou-ai/okou/commit/fdb62946143731b195b7423f51ec597e0b08d8eb))


### Refactoring

* remove expired deployment compatibility ([#58731](https://github.com/okou-ai/okou/issues/58731)) ([e4c47bf](https://github.com/okou-ai/okou/commit/e4c47bf5141f75e12d828adf842e26029063e3bf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.99.0
    * @okouai/core bumped to 8.1025.0
    * @okouai/ui bumped to 1.33.21

## [0.1345.0](https://github.com/okou-ai/okou/compare/app-v0.1344.1...app-v0.1345.0) (2026-12-22)


### Features

* **chat:** continue with approved gmail attachments in a new run ([#58507](https://github.com/okou-ai/okou/issues/58507)) ([1fa85d0](https://github.com/okou-ai/okou/commit/1fa85d0db374f8f271e348b770ca903b3398c0ea))


### Bug Fixes

* **billing:** make usage packs optional for team subscriptions ([#58626](https://github.com/okou-ai/okou/issues/58626)) ([2a0adc6](https://github.com/okou-ai/okou/commit/2a0adc692a13b5d4978bdfcf317428c4d5bd38a5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.98.0
    * @okouai/connectors bumped to 3.38.1
    * @okouai/core bumped to 8.1024.0
    * @okouai/ui bumped to 1.33.20

## [0.1344.1](https://github.com/okou-ai/okou/compare/app-v0.1344.0...app-v0.1344.1) (2026-12-22)


### Bug Fixes

* **i18n:** align web app and authentication copy across all supported locales ([#58585](https://github.com/okou-ai/okou/issues/58585)) ([8a05871](https://github.com/okou-ai/okou/commit/8a0587151e005aa9ea226c2ade08b984cfcb25ae))


### Refactoring

* **app:** remove the chrome profile discovery timeout ([#58600](https://github.com/okou-ai/okou/issues/58600)) ([f2f29ab](https://github.com/okou-ai/okou/commit/f2f29ab94dc3296f651eded5256567fcef85b8b6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.5
    * @okouai/core bumped to 8.1023.0
    * @okouai/ui bumped to 1.33.19

## [0.1344.0](https://github.com/okou-ai/okou/compare/app-v0.1343.3...app-v0.1344.0) (2026-12-22)


### Features

* **website:** add 13 website templates and motion covers to both create entry points ([#58205](https://github.com/okou-ai/okou/issues/58205)) ([80e0c8e](https://github.com/okou-ai/okou/commit/80e0c8e58e035ee988aa18768e32ef41a74840ef))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.4
    * @okouai/connectors bumped to 3.38.0
    * @okouai/core bumped to 8.1022.0
    * @okouai/ui bumped to 1.33.18

## [0.1343.3](https://github.com/okou-ai/okou/compare/app-v0.1343.2...app-v0.1343.3) (2026-12-22)


### Bug Fixes

* **billing:** show discounts and accept promotion codes on credit purchases ([#58541](https://github.com/okou-ai/okou/issues/58541)) ([8d21437](https://github.com/okou-ai/okou/commit/8d21437526947d6c722415b8261c19108f982987))
* skip unfunded auto cron slots and show the last trigger outcome ([#58493](https://github.com/okou-ai/okou/issues/58493)) ([5fac48d](https://github.com/okou-ai/okou/commit/5fac48dbff8f42e3136470cbcacc553f5adb5965))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.3
    * @okouai/core bumped to 8.1021.0
    * @okouai/ui bumped to 1.33.17

## [0.1343.2](https://github.com/okou-ai/okou/compare/app-v0.1343.1...app-v0.1343.2) (2026-12-22)


### Bug Fixes

* **api:** return 400 for invalid morning brief updates ([#58538](https://github.com/okou-ai/okou/issues/58538)) ([c4df7f9](https://github.com/okou-ai/okou/commit/c4df7f9f84f80661bd7a798829d6fef0a7da48dd))
* **chat:** keep mobile mcp approvals native and clarify permissions across clients ([#58395](https://github.com/okou-ai/okou/issues/58395)) ([019611e](https://github.com/okou-ai/okou/commit/019611e86ec3101ca42bf472e12e0c017e4b4c0a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.2
    * @okouai/core bumped to 8.1020.0
    * @okouai/ui bumped to 1.33.16

## [0.1343.1](https://github.com/okou-ai/okou/compare/app-v0.1343.0...app-v0.1343.1) (2026-12-22)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.1
    * @okouai/connectors bumped to 3.37.3
    * @okouai/core bumped to 8.1019.2
    * @okouai/ui bumped to 1.33.15

## [0.1343.0](https://github.com/okou-ai/okou/compare/app-v0.1342.0...app-v0.1343.0) (2026-12-22)


### Features

* **mail:** preview emails and move drafts to trash through gmail mcp ([#58489](https://github.com/okou-ai/okou/issues/58489)) ([c3b5bd4](https://github.com/okou-ai/okou/commit/c3b5bd4687fc9b6036c24d3fc61a9893391d4993))


### Bug Fixes

* **app:** discard queued keys when a remote desktop paste is interrupted ([#58523](https://github.com/okou-ai/okou/issues/58523)) ([e8f7a31](https://github.com/okou-ai/okou/commit/e8f7a31a8590861f22f3c65acaa103c58b8600b4))


### Performance Improvements

* **chat:** replay thread snapshots from events and freeze visibility at creation ([#58480](https://github.com/okou-ai/okou/issues/58480)) ([29212fc](https://github.com/okou-ai/okou/commit/29212fc39209928d531f88d82e6e8b43e44655e9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.0
    * @okouai/core bumped to 8.1019.1
    * @okouai/ui bumped to 1.33.14

## [0.1342.0](https://github.com/okou-ai/okou/compare/app-v0.1341.0...app-v0.1342.0) (2026-12-22)


### Features

* recognize restricted android node hosts across device directories ([#58417](https://github.com/okou-ai/okou/issues/58417)) ([35c7303](https://github.com/okou-ai/okou/commit/35c7303e6c0ef5cbfcd4bad4930e6d0d62d5253d))


### Bug Fixes

* **app:** align connector and tool permission reviews ([#58443](https://github.com/okou-ai/okou/issues/58443)) ([3d209c5](https://github.com/okou-ai/okou/commit/3d209c5da89d2a52fa0b34e6babc2a79f5b1126c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.96.0
    * @okouai/connectors bumped to 3.37.2
    * @okouai/core bumped to 8.1019.0
    * @okouai/ui bumped to 1.33.13

## [0.1341.0](https://github.com/okou-ai/okou/compare/app-v0.1340.1...app-v0.1341.0) (2026-12-22)


### Features

* **ios:** accept recommended follow-ups from the editor, keep send as send ([#58459](https://github.com/okou-ai/okou/issues/58459)) ([970bc91](https://github.com/okou-ai/okou/commit/970bc91e1770d396ab9c41865fffadce297c3a98))


### Bug Fixes

* **runner:** preserve sandbox dns and confirmed agent oom failure reasons ([#58423](https://github.com/okou-ai/okou/issues/58423)) ([e3850b6](https://github.com/okou-ai/okou/commit/e3850b68f289813fabbea1a7502673ca9043056f)) [#58416](https://github.com/okou-ai/okou/issues/58416)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.95.0
    * @okouai/core bumped to 8.1018.1
    * @okouai/ui bumped to 1.33.12

## [0.1340.1](https://github.com/okou-ai/okou/compare/app-v0.1340.0...app-v0.1340.1) (2026-12-22)


### Bug Fixes

* **app:** clarify gmail send permissions and avoid duplicate draft previews ([#58426](https://github.com/okou-ai/okou/issues/58426)) ([62ca97c](https://github.com/okou-ai/okou/commit/62ca97cc91c2c42fe63cd82594495cb727376c1b))
* **platform:** use fibonacci backoff for chat attachment uploads ([#58425](https://github.com/okou-ai/okou/issues/58425)) ([fb73213](https://github.com/okou-ai/okou/commit/fb73213a8d57a50db8567a3fb38e2d16ce93a2cf)) [#58387](https://github.com/okou-ai/okou/issues/58387)


### Performance Improvements

* **app:** share one tooltip root across standard chat controls ([#58277](https://github.com/okou-ai/okou/issues/58277)) ([8618ade](https://github.com/okou-ai/okou/commit/8618ade598880a0d528b5a05e72f6b3799e165fe))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.94.0
    * @okouai/core bumped to 8.1018.0
    * @okouai/ui bumped to 1.33.11

## [0.1340.0](https://github.com/okou-ai/okou/compare/app-v0.1339.0...app-v0.1340.0) (2026-12-22)


### Features

* **platform:** sweep a grey okou mark while the app boots ([#58399](https://github.com/okou-ai/okou/issues/58399)) ([0fc7340](https://github.com/okou-ai/okou/commit/0fc7340e649fc9d400bbe89285540827c7bd557c))
* switch displays in live remote desktop sessions ([#58294](https://github.com/okou-ai/okou/issues/58294)) ([af57176](https://github.com/okou-ai/okou/commit/af571769e2510e3222a4be8b5cc419a45743a78c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.93.0
    * @okouai/core bumped to 8.1017.1
    * @okouai/ui bumped to 1.33.10

## [0.1339.0](https://github.com/okou-ai/okou/compare/app-v0.1338.1...app-v0.1339.0) (2026-12-22)


### Features

* **desktop:** control selected chrome profiles through okou desktop ([#58272](https://github.com/okou-ai/okou/issues/58272)) ([7f1b4ce](https://github.com/okou-ai/okou/commit/7f1b4ce7da156d72b1eede6aa092b63bb0b9ed7e))


### Bug Fixes

* **platform:** recover the browser capture clock after navigation ([#58340](https://github.com/okou-ai/okou/issues/58340)) ([35d7067](https://github.com/okou-ai/okou/commit/35d7067b3aaa8d711cc16e789a6dd9b1681d9d31))


### Refactoring

* remove mail batch send and bounce status feature switches ([#58094](https://github.com/okou-ai/okou/issues/58094)) ([11d16d6](https://github.com/okou-ai/okou/commit/11d16d6c1055b23c762a57ff08b96cee2a68a7d7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.92.0
    * @okouai/core bumped to 8.1017.0
    * @okouai/ui bumped to 1.33.9

## [0.1338.1](https://github.com/okou-ai/okou/compare/app-v0.1338.0...app-v0.1338.1) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.91.1
    * @okouai/connectors bumped to 3.37.1
    * @okouai/core bumped to 8.1016.1
    * @okouai/ui bumped to 1.33.8

## [0.1338.0](https://github.com/okou-ai/okou/compare/app-v0.1337.2...app-v0.1338.0) (2026-12-21)


### Features

* **app:** enable markdown footnotes for everyone and remove the switch ([#58267](https://github.com/okou-ai/okou/issues/58267)) ([fcd7296](https://github.com/okou-ai/okou/commit/fcd7296a04f79cf85ef30efec389b8a439e9accd))
* support per-question skipping and write-in answers in web chat ([#58218](https://github.com/okou-ai/okou/issues/58218)) ([1f65c6e](https://github.com/okou-ai/okou/commit/1f65c6e46c4d54ef1cbc2a33e51f0a864aea61bc))


### Bug Fixes

* **app:** centralize device polling delays and skip real waits in tests ([#58225](https://github.com/okou-ai/okou/issues/58225)) ([26160c3](https://github.com/okou-ai/okou/commit/26160c3a490a9f965127735d5aa2717dfe5cd818))
* isolate thread host failures and defer background diagnostics ([#58287](https://github.com/okou-ai/okou/issues/58287)) ([6cd696c](https://github.com/okou-ai/okou/commit/6cd696c5f7da752b169db462c53169dfc2ee35c6))
* **web:** match complete subdivision flags in chat titles ([#58249](https://github.com/okou-ai/okou/issues/58249)) ([934170f](https://github.com/okou-ai/okou/commit/934170f4d8a0dfca26941a30298f861233b3217b))


### Refactoring

* **app:** unify website categories and video previews under one switch ([#58266](https://github.com/okou-ai/okou/issues/58266)) ([f288c73](https://github.com/okou-ai/okou/commit/f288c7370b46d12f63941c7f5245169fd06c5027))
* **node:** replace host polling with permission, session and output events ([#58115](https://github.com/okou-ai/okou/issues/58115)) ([b36b68b](https://github.com/okou-ai/okou/commit/b36b68bd48f627edd0a32455d1c4fc34e91e75d0))
* retire seven feature switches including computers at full rollout ([#58202](https://github.com/okou-ai/okou/issues/58202)) ([f250e28](https://github.com/okou-ai/okou/commit/f250e281ae81e9eaa40d9ba6ce5500fb65ef22b4))


### Performance Improvements

* skip redundant realtime draft reads after saves ([#58186](https://github.com/okou-ai/okou/issues/58186)) ([8714c70](https://github.com/okou-ai/okou/commit/8714c70e84e9b0419325d9e8fef68adccda6aec0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.91.0
    * @okouai/core bumped to 8.1016.0
    * @okouai/ui bumped to 1.33.7

## [0.1337.2](https://github.com/okou-ai/okou/compare/app-v0.1337.1...app-v0.1337.2) (2026-12-21)


### Bug Fixes

* **app:** restore website video previews on the template page ([#58185](https://github.com/okou-ai/okou/issues/58185)) ([d69425d](https://github.com/okou-ai/okou/commit/d69425da90c3b405c6b12b7b3ecb9dd2abc7f3f1))
* **runner:** report control heartbeat failures on run completion ([#58129](https://github.com/okou-ai/okou/issues/58129)) ([8bc00e1](https://github.com/okou-ai/okou/commit/8bc00e119d8bd7bf851d60492b507cd08f9e33e3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.90.0
    * @okouai/core bumped to 8.1015.2
    * @okouai/ui bumped to 1.33.6

## [0.1337.1](https://github.com/okou-ai/okou/compare/app-v0.1337.0...app-v0.1337.1) (2026-12-21)


### Refactoring

* retire sandbox leases in favor of thread nodes (release 3) ([#58031](https://github.com/okou-ai/okou/issues/58031)) ([61248bf](https://github.com/okou-ai/okou/commit/61248bfc57630dee400d2b10203dc68bf62e9ce0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.89.0
    * @okouai/core bumped to 8.1015.1
    * @okouai/ui bumped to 1.33.5

## [0.1337.0](https://github.com/okou-ai/okou/compare/app-v0.1336.0...app-v0.1337.0) (2026-12-21)


### Features

* **api:** support native gmail mcp forwarding with google approvals ([#58111](https://github.com/okou-ai/okou/issues/58111)) ([3db77d6](https://github.com/okou-ai/okou/commit/3db77d68dfb6d0f65493f5c745652b92304804a2))
* **app:** add seven styles to the 3d & technical image category ([#57592](https://github.com/okou-ai/okou/issues/57592)) ([f0c7782](https://github.com/okou-ai/okou/commit/f0c7782edcd6499e1ca1bee60d3466d4bbb09f17))


### Refactoring

* **api:** move cron jobs to cloudflare and retire the traffic split ([#58085](https://github.com/okou-ai/okou/issues/58085)) ([98203bd](https://github.com/okou-ai/okou/commit/98203bd8ffb0e4378f7ffded94e15d34bad58a72))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.88.0
    * @okouai/connectors bumped to 3.37.0
    * @okouai/core bumped to 8.1015.0
    * @okouai/ui bumped to 1.33.4

## [0.1336.0](https://github.com/okou-ai/okou/compare/app-v0.1335.0...app-v0.1336.0) (2026-12-21)


### Features

* **app:** add six material finish styles to product & material ([#57650](https://github.com/okou-ai/okou/issues/57650)) ([a8e3cb4](https://github.com/okou-ai/okou/commit/a8e3cb499917f45c5af9cbd4349ccd6e90327896))


### Bug Fixes

* **app:** show readable form answers and option selections in chat ([#58112](https://github.com/okou-ai/okou/issues/58112)) ([a7c9462](https://github.com/okou-ai/okou/commit/a7c94624a5235c57c6dfd0d73c5e302e5b9e1709))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1014.0
    * @okouai/ui bumped to 1.33.3

## [0.1335.0](https://github.com/okou-ai/okou/compare/app-v0.1334.1...app-v0.1335.0) (2026-12-21)


### Features

* **core:** enable thread nodes by default for eligible runs ([#58077](https://github.com/okou-ai/okou/issues/58077)) ([5b7449d](https://github.com/okou-ai/okou/commit/5b7449d990e001cc2e8537008c612844aa88bf64))


### Bug Fixes

* **app:** prevent social image preview flicker on hover ([#58099](https://github.com/okou-ai/okou/issues/58099)) ([2dc58e1](https://github.com/okou-ai/okou/commit/2dc58e14087a31ad8d17ca818feca5f869a78744))
* explain full google drive storage and keep uploads retryable ([#58091](https://github.com/okou-ai/okou/issues/58091)) ([664a6ac](https://github.com/okou-ai/okou/commit/664a6acc78ae7fdf275d21a9d94d931e1441026a))


### Performance Improvements

* **app:** show social image templates while the catalog loads ([#58087](https://github.com/okou-ai/okou/issues/58087)) ([e5ce4d4](https://github.com/okou-ai/okou/commit/e5ce4d4a7e5b412584472be0fd5376659f9a9511))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.87.0
    * @okouai/core bumped to 8.1013.0
    * @okouai/ui bumped to 1.33.2

## [0.1334.1](https://github.com/okou-ai/okou/compare/app-v0.1334.0...app-v0.1334.1) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1012.0
    * @okouai/ui bumped to 1.33.1

## [0.1334.0](https://github.com/okou-ai/okou/compare/app-v0.1333.1...app-v0.1334.0) (2026-12-20)


### Features

* **app:** give template pages one two-line header with search, title type tabs and motion ([#58007](https://github.com/okou-ai/okou/issues/58007)) ([afd2c17](https://github.com/okou-ai/okou/commit/afd2c17547883a868ac5d3c0842588faac8a7abf))
* connect sandbox services through run-owned thread nodes ([#58002](https://github.com/okou-ai/okou/issues/58002)) ([99e338e](https://github.com/okou-ai/okou/commit/99e338ebcffa77a1daaa6a29f7ff26d1d6743abe))


### Bug Fixes

* **app:** isolate draft saves by page and simplify browser cancellation ([#58001](https://github.com/okou-ai/okou/issues/58001)) ([7e608ac](https://github.com/okou-ai/okou/commit/7e608acdf4c910e6fa6dab44a9ab25c16b4997a1))


### Refactoring

* remove expired deployment compatibility ([#58030](https://github.com/okou-ai/okou/issues/58030)) ([2b97965](https://github.com/okou-ai/okou/commit/2b979651514a06376aaba25140e7d3ba3c044046))
* require current node, desktop and web clients and retire quic stream pairing ([#58008](https://github.com/okou-ai/okou/issues/58008)) ([706aaf4](https://github.com/okou-ai/okou/commit/706aaf469a4435acf8d63e5edabb1befcafc1073))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.86.0
    * @okouai/browser-extension-client bumped to 0.4.7
    * @okouai/core bumped to 8.1011.0
    * @okouai/ui bumped to 1.33.0

## [0.1333.1](https://github.com/okou-ai/okou/compare/app-v0.1333.0...app-v0.1333.1) (2026-12-20)


### Refactoring

* **app:** remove node file deadlines and caller abort wrappers ([#57986](https://github.com/okou-ai/okou/issues/57986)) ([6e54855](https://github.com/okou-ai/okou/commit/6e54855763ad87e15796b2eba202845f0979104d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.85.0
    * @okouai/core bumped to 8.1010.0
    * @okouai/ui bumped to 1.32.29

## [0.1333.0](https://github.com/okou-ai/okou/compare/app-v0.1332.0...app-v0.1333.0) (2026-12-20)


### Features

* **api:** use workers for previews, add lab routing and fix app store connect signing ([#57936](https://github.com/okou-ai/okou/issues/57936)) ([2f15667](https://github.com/okou-ai/okou/commit/2f15667d817dff79edd7cf024f76602ddd297c07))
* **app:** preview image templates and create six-page brand guides ([#57972](https://github.com/okou-ai/okou/issues/57972)) ([6224934](https://github.com/okou-ai/okou/commit/6224934d27fd429feda49168037b42e06a664774))
* **app:** roll out the enterprise plan card to everyone ([#57966](https://github.com/okou-ai/okou/issues/57966)) ([7f72b04](https://github.com/okou-ai/okou/commit/7f72b046afebf5447478ec3f9b3264a24e50d21e))
* **app:** roll out the tools settings cards to everyone ([#57968](https://github.com/okou-ai/okou/issues/57968)) ([85f3a3c](https://github.com/okou-ai/okou/commit/85f3a3cdd24b43dcaa10282d1de7f8185bbb713a))


### Bug Fixes

* load shared website covers in favorites with viewer access ([#57974](https://github.com/okou-ai/okou/issues/57974)) ([42a495e](https://github.com/okou-ai/okou/commit/42a495ea7330a007776d7fc8ea1d9ab98f75df58))


### Performance Improvements

* load system guides on demand instead of mounting startup skills ([#57967](https://github.com/okou-ai/okou/issues/57967)) ([a85b883](https://github.com/okou-ai/okou/commit/a85b883f6be35516bf40996d1e388b88ca7f8701))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.84.0
    * @okouai/connectors bumped to 3.36.0
    * @okouai/core bumped to 8.1009.0
    * @okouai/ui bumped to 1.32.28

## [0.1332.0](https://github.com/okou-ai/okou/compare/app-v0.1331.8...app-v0.1332.0) (2026-12-20)


### Features

* localize relay regions from the authorized tunnel directory ([#57951](https://github.com/okou-ai/okou/issues/57951)) ([0c2a90b](https://github.com/okou-ai/okou/commit/0c2a90b8257b5396ae1910f17e6f571aa70613b7))


### Bug Fixes

* **app:** cancel node file request timers on completion ([#57950](https://github.com/okou-ai/okou/issues/57950)) ([3b4ba8e](https://github.com/okou-ai/okou/commit/3b4ba8e76831a353a1fded23728de70f3b48f60c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.83.0
    * @okouai/core bumped to 8.1008.0
    * @okouai/ui bumped to 1.32.27

## [0.1331.8](https://github.com/okou-ai/okou/compare/app-v0.1331.7...app-v0.1331.8) (2026-12-20)


### Bug Fixes

* **app:** retry failed drive picker loads when the add menu reopens ([#57925](https://github.com/okou-ai/okou/issues/57925)) ([ceb1f4f](https://github.com/okou-ai/okou/commit/ceb1f4ffdb8586c44b4429683b0b0170218e9161))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.82.0
    * @okouai/connectors bumped to 3.35.0
    * @okouai/core bumped to 8.1007.0
    * @okouai/ui bumped to 1.32.26

## [0.1331.7](https://github.com/okou-ai/okou/compare/app-v0.1331.6...app-v0.1331.7) (2026-12-20)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1006.1
    * @okouai/ui bumped to 1.32.25

## [0.1331.6](https://github.com/okou-ai/okou/compare/app-v0.1331.5...app-v0.1331.6) (2026-12-20)


### Bug Fixes

* **api:** use fetch defaults for outbound redirects across runtimes ([#57888](https://github.com/okou-ai/okou/issues/57888)) ([b0a4835](https://github.com/okou-ai/okou/commit/b0a483515ab5f585ca4fc216804d6557c5165415))
* **app:** center remote desktop on a pure black background ([#57887](https://github.com/okou-ai/okou/issues/57887)) ([857c6df](https://github.com/okou-ai/okou/commit/857c6df46997acb566c191b12ca5faa0483b0169))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.81.0
    * @okouai/connectors bumped to 3.34.2
    * @okouai/core bumped to 8.1006.0
    * @okouai/ui bumped to 1.32.24

## [0.1331.5](https://github.com/okou-ai/okou/compare/app-v0.1331.4...app-v0.1331.5) (2026-12-20)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.80.1
    * @okouai/core bumped to 8.1005.1
    * @okouai/ui bumped to 1.32.23

## [0.1331.4](https://github.com/okou-ai/okou/compare/app-v0.1331.3...app-v0.1331.4) (2026-12-19)


### Bug Fixes

* stop repeated tunnel renewals and simplify v3 session handling ([#57817](https://github.com/okou-ai/okou/issues/57817)) ([1d80bb8](https://github.com/okou-ai/okou/commit/1d80bb8d5d0e56ca0de4636280e19bcd6e38af9c))


### Refactoring

* **chat:** remove instant mode and its stored data ([#57793](https://github.com/okou-ai/okou/issues/57793)) ([e0653a8](https://github.com/okou-ai/okou/commit/e0653a8bc2198d1ba017d8a23f9562c7c2fe1ddb))
* **node:** make tunnel v3 the only transport ([#57767](https://github.com/okou-ai/okou/issues/57767)) ([48c9af8](https://github.com/okou-ai/okou/commit/48c9af8ece6abbfaae13172686da0d2495260c80))
* remove expired deployment compatibility ([#57872](https://github.com/okou-ai/okou/issues/57872)) ([3bedc5d](https://github.com/okou-ai/okou/commit/3bedc5d776f7a9c689bcf2781fe61279833d568e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.80.0
    * @okouai/core bumped to 8.1005.0
    * @okouai/ui bumped to 1.32.22

## [0.1331.3](https://github.com/okou-ai/okou/compare/app-v0.1331.2...app-v0.1331.3) (2026-12-19)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.79.1
    * @okouai/core bumped to 8.1004.2
    * @okouai/ui bumped to 1.32.21

## [0.1331.2](https://github.com/okou-ai/okou/compare/app-v0.1331.1...app-v0.1331.2) (2026-12-19)


### Refactoring

* **platform:** remove artifacts, attachments, and annotation multi-command handler waivers ([#57770](https://github.com/okou-ai/okou/issues/57770)) ([4fcb09e](https://github.com/okou-ai/okou/commit/4fcb09ed46550c290b38929c10449796c26292f3))
* **platform:** remove composer, template, and capability multi-command handler waivers ([#57772](https://github.com/okou-ai/okou/issues/57772)) ([42f588b](https://github.com/okou-ai/okou/commit/42f588b2a301d3a36da2cb8dc24a4d25ea59a6f1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.79.0
    * @okouai/core bumped to 8.1004.1
    * @okouai/ui bumped to 1.32.20

## [0.1331.1](https://github.com/okou-ai/okou/compare/app-v0.1331.0...app-v0.1331.1) (2026-12-19)


### Refactoring

* **app:** drive run diagnostics connections from chat events ([#57750](https://github.com/okou-ai/okou/issues/57750)) ([87845d3](https://github.com/okou-ai/okou/commit/87845d3036b597d5f99810a0565233f566aee4d3))
* **platform:** remove chat thread and sidebar multi-command handler waivers ([#57749](https://github.com/okou-ai/okou/issues/57749)) ([c0844b3](https://github.com/okou-ai/okou/commit/c0844b34cf0559252866f1f10f5e83735c45a2db))
* **platform:** remove connectors and agentphone multi-command handler waivers ([#57754](https://github.com/okou-ai/okou/issues/57754)) ([1ac7d54](https://github.com/okou-ai/okou/commit/1ac7d540d125e4ef9279feca435d850d49fc9951))
* **platform:** remove org, billing, and settings multi-command handler waivers ([#57762](https://github.com/okou-ai/okou/issues/57762)) ([d35c0de](https://github.com/okou-ai/okou/commit/d35c0de018225fc2f60d7fc8f28039c6855a3edf))

## [0.1331.0](https://github.com/okou-ai/okou/compare/app-v0.1330.0...app-v0.1331.0) (2026-12-19)


### Features

* review remote permissions in batches and choose grant durations ([#57698](https://github.com/okou-ai/okou/issues/57698)) ([f8a4517](https://github.com/okou-ai/okou/commit/f8a4517addf30e0762f371198e6d663f7985648f))
* **tunnel:** bridge chrome v3 control sessions through local iroh ([#57739](https://github.com/okou-ai/okou/issues/57739)) ([216ae76](https://github.com/okou-ai/okou/commit/216ae76f69468b8772dc95b300482b659e3e96a1))


### Refactoring

* **platform:** remove browser, bootstrap, and feature guide multi-command handler waivers ([#57743](https://github.com/okou-ai/okou/issues/57743)) ([e5fd758](https://github.com/okou-ai/okou/commit/e5fd758b0037127980c7a20253f0bfdca639fa2a))
* **platform:** remove onboarding multi-command handler waivers ([#57711](https://github.com/okou-ai/okou/issues/57711)) ([5a2c714](https://github.com/okou-ai/okou/commit/5a2c7146e5534abf3c760c669b7e3123daa915b3))
* **platform:** remove projects and workflows multi-command handler waivers ([#57729](https://github.com/okou-ai/okou/issues/57729)) ([2b9f114](https://github.com/okou-ai/okou/commit/2b9f114f5d9b628d24983f2e64adabf8ca2b0d64))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.78.0
    * @okouai/core bumped to 8.1004.0
    * @okouai/ui bumped to 1.32.19

## [0.1330.0](https://github.com/okou-ai/okou/compare/app-v0.1329.0...app-v0.1330.0) (2026-12-19)


### Features

* **app:** open account settings in a standalone clerk dialog ([#57710](https://github.com/okou-ai/okou/issues/57710)) ([c4d54e0](https://github.com/okou-ai/okou/commit/c4d54e03f104f6d20756de711334d0f941e8f603))


### Bug Fixes

* restore live plan updates and scope member events by workspace ([#57697](https://github.com/okou-ai/okou/issues/57697)) ([fedf570](https://github.com/okou-ai/okou/commit/fedf570f6bc9b2e8c5143425a95daa35cd2f0c5d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
    * @okouai/ui bumped to 1.32.18

## [0.1329.0](https://github.com/okou-ai/okou/compare/app-v0.1328.0...app-v0.1329.0) (2026-12-19)


### Features

* **lint:** disallow multiple ccstate command calls in a single view handler ([#57637](https://github.com/okou-ai/okou/issues/57637)) ([f34f360](https://github.com/okou-ai/okou/commit/f34f3603f12ba8f199618071283a2101b3aef283))


### Bug Fixes

* **app:** defer terminal verification until the terminal opens ([#57693](https://github.com/okou-ai/okou/issues/57693)) ([9f064ca](https://github.com/okou-ai/okou/commit/9f064ca82ecdea4966a72a8ce794e103fdb0d37a))
* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))
* use ably only to notify clients of draft changes ([#57686](https://github.com/okou-ai/okou/issues/57686)) ([fffa65d](https://github.com/okou-ai/okou/commit/fffa65df4afd026322d0d0e99be9526d79b2bdb5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.76.1
    * @okouai/core bumped to 8.1002.0
    * @okouai/ui bumped to 1.32.17

## [0.1328.0](https://github.com/okou-ai/okou/compare/app-v0.1327.0...app-v0.1328.0) (2026-12-18)


### Features

* allow multiple projects to use the same local folder ([#57656](https://github.com/okou-ai/okou/issues/57656)) ([a3943b1](https://github.com/okou-ai/okou/commit/a3943b12d5158f24b6450be83156fb3c91753fdd))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))


### Bug Fixes

* **app:** reconnect thread agent activity on visible chat updates ([#57663](https://github.com/okou-ai/okou/issues/57663)) ([4cd291b](https://github.com/okou-ai/okou/commit/4cd291b5320f9d7805df80b58c1b68e4239da38c))
* **app:** shorten the computer navigation label across locales ([#57654](https://github.com/okou-ai/okou/issues/57654)) ([3061f04](https://github.com/okou-ai/okou/commit/3061f04b9ea41979c8e3768ecfd78f6b11a65060))
* **app:** simplify run activity section headings ([#57657](https://github.com/okou-ai/okou/issues/57657)) ([dc7e20a](https://github.com/okou-ai/okou/commit/dc7e20abc36f00ebd508c2522518fe523bd271d4))
* **app:** use the same activity panel for current and previous runs ([#57655](https://github.com/okou-ai/okou/issues/57655)) ([42ebf81](https://github.com/okou-ai/okou/commit/42ebf8182e890822a68da6595a9d5cb0a442d6fe))
* **node:** replace custom tunnel, ticket and file handling with standard libraries ([#57666](https://github.com/okou-ai/okou/issues/57666)) ([da650bf](https://github.com/okou-ai/okou/commit/da650bf2c0e4063b28573fcdf0794544a29ece7c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.76.0
    * @okouai/core bumped to 8.1001.0
    * @okouai/ui bumped to 1.32.16

## [0.1327.0](https://github.com/okou-ai/okou/compare/app-v0.1326.3...app-v0.1327.0) (2026-12-18)


### Features

* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))
* **app:** extend the preview-first template page to all create entry points ([#57636](https://github.com/okou-ai/okou/issues/57636)) ([9cb8417](https://github.com/okou-ai/okou/commit/9cb841775dc6e576d20ba9b25f69141f34f0c65f))


### Refactoring

* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.75.0
    * @okouai/core bumped to 8.1000.0
    * @okouai/ui bumped to 1.32.15

## [0.1326.3](https://github.com/okou-ai/okou/compare/app-v0.1326.2...app-v0.1326.3) (2026-12-18)


### Refactoring

* **app:** let base ui restore focus after popups close ([#57630](https://github.com/okou-ai/okou/issues/57630)) ([377b857](https://github.com/okou-ai/okou/commit/377b857a87b8231f1fe24dfeccc078f431fd8622))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.74.0
    * @okouai/core bumped to 8.999.0
    * @okouai/ui bumped to 1.32.14

## [0.1326.2](https://github.com/okou-ai/okou/compare/app-v0.1326.1...app-v0.1326.2) (2026-12-18)


### Bug Fixes

* **app:** remove artifacts from the run activity panel ([#57632](https://github.com/okou-ai/okou/issues/57632)) ([9c081b2](https://github.com/okou-ai/okou/commit/9c081b2f49579f39d6681341eaa3e645550f0cd4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.73.0
    * @okouai/core bumped to 8.998.2
    * @okouai/ui bumped to 1.32.13

## [0.1326.1](https://github.com/okou-ai/okou/compare/app-v0.1326.0...app-v0.1326.1) (2026-12-18)


### Bug Fixes

* **app:** match cmd+shift+o to the okou rail ([#57618](https://github.com/okou-ai/okou/issues/57618)) ([b03c876](https://github.com/okou-ai/okou/commit/b03c87695c218e0ead89a229f080c50d65bc08af))
* **mail:** bind gmail mcp draft reviews to the original connection ([#57583](https://github.com/okou-ai/okou/issues/57583)) ([5fd885b](https://github.com/okou-ai/okou/commit/5fd885bda1f5554063280aff45c7421d90503a7d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.72.1
    * @okouai/core bumped to 8.998.1
    * @okouai/ui bumped to 1.32.12

## [0.1326.0](https://github.com/okou-ai/okou/compare/app-v0.1325.0...app-v0.1326.0) (2026-12-18)


### Features

* **app:** add social image templates and a size picker to the composer ([#57567](https://github.com/okou-ai/okou/issues/57567)) ([192f9cf](https://github.com/okou-ai/okou/commit/192f9cf5da19bc845cdec6f18805a24ec3abde5a))
* **chat:** retain the latest run activity per thread ([#57577](https://github.com/okou-ai/okou/issues/57577)) ([35745e9](https://github.com/okou-ai/okou/commit/35745e976b6170cf4837aabd0cccff9f22392109))


### Bug Fixes

* **remote-desktop:** show live iroh rtt and relay details for tunnel v3 ([#57590](https://github.com/okou-ai/okou/issues/57590)) ([5687e6e](https://github.com/okou-ai/okou/commit/5687e6e09aee691a59209c6d8702a5403a5d5ac4))


### Refactoring

* **app:** own elicitation choices and advancement in commands ([#57599](https://github.com/okou-ai/okou/issues/57599)) ([cfad9b5](https://github.com/okou-ai/okou/commit/cfad9b570eb436c898601773ba2a588d6703a7e9))
* **app:** own public oauth client invariants in the form command ([#57602](https://github.com/okou-ai/okou/issues/57602)) ([8294988](https://github.com/okou-ai/okou/commit/8294988912a6ecc9019ec7bf89f6364d9e804563))
* **app:** own template selection and draft saving in commands ([#57607](https://github.com/okou-ai/okou/issues/57607)) ([663e363](https://github.com/okou-ai/okou/commit/663e3633c8f460bdb1dafcb92a3cf481b44dd1ac))
* **app:** own workflow private confirmation in one command ([#57606](https://github.com/okou-ai/okou/issues/57606)) ([e3e549d](https://github.com/okou-ai/okou/commit/e3e549da40aa1682801406429f7ef0dd659ee420))
* retire computer access limit and remote computer update feature switches ([#57579](https://github.com/okou-ai/okou/issues/57579)) ([35443ed](https://github.com/okou-ai/okou/commit/35443edb4a1b57e874ba653f22c1962652939646))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.72.0
    * @okouai/core bumped to 8.998.0
    * @okouai/ui bumped to 1.32.11

## [0.1325.0](https://github.com/okou-ai/okou/compare/app-v0.1324.0...app-v0.1325.0) (2026-12-18)


### Features

* add inline chat options preview and selection card ([#57568](https://github.com/okou-ai/okou/issues/57568)) ([2a15166](https://github.com/okou-ai/okou/commit/2a15166c0436f3e05a41d98d9b9ccb8c4a3cc3a9))
* **app:** align team paywall upsells, plan highlights, and audit button ([#57505](https://github.com/okou-ai/okou/issues/57505)) ([e9f00e5](https://github.com/okou-ai/okou/commit/e9f00e5b05ae2f0335030a6ec6a1b7912b57ff10))


### Bug Fixes

* **connectors:** fix custom connector manual oauth follow-up issues ([#57573](https://github.com/okou-ai/okou/issues/57573)) ([4b782c3](https://github.com/okou-ai/okou/commit/4b782c311e8b1d6f822c06b84e47706c48a2c95b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.71.0
    * @okouai/core bumped to 8.997.1
    * @okouai/ui bumped to 1.32.10

## [0.1324.0](https://github.com/okou-ai/okou/compare/app-v0.1323.0...app-v0.1324.0) (2026-12-18)


### Features

* **app:** add eight material & finish cube covers and move screen print to poster ([#57474](https://github.com/okou-ai/okou/issues/57474)) ([131796f](https://github.com/okou-ai/okou/commit/131796fa6bcafc4b9a497157390374a4411df7cc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.997.0
    * @okouai/ui bumped to 1.32.9

## [0.1323.0](https://github.com/okou-ai/okou/compare/app-v0.1322.2...app-v0.1323.0) (2026-12-18)


### Features

* **app:** add five styles to the product & material image category ([#57380](https://github.com/okou-ai/okou/issues/57380)) ([e36a617](https://github.com/okou-ai/okou/commit/e36a617b09aa9876e89830d2d7fd5d73043fa759))
* **app:** show inline chat forms one question at a time ([#57509](https://github.com/okou-ai/okou/issues/57509)) ([b2aaa91](https://github.com/okou-ai/okou/commit/b2aaa916efb3d44da92530c6736e3794b5c474c1))


### Bug Fixes

* **connectors:** fix custom http mcp static oauth, public pkce clients, and runtime refresh ([#57489](https://github.com/okou-ai/okou/issues/57489)) ([a2e2a54](https://github.com/okou-ai/okou/commit/a2e2a544fe285ed57d984db3434249548a198178))


### Refactoring

* remove newTemplate feature switch ([#57515](https://github.com/okou-ai/okou/issues/57515)) ([e5c4bd9](https://github.com/okou-ai/okou/commit/e5c4bd98e0b161f7a26dfd04faa94ec9105056c8))
* remove workflow recap feature switch ([#57514](https://github.com/okou-ai/okou/issues/57514)) ([0640887](https://github.com/okou-ai/okou/commit/06408875b8da467d19a51ed3fcf4d8eb66469a0f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.70.0
    * @okouai/core bumped to 8.996.0
    * @okouai/ui bumped to 1.32.8

## [0.1322.2](https://github.com/okou-ai/okou/compare/app-v0.1322.1...app-v0.1322.2) (2026-12-18)


### Bug Fixes

* **app:** wait for loaded presentation preview frames before repainting themes ([#57519](https://github.com/okou-ai/okou/issues/57519)) ([b03d550](https://github.com/okou-ai/okou/commit/b03d5508a287127a8de758b3df9d9ee016a72c10))
* **connectors:** preserve manual secret spaces and expand web manual auth config ([#57488](https://github.com/okou-ai/okou/issues/57488)) ([2df8118](https://github.com/okou-ai/okou/commit/2df8118062f763ae48dfd3526f04768fc550243b))
* **mail:** let users retry gmail draft reads after connection timeouts ([#57507](https://github.com/okou-ai/okou/issues/57507)) ([93de91b](https://github.com/okou-ai/okou/commit/93de91b73a6a11ffb32923dc7c62d2d74969d357))
* **platform:** keep one live session output preview per thread ([#57536](https://github.com/okou-ai/okou/issues/57536)) ([f46273c](https://github.com/okou-ai/okou/commit/f46273c51c93dedac79a98790c3a165bed4f7a63))
* **platform:** remove hardcoded pricing fallbacks in plan chooser ([#57504](https://github.com/okou-ai/okou/issues/57504)) ([1014a32](https://github.com/okou-ai/okou/commit/1014a32c7d820e9fefb189e40e8cf746720a1b89))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.69.0
    * @okouai/connectors bumped to 3.34.1
    * @okouai/core bumped to 8.995.0
    * @okouai/ui bumped to 1.32.7

## [0.1322.1](https://github.com/okou-ai/okou/compare/app-v0.1322.0...app-v0.1322.1) (2026-12-18)


### Bug Fixes

* **app:** render chat markdown image and video previews as blocks ([#57502](https://github.com/okou-ai/okou/issues/57502)) ([f1580a3](https://github.com/okou-ai/okou/commit/f1580a3be872e30948478725f4dab19c42602d47))
* show invalid custom connector prefixes inline ([#57496](https://github.com/okou-ai/okou/issues/57496)) ([2e1e691](https://github.com/okou-ai/okou/commit/2e1e6915f4de669fb1f7f525e1135a624c1609c5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.68.0
    * @okouai/connectors bumped to 3.34.0
    * @okouai/core bumped to 8.994.0
    * @okouai/ui bumped to 1.32.6

## [0.1322.0](https://github.com/okou-ai/okou/compare/app-v0.1321.0...app-v0.1322.0) (2026-12-18)


### Features

* enable mail batch send and bounce status by default for all workspaces ([#57381](https://github.com/okou-ai/okou/issues/57381)) ([5b9da70](https://github.com/okou-ai/okou/commit/5b9da7045b01caf60b1ce80e98c03c10b5dc756c))


### Refactoring

* **app:** migrate mail frontend to async computed and loadable state ([#57457](https://github.com/okou-ai/okou/issues/57457)) ([243547a](https://github.com/okou-ai/okou/commit/243547aea42d1a75c7804a03bad6a4b4c9a43434))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.993.0
    * @okouai/ui bumped to 1.32.5

## [0.1321.0](https://github.com/okou-ai/okou/compare/app-v0.1320.0...app-v0.1321.0) (2026-12-18)


### Features

* **app:** remember last visited chat page on rail tab ([#57454](https://github.com/okou-ai/okou/issues/57454)) ([1dff5f3](https://github.com/okou-ai/okou/commit/1dff5f3ed196e19210fc84f2c3d26856ebdddd59))


### Bug Fixes

* **app:** hide slash suggestion menu when no items match ([#57427](https://github.com/okou-ai/okou/issues/57427)) ([59fc34f](https://github.com/okou-ai/okou/commit/59fc34f25119c8e11a84d63a507231c253c88988))

## [0.1320.0](https://github.com/okou-ai/okou/compare/app-v0.1319.1...app-v0.1320.0) (2026-12-17)


### Features

* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))


### Bug Fixes

* **connectors:** resume catalog sync with a single v5 reader ([#57389](https://github.com/okou-ai/okou/issues/57389)) ([1d10f8a](https://github.com/okou-ai/okou/commit/1d10f8a9ddf07deb69c465e5bcc23f53bd98f713))


### Refactoring

* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.67.0
    * @okouai/connectors bumped to 3.33.1
    * @okouai/core bumped to 8.992.0
    * @okouai/ui bumped to 1.32.4

## [0.1319.1](https://github.com/okou-ai/okou/compare/app-v0.1319.0...app-v0.1319.1) (2026-12-17)


### Refactoring

* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.66.1
    * @okouai/core bumped to 8.991.1
    * @okouai/ui bumped to 1.32.3

## [0.1319.0](https://github.com/okou-ai/okou/compare/app-v0.1318.0...app-v0.1319.0) (2026-12-17)


### Features

* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))
* **api:** extend the team reverification window to 60 minutes ([#57374](https://github.com/okou-ai/okou/issues/57374)) ([eebcc4b](https://github.com/okou-ai/okou/commit/eebcc4b7b5b9f09252176f234941d305987675ea))


### Bug Fixes

* **platform:** enforce unified html allowlist in markdown pipeline ([#57372](https://github.com/okou-ai/okou/issues/57372)) ([6a33a41](https://github.com/okou-ai/okou/commit/6a33a4136cff16add66ef24a94d4adfc79991225))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.66.0
    * @okouai/core bumped to 8.991.0
    * @okouai/ui bumped to 1.32.2

## [0.1318.0](https://github.com/okou-ai/okou/compare/app-v0.1317.1...app-v0.1318.0) (2026-12-17)


### Features

* **platform:** hand off unavailable gmail attachments to the chat file picker ([#57329](https://github.com/okou-ai/okou/issues/57329)) ([17d9111](https://github.com/okou-ai/okou/commit/17d9111038393d9d0043fcbb83e5e55369fe9de3))
* **platform:** restore unfinished gmail batch selections after reload ([#57343](https://github.com/okou-ai/okou/issues/57343)) ([0cf54e6](https://github.com/okou-ai/okou/commit/0cf54e68f8800473f1d69bf8cfb01220920ea6b6))
* **platform:** support click-to-reveal beats in presentation template preview ([#57341](https://github.com/okou-ai/okou/issues/57341)) ([e1c961f](https://github.com/okou-ai/okou/commit/e1c961f99c61ffcae5c5d15b56fd4635a3ca2923))


### Bug Fixes

* **platform:** restrict embedded content, controls and urls in markdown ([#57345](https://github.com/okou-ai/okou/issues/57345)) ([b8615d1](https://github.com/okou-ai/okou/commit/b8615d132b234d4fb2c366763abeed0de842d59d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.65.0
    * @okouai/core bumped to 8.990.1
    * @okouai/ui bumped to 1.32.1

## [0.1317.1](https://github.com/okou-ai/okou/compare/app-v0.1317.0...app-v0.1317.1) (2026-12-17)


### Bug Fixes

* **platform:** use antigravity logo for antigravity provider icon ([#57328](https://github.com/okou-ai/okou/issues/57328)) ([a3bcbfc](https://github.com/okou-ai/okou/commit/a3bcbfca75d87792b5a27395996c6ea4fb28c788))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.64.0
    * @okouai/core bumped to 8.990.0
    * @okouai/ui bumped to 1.32.0

## [0.1317.0](https://github.com/okou-ai/okou/compare/app-v0.1316.0...app-v0.1317.0) (2026-12-17)


### Features

* enable workflow recap by default for all workspaces ([#57315](https://github.com/okou-ai/okou/issues/57315)) ([fd59c34](https://github.com/okou-ai/okou/commit/fd59c349f346d6185bdcf46516f8bbe8f4412e0d))


### Bug Fixes

* **app:** avoid double dimming when verifying over an open dialog ([#57304](https://github.com/okou-ai/okou/issues/57304)) ([a04f470](https://github.com/okou-ai/okou/commit/a04f470b8073f93c9fb4227f2029baa9ddd29704))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.989.0
    * @okouai/ui bumped to 1.31.16

## [0.1316.0](https://github.com/okou-ai/okou/compare/app-v0.1315.1...app-v0.1316.0) (2026-12-17)


### Features

* **app:** move project picker into composer footer and fix search input ([#57235](https://github.com/okou-ai/okou/issues/57235)) ([942b67b](https://github.com/okou-ai/okou/commit/942b67b65d980ae21aea2fa639eb386dab30783f))
* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))


### Refactoring

* **app:** cancel superseded presentation preview timers ([#57294](https://github.com/okou-ai/okou/issues/57294)) ([77b3c21](https://github.com/okou-ai/okou/commit/77b3c2129b04551857d217205e1dede946112f13))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.63.0
    * @okouai/connectors bumped to 3.33.0
    * @okouai/core bumped to 8.988.1
    * @okouai/ui bumped to 1.31.15

## [0.1315.1](https://github.com/okou-ai/okou/compare/app-v0.1315.0...app-v0.1315.1) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.988.0
    * @okouai/ui bumped to 1.31.14

## [0.1315.0](https://github.com/okou-ai/okou/compare/app-v0.1314.0...app-v0.1315.0) (2026-12-17)


### Features

* version pro cloud computer limits by stripe price ([#57246](https://github.com/okou-ai/okou/issues/57246)) ([79e6e07](https://github.com/okou-ai/okou/commit/79e6e07dca566fe0741ced8cb3cf82aae319b760))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.62.0
    * @okouai/core bumped to 8.987.1
    * @okouai/ui bumped to 1.31.13

## [0.1314.0](https://github.com/okou-ai/okou/compare/app-v0.1313.5...app-v0.1314.0) (2026-12-17)


### Features

* **app:** add enterprise sales card to the plan chooser ([#57071](https://github.com/okou-ai/okou/issues/57071)) ([25c17c1](https://github.com/okou-ai/okou/commit/25c17c1071f73e56b9f1e703e0fdd4d109e7c359))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.987.0
    * @okouai/ui bumped to 1.31.12

## [0.1313.5](https://github.com/okou-ai/okou/compare/app-v0.1313.4...app-v0.1313.5) (2026-12-17)


### Bug Fixes

* **api:** read computer presence per host instead of in the host list ([#57240](https://github.com/okou-ai/okou/issues/57240)) ([c99f7d9](https://github.com/okou-ai/okou/commit/c99f7d9819843ca5fb8a729f7a05958ededfcf68))
* **platform:** treat dismissed clerk reverification as a cancelled outcome ([#57261](https://github.com/okou-ai/okou/issues/57261)) ([a7f6f53](https://github.com/okou-ai/okou/commit/a7f6f53786d2ebe53e04fe05ae560bb902bda274)) [#57218](https://github.com/okou-ai/okou/issues/57218)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.4
    * @okouai/core bumped to 8.986.4
    * @okouai/ui bumped to 1.31.11

## [0.1313.4](https://github.com/okou-ai/okou/compare/app-v0.1313.3...app-v0.1313.4) (2026-12-17)


### Bug Fixes

* **app:** make remote approval cards status-only ([#57254](https://github.com/okou-ai/okou/issues/57254)) ([f734ba1](https://github.com/okou-ai/okou/commit/f734ba15689847fdc2db247b90dd95d15314de68))

## [0.1313.3](https://github.com/okou-ai/okou/compare/app-v0.1313.2...app-v0.1313.3) (2026-12-17)


### Bug Fixes

* **platform:** use a white outlined new chat button on computers ([#57234](https://github.com/okou-ai/okou/issues/57234)) ([3693e9f](https://github.com/okou-ai/okou/commit/3693e9f05a0136e76e4d5ccdba0e273698a497e7))

## [0.1313.2](https://github.com/okou-ai/okou/compare/app-v0.1313.1...app-v0.1313.2) (2026-12-17)


### Bug Fixes

* apply org overdrafts directly to the grant that pays them off ([#57156](https://github.com/okou-ai/okou/issues/57156)) ([3f9ed3c](https://github.com/okou-ai/okou/commit/3f9ed3c5f07a32a0edf2490e14385b2561cce039))
* classify browser attachment upload failures in sentry ([#57239](https://github.com/okou-ai/okou/issues/57239)) ([b24d35b](https://github.com/okou-ai/okou/commit/b24d35b7e0c84ab783a94c40a6ae6ece9eff682b))
* unify dark-mode handling for connector and static brand icons ([#57237](https://github.com/okou-ai/okou/issues/57237)) ([f241773](https://github.com/okou-ai/okou/commit/f241773dca36486ac4d28bc23d72a9cba2f860c0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.3
    * @okouai/core bumped to 8.986.3
    * @okouai/ui bumped to 1.31.10

## [0.1313.1](https://github.com/okou-ai/okou/compare/app-v0.1313.0...app-v0.1313.1) (2026-12-17)


### Refactoring

* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.2
    * @okouai/core bumped to 8.986.2
    * @okouai/ui bumped to 1.31.9

## [0.1313.0](https://github.com/okou-ai/okou/compare/app-v0.1312.0...app-v0.1313.0) (2026-12-17)


### Features

* gate workspace security controls on team entitlements and highlight team on upgrade ([#57160](https://github.com/okou-ai/okou/issues/57160)) ([6a7506a](https://github.com/okou-ai/okou/commit/6a7506a2496792fcd2515de230cc80e2fec1b489))


### Bug Fixes

* **app:** hide the run activity panel with a container query ([#57176](https://github.com/okou-ai/okou/issues/57176)) ([72a31d7](https://github.com/okou-ai/okou/commit/72a31d70d692282cfc99dc79945ae8d1f92421ae))


### Refactoring

* **platform:** share one computer identity row across computer lists ([#57177](https://github.com/okou-ai/okou/issues/57177)) ([2890a0b](https://github.com/okou-ai/okou/commit/2890a0ba27c9aa6fc2a0710b76968827933c0cb4))
* remove expired image catalog compatibility ([#57203](https://github.com/okou-ai/okou/issues/57203)) ([20f06ba](https://github.com/okou-ai/okou/commit/20f06ba2cfa991f59aacb833f00cf635bbd5bea4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.1
    * @okouai/core bumped to 8.986.1
    * @okouai/ui bumped to 1.31.8

## [0.1312.0](https://github.com/okou-ai/okou/compare/app-v0.1311.1...app-v0.1312.0) (2026-12-16)


### Features

* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* show a private memory reflection after finishing for you ([#57163](https://github.com/okou-ai/okou/issues/57163)) ([6fd36da](https://github.com/okou-ai/okou/commit/6fd36dac204a37809f3ccb34f0e53b1912b2da2a))


### Bug Fixes

* **app:** simplify remote device approval cards ([#57150](https://github.com/okou-ai/okou/issues/57150)) ([dc7d1c3](https://github.com/okou-ai/okou/commit/dc7d1c34fdc5b7605a107823c85002af73f920ad))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.0
    * @okouai/core bumped to 8.986.0
    * @okouai/ui bumped to 1.31.7

## [0.1311.1](https://github.com/okou-ai/okou/compare/app-v0.1311.0...app-v0.1311.1) (2026-12-16)


### Refactoring

* remove legacy local development entry points ([#57126](https://github.com/okou-ai/okou/issues/57126)) ([555e71d](https://github.com/okou-ai/okou/commit/555e71dee598801802e72f57b74953a84e41f9cd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.60.1
    * @okouai/core bumped to 8.985.1
    * @okouai/ui bumped to 1.31.6

## [0.1311.0](https://github.com/okou-ai/okou/compare/app-v0.1310.1...app-v0.1311.0) (2026-12-16)


### Features

* graduate composer image controls and align chat activity and pi delegation betas ([#57123](https://github.com/okou-ai/okou/issues/57123)) ([c7cdcf4](https://github.com/okou-ai/okou/commit/c7cdcf46d85acfac3608c264f67c1154b873185d))


### Bug Fixes

* **app:** accept remote approval links missing the thread id query parameter ([#57128](https://github.com/okou-ai/okou/issues/57128)) ([d0070ef](https://github.com/okou-ai/okou/commit/d0070efb422df0ceb91bd1f60ed16e67e77cf371))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.60.0
    * @okouai/core bumped to 8.985.0
    * @okouai/ui bumped to 1.31.5

## [0.1310.1](https://github.com/okou-ai/okou/compare/app-v0.1310.0...app-v0.1310.1) (2026-12-16)


### Bug Fixes

* **app:** remove counts from presentation template tabs ([#57127](https://github.com/okou-ai/okou/issues/57127)) ([6351f59](https://github.com/okou-ai/okou/commit/6351f594721b3bf6e224fd27c8c2043533fa321e))

## [0.1310.0](https://github.com/okou-ai/okou/compare/app-v0.1309.0...app-v0.1310.0) (2026-12-16)


### Features

* **app:** add five styles to the 3d & technical image category ([#57087](https://github.com/okou-ai/okou/issues/57087)) ([60c9d1c](https://github.com/okou-ai/okou/commit/60c9d1ca830647cec017a1d520b5134608e8a072))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))


### Bug Fixes

* **app:** keep thinking summaries independent of the activity panel ([#57115](https://github.com/okou-ai/okou/issues/57115)) ([14820f0](https://github.com/okou-ai/okou/commit/14820f0ee424b3305e763e085fd05d29a570cf2c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.59.0
    * @okouai/core bumped to 8.984.0
    * @okouai/ui bumped to 1.31.4

## [0.1309.0](https://github.com/okou-ai/okou/compare/app-v0.1308.0...app-v0.1309.0) (2026-12-16)


### Features

* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))


### Bug Fixes

* **app:** keep Teams status on return and unify Works channel skeletons ([#57091](https://github.com/okou-ai/okou/issues/57091)) ([855f88f](https://github.com/okou-ai/okou/commit/855f88f4a72eb030eacf1420b1ebcf4b274ba849))
* show connectors and computers visited during the active run ([#57067](https://github.com/okou-ai/okou/issues/57067)) ([7eac140](https://github.com/okou-ai/okou/commit/7eac140a41668d062f38a16e1d02e2a90fb81971))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.58.0
    * @okouai/core bumped to 8.983.0
    * @okouai/ui bumped to 1.31.3

## [0.1308.0](https://github.com/okou-ai/okou/compare/app-v0.1307.0...app-v0.1308.0) (2026-12-16)


### Features

* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.57.0
    * @okouai/core bumped to 8.982.0
    * @okouai/ui bumped to 1.31.2

## [0.1307.0](https://github.com/okou-ai/okou/compare/app-v0.1306.0...app-v0.1307.0) (2026-12-16)


### Features

* **app:** add image category tabs and six poster templates ([#56993](https://github.com/okou-ai/okou/issues/56993)) ([ad21076](https://github.com/okou-ai/okou/commit/ad2107656974fe055343aeeebfc9549e476a4193))
* **app:** show personal cloud usage and device access on the computers page ([#56990](https://github.com/okou-ai/okou/issues/56990)) ([b5aa5bf](https://github.com/okou-ai/okou/commit/b5aa5bf6328db5075db89697372c20be2d509ecf))


### Bug Fixes

* **app:** keep for you cards visible during feed refreshes ([#57010](https://github.com/okou-ai/okou/issues/57010)) ([904aa80](https://github.com/okou-ai/okou/commit/904aa80d2c5109c56eb563ec9e893dd58c92951c))
* **app:** keep remote approval details on single lines and show full text on hover ([#57026](https://github.com/okou-ai/okou/issues/57026)) ([f3ed99c](https://github.com/okou-ai/okou/commit/f3ed99cc8e92a03f070a864f49d212be70dd4523))
* **app:** retain wallet updates during pending authorization reads ([#57007](https://github.com/okou-ai/okou/issues/57007)) ([8a12568](https://github.com/okou-ai/okou/commit/8a12568ec6ce76eb479ecdfa66044516d22d7fd3))
* share connector account signals per thread and refresh cards from ably ([#57002](https://github.com/okou-ai/okou/issues/57002)) ([e42e180](https://github.com/okou-ai/okou/commit/e42e180879aa772252009d48ecaa603a823d8190))


### Refactoring

* **app:** reconcile run activity during thread row sync ([#57013](https://github.com/okou-ai/okou/issues/57013)) ([d662ff9](https://github.com/okou-ai/okou/commit/d662ff9557453b9a8defa6cccf62a555934c7cf5))
* remove chat response feedback feature switch ([#57028](https://github.com/okou-ai/okou/issues/57028)) ([7619b7b](https://github.com/okou-ai/okou/commit/7619b7b7e5e3b318cd1f36c6c57642c84f82a775))
* remove presentationDeliveryActions feature switch ([#57027](https://github.com/okou-ai/okou/issues/57027)) ([92b5b91](https://github.com/okou-ai/okou/commit/92b5b91bf055d1c6044ec39d68134bb1aa92a1e3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.56.0
    * @okouai/core bumped to 8.981.0
    * @okouai/ui bumped to 1.31.1

## [0.1306.0](https://github.com/okou-ai/okou/compare/app-v0.1305.0...app-v0.1306.0) (2026-12-16)


### Features

* add a themed sidebar guide and an owner-only workflow picker api ([#56989](https://github.com/okou-ai/okou/issues/56989)) ([7fd9f3d](https://github.com/okou-ai/okou/commit/7fd9f3d2806fadf0b7591dac42a11644f943d9a5))
* **presentation:** refresh precision-minimal, bold-signal, and editorial-luxury preview assets ([#56999](https://github.com/okou-ai/okou/issues/56999)) ([fba4652](https://github.com/okou-ai/okou/commit/fba465251be24d2ae65a63cdbb0b279b245e2e55))
* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.55.0
    * @okouai/core bumped to 8.980.0
    * @okouai/ui bumped to 1.31.0

## [0.1305.0](https://github.com/okou-ai/okou/compare/app-v0.1304.1...app-v0.1305.0) (2026-12-16)


### Features

* **app:** autoplay visible website template previews ([#56890](https://github.com/okou-ai/okou/issues/56890)) ([59ebc37](https://github.com/okou-ai/okou/commit/59ebc375b6391aefa7b2a708394b94326f5fdc8e))


### Bug Fixes

* **app:** show the access history skeleton when filters change ([#56986](https://github.com/okou-ai/okou/issues/56986)) ([9dfa317](https://github.com/okou-ai/okou/commit/9dfa317f271b5ca1200f9058ccda0e2adabe6448))
* honor posthog choice shuffling per user in billing surveys ([#56981](https://github.com/okou-ai/okou/issues/56981)) ([70f3ea6](https://github.com/okou-ai/okou/commit/70f3ea663da34b8dd41d239b17a02dfcbdbeec72))


### Refactoring

* remove auditEvents feature switch ([#56987](https://github.com/okou-ai/okou/issues/56987)) ([d522ad0](https://github.com/okou-ai/okou/commit/d522ad0d9969084d99a23eddd1c66788b94cd789))


### Performance Improvements

* **app:** coalesce streaming chat presentation updates ([#56980](https://github.com/okou-ai/okou/issues/56980)) ([39a8b2d](https://github.com/okou-ai/okou/commit/39a8b2d42ddd4b2ae4bc80380914a26fd2f968b9))
* **app:** defer syntax highlighting for open code fences in chat ([#56971](https://github.com/okou-ai/okou/issues/56971)) ([86ec59c](https://github.com/okou-ai/okou/commit/86ec59c8725be3d1040597912fb4f5457bf739a3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.54.0
    * @okouai/core bumped to 8.979.0
    * @okouai/ui bumped to 1.30.12

## [0.1304.1](https://github.com/okou-ai/okou/compare/app-v0.1304.0...app-v0.1304.1) (2026-12-16)


### Bug Fixes

* **app:** rename newTemplate switch and fix HTML preview themes and inline images ([#56917](https://github.com/okou-ai/okou/issues/56917)) ([a164229](https://github.com/okou-ai/okou/commit/a1642296467f9a139fd0b824d727a38cc6c3fa1a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.978.1
    * @okouai/ui bumped to 1.30.11

## [0.1304.0](https://github.com/okou-ai/okou/compare/app-v0.1303.0...app-v0.1304.0) (2026-12-16)


### Features

* **app:** toggle image generation from the composer model picker ([#56929](https://github.com/okou-ai/okou/issues/56929)) ([e4b5e42](https://github.com/okou-ai/okou/commit/e4b5e4297b02d81111b9bd78875f443e7b6c6a96))
* **computer:** simplify agent access menus on web and macos ([#56927](https://github.com/okou-ai/okou/issues/56927)) ([6a245cd](https://github.com/okou-ai/okou/commit/6a245cd2d019440445591c6932bec8c6d8ce39de))
* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.978.0
    * @okouai/ui bumped to 1.30.10

## [0.1303.0](https://github.com/okou-ai/okou/compare/app-v0.1302.0...app-v0.1303.0) (2026-12-16)


### Features

* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))


### Bug Fixes

* **app:** reveal custom connector icon removal on hover ([#56862](https://github.com/okou-ai/okou/issues/56862)) ([796db13](https://github.com/okou-ai/okou/commit/796db13977dbe89144cca5850618df49633479de))
* render linux remote desktop cursors locally ([#56882](https://github.com/okou-ai/okou/issues/56882)) ([537a530](https://github.com/okou-ai/okou/commit/537a53012542646fdce90ad91e911798622516ec))
* skip archived projects when moving sidebar projects ([#56904](https://github.com/okou-ai/okou/issues/56904)) ([2ca0bf0](https://github.com/okou-ai/okou/commit/2ca0bf0fe1410edb8ebca91315bf51debf9627aa))


### Refactoring

* remove whatsapp integration feature switch ([#56903](https://github.com/okou-ai/okou/issues/56903)) ([c4abd57](https://github.com/okou-ai/okou/commit/c4abd5704e48d605308a57971388ade18314bab4))
* rename the live progress switch for all agents ([#56893](https://github.com/okou-ai/okou/issues/56893)) ([2f03766](https://github.com/okou-ai/okou/commit/2f037668b6b78f1b6ec751ee8ad5049beda3254e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.53.0
    * @okouai/core bumped to 8.977.0
    * @okouai/ui bumped to 1.30.9

## [0.1302.0](https://github.com/okou-ai/okou/compare/app-v0.1301.2...app-v0.1302.0) (2026-12-16)


### Features

* **presentation:** add mediterranean presentation template ([#56678](https://github.com/okou-ai/okou/issues/56678)) ([a7f05f3](https://github.com/okou-ai/okou/commit/a7f05f3abc6955727db8e2133e99a6804ab47492))


### Bug Fixes

* **app:** deduplicate folded remote approvals by action id ([#56847](https://github.com/okou-ai/okou/issues/56847)) ([97eacb9](https://github.com/okou-ai/okou/commit/97eacb94e337a74a23d8d8ed429dac20a242866f))
* **app:** sync the chat bottom button when scrolling over html previews ([#56880](https://github.com/okou-ai/okou/issues/56880)) ([b589c85](https://github.com/okou-ai/okou/commit/b589c85036e282346777c69bf32d3fb0d08f1d0a))


### Refactoring

* eliminate redundant signal wrappers, forwarding layers, and fix G03 connector card refetch ([#56858](https://github.com/okou-ai/okou/issues/56858)) ([39f4c2f](https://github.com/okou-ai/okou/commit/39f4c2f5feac1eb2d15db1e94ca7c1839ea4f41f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.52.0
    * @okouai/core bumped to 8.976.0
    * @okouai/ui bumped to 1.30.8

## [0.1301.2](https://github.com/okou-ai/okou/compare/app-v0.1301.1...app-v0.1301.2) (2026-12-16)


### Performance Improvements

* **app:** reduce worker startup prefetches from eight to four ([#56842](https://github.com/okou-ai/okou/issues/56842)) ([2283abb](https://github.com/okou-ai/okou/commit/2283abb34ef610a9f0e30ee1809c3b86df9a4bd6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.2
    * @okouai/core bumped to 8.975.2
    * @okouai/ui bumped to 1.30.7

## [0.1301.1](https://github.com/okou-ai/okou/compare/app-v0.1301.0...app-v0.1301.1) (2026-12-16)


### Bug Fixes

* scope computer sessions to the sidebar and use shared controls ([#56830](https://github.com/okou-ai/okou/issues/56830)) ([6407815](https://github.com/okou-ai/okou/commit/6407815d9b29a6e5ffc502dd3be093f00f2bd57f))


### Refactoring

* eliminate forwarding adapters and single-caller wrappers across api, platform, cli, and connectors ([#56829](https://github.com/okou-ai/okou/issues/56829)) ([437fa43](https://github.com/okou-ai/okou/commit/437fa43dc14d9d4fc7be9f3bb643615c27a21999))
* retire five released computer and workspace feature switches ([#56825](https://github.com/okou-ai/okou/issues/56825)) ([3277263](https://github.com/okou-ai/okou/commit/3277263857da0384e04aa86f14194eab1a378b2b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.1
    * @okouai/connectors bumped to 3.32.9
    * @okouai/core bumped to 8.975.1
    * @okouai/ui bumped to 1.30.6

## [0.1301.0](https://github.com/okou-ai/okou/compare/app-v0.1300.2...app-v0.1301.0) (2026-12-16)


### Features

* move node presence, wakes and signaling to pipe durable objects ([#56820](https://github.com/okou-ai/okou/issues/56820)) ([ad4793b](https://github.com/okou-ai/okou/commit/ad4793b06a1b48fc3092b90fd1b74d81337d6bf7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.0
    * @okouai/core bumped to 8.975.0
    * @okouai/ui bumped to 1.30.5

## [0.1300.2](https://github.com/okou-ai/okou/compare/app-v0.1300.1...app-v0.1300.2) (2026-12-16)


### Refactoring

* eliminate dead fields, passthrough wrappers, and unused branches ([#56816](https://github.com/okou-ai/okou/issues/56816)) ([85c2562](https://github.com/okou-ai/okou/commit/85c256264e7a3599d74772edf9a6018147a57ffe))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.2
    * @okouai/connectors bumped to 3.32.8
    * @okouai/core bumped to 8.974.2
    * @okouai/ui bumped to 1.30.4

## [0.1300.1](https://github.com/okou-ai/okou/compare/app-v0.1300.0...app-v0.1300.1) (2026-12-15)


### Bug Fixes

* align remote desktop connection stats and remove the idle hint ([#56815](https://github.com/okou-ai/okou/issues/56815)) ([421b295](https://github.com/okou-ai/okou/commit/421b29596e3b4f53e4fa5953e5b685bc741289c9))
* keep agent access open and group device permissions by control and network ([#56799](https://github.com/okou-ai/okou/issues/56799)) ([6328047](https://github.com/okou-ai/okou/commit/6328047b6934606e4e21de715fefa8a7b9efd974))


### Refactoring

* **app:** keep For you visible when the feed is empty ([#56743](https://github.com/okou-ai/okou/issues/56743)) ([22ccf01](https://github.com/okou-ai/okou/commit/22ccf01e7c8594568b5b765318c3f630b27f4675))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.1
    * @okouai/core bumped to 8.974.1
    * @okouai/ui bumped to 1.30.3

## [0.1300.0](https://github.com/okou-ai/okou/compare/app-v0.1299.0...app-v0.1300.0) (2026-12-15)


### Features

* report live claude code subagents and plans in the thinking popover ([#56773](https://github.com/okou-ai/okou/issues/56773)) ([5d7bb6e](https://github.com/okou-ai/okou/commit/5d7bb6e079cf4734fbad15c15b6bfaa69595a78f))
* share clipboard content over paired desktop sessions ([#56791](https://github.com/okou-ai/okou/issues/56791)) ([02b3beb](https://github.com/okou-ai/okou/commit/02b3beb5ef3459518a628357d30967c4cd8cb3c6))


### Refactoring

* eliminate dead parameters, branches, and unused metadata fields across app and api ([#56812](https://github.com/okou-ai/okou/issues/56812)) ([ea16d2c](https://github.com/okou-ai/okou/commit/ea16d2c95ca88b710cc5b297a72cd83fa02b10c9))
* eliminate redundant queries, action-block fan-out and dead exports ([#56805](https://github.com/okou-ai/okou/issues/56805)) ([0f8983a](https://github.com/okou-ai/okou/commit/0f8983a3c4dbc81f7e8d33d6d87a82879045437c))
* eliminate unused sql returning projections and dead logic across api, app, and packages ([#56814](https://github.com/okou-ai/okou/issues/56814)) ([62a7c3d](https://github.com/okou-ai/okou/commit/62a7c3d8eb34a6d11b061da3fa4b965596738aca))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.0
    * @okouai/browser-extension-client bumped to 0.4.6
    * @okouai/connectors bumped to 3.32.7
    * @okouai/core bumped to 8.974.0
    * @okouai/ui bumped to 1.30.2

## [0.1299.0](https://github.com/okou-ai/okou/compare/app-v0.1298.0...app-v0.1299.0) (2026-12-15)


### Features

* add desktop resolution controls, adaptive video bitrate and smoother input ([#56769](https://github.com/okou-ai/okou/issues/56769)) ([321bc77](https://github.com/okou-ai/okou/commit/321bc77ddc76fd149b8a880c35c70593f600d869))


### Refactoring

* **api,platform:** eliminate dead connector timing, account selection, composer, callback, and hosted site logic ([#56749](https://github.com/okou-ai/okou/issues/56749)) ([862c1f3](https://github.com/okou-ai/okou/commit/862c1f3e6095cf0562199fd9d043173a21a76c5c))
* eliminate redundant sql queries, banking polling fanout, and dead code ([#56788](https://github.com/okou-ai/okou/issues/56788)) ([44b8745](https://github.com/okou-ai/okou/commit/44b8745be0e7f417067a623c733daa4a1ccb5e19))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.49.0
    * @okouai/connectors bumped to 3.32.6
    * @okouai/core bumped to 8.973.0
    * @okouai/ui bumped to 1.30.1

## [0.1298.0](https://github.com/okou-ai/okou/compare/app-v0.1297.0...app-v0.1298.0) (2026-12-15)


### Features

* **app:** keep remote session visibility and control status in view ([#56738](https://github.com/okou-ai/okou/issues/56738)) ([638c16f](https://github.com/okou-ai/okou/commit/638c16fc3fb17338843cb4cb0f5097ff28349949))
* **app:** track global keyboard shortcuts in posthog ([#56751](https://github.com/okou-ai/okou/issues/56751)) ([1f75969](https://github.com/okou-ai/okou/commit/1f75969209f3da2245f92a9e9401cc91149de76e))
* **platform:** add stats for nerds heading to live chat diagnostics ([#56741](https://github.com/okou-ai/okou/issues/56741)) ([2a3f1ad](https://github.com/okou-ai/okou/commit/2a3f1adad2d35bcada8fad76a4402de8b8535467))
* release trickle ice and web terminals and unify computers controls ([#56746](https://github.com/okou-ai/okou/issues/56746)) ([305921e](https://github.com/okou-ai/okou/commit/305921ee6b616428203b7cbe6bbc7728a9f5c35f))


### Bug Fixes

* **app:** keep action cards visible below folded chat replies ([#56756](https://github.com/okou-ai/okou/issues/56756)) ([1aec9f8](https://github.com/okou-ai/okou/commit/1aec9f8527c86e7071141466fe287c55dbceea0e))
* **platform:** keep final replies below late-confirmed follow-ups ([#56671](https://github.com/okou-ai/okou/issues/56671)) ([ce3bca1](https://github.com/okou-ai/okou/commit/ce3bca1c4a2b93a1c0ed15d6c6be28ff1c97f208))
* start web terminals in the project folder with the configured login shell ([#56761](https://github.com/okou-ai/okou/issues/56761)) ([345fef7](https://github.com/okou-ai/okou/commit/345fef7ae7f662b0fdfb6d0cc9fd422c4475e7a0))


### Refactoring

* remove subscription promotion codes feature switch ([#56753](https://github.com/okou-ai/okou/issues/56753)) ([f1d7c01](https://github.com/okou-ai/okou/commit/f1d7c0139613dd55d50e438535a7af2b85ae0a93))


### Performance Improvements

* **platform:** streamline sidebar updates and exclude hidden chats ([#56755](https://github.com/okou-ai/okou/issues/56755)) ([95ca596](https://github.com/okou-ai/okou/commit/95ca596e1ec2592a80e606b2ca80689226e5158e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.48.0
    * @okouai/core bumped to 8.972.0
    * @okouai/ui bumped to 1.30.0

## [0.1297.0](https://github.com/okou-ai/okou/compare/app-v0.1296.0...app-v0.1297.0) (2026-12-15)


### Features

* **app:** move access history into settings ([#56226](https://github.com/okou-ai/okou/issues/56226)) ([b57c53a](https://github.com/okou-ai/okou/commit/b57c53ac30bd7ec327863eb64d56b1049b552eac))
* collect codex quota and plan in the running sandbox ([#56281](https://github.com/okou-ai/okou/issues/56281)) ([0c7d3c7](https://github.com/okou-ai/okou/commit/0c7d3c78bb08cfa6ae9509993aa8cca7848d85d6))


### Bug Fixes

* **app:** fit the linux install command without scrollbars ([#56733](https://github.com/okou-ai/okou/issues/56733)) ([d6d6fd0](https://github.com/okou-ai/okou/commit/d6d6fd0783ed6a7dbb99eab9af00451416734667))
* **app:** include shared computers in chat mentions ([#56728](https://github.com/okou-ai/okou/issues/56728)) ([64b3636](https://github.com/okou-ai/okou/commit/64b3636b16cc7e0161032dc9b3aacd53b3f85ff0))
* **app:** match the credits menu skeleton to the quest list ([#56667](https://github.com/okou-ai/okou/issues/56667)) ([4420d9e](https://github.com/okou-ai/okou/commit/4420d9e6decb561b46f870cf890234c6d7a6dcc8))
* **app:** move connection controls beside the desktop chat menu ([#56663](https://github.com/okou-ai/okou/issues/56663)) ([55d5a3c](https://github.com/okou-ai/okou/commit/55d5a3c3401ad5cba058ba0bfc40fca279dc7ce0))


### Refactoring

* **platform:** reuse active chat indicators on the computers page ([#56644](https://github.com/okou-ai/okou/issues/56644)) ([4cedf24](https://github.com/okou-ai/okou/commit/4cedf24291082934abb1aa550fb7d15c8136c1bd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.47.0
    * @okouai/core bumped to 8.971.0
    * @okouai/ui bumped to 1.29.33

## [0.1296.0](https://github.com/okou-ai/okou/compare/app-v0.1295.0...app-v0.1296.0) (2026-12-15)


### Features

* **app:** add in-page fullscreen to the cloud browser sidebar ([#56600](https://github.com/okou-ai/okou/issues/56600)) ([77d26b5](https://github.com/okou-ai/okou/commit/77d26b58a494bcdb3fe723b2128e4fd425c53e6b))
* **app:** enable composer tray categories for everyone ([#56605](https://github.com/okou-ai/okou/issues/56605)) ([09ad087](https://github.com/okou-ai/okou/commit/09ad087657e6df8d6645670297b6e5af3fadfd74))
* **app:** show workflow overview with triggers and recap flow ([#56597](https://github.com/okou-ai/okou/issues/56597)) ([79d52dc](https://github.com/okou-ai/okou/commit/79d52dc7696f3d8f86dfa375dfa7dd785efd84a8))
* reverify sensitive grants and audit web terminal and desktop access ([#56554](https://github.com/okou-ai/okou/issues/56554)) ([1d86393](https://github.com/okou-ai/okou/commit/1d863930f12a16bac46893eb9fde3fc80c307529))


### Bug Fixes

* **app:** preserve scroll position when reopening chats with html previews ([#56590](https://github.com/okou-ai/okou/issues/56590)) ([dac127f](https://github.com/okou-ai/okou/commit/dac127fe23904f812b6b725d94536071f19503b9))
* **app:** preview project deletion locally and reduce large test fixtures ([#56604](https://github.com/okou-ai/okou/issues/56604)) ([b8c5b13](https://github.com/okou-ai/okou/commit/b8c5b134f9a02d2abd0b17bc2ccf1bbd22eb5a73))


### Refactoring

* **platform:** always skip folders pasted or dropped into chat ([#56607](https://github.com/okou-ai/okou/issues/56607)) ([6fc5b2b](https://github.com/okou-ai/okou/commit/6fc5b2b9ac134a6898ded88aefa5201d3e1da184))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.46.0
    * @okouai/core bumped to 8.970.0
    * @okouai/ui bumped to 1.29.32

## [0.1295.0](https://github.com/okou-ai/okou/compare/app-v0.1294.0...app-v0.1295.0) (2026-12-15)


### Features

* limit audit history to three recent events outside team plans ([#56569](https://github.com/okou-ai/okou/issues/56569)) ([cd24ee1](https://github.com/okou-ai/okou/commit/cd24ee123087bb67d26b098b1077eff1007a269b))
* replace novnc with paired remote desktop video streaming ([#56568](https://github.com/okou-ai/okou/issues/56568)) ([7d1bf44](https://github.com/okou-ai/okou/commit/7d1bf445310c04f3c7b948b705977f872e484c4c))


### Bug Fixes

* **app:** make chat html preview backgrounds transparent by default ([#56563](https://github.com/okou-ai/okou/issues/56563)) ([63b46da](https://github.com/okou-ai/okou/commit/63b46da274bd19e1ec93cf07eef0c149ea5e4b87))
* **app:** size credit expiry reminders to their content ([#56217](https://github.com/okou-ai/okou/issues/56217)) ([548d5e8](https://github.com/okou-ai/okou/commit/548d5e89291c294f5bb44835964c84bba4782600))


### Refactoring

* **platform:** keep the live usage popover read-only ([#56565](https://github.com/okou-ai/okou/issues/56565)) ([8a2e0e9](https://github.com/okou-ai/okou/commit/8a2e0e961e4ab4fe6d6b4ca2c167fd72a7e85786))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.45.0
    * @okouai/core bumped to 8.969.0
    * @okouai/ui bumped to 1.29.31

## [0.1294.0](https://github.com/okou-ai/okou/compare/app-v0.1293.0...app-v0.1294.0) (2026-12-15)


### Features

* **app:** offer macos and linux setup on the channels computer card ([#56547](https://github.com/okou-ai/okou/issues/56547)) ([05d6bda](https://github.com/okou-ai/okou/commit/05d6bda70a8808d9a61aed8c5083947923c5ce3d))
* **app:** show direct and relay connections in computer network details ([#56552](https://github.com/okou-ai/okou/issues/56552)) ([1d67337](https://github.com/okou-ai/okou/commit/1d67337ff0a4accc9399ead1941251cc687380ab))
* probe the live sandbox and control the current run from the usage panel ([#56433](https://github.com/okou-ai/okou/issues/56433)) ([c93d337](https://github.com/okou-ai/okou/commit/c93d337cfa487d532e5887fd03c84e302f1f20b6))


### Bug Fixes

* **app:** show only the latest recap for each workflow in a chat run ([#56446](https://github.com/okou-ai/okou/issues/56446)) ([0cb429d](https://github.com/okou-ai/okou/commit/0cb429d02e25e9922232b49bd89be8a25e7e8b81))
* **mail:** stream draft reviews by batch id ([#56442](https://github.com/okou-ai/okou/issues/56442)) ([4b2b29e](https://github.com/okou-ai/okou/commit/4b2b29ec44d4d5d6a10f97b8142f506b4ed5f230))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.44.0
    * @okouai/core bumped to 8.968.0
    * @okouai/ui bumped to 1.29.30

## [0.1293.0](https://github.com/okou-ai/okou/compare/app-v0.1292.0...app-v0.1293.0) (2026-12-15)


### Features

* **app:** render static html previews in chat replies under the markdown switch ([#56327](https://github.com/okou-ai/okou/issues/56327)) ([d77f705](https://github.com/okou-ai/okou/commit/d77f70565a82c7131786d9a3b38391cbf34863b0))


### Bug Fixes

* classify antigravity account verification failures ([#56381](https://github.com/okou-ai/okou/issues/56381)) ([8096cdd](https://github.com/okou-ai/okou/commit/8096cdd5c8b246bc6c6b133e1b509220c906eff7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.43.1
    * @okouai/core bumped to 8.967.0
    * @okouai/ui bumped to 1.29.29

## [0.1292.0](https://github.com/okou-ai/okou/compare/app-v0.1291.2...app-v0.1292.0) (2026-12-15)


### Features

* **website:** add twelve wave-1 industry website templates to the picker ([#56357](https://github.com/okou-ai/okou/issues/56357)) ([45a78fd](https://github.com/okou-ai/okou/commit/45a78fdc6d2b2c0227879d5316c016acd957a77b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.966.0
    * @okouai/ui bumped to 1.29.28

## [0.1291.2](https://github.com/okou-ai/okou/compare/app-v0.1291.1...app-v0.1291.2) (2026-12-15)


### Refactoring

* **platform:** consolidate workflow automation forms and shared helpers ([#56404](https://github.com/okou-ai/okou/issues/56404)) ([d86b69f](https://github.com/okou-ai/okou/commit/d86b69f0e3b21f9942993293d674482074f94452))
* **platform:** eliminate redundant billing, workspace, settings, and permissions logic ([#56385](https://github.com/okou-ai/okou/issues/56385)) ([d91ed7a](https://github.com/okou-ai/okou/commit/d91ed7a3fc5ec9059c690b54639d73dc1180565d))
* **platform:** unify connector connect, account dialog, and custom connector flows ([#56396](https://github.com/okou-ai/okou/issues/56396)) ([baefe31](https://github.com/okou-ai/okou/commit/baefe319a5985e722471f31600d540dd8d44c096))
* remove expired deployment compatibility ([#56405](https://github.com/okou-ai/okou/issues/56405)) ([e89de76](https://github.com/okou-ai/okou/commit/e89de7640759aaa9e10f1d52e5d0b6ec8688ec07))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.43.0
    * @okouai/core bumped to 8.965.2
    * @okouai/ui bumped to 1.29.27

## [0.1291.1](https://github.com/okou-ai/okou/compare/app-v0.1291.0...app-v0.1291.1) (2026-12-14)


### Performance Improvements

* speed up resource cold starts with realtime signaling and trickle ice ([#56360](https://github.com/okou-ai/okou/issues/56360)) ([24b9d13](https://github.com/okou-ai/okou/commit/24b9d132d5475258c36676377a9215ee0108bc9b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.42.1
    * @okouai/core bumped to 8.965.1
    * @okouai/ui bumped to 1.29.26

## [0.1291.0](https://github.com/okou-ai/okou/compare/app-v0.1290.0...app-v0.1291.0) (2026-12-14)


### Features

* bring active tasks and shared devices together behind the computers beta ([#56349](https://github.com/okou-ai/okou/issues/56349)) ([9fda1d3](https://github.com/okou-ai/okou/commit/9fda1d33c5f3765d739eb0f35998324187cd3c2f))
* use native remote desktop for owners and shared users without vnc fallback ([#56352](https://github.com/okou-ai/okou/issues/56352)) ([448cf03](https://github.com/okou-ai/okou/commit/448cf034a644116b449869c4ea0074b4369cc76a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.42.0
    * @okouai/core bumped to 8.965.0
    * @okouai/ui bumped to 1.29.25

## [0.1290.0](https://github.com/okou-ai/okou/compare/app-v0.1289.0...app-v0.1290.0) (2026-12-14)


### Features

* add the culture stickerbomb website template to the picker ([#56237](https://github.com/okou-ai/okou/issues/56237)) ([6281c32](https://github.com/okou-ai/okou/commit/6281c3267425b886debcdcde1fc8c8aedc32ed18))
* show stripe discounts and accept promotion codes for plans and cloud computers ([#56320](https://github.com/okou-ai/okou/issues/56320)) ([c6f7070](https://github.com/okou-ai/okou/commit/c6f7070610f7e701e1017056369c6d61723f6335))


### Bug Fixes

* **app:** let users select project folders without granting agent access ([#56348](https://github.com/okou-ai/okou/issues/56348)) ([00fce51](https://github.com/okou-ai/okou/commit/00fce5109e27f0b9bae8c5e793cd09a613c42695))
* **app:** refine workflow recap hover and make connectors read-only ([#56323](https://github.com/okou-ai/okou/issues/56323)) ([fe7b9df](https://github.com/okou-ai/okou/commit/fe7b9dfd0c48298e70ec8754f690aaf206df96e5))
* **app:** show a skeleton while live output speed loads ([#56326](https://github.com/okou-ai/okou/issues/56326)) ([e4a4144](https://github.com/okou-ai/okou/commit/e4a4144a8ab7107433c2c0939b03c221de3d914a))
* **platform:** skip folders pasted or dropped into the chat composer ([#56342](https://github.com/okou-ai/okou/issues/56342)) ([2088f34](https://github.com/okou-ai/okou/commit/2088f342cde0a562c91590a7dd2babe025f631f2))


### Performance Improvements

* **platform:** load ghostty on the first terminal snapshot ([#56343](https://github.com/okou-ai/okou/issues/56343)) ([0482f2b](https://github.com/okou-ai/okou/commit/0482f2b1aca42b361eef8b54a55557e9b5d1a5a0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.41.0
    * @okouai/core bumped to 8.964.0
    * @okouai/ui bumped to 1.29.24

## [0.1289.0](https://github.com/okou-ai/okou/compare/app-v0.1288.0...app-v0.1289.0) (2026-12-14)


### Features

* **billing:** price team from stripe and preserve existing subscription fees ([#56314](https://github.com/okou-ai/okou/issues/56314)) ([1e59f6d](https://github.com/okou-ai/okou/commit/1e59f6d989d50d45f4950d847efcb4f6d138700e))
* parse and display claude model-scoped weekly subscription usage ([#56286](https://github.com/okou-ai/okou/issues/56286)) ([3101410](https://github.com/okou-ai/okou/commit/31014100a8e8974885de46bb94495c190e2034de))
* stream native mac and linux desktops over paired node sessions ([#56283](https://github.com/okou-ai/okou/issues/56283)) ([1ac527c](https://github.com/okou-ai/okou/commit/1ac527c7961a08ca243c030cf1a30800d9ecc47e))


### Bug Fixes

* **app:** let users retry failed chat messages with the original event id ([#56293](https://github.com/okou-ai/okou/issues/56293)) ([5be45d7](https://github.com/okou-ai/okou/commit/5be45d7824c52e1574160ae2543c3318b36d3ee7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.40.0
    * @okouai/core bumped to 8.963.0
    * @okouai/ui bumped to 1.29.23

## [0.1288.0](https://github.com/okou-ai/okou/compare/app-v0.1287.0...app-v0.1288.0) (2026-12-14)


### Features

* clarify mcp form responses and streamline choice cards ([#56240](https://github.com/okou-ai/okou/issues/56240)) ([4bc0475](https://github.com/okou-ai/okou/commit/4bc04758bf6a5a61a66140a5ef98aaca6d5ac3ed))


### Bug Fixes

* **app:** load live run diagnostics only when the thinking popover opens ([#56277](https://github.com/okou-ai/okou/issues/56277)) ([5e64d40](https://github.com/okou-ai/okou/commit/5e64d40547c7f9398ce9401fb2ed888ebcbb37b0))


### Refactoring

* **app,api-contracts:** remove offline /activities/inspect log inspector ([#56292](https://github.com/okou-ai/okou/issues/56292)) ([6c0ad4d](https://github.com/okou-ai/okou/commit/6c0ad4d69d3ebc6a9d043d5241e440929ac1b4b5))
* **app:** name onboarding and checkout events by acquisition purpose ([#56274](https://github.com/okou-ai/okou/issues/56274)) ([a7f0144](https://github.com/okou-ai/okou/commit/a7f014462d1485faff3dd66dd852525296a2d0f1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.39.0
    * @okouai/core bumped to 8.962.1
    * @okouai/ui bumped to 1.29.22

## [0.1287.0](https://github.com/okou-ai/okou/compare/app-v0.1286.0...app-v0.1287.0) (2026-12-14)


### Features

* show workflow recap cards in chat and workflow details ([#56200](https://github.com/okou-ai/okou/issues/56200)) ([8ff091b](https://github.com/okou-ai/okou/commit/8ff091bc2a193344b141b06f4c6f679ea6aec8b5))


### Bug Fixes

* **app:** align the project row with the open capability tray ([#56244](https://github.com/okou-ai/okou/issues/56244)) ([1ea6894](https://github.com/okou-ai/okou/commit/1ea689403094a41977b9848a3895daf5fc290979))
* **app:** keep emoji inline in project titles ([#56257](https://github.com/okou-ai/okou/issues/56257)) ([9cf2168](https://github.com/okou-ai/okou/commit/9cf21687010b78abe617387af3dde1959a5f9d43))
* **app:** keep node network charts compact on wide dashboards ([#56261](https://github.com/okou-ai/okou/issues/56261)) ([2aec82f](https://github.com/okou-ai/okou/commit/2aec82f98684772b515157feed4d57c30670b9eb))
* **app:** link to vnc setup when the remote desktop is unreachable ([#56262](https://github.com/okou-ai/okou/issues/56262)) ([847721a](https://github.com/okou-ai/okou/commit/847721a15ae3fdab95ba8975b227750bc1437ee5))
* **app:** preserve the work header and remove the run estimate popover ([#56260](https://github.com/okou-ai/okou/issues/56260)) ([e1f15b6](https://github.com/okou-ai/okou/commit/e1f15b65229a108f92dccdd6390f67726931f91d))
* **app:** show estimated credits on every plan for okou auto runs ([#56266](https://github.com/okou-ai/okou/issues/56266)) ([1a69897](https://github.com/okou-ai/okou/commit/1a69897ad0ba9cdb48c34b5e399eb57978b80cda))


### Refactoring

* **app:** simplify the security audit log and remove filter controls ([#56258](https://github.com/okou-ai/okou/issues/56258)) ([3e94f18](https://github.com/okou-ai/okou/commit/3e94f183eda964e63e1e6d9752719722b211b04b))
* retire the node tunnel loopback transport ([#56235](https://github.com/okou-ai/okou/issues/56235)) ([a5b4b3f](https://github.com/okou-ai/okou/commit/a5b4b3f1e7af106a7b1d621c974162d1187d1e99))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.38.0
    * @okouai/core bumped to 8.962.0
    * @okouai/ui bumped to 1.29.21

## [0.1286.0](https://github.com/okou-ai/okou/compare/app-v0.1285.0...app-v0.1286.0) (2026-12-14)


### Features

* **api:** calibrate future run estimates from settled usage ([#56202](https://github.com/okou-ai/okou/issues/56202)) ([9bae237](https://github.com/okou-ai/okou/commit/9bae237279ff5f36361a6229e8a52fdeef653734))
* **app:** open remote nodes in a shared sidebar and stop directory polling ([#56203](https://github.com/okou-ai/okou/issues/56203)) ([18001c5](https://github.com/okou-ai/okou/commit/18001c56af535c80fe8103a1c12e344613caca43))


### Bug Fixes

* **app:** show a fallback cursor when VNC provides no visible pointer ([#56232](https://github.com/okou-ai/okou/issues/56232)) ([9892c7b](https://github.com/okou-ai/okou/commit/9892c7b139624208b6560b33c5cb6e0c257596ea))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.37.0
    * @okouai/core bumped to 8.961.0
    * @okouai/ui bumped to 1.29.20

## [0.1285.0](https://github.com/okou-ai/okou/compare/app-v0.1284.0...app-v0.1285.0) (2026-12-14)


### Features

* **app:** gate website categories separately in the composer tray ([#56224](https://github.com/okou-ai/okou/issues/56224)) ([5dee68c](https://github.com/okou-ai/okou/commit/5dee68cad8130ec4435758ce91520abb18199562))


### Bug Fixes

* **app:** fit project names and device paths in the composer and picker ([#56213](https://github.com/okou-ai/okou/issues/56213)) ([f0cb1bb](https://github.com/okou-ai/okou/commit/f0cb1bb4907d7b97fae6a9a5df1eb3d8558f57a1))
* **app:** make subtitles opt-in for narrated presentation videos ([#56193](https://github.com/okou-ai/okou/issues/56193)) ([845ce81](https://github.com/okou-ai/okou/commit/845ce816218f1efa5becb3ae5b7fada85bce7133))


### Refactoring

* remove composer placeholder feature switch ([#56223](https://github.com/okou-ai/okou/issues/56223)) ([2f0100d](https://github.com/okou-ai/okou/commit/2f0100dd3e74809a30a20d2e9a9a48df13e966c4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.960.0
    * @okouai/ui bumped to 1.29.19

## [0.1284.0](https://github.com/okou-ai/okou/compare/app-v0.1283.0...app-v0.1284.0) (2026-12-14)


### Features

* **app:** streamline project computer and folder selection ([#56212](https://github.com/okou-ai/okou/issues/56212)) ([97d4e42](https://github.com/okou-ai/okou/commit/97d4e422888b7d0480a69bd32f4f1a0060f958a7))
* simplify activity history and group permission grants by request ([#56201](https://github.com/okou-ai/okou/issues/56201)) ([8acc391](https://github.com/okou-ai/okou/commit/8acc391b685816c90edb8e066f0f175351ac7cc1))


### Bug Fixes

* **browser:** retain live session on revalidation and simplify frame diagnostics ([#56174](https://github.com/okou-ai/okou/issues/56174)) ([46b85c4](https://github.com/okou-ai/okou/commit/46b85c48a5f39de4ae53bc79aedd3574e5328395))
* open thinking indicator stats on click ([#56205](https://github.com/okou-ai/okou/issues/56205)) ([27baf2f](https://github.com/okou-ai/okou/commit/27baf2fe1b7bcc70570da032a8f844d7030b19bc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.36.0
    * @okouai/core bumped to 8.959.1
    * @okouai/ui bumped to 1.29.18

## [0.1283.0](https://github.com/okou-ai/okou/compare/app-v0.1282.0...app-v0.1283.0) (2026-12-14)


### Features

* **app:** choose projects above the composer and collapse queued automations ([#56188](https://github.com/okou-ai/okou/issues/56188)) ([ecf72bf](https://github.com/okou-ai/okou/commit/ecf72bf7d24a22cc3df90e598858bc13b352588d))
* **app:** show an estimated duration while an okou auto artifact run works ([#55714](https://github.com/okou-ai/okou/issues/55714)) ([372239c](https://github.com/okou-ai/okou/commit/372239cdaaa877b52b08f787cae5f532bc501483))
* batch mac access changes while enforcing individual service grants ([#56187](https://github.com/okou-ai/okou/issues/56187)) ([20081dc](https://github.com/okou-ai/okou/commit/20081dcd4b965dadbd0cfeb4237125c000637617))


### Bug Fixes

* separate shared device web access from agent permissions ([#56184](https://github.com/okou-ai/okou/issues/56184)) ([593e68e](https://github.com/okou-ai/okou/commit/593e68e3dbe47f6705cbb4c5cdbfc18346cb275e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.35.0
    * @okouai/core bumped to 8.959.0
    * @okouai/ui bumped to 1.29.17

## [0.1282.0](https://github.com/okou-ai/okou/compare/app-v0.1281.0...app-v0.1282.0) (2026-12-14)


### Features

* split chat connectors and remote access into separate sidebars ([#56169](https://github.com/okou-ai/okou/issues/56169)) ([5c8459e](https://github.com/okou-ai/okou/commit/5c8459e4616f61a9f99ff84a95496e9e4a23b1a2))


### Bug Fixes

* restore external artifact email invitations ([#56176](https://github.com/okou-ai/okou/issues/56176)) ([415a00e](https://github.com/okou-ai/okou/commit/415a00e3e237f3305e39f127cfca5b070e79b2a1))
* show custom connector icons on oauth completion ([#55711](https://github.com/okou-ai/okou/issues/55711)) ([d195d98](https://github.com/okou-ai/okou/commit/d195d9816d30f736da0256e6c439906cc966e2a2))


### Refactoring

* remove composer image model picker feature switch ([#56178](https://github.com/okou-ai/okou/issues/56178)) ([172ac45](https://github.com/okou-ai/okou/commit/172ac459bc259e5c4546952983c233860b9054cf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.34.1
    * @okouai/connectors bumped to 3.32.5
    * @okouai/core bumped to 8.958.1
    * @okouai/ui bumped to 1.29.16

## [0.1281.0](https://github.com/okou-ai/okou/compare/app-v0.1280.0...app-v0.1281.0) (2026-12-14)


### Features

* open remote terminals and desktops in sidebars ([#56152](https://github.com/okou-ai/okou/issues/56152)) ([aff001a](https://github.com/okou-ai/okou/commit/aff001a376087cd7da56138b48c3c5e56d5ec00a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.34.0
    * @okouai/core bumped to 8.958.0
    * @okouai/ui bumped to 1.29.15

## [0.1280.0](https://github.com/okou-ai/okou/compare/app-v0.1279.1...app-v0.1280.0) (2026-12-14)


### Features

* **app:** manage permissions directly from remote device cards ([#56151](https://github.com/okou-ai/okou/issues/56151)) ([45edf0c](https://github.com/okou-ai/okou/commit/45edf0c789328631888f6dd25a3641cfb3886db0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.957.2
    * @okouai/ui bumped to 1.29.14

## [0.1279.1](https://github.com/okou-ai/okou/compare/app-v0.1279.0...app-v0.1279.1) (2026-12-13)


### Refactoring

* make 17 chat, model and remote features permanent ([#56097](https://github.com/okou-ai/okou/issues/56097)) ([759a6a7](https://github.com/okou-ai/okou/commit/759a6a74f5960e8663214832346cce9d9b83b458))
* remove expired deployment compatibility ([#56146](https://github.com/okou-ai/okou/issues/56146)) ([d05d19f](https://github.com/okou-ai/okou/commit/d05d19f420b854cef3db8d0b7f3bef2b66f84bb0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.33.1
    * @okouai/core bumped to 8.957.1
    * @okouai/ui bumped to 1.29.13

## [0.1279.0](https://github.com/okou-ai/okou/compare/app-v0.1278.0...app-v0.1279.0) (2026-12-13)


### Features

* add shared web terminals and direct node tunnels ([#56095](https://github.com/okou-ai/okou/issues/56095)) ([db12e6e](https://github.com/okou-ai/okou/commit/db12e6e25526725623acc09a1d9fed33a8e7960d))
* **app:** preview device resources in remote access rows ([#56100](https://github.com/okou-ai/okou/issues/56100)) ([34cc970](https://github.com/okou-ai/okou/commit/34cc9704adaef8f736d7e4404e19769cb9b39437))
* **cli:** show remote host status, latency and sharing details ([#56102](https://github.com/okou-ai/okou/issues/56102)) ([fbcf2bb](https://github.com/okou-ai/okou/commit/fbcf2bb53b06dfd44f0a04ede12f155ff5ed24d0))
* unify agent access on mac desktop across chats and device settings ([#56098](https://github.com/okou-ai/okou/issues/56098)) ([228e2fa](https://github.com/okou-ai/okou/commit/228e2fa8e485ec794a726713b30bea7d373abb33))


### Bug Fixes

* **app:** align remote device rows and permission controls in chat ([#56089](https://github.com/okou-ai/okou/issues/56089)) ([072e65d](https://github.com/okou-ai/okou/commit/072e65d69f42bf5c82eea5b73827ddf5665a7a06))
* **app:** remove device access summaries from the connections sidebar ([#56093](https://github.com/okou-ai/okou/issues/56093)) ([f8dd614](https://github.com/okou-ai/okou/commit/f8dd6144864de8407aad0b1ef88b22aabf347685))
* **app:** separate folder selection from project creation and open the new project ([#56103](https://github.com/okou-ai/okou/issues/56103)) ([eda4379](https://github.com/okou-ai/okou/commit/eda437993a07a90c88ebe0ece1380798afb2777e))
* **platform:** scope the chat list to chat pages and share optional sidebars ([#56109](https://github.com/okou-ai/okou/issues/56109)) ([7753dce](https://github.com/okou-ai/okou/commit/7753dcea5541d634c668ae01461a3f78ef769a9e))


### Refactoring

* **app:** prioritize desktop and terminal in the remote device menu ([#56108](https://github.com/okou-ai/okou/issues/56108)) ([6797c7e](https://github.com/okou-ai/okou/commit/6797c7e92e8d9273bc234945e9d121daf11b6af1))
* **app:** simplify thread resources and activity inspection ([#56094](https://github.com/okou-ai/okou/issues/56094)) ([5db5596](https://github.com/okou-ai/okou/commit/5db5596ad47eedaac3c198c8b9da699a7f5abc54))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.33.0
    * @okouai/core bumped to 8.957.0
    * @okouai/ui bumped to 1.29.12

## [0.1278.0](https://github.com/okou-ai/okou/compare/app-v0.1277.0...app-v0.1278.0) (2026-12-13)


### Features

* **remote:** forward tcp ports to hosts reachable from the device ([#56070](https://github.com/okou-ai/okou/issues/56070)) ([12ca6e1](https://github.com/okou-ai/okou/commit/12ca6e1862e76e67e1f77f9451fac0b1bcad2922))
* separate owner tunnels from agent grants and stream node resources ([#56069](https://github.com/okou-ai/okou/issues/56069)) ([e6f5e05](https://github.com/okou-ai/okou/commit/e6f5e05318c30c060e8d73069726f1e6b0fd10b0))


### Bug Fixes

* **app:** hide zero output speed in the thinking indicator ([#56079](https://github.com/okou-ai/okou/issues/56079)) ([247468d](https://github.com/okou-ai/okou/commit/247468def15e322cca4206cc8e2148e35ab6b1dc))
* **app:** request narration and script checks when converting slides to video ([#56068](https://github.com/okou-ai/okou/issues/56068)) ([0fe58e3](https://github.com/okou-ai/okou/commit/0fe58e3ed6f7092e671457fef9ec92fe8530613c))
* **app:** restrict subscription usage fallback to weekly and five-hour resets ([#56066](https://github.com/okou-ai/okou/issues/56066)) ([31173d9](https://github.com/okou-ai/okou/commit/31173d93790584e822385d188855ec3428d6ad20))


### Refactoring

* **app:** share artifact previews and simplify attachment rendering ([#56076](https://github.com/okou-ai/okou/issues/56076)) ([3422a8c](https://github.com/okou-ai/okou/commit/3422a8c92a1c0413761ccb3eb8b73da87225fb25))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.32.0
    * @okouai/core bumped to 8.956.0
    * @okouai/ui bumped to 1.29.11

## [0.1277.0](https://github.com/okou-ai/okou/compare/app-v0.1276.0...app-v0.1277.0) (2026-12-13)


### Features

* share remote nodes with scoped relay access and run-owned sandbox nodes ([#56055](https://github.com/okou-ai/okou/issues/56055)) ([ba2669a](https://github.com/okou-ai/okou/commit/ba2669a9b1089778fa76cb57c244370e584d07f2))


### Bug Fixes

* **android:** align built-in tool settings with web ([#56024](https://github.com/okou-ai/okou/issues/56024)) ([c06a789](https://github.com/okou-ai/okou/commit/c06a789eec889c71662313acc66f44dead371e80))
* **app:** open usage from the full thinking row and align it to the left ([#56057](https://github.com/okou-ai/okou/issues/56057)) ([9ff55f9](https://github.com/okou-ai/okou/commit/9ff55f91c65d268677f815aa4c85db7338b8b42f))
* **app:** show only live speed beside the thinking label ([#56052](https://github.com/okou-ai/okou/issues/56052)) ([feed2f2](https://github.com/okou-ai/okou/commit/feed2f2b64a85b677082ad99e82c991eefaa6378))


### Refactoring

* **app:** share chat event projections and optimistic edit settlement ([#56063](https://github.com/okou-ai/okou/issues/56063)) ([3f14275](https://github.com/okou-ai/okou/commit/3f1427561bf3f3d546bbd0dda08c8b3d12f83055))
* **app:** unify workflow trigger forms and remove unreachable directory choices ([#56056](https://github.com/okou-ai/okou/issues/56056)) ([1f8106d](https://github.com/okou-ai/okou/commit/1f8106dc22a8cbee762cbf04ee5383af2230a856))


### Performance Improvements

* **app:** scope get started subscriptions to visible content ([#56058](https://github.com/okou-ai/okou/issues/56058)) ([9dfbd5c](https://github.com/okou-ai/okou/commit/9dfbd5c511750158cb16f4cf3c73e2f8aaeaa5eb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.31.0
    * @okouai/core bumped to 8.955.0
    * @okouai/ui bumped to 1.29.10

## [0.1276.0](https://github.com/okou-ai/okou/compare/app-v0.1275.0...app-v0.1276.0) (2026-12-13)


### Features

* manage remote computer permissions by service ([#56022](https://github.com/okou-ai/okou/issues/56022)) ([1b07bbd](https://github.com/okou-ai/okou/commit/1b07bbd92f4b16eb43c36ce31899e169fedcab6e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.30.0
    * @okouai/core bumped to 8.954.0
    * @okouai/ui bumped to 1.29.9

## [0.1275.0](https://github.com/okou-ai/okou/compare/app-v0.1274.0...app-v0.1275.0) (2026-12-13)


### Features

* show live output speed, 30-second history and average ttft ([#56008](https://github.com/okou-ai/okou/issues/56008)) ([6e37bab](https://github.com/okou-ai/okou/commit/6e37bab6ab4b6b6e14d57d8f7cdb5653e36c5232))


### Refactoring

* **app:** simplify chat action cards and browser input drafts ([#56016](https://github.com/okou-ai/okou/issues/56016)) ([4f85878](https://github.com/okou-ai/okou/commit/4f858788d046ebae6443d520281132feff56ded1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.29.0
    * @okouai/core bumped to 8.953.1
    * @okouai/ui bumped to 1.29.8

## [0.1274.0](https://github.com/okou-ai/okou/compare/app-v0.1273.0...app-v0.1274.0) (2026-12-13)


### Features

* report and display ably latency for remote computers ([#56009](https://github.com/okou-ai/okou/issues/56009)) ([fa90631](https://github.com/okou-ai/okou/commit/fa906317da0b2c1695bbc3355e44946b5fbc917b))


### Refactoring

* **app:** simplify sign-in sessions and connector completion ([#56007](https://github.com/okou-ai/okou/issues/56007)) ([b859b0c](https://github.com/okou-ai/okou/commit/b859b0c4a9c0464c8bc354e884f106f8f53313cf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.28.0
    * @okouai/core bumped to 8.953.0
    * @okouai/ui bumped to 1.29.7

## [0.1273.0](https://github.com/okou-ai/okou/compare/app-v0.1272.2...app-v0.1273.0) (2026-12-13)


### Features

* unify desktop and standalone device hosts under okou-node ([#56002](https://github.com/okou-ai/okou/issues/56002)) ([4573129](https://github.com/okou-ai/okou/commit/457312952c85becc4e02f0fba18c29a4ca71ce48))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.27.0
    * @okouai/core bumped to 8.952.0
    * @okouai/ui bumped to 1.29.6

## [0.1272.2](https://github.com/okou-ai/okou/compare/app-v0.1272.1...app-v0.1272.2) (2026-12-13)


### Bug Fixes

* **app:** keep the live token popover stable during generation ([#55998](https://github.com/okou-ai/okou/issues/55998)) ([cfa98ac](https://github.com/okou-ai/okou/commit/cfa98acaf1ac73dd08c04e4b6b7a4ad03998274f))
* **platform:** keep the thinking row stable when usage metrics appear ([#55996](https://github.com/okou-ai/okou/issues/55996)) ([08e65c6](https://github.com/okou-ai/okou/commit/08e65c6febbc9bf047a34101b5b30c3396061abd))


### Refactoring

* retire remote-devices feature switch and legacy remote auth ([#55976](https://github.com/okou-ai/okou/issues/55976)) ([bab3b29](https://github.com/okou-ai/okou/commit/bab3b293041e5f39b81201c343b428d9593a3045))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.3
    * @okouai/core bumped to 8.951.2
    * @okouai/ui bumped to 1.29.5

## [0.1272.1](https://github.com/okou-ai/okou/compare/app-v0.1272.0...app-v0.1272.1) (2026-12-13)


### Refactoring

* retire private networks and standalone remote hosts ([#55982](https://github.com/okou-ai/okou/issues/55982)) ([13d3bc8](https://github.com/okou-ai/okou/commit/13d3bc8a62de0d57bd97b02ef3416e0ef69fe314))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.2
    * @okouai/connectors bumped to 3.32.4
    * @okouai/core bumped to 8.951.1
    * @okouai/ui bumped to 1.29.4

## [0.1272.0](https://github.com/okou-ai/okou/compare/app-v0.1271.0...app-v0.1272.0) (2026-12-13)


### Features

* **core:** roll out browser remote desktop, codex ultrafast and live agent context to beta ([#55968](https://github.com/okou-ai/okou/issues/55968)) ([71d5a34](https://github.com/okou-ai/okou/commit/71d5a34ccd80e5c79f923a3e3e6e386884cb87fe))


### Performance Improvements

* load get started details only when the menu opens ([#55957](https://github.com/okou-ai/okou/issues/55957)) ([82e8360](https://github.com/okou-ai/okou/commit/82e8360f9aab327a67170672ddc366ce6cb764dd))


### Reverts

* restore app translation selectors and explicit api route policies ([#55964](https://github.com/okou-ai/okou/issues/55964)) ([219a686](https://github.com/okou-ai/okou/commit/219a686b9813f5c68de20ad110678ed034fdf9bf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.1
    * @okouai/core bumped to 8.951.0
    * @okouai/ui bumped to 1.29.3

## [0.1271.0](https://github.com/okou-ai/okou/compare/app-v0.1270.0...app-v0.1271.0) (2026-12-13)


### Features

* scope gateway access to registered connections and retire standalone remote hosts ([#55955](https://github.com/okou-ai/okou/issues/55955)) ([2066090](https://github.com/okou-ai/okou/commit/20660909a345b88f641fc6f0b76910e3fa99da3b))


### Bug Fixes

* **app:** fill the chat connections sidebar and reuse shared controls ([#55949](https://github.com/okou-ai/okou/issues/55949)) ([bc07f54](https://github.com/okou-ai/okou/commit/bc07f5494a8a895dd3c63a95efe9230fdbb3d24e))
* **app:** label the archived project action unarchive ([#55948](https://github.com/okou-ai/okou/issues/55948)) ([d2f6728](https://github.com/okou-ai/okou/commit/d2f67287fb56480d49d7902fc22a2e224a986803))


### Refactoring

* **app:** share draft autosave and clear across threads and workspaces ([#55945](https://github.com/okou-ai/okou/issues/55945)) ([f938294](https://github.com/okou-ai/okou/commit/f93829461f0d64a1d7fd375cb494c8b034b66833))
* **app:** share draft restoration across threads and workspaces ([#55943](https://github.com/okou-ai/okou/issues/55943)) ([c552cd8](https://github.com/okou-ai/okou/commit/c552cd84eb6f79d38badad6857e0b6f7560db209))
* **app:** use typed keys for static translation labels ([#55947](https://github.com/okou-ai/okou/issues/55947)) ([2ceec2d](https://github.com/okou-ai/okou/commit/2ceec2d244415f88b586b85310eb9e0733875cf6))
* bind api route policies and use typed app translation keys ([#55950](https://github.com/okou-ai/okou/issues/55950)) ([bc95289](https://github.com/okou-ai/okou/commit/bc9528961dda594a13dd31dee574426a84eefd3d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.0
    * @okouai/core bumped to 8.950.1
    * @okouai/ui bumped to 1.29.2

## [0.1270.0](https://github.com/okou-ai/okou/compare/app-v0.1269.0...app-v0.1270.0) (2026-12-12)


### Features

* **app:** add a beta connections sidebar to chat ([#55920](https://github.com/okou-ai/okou/issues/55920)) ([11cc08b](https://github.com/okou-ai/okou/commit/11cc08b6ab7a7a179e9739446689eab187780570))
* show live and recent run diagnostics in chat ([#55928](https://github.com/okou-ai/okou/issues/55928)) ([0234dbf](https://github.com/okou-ai/okou/commit/0234dbf7714ba3df86578f622a44272082f96478))


### Bug Fixes

* **chat:** deduplicate card follow-ups across web and android and preserve delivery outcomes ([#55806](https://github.com/okou-ai/okou/issues/55806)) ([9ea0dde](https://github.com/okou-ai/okou/commit/9ea0dded305a147df9bbb5b7e913d63d97cc5692))


### Refactoring

* **app:** serialize connector grants from the permission draft ([#55912](https://github.com/okou-ai/okou/issues/55912)) ([8785fcc](https://github.com/okou-ai/okou/commit/8785fccc3fa0546b7ae3c246fca24dd583a2a803))
* **app:** share draft restoration for message bodies and feedback notes ([#55942](https://github.com/okou-ai/okou/issues/55942)) ([0df2e87](https://github.com/okou-ai/okou/commit/0df2e877b4a288766cf78a90d44fb7b9a40b68f7))
* **app:** share inline rendering for chat messages and feedback notes ([#55940](https://github.com/okou-ai/okou/issues/55940)) ([fa03c25](https://github.com/okou-ai/okou/commit/fa03c25c4551d4fcafbf45b612dfa194d0644ae3))
* **app:** share workflow automation form submission ([#55932](https://github.com/okou-ai/okou/issues/55932)) ([371c22c](https://github.com/okou-ai/okou/commit/371c22cf6f6b46e3087580e7be492e5961c9a94f))
* **app:** simplify connector permission card state ([#55919](https://github.com/okou-ai/okou/issues/55919)) ([4289560](https://github.com/okou-ai/okou/commit/428956051d866437849582aff3fd4ea665b58e73))
* **app:** simplify connector permission change detection ([#55914](https://github.com/okou-ai/okou/issues/55914)) ([dc3c33c](https://github.com/okou-ai/okou/commit/dc3c33cd305351d957f8223b870ed5af20037828))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.25.0
    * @okouai/core bumped to 8.950.0
    * @okouai/ui bumped to 1.29.1

## [0.1269.0](https://github.com/okou-ai/okou/compare/app-v0.1268.0...app-v0.1269.0) (2026-12-12)


### Features

* **app:** show live remote desktop stats and enable input by default ([#55908](https://github.com/okou-ai/okou/issues/55908)) ([312c27f](https://github.com/okou-ai/okou/commit/312c27f41749a4af08d0dceb59808f493b23bad9))
* show live agent context in the chat sidebar ([#55886](https://github.com/okou-ai/okou/issues/55886)) ([ece73dc](https://github.com/okou-ai/okou/commit/ece73dc2a9966621a189d2638b0f6c5e357d180d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.24.0
    * @okouai/core bumped to 8.949.0
    * @okouai/ui bumped to 1.29.0

## [0.1268.0](https://github.com/okou-ai/okou/compare/app-v0.1267.1...app-v0.1268.0) (2026-12-12)


### Features

* open approved remote desktops in the chat sidebar ([#55881](https://github.com/okou-ai/okou/issues/55881)) ([c1660b9](https://github.com/okou-ai/okou/commit/c1660b91e70afb02bcc3618c3cc0a81cf0de43e6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.23.0
    * @okouai/core bumped to 8.948.0
    * @okouai/ui bumped to 1.28.26

## [0.1267.1](https://github.com/okou-ai/okou/compare/app-v0.1267.0...app-v0.1267.1) (2026-12-12)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.22.1
    * @okouai/connectors bumped to 3.32.3
    * @okouai/core bumped to 8.947.1
    * @okouai/ui bumped to 1.28.25

## [0.1267.0](https://github.com/okou-ai/okou/compare/app-v0.1266.0...app-v0.1267.0) (2026-12-12)


### Features

* unify node tunnels and publish sandbox services ([#55809](https://github.com/okou-ai/okou/issues/55809)) ([816fe57](https://github.com/okou-ai/okou/commit/816fe57a55e84dbe1c191de8484815197c4270d9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.22.0
    * @okouai/core bumped to 8.947.0
    * @okouai/ui bumped to 1.28.24

## [0.1266.0](https://github.com/okou-ai/okou/compare/app-v0.1265.1...app-v0.1266.0) (2026-12-12)


### Features

* **core:** enable the node tunnel by default for everyone ([#55814](https://github.com/okou-ai/okou/issues/55814)) ([781a047](https://github.com/okou-ai/okou/commit/781a0471477a5a542dd73752fd28fb3a0baf6b3e))


### Bug Fixes

* **app:** keep chat updates live after back navigation ([#55811](https://github.com/okou-ai/okou/issues/55811)) ([b82f14a](https://github.com/okou-ai/okou/commit/b82f14a1f056ded8b89112444d35d6598c70d12e))
* **app:** use tabular digits for chat run durations ([#55798](https://github.com/okou-ai/okou/issues/55798)) ([3876784](https://github.com/okou-ai/okou/commit/3876784d0462bd866c8e90ebcf85cff6001f5896))
* **app:** use the split icon for fork from here ([#55807](https://github.com/okou-ai/okou/issues/55807)) ([4329442](https://github.com/okou-ai/okou/commit/4329442efdb1f7258428227230df761beb6cbfef))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.946.0
    * @okouai/ui bumped to 1.28.23

## [0.1265.1](https://github.com/okou-ai/okou/compare/app-v0.1265.0...app-v0.1265.1) (2026-12-12)


### Refactoring

* replace custom node tunnel multiplexing with yamux ([#55770](https://github.com/okou-ai/okou/issues/55770)) ([78c028b](https://github.com/okou-ai/okou/commit/78c028b6c9bc53244f9900f352a2b8b4d511d2e4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.21.1
    * @okouai/core bumped to 8.945.1
    * @okouai/ui bumped to 1.28.22

## [0.1265.0](https://github.com/okou-ai/okou/compare/app-v0.1264.4...app-v0.1265.0) (2026-12-12)


### Features

* add node tunnel for desktop and gateway access (node tunnel release 1) ([#55727](https://github.com/okou-ai/okou/issues/55727)) ([176b760](https://github.com/okou-ai/okou/commit/176b760605f1e22f5032b51202e9f06937d89716))
* fork a chat from a specific assistant reply ([#55765](https://github.com/okou-ai/okou/issues/55765)) ([058922e](https://github.com/okou-ai/okou/commit/058922e6d1cea0f2dbe942f53281f77b6f3c5fac))


### Bug Fixes

* **app:** remove the mermaid source disclosure from chat threads ([#55762](https://github.com/okou-ai/okou/issues/55762)) ([d58e6a8](https://github.com/okou-ai/okou/commit/d58e6a885d0cdce1eb9414310c6a9b7e2ea2a12c))


### Performance Improvements

* **app:** load drive picker data only when the add menu opens ([#55761](https://github.com/okou-ai/okou/issues/55761)) ([4565b61](https://github.com/okou-ai/okou/commit/4565b6106da5d1673dc55a4259e76787b6de0354))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.21.0
    * @okouai/core bumped to 8.945.0
    * @okouai/ui bumped to 1.28.21

## [0.1264.4](https://github.com/okou-ai/okou/compare/app-v0.1264.3...app-v0.1264.4) (2026-12-12)


### Bug Fixes

* **app:** show each provider's default account in subscription usage ([#55755](https://github.com/okou-ai/okou/issues/55755)) ([ea6006b](https://github.com/okou-ai/okou/commit/ea6006be9ec9bb73e19f32ea0ef382871131dacb))

## [0.1264.3](https://github.com/okou-ai/okou/compare/app-v0.1264.2...app-v0.1264.3) (2026-12-11)


### Refactoring

* remove expired deployment compatibility ([#55750](https://github.com/okou-ai/okou/issues/55750)) ([9bc5a02](https://github.com/okou-ai/okou/commit/9bc5a023a8d1300f6a3692607a26f031af4d54d9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.6
    * @okouai/core bumped to 8.944.3
    * @okouai/ui bumped to 1.28.20

## [0.1264.2](https://github.com/okou-ai/okou/compare/app-v0.1264.1...app-v0.1264.2) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.5
    * @okouai/core bumped to 8.944.2
    * @okouai/ui bumped to 1.28.19

## [0.1264.1](https://github.com/okou-ai/okou/compare/app-v0.1264.0...app-v0.1264.1) (2026-12-11)


### Bug Fixes

* **app:** keep a narrow composer's send in place and its task on one row where it fits ([#55712](https://github.com/okou-ai/okou/issues/55712)) ([4b36961](https://github.com/okou-ai/okou/commit/4b36961c8b0712e5f9a8017f958b386a2703e179))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.4
    * @okouai/core bumped to 8.944.1
    * @okouai/ui bumped to 1.28.18

## [0.1264.0](https://github.com/okou-ai/okou/compare/app-v0.1263.0...app-v0.1264.0) (2026-12-11)


### Features

* track interest in presentation actions ([#55709](https://github.com/okou-ai/okou/issues/55709)) ([997a9bc](https://github.com/okou-ai/okou/commit/997a9bc5d0d54fd778a2531dc3e91e506fc58330))


### Bug Fixes

* **app:** lock html preview root height instead of rejecting percentages ([#55701](https://github.com/okou-ai/okou/issues/55701)) ([8c25364](https://github.com/okou-ai/okou/commit/8c253649d646e22c16dd076e604c884fb8478ebe))
* **app:** render markdown footnotes behind a staff rollout ([#55700](https://github.com/okou-ai/okou/issues/55700)) ([aaa14c5](https://github.com/okou-ai/okou/commit/aaa14c5f70b887f0d0d3714bb44b008f1326bbfa))


### Refactoring

* **app:** remove image model descriptions and feature switch ([#55702](https://github.com/okou-ai/okou/issues/55702)) ([224363c](https://github.com/okou-ai/okou/commit/224363c9b0a795715d5c822e300566522807941c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.3
    * @okouai/core bumped to 8.944.0
    * @okouai/ui bumped to 1.28.17

## [0.1263.0](https://github.com/okou-ai/okou/compare/app-v0.1262.0...app-v0.1263.0) (2026-12-11)


### Features

* **app:** add model logos to the image model picker ([#55704](https://github.com/okou-ai/okou/issues/55704)) ([a195b4f](https://github.com/okou-ai/okou/commit/a195b4f6ba33e4de6a39d172ec4b9a903cc0ef14))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.2
    * @okouai/core bumped to 8.943.1
    * @okouai/ui bumped to 1.28.16

## [0.1262.0](https://github.com/okou-ai/okou/compare/app-v0.1261.0...app-v0.1262.0) (2026-12-11)


### Features

* **platform:** add beta wide markdown table dialog and bullet list view ([#55671](https://github.com/okou-ai/okou/issues/55671)) ([d12fce1](https://github.com/okou-ai/okou/commit/d12fce1424b6265a771cf1bf323396d690204f31))


### Bug Fixes

* **app:** refine the bounced-mail display ([#55612](https://github.com/okou-ai/okou/issues/55612)) ([8494c8d](https://github.com/okou-ai/okou/commit/8494c8d7ce8cdb855a9112c84be33dd50667fdaa))
* **app:** title a directly opened tray and scroll covers from its edge ([#55635](https://github.com/okou-ai/okou/issues/55635)) ([a804cac](https://github.com/okou-ai/okou/commit/a804cac3aebf385e29ac3841a80a17d68319e2bc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.1
    * @okouai/core bumped to 8.943.0
    * @okouai/ui bumped to 1.28.15

## [0.1261.0](https://github.com/okou-ai/okou/compare/app-v0.1260.1...app-v0.1261.0) (2026-12-11)


### Features

* **computer-use:** retire legacy desktop shell and command queue (release 2) ([#55677](https://github.com/okou-ai/okou/issues/55677)) ([129060d](https://github.com/okou-ai/okou/commit/129060d1162910a8ad4bf5052f316de6637dcd2f))
* **platform:** update Pro and Team plan sandwich illustrations to Okou style ([#55611](https://github.com/okou-ai/okou/issues/55611)) ([24088eb](https://github.com/okou-ai/okou/commit/24088ebb0ba0f754b1f4de0abfeb81fed4a939f0))


### Refactoring

* remove artifact library feature switch ([#55674](https://github.com/okou-ai/okou/issues/55674)) ([a70087c](https://github.com/okou-ai/okou/commit/a70087c3ddd0f2ad126c86161ec66e9eeeeb9126))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.0
    * @okouai/core bumped to 8.942.0
    * @okouai/ui bumped to 1.28.14

## [0.1260.1](https://github.com/okou-ai/okou/compare/app-v0.1260.0...app-v0.1260.1) (2026-12-11)


### Performance Improvements

* **projects:** make project deletion optimistic and index thread detach ([#55662](https://github.com/okou-ai/okou/issues/55662)) ([a5767b1](https://github.com/okou-ai/okou/commit/a5767b109cc405b6d1d8afc1aac25180bd8d83cd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.941.0
    * @okouai/ui bumped to 1.28.13

## [0.1260.0](https://github.com/okou-ai/okou/compare/app-v0.1259.0...app-v0.1260.0) (2026-12-11)


### Features

* **app:** render html preview blocks in markdown reports ([#55646](https://github.com/okou-ai/okou/issues/55646)) ([7128934](https://github.com/okou-ai/okou/commit/7128934dc927aeb8abddac5429cf94efc30b62cf))


### Bug Fixes

* **platform:** align remote devices icon in connector menu ([#55672](https://github.com/okou-ai/okou/issues/55672)) ([07a7c1d](https://github.com/okou-ai/okou/commit/07a7c1dfbe6ae98f90957af9548d2829d32f1524))
* **platform:** use 0-indexed pipe frame sequence numbers in directory browser ([#55655](https://github.com/okou-ai/okou/issues/55655)) ([6cbbd8f](https://github.com/okou-ai/okou/commit/6cbbd8f3ac191ef122d252a56d66ceeb3c29220c))
* **platform:** use Gemini icon instead of Google One for Google AI models ([#55294](https://github.com/okou-ai/okou/issues/55294)) ([e05dfc2](https://github.com/okou-ai/okou/commit/e05dfc20e0f7b7aa60114ec17fb76f00da176805))


### Refactoring

* remove project artifact mentions feature switch ([#55660](https://github.com/okou-ai/okou/issues/55660)) ([7800fe0](https://github.com/okou-ai/okou/commit/7800fe02e50779a2190f571a69fb075a662fc547))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.940.0
    * @okouai/ui bumped to 1.28.12

## [0.1259.0](https://github.com/okou-ai/okou/compare/app-v0.1258.6...app-v0.1259.0) (2026-12-11)


### Features

* add remote direct pipe wake and directories over pipe (release 1) ([#55631](https://github.com/okou-ai/okou/issues/55631)) ([c15804d](https://github.com/okou-ai/okou/commit/c15804d4daf619da7422f163c9642ee9a22844ef))
* roll out drive picker and artifact browsing to everyone ([#55607](https://github.com/okou-ai/okou/issues/55607)) ([6cabad3](https://github.com/okou-ai/okou/commit/6cabad36668eacb5bce8090d80614cfcbecdec47))
* support custom connector icon uploads ([#55519](https://github.com/okou-ai/okou/issues/55519)) ([e5eb0cb](https://github.com/okou-ai/okou/commit/e5eb0cbd99fdd7acf2ba9e6f501a29e1a839971d))


### Refactoring

* remove expanded image models feature switch ([#55620](https://github.com/okou-ai/okou/issues/55620)) ([118206a](https://github.com/okou-ai/okou/commit/118206a6858c58d5e837b2b80b6377340a81faba))
* remove workflow sharing roles feature switch ([#55622](https://github.com/okou-ai/okou/issues/55622)) ([813ba09](https://github.com/okou-ai/okou/commit/813ba09deb4bf4425e1a763157654b67d1b85424))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.19.0
    * @okouai/core bumped to 8.939.0
    * @okouai/ui bumped to 1.28.11

## [0.1258.6](https://github.com/okou-ai/okou/compare/app-v0.1258.5...app-v0.1258.6) (2026-12-11)


### Refactoring

* **app:** retire hosted download api compatibility ([#55604](https://github.com/okou-ai/okou/issues/55604)) ([f0b7800](https://github.com/okou-ai/okou/commit/f0b78002e4cafc753d9a3068b7597c6731648c16))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.18.1
    * @okouai/core bumped to 8.938.6
    * @okouai/ui bumped to 1.28.10

## [0.1258.5](https://github.com/okou-ai/okou/compare/app-v0.1258.4...app-v0.1258.5) (2026-12-11)


### Bug Fixes

* align audit history scope and use page sidebar ([#55605](https://github.com/okou-ai/okou/issues/55605)) ([22c8321](https://github.com/okou-ai/okou/commit/22c83210750bdd86e85d862994d4f04ccc3e78bf))
* **app:** bump chat idb cache version to rebuild project local folder bindings ([#55588](https://github.com/okou-ai/okou/issues/55588)) ([701c322](https://github.com/okou-ai/okou/commit/701c322b5ef37bb562b975aa43b5824fd8a2baf2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.18.0
    * @okouai/core bumped to 8.938.5
    * @okouai/ui bumped to 1.28.9

## [0.1258.4](https://github.com/okou-ai/okou/compare/app-v0.1258.3...app-v0.1258.4) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.17.0
    * @okouai/connectors bumped to 3.32.2
    * @okouai/core bumped to 8.938.4
    * @okouai/ui bumped to 1.28.8

## [0.1258.3](https://github.com/okou-ai/okou/compare/app-v0.1258.2...app-v0.1258.3) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.16.0
    * @okouai/core bumped to 8.938.3
    * @okouai/ui bumped to 1.28.7

## [0.1258.2](https://github.com/okou-ai/okou/compare/app-v0.1258.1...app-v0.1258.2) (2026-12-10)


### Refactoring

* **api:** decouple billing ledger from agent_runs ([#55487](https://github.com/okou-ai/okou/issues/55487)) ([8d559c7](https://github.com/okou-ai/okou/commit/8d559c769943306c4fd46ce61b5ee11f3e097e90))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.15.1
    * @okouai/core bumped to 8.938.2
    * @okouai/ui bumped to 1.28.6

## [0.1258.1](https://github.com/okou-ai/okou/compare/app-v0.1258.0...app-v0.1258.1) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.15.0
    * @okouai/core bumped to 8.938.1
    * @okouai/ui bumped to 1.28.5

## [0.1258.0](https://github.com/okou-ai/okou/compare/app-v0.1257.0...app-v0.1258.0) (2026-12-10)


### Features

* add nano banana 3 image generation ([#55473](https://github.com/okou-ai/okou/issues/55473)) ([22f7a6c](https://github.com/okou-ai/okou/commit/22f7a6c27b20c0930d4165128dea0b9535a61a12))
* **app:** display cache hit rate in subscription token usage ([#55494](https://github.com/okou-ai/okou/issues/55494)) ([219361e](https://github.com/okou-ai/okou/commit/219361ec693f9f830a9695ff0d3c4b650246cb29))


### Bug Fixes

* **app:** align channel app illustrations and enable staff rollout ([#55504](https://github.com/okou-ai/okou/issues/55504)) ([294bc5f](https://github.com/okou-ai/okou/commit/294bc5fd806397b4da011f422c87c35c770737c9))
* **app:** start custom connector authorization directly ([#55505](https://github.com/okou-ai/okou/issues/55505)) ([51fa4a7](https://github.com/okou-ai/okou/commit/51fa4a740df2f5acabe82dc4978d7fba16ce776a))
* **app:** trim leading and trailing whitespace on sent draft messages ([#55501](https://github.com/okou-ai/okou/issues/55501)) ([c9e5ecb](https://github.com/okou-ai/okou/commit/c9e5ecb1040b601eb463cb6703a8c31b554cef6c))
* **platform:** align workflow access control with paired selects and unified card ([#55491](https://github.com/okou-ai/okou/issues/55491)) ([120423c](https://github.com/okou-ai/okou/commit/120423cb518ab1afcee4fe4481f008be6216ad12))
* preserve authorized hosted publication downloads ([#55496](https://github.com/okou-ai/okou/issues/55496)) ([2b76c69](https://github.com/okou-ai/okou/commit/2b76c69756161b1d6edafe9d18356eaeaefa7965))
* show byte progress for parallel publication downloads ([#55489](https://github.com/okou-ai/okou/issues/55489)) ([325caa2](https://github.com/okou-ai/okou/commit/325caa2ba0cdf0e8dc49a39ed1dd98099c87f8e4))


### Refactoring

* remove audience restrictions on feature switch overrides ([#55508](https://github.com/okou-ai/okou/issues/55508)) ([5af30fa](https://github.com/okou-ai/okou/commit/5af30fa33973b37b92c54cc8d24750c83d7c65a0))
* remove daily checkins feature switch ([#55515](https://github.com/okou-ai/okou/issues/55515)) ([2c106c3](https://github.com/okou-ai/okou/commit/2c106c3da1f89c886bd8b1bee90be65cca260bc1))
* remove marketing prefill feature switch ([#55509](https://github.com/okou-ai/okou/issues/55509)) ([4e5a7bd](https://github.com/okou-ai/okou/commit/4e5a7bdaa262fb6f658b0346dbb475675bc5cb3a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.14.0
    * @okouai/core bumped to 8.938.0
    * @okouai/ui bumped to 1.28.4

## [0.1257.0](https://github.com/okou-ai/okou/compare/app-v0.1256.0...app-v0.1257.0) (2026-12-10)


### Features

* **app:** track follow-up placeholder telemetry in posthog ([#55477](https://github.com/okou-ai/okou/issues/55477)) ([2acf467](https://github.com/okou-ai/okou/commit/2acf4678d05ce6baa3cf807b26dd2d0452919e3d))

## [0.1256.0](https://github.com/okou-ai/okou/compare/app-v0.1255.2...app-v0.1256.0) (2026-12-10)


### Features

* **app:** add gated app downloads to channels ([#55466](https://github.com/okou-ai/okou/issues/55466)) ([93916bb](https://github.com/okou-ai/okou/commit/93916bb7365d64f7fa5472f180baec98afdf3b8e))
* **app:** prioritize permissions in compact audit history ([#55469](https://github.com/okou-ai/okou/issues/55469)) ([0aa4d67](https://github.com/okou-ai/okou/commit/0aa4d6754db085eddf040f91918ad6689ffde140))


### Bug Fixes

* **app:** shorten website example all labels across locales ([#55468](https://github.com/okou-ai/okou/issues/55468)) ([74d535d](https://github.com/okou-ai/okou/commit/74d535dcc10024c2e940a35964d7cf10dc4c43db))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.937.0
    * @okouai/ui bumped to 1.28.3

## [0.1255.2](https://github.com/okou-ai/okou/compare/app-v0.1255.1...app-v0.1255.2) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.2
    * @okouai/connectors bumped to 3.32.1
    * @okouai/core bumped to 8.936.1
    * @okouai/ui bumped to 1.28.2

## [0.1255.1](https://github.com/okou-ai/okou/compare/app-v0.1255.0...app-v0.1255.1) (2026-12-10)


### Bug Fixes

* **app:** align the for you progress bar with the card on wide pages ([#55442](https://github.com/okou-ai/okou/issues/55442)) ([c54504f](https://github.com/okou-ai/okou/commit/c54504fb157edf8e30094034ce22a40359222e10))
* **app:** prevent tray close button clipping and enable staff categories ([#55460](https://github.com/okou-ai/okou/issues/55460)) ([0958d38](https://github.com/okou-ai/okou/commit/0958d38fb01e203a8539ebe498ed163c9684a963))
* **app:** restore computer setup in the connector menu ([#55456](https://github.com/okou-ai/okou/issues/55456)) ([f2e6c79](https://github.com/okou-ai/okou/commit/f2e6c79d51e3adc8f52b0b0c8809b6d1fa3cc45f))
* **platform:** replace audience tabs with select and align share popover layout ([#55337](https://github.com/okou-ai/okou/issues/55337)) ([ee6b216](https://github.com/okou-ai/okou/commit/ee6b216896de531e562a4e38f0efecc4bafed9eb))


### Refactoring

* **app:** remove the composer report tab and its feature switch ([#55450](https://github.com/okou-ai/okou/issues/55450)) ([6a8c845](https://github.com/okou-ai/okou/commit/6a8c8450f6f4ef58d4daf90c01a2dfc8e4b713fa))
* remove the abandoned composer quick actions feature ([#55457](https://github.com/okou-ai/okou/issues/55457)) ([b385cae](https://github.com/okou-ai/okou/commit/b385caeb6b5f64a5e4ef5867c81b79538b7f38d0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.1
    * @okouai/core bumped to 8.936.0
    * @okouai/ui bumped to 1.28.1

## [0.1255.0](https://github.com/okou-ai/okou/compare/app-v0.1254.1...app-v0.1255.0) (2026-12-10)


### Features

* **app:** show read-only local folder pill and segmented project chip in composer ([#55432](https://github.com/okou-ai/okou/issues/55432)) ([1723167](https://github.com/okou-ai/okou/commit/1723167829221c32dca36974d51c3c8d2fb9bf4d))
* **platform:** add template categories and kind tabs to the composer tray ([#55305](https://github.com/okou-ai/okou/issues/55305)) ([ede1e7e](https://github.com/okou-ai/okou/commit/ede1e7e64da704113fd30fbedc1bec60a93228cc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.0
    * @okouai/core bumped to 8.935.0
    * @okouai/ui bumped to 1.28.0

## [0.1254.1](https://github.com/okou-ai/okou/compare/app-v0.1254.0...app-v0.1254.1) (2026-12-10)


### Bug Fixes

* **platform:** keep the voice tray inside a narrow composer ([#55420](https://github.com/okou-ai/okou/issues/55420)) ([3600ece](https://github.com/okou-ai/okou/commit/3600ece8bf95c065572f333e64aa636182e700b9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.12.0
    * @okouai/connectors bumped to 3.32.0
    * @okouai/core bumped to 8.934.0
    * @okouai/ui bumped to 1.27.33

## [0.1254.0](https://github.com/okou-ai/okou/compare/app-v0.1253.2...app-v0.1254.0) (2026-12-10)


### Features

* merge desktop workspace bindings into event-sourced projects ([#55408](https://github.com/okou-ai/okou/issues/55408)) ([e0feb1c](https://github.com/okou-ai/okou/commit/e0feb1ce0c35744ad444810dc0db8e9ff17f2973))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.11.0
    * @okouai/core bumped to 8.933.0
    * @okouai/ui bumped to 1.27.32

## [0.1253.2](https://github.com/okou-ai/okou/compare/app-v0.1253.1...app-v0.1253.2) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.932.4
    * @okouai/ui bumped to 1.27.31

## [0.1253.1](https://github.com/okou-ai/okou/compare/app-v0.1253.0...app-v0.1253.1) (2026-12-10)


### Performance Improvements

* **platform:** replace recharts with lightweight stacked bar chart ([#55395](https://github.com/okou-ai/okou/issues/55395)) ([1995a0c](https://github.com/okou-ai/okou/commit/1995a0c9961df35375449d00af27eb3bc1675a82))

## [0.1253.0](https://github.com/okou-ai/okou/compare/app-v0.1252.2...app-v0.1253.0) (2026-12-10)


### Features

* **app:** add audit history page with task journey and split views ([#55327](https://github.com/okou-ai/okou/issues/55327)) ([dd2919f](https://github.com/okou-ai/okou/commit/dd2919f6020606f38159655ab27aa4f786a19e73))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.10.0
    * @okouai/core bumped to 8.932.3
    * @okouai/ui bumped to 1.27.30

## [0.1252.2](https://github.com/okou-ai/okou/compare/app-v0.1252.1...app-v0.1252.2) (2026-12-10)


### Bug Fixes

* **app:** let for you cards expand downward with page scroll ([#55356](https://github.com/okou-ai/okou/issues/55356)) ([c5a96c2](https://github.com/okou-ai/okou/commit/c5a96c25809ec6111f195aae45129be1d15b3410))

## [0.1252.1](https://github.com/okou-ai/okou/compare/app-v0.1252.0...app-v0.1252.1) (2026-12-09)


### Bug Fixes

* **app:** remove period metadata from subscription token usage ([#55346](https://github.com/okou-ai/okou/issues/55346)) ([79ffdff](https://github.com/okou-ai/okou/commit/79ffdff552ba560326ef672894a58f2ba3e1b7be))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.9.0
    * @okouai/core bumped to 8.932.2
    * @okouai/ui bumped to 1.27.29

## [0.1252.0](https://github.com/okou-ai/okou/compare/app-v0.1251.0...app-v0.1252.0) (2026-12-09)


### Features

* add workspaces entity, skills indexing, and loopback file search ([#55318](https://github.com/okou-ai/okou/issues/55318)) ([533b5fb](https://github.com/okou-ai/okou/commit/533b5fb7652bf5758aeafc75f5b8acce380922d8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.8.0
    * @okouai/core bumped to 8.932.1
    * @okouai/ui bumped to 1.27.28

## [0.1251.0](https://github.com/okou-ai/okou/compare/app-v0.1250.1...app-v0.1251.0) (2026-12-09)


### Features

* **mail:** add server-side batch send and minute gmail send queue ([#55320](https://github.com/okou-ai/okou/issues/55320)) ([59692e1](https://github.com/okou-ai/okou/commit/59692e1a4a0eaea619e937766aab6cb56fdb1f50))
* **usage:** add gated subscription token usage chart ([#55326](https://github.com/okou-ai/okou/issues/55326)) ([111f836](https://github.com/okou-ai/okou/commit/111f83693b73c56735eb364efc14b432ab82212b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.7.0
    * @okouai/core bumped to 8.932.0
    * @okouai/ui bumped to 1.27.27

## [0.1250.1](https://github.com/okou-ai/okou/compare/app-v0.1250.0...app-v0.1250.1) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.6.0
    * @okouai/core bumped to 8.931.0
    * @okouai/ui bumped to 1.27.26

## [0.1250.0](https://github.com/okou-ai/okou/compare/app-v0.1249.2...app-v0.1250.0) (2026-12-09)


### Features

* add owner-managed workflow access ([#55283](https://github.com/okou-ai/okou/issues/55283)) ([2560d54](https://github.com/okou-ai/okou/commit/2560d54fd4cb9a13aa134bdcedca6c4dd781fd35))
* **api:** add unified connector and remote device audit history ([#55299](https://github.com/okou-ai/okou/issues/55299)) ([2768b2d](https://github.com/okou-ai/okou/commit/2768b2dd6d154f94d29e76af6a95d9d2fa81e149))


### Bug Fixes

* **app:** make batch mail controls responsive while drafts load ([#55310](https://github.com/okou-ai/okou/issues/55310)) ([04a8c36](https://github.com/okou-ai/okou/commit/04a8c366ab8e88ca4d642ec728144725f57ebc5c))
* **app:** remove the built-in report slash shortcut ([#55303](https://github.com/okou-ai/okou/issues/55303)) ([215e24d](https://github.com/okou-ai/okou/commit/215e24d814b79b4b775551101550e5a5237ba4d1))
* **mail:** retry transient gmail send declines and send batches two at a time ([#55293](https://github.com/okou-ai/okou/issues/55293)) ([bbdb558](https://github.com/okou-ai/okou/commit/bbdb558f151d166f531f9d9f7d730cad9c2f54bf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.5.0
    * @okouai/core bumped to 8.930.0
    * @okouai/ui bumped to 1.27.25

## [0.1249.2](https://github.com/okou-ai/okou/compare/app-v0.1249.1...app-v0.1249.2) (2026-12-09)


### Bug Fixes

* **app:** use a neutral chat composer placeholder ([#55295](https://github.com/okou-ai/okou/issues/55295)) ([9263cc5](https://github.com/okou-ai/okou/commit/9263cc517d7447fef13bf638c422565d2a42a081))


### Refactoring

* **app:** always link run debug URLs without env=dev ([#55289](https://github.com/okou-ai/okou/issues/55289)) ([33f0e20](https://github.com/okou-ai/okou/commit/33f0e204474206e6d1fc9e0fecbc15fe37fb258c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.3
    * @okouai/core bumped to 8.929.2
    * @okouai/ui bumped to 1.27.24

## [0.1249.1](https://github.com/okou-ai/okou/compare/app-v0.1249.0...app-v0.1249.1) (2026-12-09)


### Bug Fixes

* **app:** render and filter batch mail progressively ([#55269](https://github.com/okou-ai/okou/issues/55269)) ([8c1ee5c](https://github.com/okou-ai/okou/commit/8c1ee5c217d6127ee34f217ab4c8700bca62706c))
* **platform:** align remote access section headings and clean up private network settings ([#55267](https://github.com/okou-ai/okou/issues/55267)) ([c2bbccb](https://github.com/okou-ai/okou/commit/c2bbccb3216f4b45178c42bc0d69268a7dc259dd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.2
    * @okouai/core bumped to 8.929.1
    * @okouai/ui bumped to 1.27.23

## [0.1249.0](https://github.com/okou-ai/okou/compare/app-v0.1248.0...app-v0.1249.0) (2026-12-09)


### Features

* **api,app:** enrich run debug snapshots and restore chat links ([#55259](https://github.com/okou-ai/okou/issues/55259)) ([1672727](https://github.com/okou-ai/okou/commit/1672727090b48bac1da819957339d00ae7859047))


### Bug Fixes

* **app:** confirm asynchronous daily check-ins before reward settlement ([#55261](https://github.com/okou-ai/okou/issues/55261)) ([0b1c9ad](https://github.com/okou-ai/okou/commit/0b1c9adb780ce9e1e168ae8dc84096d0d89ff83a))

## [0.1248.0](https://github.com/okou-ai/okou/compare/app-v0.1247.1...app-v0.1248.0) (2026-12-09)


### Features

* **app:** add contextual composer placeholders ([#55250](https://github.com/okou-ai/okou/issues/55250)) ([21996d8](https://github.com/okou-ai/okou/commit/21996d8bbbba6ce59f533db5dfdc081b1e77327a))


### Bug Fixes

* **app:** refine the for you card layout and motion ([#55186](https://github.com/okou-ai/okou/issues/55186)) ([4388a23](https://github.com/okou-ai/okou/commit/4388a23ca7781f54ff62731f8d89e44923d34f67))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.929.0
    * @okouai/ui bumped to 1.27.22

## [0.1247.1](https://github.com/okou-ai/okou/compare/app-v0.1247.0...app-v0.1247.1) (2026-12-09)


### Bug Fixes

* **app:** draw the composer workspace popover rows with shared components ([#55235](https://github.com/okou-ai/okou/issues/55235)) ([81284c6](https://github.com/okou-ai/okou/commit/81284c616e8372e9d7a778f182590b7e351801a3))
* **app:** update get-started check-in state on 202 receipt when DailyCheckins is off ([#55232](https://github.com/okou-ai/okou/issues/55232)) ([416dc94](https://github.com/okou-ai/okou/commit/416dc94652305e7d5d256673253ee855d338f942))
* **mail:** load batch email cards from one stored batch read ([#55217](https://github.com/okou-ai/okou/issues/55217)) ([2a6070a](https://github.com/okou-ai/okou/commit/2a6070a5d804713c7640a4348c06384915e6e483))
* **platform:** polish remote access directory cards, labels, menus, and connections dialog ([#55252](https://github.com/okou-ai/okou/issues/55252)) ([234dfed](https://github.com/okou-ai/okou/commit/234dfed0b89b486463c6e67a0d17a7a1de45be44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.1
    * @okouai/core bumped to 8.928.1
    * @okouai/ui bumped to 1.27.21

## [0.1247.0](https://github.com/okou-ai/okou/compare/app-v0.1246.0...app-v0.1247.0) (2026-12-09)


### Features

* **platform:** move remote access guide to compact toolbar icon button ([#55210](https://github.com/okou-ai/okou/issues/55210)) ([5cdfd58](https://github.com/okou-ai/okou/commit/5cdfd585880612b02b2455ef5ff4076bb392afee))


### Bug Fixes

* **platform:** unify remote access dialogs with standard components ([#55193](https://github.com/okou-ai/okou/issues/55193)) ([0cec930](https://github.com/okou-ai/okou/commit/0cec930425b5084d1bfc8739720baf7bb9637a16))

## [0.1246.0](https://github.com/okou-ai/okou/compare/app-v0.1245.1...app-v0.1246.0) (2026-12-09)


### Features

* rename built-in auto model display name to okou ([#55180](https://github.com/okou-ai/okou/issues/55180)) ([097c6b3](https://github.com/okou-ai/okou/commit/097c6b3e21c8e5ea6f7f77778c21dcd83f0463a4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.0
    * @okouai/connectors bumped to 3.31.0
    * @okouai/core bumped to 8.928.0
    * @okouai/ui bumped to 1.27.20

## [0.1245.1](https://github.com/okou-ai/okou/compare/app-v0.1245.0...app-v0.1245.1) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.3.0
    * @okouai/core bumped to 8.927.1
    * @okouai/ui bumped to 1.27.19

## [0.1245.0](https://github.com/okou-ai/okou/compare/app-v0.1244.5...app-v0.1245.0) (2026-12-09)


### Features

* **chat:** store workspace in thread meta and retire legacy remote toggles ([#55164](https://github.com/okou-ai/okou/issues/55164)) ([a0aad8b](https://github.com/okou-ai/okou/commit/a0aad8bf2ec24eee4b588f48156ccf78726e13cc))


### Bug Fixes

* **app:** remove swipe paging from for you cards ([#55169](https://github.com/okou-ai/okou/issues/55169)) ([0a970a3](https://github.com/okou-ai/okou/commit/0a970a3536ab4168df1d6b2e0f933f6973e9eb12))


### Reverts

* **app:** remove checkbox context from artifact previews ([#55174](https://github.com/okou-ai/okou/issues/55174)) ([d19835e](https://github.com/okou-ai/okou/commit/d19835e526926281d908c7a38baf7935d8c8d12d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.2.0
    * @okouai/core bumped to 8.927.0
    * @okouai/ui bumped to 1.27.18

## [0.1244.5](https://github.com/okou-ai/okou/compare/app-v0.1244.4...app-v0.1244.5) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.1.0
    * @okouai/core bumped to 8.926.4
    * @okouai/ui bumped to 1.27.17

## [0.1244.4](https://github.com/okou-ai/okou/compare/app-v0.1244.3...app-v0.1244.4) (2026-12-09)


### Refactoring

* **app:** refresh subscription usage on popover open and drop composer quota ([#55150](https://github.com/okou-ai/okou/issues/55150)) ([259130a](https://github.com/okou-ai/okou/commit/259130ac0f8a82e2fda7c18dacdc42b394f36368))

## [0.1244.3](https://github.com/okou-ai/okou/compare/app-v0.1244.2...app-v0.1244.3) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.0.0
    * @okouai/core bumped to 8.926.3
    * @okouai/ui bumped to 1.27.16

## [0.1244.2](https://github.com/okou-ai/okou/compare/app-v0.1244.1...app-v0.1244.2) (2026-12-08)


### Refactoring

* remove remote device connection moves and simplify device cards ([#55120](https://github.com/okou-ai/okou/issues/55120)) ([6c6d55c](https://github.com/okou-ai/okou/commit/6c6d55c8e9655772f948a669e24af35d18390621))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.2
    * @okouai/core bumped to 8.926.2
    * @okouai/ui bumped to 1.27.15

## [0.1244.1](https://github.com/okou-ai/okou/compare/app-v0.1244.0...app-v0.1244.1) (2026-12-08)


### Performance Improvements

* **app:** debounce connector catalog discovery search by 200ms ([#55110](https://github.com/okou-ai/okou/issues/55110)) ([cb061fa](https://github.com/okou-ai/okou/commit/cb061fa1e24f4fee943bc2a40250193d63fa5190))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.1
    * @okouai/core bumped to 8.926.1
    * @okouai/ui bumped to 1.27.14

## [0.1244.0](https://github.com/okou-ai/okou/compare/app-v0.1243.0...app-v0.1244.0) (2026-12-08)


### Features

* **app:** add checkbox context from artifact previews ([#55102](https://github.com/okou-ai/okou/issues/55102)) ([459a0e5](https://github.com/okou-ai/okou/commit/459a0e501ec41024bd362835b6dad9176dda0cc4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.0
    * @okouai/core bumped to 8.926.0
    * @okouai/ui bumped to 1.27.13

## [0.1243.0](https://github.com/okou-ai/okou/compare/app-v0.1242.1...app-v0.1243.0) (2026-12-08)


### Features

* **platform:** align add credential dialog with remote access design system ([#55094](https://github.com/okou-ai/okou/issues/55094)) ([5902580](https://github.com/okou-ai/okou/commit/59025807e0ced694a3143c542dbf439b7a4a9d64))
* **platform:** polish private network settings and dialog forms ([#55091](https://github.com/okou-ai/okou/issues/55091)) ([59dd7fa](https://github.com/okou-ai/okou/commit/59dd7fa81107bce05521d1d586b568e135719d36))
* **platform:** streamline remote access device and connection dialogs ([#55080](https://github.com/okou-ai/okou/issues/55080)) ([84ee3ac](https://github.com/okou-ai/okou/commit/84ee3ac8b7ddb27de5389ced68e707443f7662c9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.180.0
    * @okouai/core bumped to 8.925.2
    * @okouai/ui bumped to 1.27.12

## [0.1242.1](https://github.com/okou-ai/okou/compare/app-v0.1242.0...app-v0.1242.1) (2026-12-08)


### Bug Fixes

* **app:** preserve formulas in chat quotes ([#55084](https://github.com/okou-ai/okou/issues/55084)) ([2748a28](https://github.com/okou-ai/okou/commit/2748a28c1a73d657b53cf875224f3b78d51bbb69))


### Refactoring

* remove followup placeholder and thread workspace feature switches ([#55068](https://github.com/okou-ai/okou/issues/55068)) ([3559790](https://github.com/okou-ai/okou/commit/3559790b71e8005d2208f27916ac324f977b516c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.925.1
    * @okouai/ui bumped to 1.27.11

## [0.1242.0](https://github.com/okou-ai/okou/compare/app-v0.1241.0...app-v0.1242.0) (2026-12-08)


### Features

* **app:** simplify private network settings in one dialog ([#55065](https://github.com/okou-ai/okou/issues/55065)) ([304604a](https://github.com/okou-ai/okou/commit/304604ae81bbe7b9af34dbdb536fc39eea742075))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.925.0
    * @okouai/ui bumped to 1.27.10

## [0.1241.0](https://github.com/okou-ai/okou/compare/app-v0.1240.0...app-v0.1241.0) (2026-12-08)


### Features

* **app:** simplify private network creation in one dialog ([#55057](https://github.com/okou-ai/okou/issues/55057)) ([d633cd0](https://github.com/okou-ai/okou/commit/d633cd06836523f9cc19b65542fb5b616e52d584))
* **platform:** describe models in the image picker ([#55062](https://github.com/okou-ai/okou/issues/55062)) ([5c09052](https://github.com/okou-ai/okou/commit/5c09052b656156813aa6e6bba3f6e156e87dd9dc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.179.0
    * @okouai/core bumped to 8.924.0
    * @okouai/ui bumped to 1.27.9

## [0.1240.0](https://github.com/okou-ai/okou/compare/app-v0.1239.0...app-v0.1240.0) (2026-12-08)


### Features

* **billing:** settle grants by stripe price and protect paid subscriptions ([#55049](https://github.com/okou-ai/okou/issues/55049)) ([91f9a74](https://github.com/okou-ai/okou/commit/91f9a74faeaf1d51264a5f2e0b2ebc3615115444))
* **mail:** send confirmed mail batches with rolling concurrency of 3 ([#55050](https://github.com/okou-ai/okou/issues/55050)) ([309bc0d](https://github.com/okou-ai/okou/commit/309bc0dccf185110bf69ff0a991ef4d09145cc70))


### Bug Fixes

* **app:** clarify local workspace entry icon ([#55052](https://github.com/okou-ai/okou/issues/55052)) ([ad36d50](https://github.com/okou-ai/okou/commit/ad36d507e1447164914c55cd72ab84f22d1f1a72))
* **platform:** align remote access toolbar controls ([#55053](https://github.com/okou-ai/okou/issues/55053)) ([e3665e5](https://github.com/okou-ai/okou/commit/e3665e50fe0bdbe325724568cad646b1045c892b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.178.0
    * @okouai/core bumped to 8.923.1
    * @okouai/ui bumped to 1.27.8

## [0.1239.0](https://github.com/okou-ai/okou/compare/app-v0.1238.5...app-v0.1239.0) (2026-12-08)


### Features

* enable thread workspace and remote devices feature switches ([#55045](https://github.com/okou-ai/okou/issues/55045)) ([30f3b8c](https://github.com/okou-ai/okou/commit/30f3b8cfab74284ffad10217b6350f8be9bceae3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.923.0
    * @okouai/ui bumped to 1.27.7

## [0.1238.5](https://github.com/okou-ai/okou/compare/app-v0.1238.4...app-v0.1238.5) (2026-12-08)


### Bug Fixes

* **app:** discard stale session output after run completion ([#55012](https://github.com/okou-ai/okou/issues/55012)) ([520b457](https://github.com/okou-ai/okou/commit/520b45704e08373735d518740fedf0b2d5c31c9e))
* **app:** polish the delivered-deck suggestion chips ([#55026](https://github.com/okou-ai/okou/issues/55026)) ([88ec06d](https://github.com/okou-ai/okou/commit/88ec06d78bf663cb386b2f32518456c1d59f678f))
* **app:** polish the google drive picker menu and attachment motion ([#55020](https://github.com/okou-ai/okou/issues/55020)) ([9da785e](https://github.com/okou-ai/okou/commit/9da785eecd7fab9ef96ce366922322af62773e7f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.177.0
    * @okouai/core bumped to 8.922.6
    * @okouai/ui bumped to 1.27.6

## [0.1238.4](https://github.com/okou-ai/okou/compare/app-v0.1238.3...app-v0.1238.4) (2026-12-08)


### Bug Fixes

* **app:** polish project artifact mentions in the composer ([#55002](https://github.com/okou-ai/okou/issues/55002)) ([be7f770](https://github.com/okou-ai/okou/commit/be7f7702d9b72e0b178cf671a1eef8033e0ac8f1))

## [0.1238.3](https://github.com/okou-ai/okou/compare/app-v0.1238.2...app-v0.1238.3) (2026-12-08)


### Bug Fixes

* **app:** hide raw wechat account id on works card ([#54991](https://github.com/okou-ai/okou/issues/54991)) ([33d3145](https://github.com/okou-ai/okou/commit/33d31456d558e1cbe8c72ac1621ad1d997d18c42))
* **app:** polish batch email review feedback, status and motion ([#54966](https://github.com/okou-ai/okou/issues/54966)) ([b6d2d8f](https://github.com/okou-ai/okou/commit/b6d2d8fc9ca039a7aceaeced12def762842f980c))
* **app:** scope the artifact search spinner to searches ([#54993](https://github.com/okou-ai/okou/issues/54993)) ([7d881dd](https://github.com/okou-ai/okou/commit/7d881ddc434d0c3b807cf49531a793767757095b))

## [0.1238.2](https://github.com/okou-ai/okou/compare/app-v0.1238.1...app-v0.1238.2) (2026-12-08)


### Bug Fixes

* **app:** clarify when task reward credits arrive ([#54992](https://github.com/okou-ai/okou/issues/54992)) ([ea02e80](https://github.com/okou-ai/okou/commit/ea02e805caab7faa1f086efb4179b203d9ff4aae))


### Refactoring

* **api,app,db:** retire activity debug views and add last_thread_run_meta ([#54976](https://github.com/okou-ai/okou/issues/54976)) ([b19d80c](https://github.com/okou-ai/okou/commit/b19d80ca752a6dac89cb0c8721c2b95b0441bd63))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.176.1
    * @okouai/core bumped to 8.922.5
    * @okouai/ui bumped to 1.27.5

## [0.1238.1](https://github.com/okou-ai/okou/compare/app-v0.1238.0...app-v0.1238.1) (2026-12-08)


### Bug Fixes

* **app:** remove capability tray scroll snap and keep scrollbar above composer ([#54986](https://github.com/okou-ai/okou/issues/54986)) ([0f110cd](https://github.com/okou-ai/okou/commit/0f110cdd714cce6f20ad55c7e8d9307c687d6d9a))
* **app:** skip thread workspace fetch before optimistic creation settles ([#54982](https://github.com/okou-ai/okou/issues/54982)) ([3254f9e](https://github.com/okou-ai/okou/commit/3254f9e9c5fa475363e326ca9118102f06e16f4c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.176.0
    * @okouai/core bumped to 8.922.4
    * @okouai/ui bumped to 1.27.4

## [0.1238.0](https://github.com/okou-ai/okou/compare/app-v0.1237.2...app-v0.1238.0) (2026-12-08)


### Features

* **app:** render unbound workspace button as icon without divider ([#54948](https://github.com/okou-ai/okou/issues/54948)) ([00108fd](https://github.com/okou-ai/okou/commit/00108fdf949b79aa4036232438562a613cabc2fa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.175.0
    * @okouai/core bumped to 8.922.3
    * @okouai/ui bumped to 1.27.3

## [0.1237.2](https://github.com/okou-ai/okou/compare/app-v0.1237.1...app-v0.1237.2) (2026-12-07)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.174.0
    * @okouai/core bumped to 8.922.2
    * @okouai/ui bumped to 1.27.2

## [0.1237.1](https://github.com/okou-ai/okou/compare/app-v0.1237.0...app-v0.1237.1) (2026-12-07)


### Bug Fixes

* **platform:** align remote access navigation and forms with the design system ([#54881](https://github.com/okou-ai/okou/issues/54881)) ([ce4a4e3](https://github.com/okou-ai/okou/commit/ce4a4e3ec46b3b539b7a8d05c50667d4f19893f9))
* **platform:** tidy the built-in tools cards ([#54878](https://github.com/okou-ai/okou/issues/54878)) ([3bcf7a6](https://github.com/okou-ai/okou/commit/3bcf7a602bb5c4dbb903c1ded6c643c63762a310))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.173.0
    * @okouai/core bumped to 8.922.1
    * @okouai/ui bumped to 1.27.1

## [0.1237.0](https://github.com/okou-ai/okou/compare/app-v0.1236.0...app-v0.1237.0) (2026-12-07)


### Features

* load batch email reviews on scroll and send across the full selection ([#54859](https://github.com/okou-ai/okou/issues/54859)) ([a976317](https://github.com/okou-ai/okou/commit/a976317b56120152002c329fc0722b9e1b63400e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.172.1
    * @okouai/core bumped to 8.922.0
    * @okouai/ui bumped to 1.27.0

## [0.1236.0](https://github.com/okou-ai/okou/compare/app-v0.1235.0...app-v0.1236.0) (2026-12-07)


### Features

* add workspace folder browser in composer popover ([#54850](https://github.com/okou-ai/okou/issues/54850)) ([3865511](https://github.com/okou-ai/okou/commit/3865511bdb6664e4f1e8242034688098b2f5a1b7))
* support mcp form elicitation via url-backed chat cards and standalone pages ([#54798](https://github.com/okou-ai/okou/issues/54798)) ([11f534f](https://github.com/okou-ai/okou/commit/11f534fce8f0982b61805f40881248028ff4d2a4))


### Bug Fixes

* **platform:** sort image model options by vendor ([#54853](https://github.com/okou-ai/okou/issues/54853)) ([ba1ca68](https://github.com/okou-ai/okou/commit/ba1ca68faa1c060513616504cece95c02e2c9741))
* **ui:** paint scroll-area focus ring on root overlay and standardize focusable modes ([#54854](https://github.com/okou-ai/okou/issues/54854)) ([29527a6](https://github.com/okou-ai/okou/commit/29527a6ee8ef482a5775f11cf60c5131bd8d2cfc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.172.0
    * @okouai/core bumped to 8.921.0
    * @okouai/ui bumped to 1.26.5

## [0.1235.0](https://github.com/okou-ai/okou/compare/app-v0.1234.0...app-v0.1235.0) (2026-12-07)


### Features

* **app:** show create shortcuts in slash search ([#54839](https://github.com/okou-ai/okou/issues/54839)) ([26fef48](https://github.com/okou-ai/okou/commit/26fef487d839b9eb3f855e18cdf51bbf7d46f450))


### Refactoring

* **chat:** retire the cancellation recovery pending thread state ([#54814](https://github.com/okou-ai/okou/issues/54814)) ([c33142b](https://github.com/okou-ai/okou/commit/c33142b1603a2ba04986ebb4a92b5b37a5741eba))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.171.1
    * @okouai/core bumped to 8.920.0
    * @okouai/ui bumped to 1.26.4

## [0.1234.0](https://github.com/okou-ai/okou/compare/app-v0.1233.2...app-v0.1234.0) (2026-12-07)


### Features

* add composer thread workspace binding ([#54820](https://github.com/okou-ai/okou/issues/54820)) ([058736b](https://github.com/okou-ai/okou/commit/058736b7bcc05cd38a16957e7f2c5ee729bd12b8))


### Bug Fixes

* **app:** open artifact source chats without a page reload ([#54827](https://github.com/okou-ai/okou/issues/54827)) ([302cb7b](https://github.com/okou-ai/okou/commit/302cb7b8c2e38240926a7327b08bf69c96730209))
* **platform:** lighten the voice chip play control and tidy the recording tray ([#54836](https://github.com/okou-ai/okou/issues/54836)) ([3ff3bbd](https://github.com/okou-ai/okou/commit/3ff3bbd3479ff3e1ddb657a4e16622b96ebb5e03))


### Refactoring

* **platform:** bound browser input drain loop by pending receipts ([#54831](https://github.com/okou-ai/okou/issues/54831)) ([59a362d](https://github.com/okou-ai/okou/commit/59a362d039dbbeda485c0da74bd99e41cd3de236))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.171.0
    * @okouai/core bumped to 8.919.0
    * @okouai/ui bumped to 1.26.3

## [0.1233.2](https://github.com/okou-ai/okou/compare/app-v0.1233.1...app-v0.1233.2) (2026-12-07)


### Bug Fixes

* **app:** remove project filtering from the artifact library ([#54795](https://github.com/okou-ai/okou/issues/54795)) ([6d73731](https://github.com/okou-ai/okou/commit/6d73731b771a4b4eb7bea9346c1a91950d20dd12))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.4
    * @okouai/core bumped to 8.918.0
    * @okouai/ui bumped to 1.26.2

## [0.1233.1](https://github.com/okou-ai/okou/compare/app-v0.1233.0...app-v0.1233.1) (2026-12-07)


### Bug Fixes

* **platform:** refine the composer voice recording tray ([#54796](https://github.com/okou-ai/okou/issues/54796)) ([effea32](https://github.com/okou-ai/okou/commit/effea32f957034ba806bef4252f2d2a805739bc8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.3
    * @okouai/core bumped to 8.917.3
    * @okouai/ui bumped to 1.26.1

## [0.1233.0](https://github.com/okou-ai/okou/compare/app-v0.1232.0...app-v0.1233.0) (2026-12-07)


### Features

* **app:** refine the artifact link hover card layout ([#54771](https://github.com/okou-ai/okou/issues/54771)) ([334df06](https://github.com/okou-ai/okou/commit/334df0696fb529479c23923cba02b8a90f85978b))


### Bug Fixes

* **app:** land fork references on one line above the draft ([#54761](https://github.com/okou-ai/okou/issues/54761)) ([1af9221](https://github.com/okou-ai/okou/commit/1af9221d4a237530b3c161f3daa4341ba5cfbb30))
* **platform:** keep the chat list viewport from taking focus ([#54759](https://github.com/okou-ai/okou/issues/54759)) ([a3ab547](https://github.com/okou-ai/okou/commit/a3ab5479a042d468359eeb487bd9db6edb6cc627))


### Refactoring

* **billing:** retire app redemption flows ([#54141](https://github.com/okou-ai/okou/issues/54141)) ([090d33a](https://github.com/okou-ai/okou/commit/090d33a6e2aec11a9e44cf129633364a555e92bc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.2
    * @okouai/core bumped to 8.917.2
    * @okouai/ui bumped to 1.26.0

## [0.1232.0](https://github.com/okou-ai/okou/compare/app-v0.1231.0...app-v0.1232.0) (2026-12-07)


### Features

* **app:** open create tabs from typed slash shortcuts ([#54740](https://github.com/okou-ai/okou/issues/54740)) ([dbe19c9](https://github.com/okou-ai/okou/commit/dbe19c9459f1178726d7ebff57eb4449b761589e))


### Bug Fixes

* **app:** scope the quick actions connector catalog ([#54729](https://github.com/okou-ai/okou/issues/54729)) ([e5ddbb1](https://github.com/okou-ai/okou/commit/e5ddbb1cec54918a3b4d94d37e434e29c6f91c32))
* **browser:** ignore neutral hover during viewer disposal ([#54747](https://github.com/okou-ai/okou/issues/54747)) ([c3290cb](https://github.com/okou-ai/okou/commit/c3290cb190d276188d1daae7de93d08874005b8f))
* **platform:** localize google ai errors and fix reset card, framework label, and dialog races ([#54750](https://github.com/okou-ai/okou/issues/54750)) ([72508b9](https://github.com/okou-ai/okou/commit/72508b9712dfdacffa1c83482b53c99a5f8d6e28))


### Refactoring

* remove the pi codex subscription reader path ([#54730](https://github.com/okou-ai/okou/issues/54730)) ([a572280](https://github.com/okou-ai/okou/commit/a572280454bacbd13488eeb5645d77803da9f75b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.1
    * @okouai/core bumped to 8.917.1
    * @okouai/ui bumped to 1.25.20

## [0.1231.0](https://github.com/okou-ai/okou/compare/app-v0.1230.2...app-v0.1231.0) (2026-12-07)


### Features

* run codex subscriptions on native codex and retire the codex execution switch ([#54685](https://github.com/okou-ai/okou/issues/54685)) ([6d6f676](https://github.com/okou-ai/okou/commit/6d6f676cab42543ff83a46ae5907cf0637c5bb67))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.0
    * @okouai/core bumped to 8.917.0
    * @okouai/ui bumped to 1.25.19

## [0.1230.2](https://github.com/okou-ai/okou/compare/app-v0.1230.1...app-v0.1230.2) (2026-12-06)


### Performance Improvements

* **app:** speed up artifact project and favorites switching ([#54669](https://github.com/okou-ai/okou/issues/54669)) ([7069161](https://github.com/okou-ai/okou/commit/70691611dd306545bf881871537de799f755d987))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.169.1
    * @okouai/core bumped to 8.916.3
    * @okouai/ui bumped to 1.25.18

## [0.1230.1](https://github.com/okou-ai/okou/compare/app-v0.1230.0...app-v0.1230.1) (2026-12-06)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.169.0
    * @okouai/connectors bumped to 3.30.3
    * @okouai/core bumped to 8.916.2
    * @okouai/ui bumped to 1.25.17

## [0.1230.0](https://github.com/okou-ai/okou/compare/app-v0.1229.5...app-v0.1230.0) (2026-12-06)


### Features

* **platform:** add illustrated pay-as-you-go dialog ([#54207](https://github.com/okou-ai/okou/issues/54207)) ([619644d](https://github.com/okou-ai/okou/commit/619644df5c3cc39e2fc6f8c57f6709704f8fae9f))
* report actual runner storage mounts in activity debug ([#54587](https://github.com/okou-ai/okou/issues/54587)) ([5298676](https://github.com/okou-ai/okou/commit/5298676a8619c4d502dc8af50aba2bb3ac65704b))


### Bug Fixes

* **app:** allow free users to download chat uploads ([#54607](https://github.com/okou-ai/okou/issues/54607)) ([717fd8e](https://github.com/okou-ai/okou/commit/717fd8e4264204b0a8b135d119e462a4b93dcee9))
* **app:** keep the for you loading skeleton at card height ([#54598](https://github.com/okou-ai/okou/issues/54598)) ([f3605c3](https://github.com/okou-ai/okou/commit/f3605c39696a5a7c2549dabf877426d935e8bf40))
* **app:** size the for you deck to its content ([#54211](https://github.com/okou-ai/okou/issues/54211)) ([f48b974](https://github.com/okou-ai/okou/commit/f48b974201c7928d55e5a8a5e44746854f3b0137))
* **billing:** clarify plan value and align pricing cards ([#54206](https://github.com/okou-ai/okou/issues/54206)) ([7d60fdb](https://github.com/okou-ai/okou/commit/7d60fdb547fbfd65d1df20802de507a1563d9f45))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.168.0
    * @okouai/core bumped to 8.916.1
    * @okouai/ui bumped to 1.25.16

## [0.1229.5](https://github.com/okou-ai/okou/compare/app-v0.1229.4...app-v0.1229.5) (2026-12-06)


### Bug Fixes

* **app:** use the composer image model for the current run ([#54219](https://github.com/okou-ai/okou/issues/54219)) ([5ff097c](https://github.com/okou-ai/okou/commit/5ff097c1b0393856cd0f1dca86debd15cdf9efe5))
* **platform:** reset ended google ai sign-in sessions and align account menu rows ([#54521](https://github.com/okou-ai/okou/issues/54521)) ([39666f6](https://github.com/okou-ai/okou/commit/39666f6e6450379d0c3f164d281eaf3540f5069a))


### Refactoring

* **api:** drop run reads from model recovery and failed-run account routes ([#54479](https://github.com/okou-ai/okou/issues/54479)) ([d8c05b7](https://github.com/okou-ai/okou/commit/d8c05b7640b90e64b55bd0722e994d121232c8a1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.3
    * @okouai/core bumped to 8.916.0
    * @okouai/ui bumped to 1.25.15

## [0.1229.4](https://github.com/okou-ai/okou/compare/app-v0.1229.3...app-v0.1229.4) (2026-12-05)


### Bug Fixes

* **platform:** complete google ai icon, quota, reconnect, and usage-limit handling ([#54432](https://github.com/okou-ai/okou/issues/54432)) ([aeff830](https://github.com/okou-ai/okou/commit/aeff830e3a2658d9398da4b8ec6e082ae91df3e8))


### Refactoring

* **api:** remove unused run list and run detail routes ([#54425](https://github.com/okou-ai/okou/issues/54425)) ([b72b925](https://github.com/okou-ai/okou/commit/b72b92522b05eab38ffeb69e70e0f30a845db652))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.2
    * @okouai/core bumped to 8.915.6
    * @okouai/ui bumped to 1.25.14

## [0.1229.3](https://github.com/okou-ai/okou/compare/app-v0.1229.2...app-v0.1229.3) (2026-12-05)


### Refactoring

* **db:** drop dead run storage and stop unused run writes ([#54391](https://github.com/okou-ai/okou/issues/54391)) ([fbdd4c5](https://github.com/okou-ai/okou/commit/fbdd4c54a7dc04bc015fcc584e7ec125607b9378))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.1
    * @okouai/core bumped to 8.915.5
    * @okouai/ui bumped to 1.25.13

## [0.1229.2](https://github.com/okou-ai/okou/compare/app-v0.1229.1...app-v0.1229.2) (2026-12-05)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.0
    * @okouai/core bumped to 8.915.4
    * @okouai/ui bumped to 1.25.12

## [0.1229.1](https://github.com/okou-ai/okou/compare/app-v0.1229.0...app-v0.1229.1) (2026-12-05)


### Bug Fixes

* **app:** abort the root signal on safari unload to release discarded pages ([#54379](https://github.com/okou-ai/okou/issues/54379)) ([9ba8e0b](https://github.com/okou-ai/okou/commit/9ba8e0b0b858a9db644c10f5003b25b89a0d6b9e))
* **app:** rank mention and slash suggestions per source, three each ([#54387](https://github.com/okou-ai/okou/issues/54387)) ([fbca930](https://github.com/okou-ai/okou/commit/fbca9307b64f786ef85667309f2b1c3e7508ac1d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.3
    * @okouai/core bumped to 8.915.3
    * @okouai/ui bumped to 1.25.11

## [0.1229.0](https://github.com/okou-ai/okou/compare/app-v0.1228.1...app-v0.1229.0) (2026-12-04)


### Features

* **app:** add connector quick actions to the composer ([#54242](https://github.com/okou-ai/okou/issues/54242)) ([390c1bc](https://github.com/okou-ai/okou/commit/390c1bc0bf43f78f82a9c57472b2960c03cd005d))


### Bug Fixes

* **ui:** omit focus outline on non-tabbable scroll viewports ([#54297](https://github.com/okou-ai/okou/issues/54297)) ([436d707](https://github.com/okou-ai/okou/commit/436d707bae200a4ada1a55f1522a29dba6eff312))


### Performance Improvements

* **app:** right-size chat and markdown image thumbnails ([#54299](https://github.com/okou-ai/okou/issues/54299)) ([bc5acc9](https://github.com/okou-ai/okou/commit/bc5acc9bd5aa2395c03c5d61493262d2e99b4512))
* **models:** unify startup model endpoints into get /api/v2/models ([#54280](https://github.com/okou-ai/okou/issues/54280)) ([ceaa263](https://github.com/okou-ai/okou/commit/ceaa263c5acec9ce1d5f8b8c675e1db0c04bfc10))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.2
    * @okouai/connectors bumped to 3.30.2
    * @okouai/core bumped to 8.915.2
    * @okouai/ui bumped to 1.25.10

## [0.1228.1](https://github.com/okou-ai/okou/compare/app-v0.1228.0...app-v0.1228.1) (2026-12-04)


### Refactoring

* **api-contracts:** extract backend-only constants and mark side-effect-free ([#54272](https://github.com/okou-ai/okou/issues/54272)) ([bc19f87](https://github.com/okou-ai/okou/commit/bc19f872cc17549c20573d72e12b24ef95d5cc30))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.1
    * @okouai/core bumped to 8.915.1
    * @okouai/ui bumped to 1.25.9

## [0.1228.0](https://github.com/okou-ai/okou/compare/app-v0.1227.0...app-v0.1228.0) (2026-12-04)


### Features

* **app:** choose the presentation format in the composer ([#54193](https://github.com/okou-ai/okou/issues/54193)) ([85ee723](https://github.com/okou-ai/okou/commit/85ee7231630e1798d3ee873088daceb899ae8d34))
* **browser:** restore lightweight address-bar search and completion ([#54245](https://github.com/okou-ai/okou/issues/54245)) ([bbab275](https://github.com/okou-ai/okou/commit/bbab27570b76c3faee0900be4aec17c683ba12a4))
* filter artifact library by project ([#54249](https://github.com/okou-ai/okou/issues/54249)) ([3e88e07](https://github.com/okou-ai/okou/commit/3e88e07e75cb93a99ec79dcca5eb5b561e5f6972))


### Bug Fixes

* **platform:** show keyboard focus on the chat sidebar ([#54227](https://github.com/okou-ai/okou/issues/54227)) ([3792811](https://github.com/okou-ai/okou/commit/37928111618c098dea3a1d6e8ca95997cca80beb))


### Refactoring

* **app:** link remote access help to the public docs ([#54247](https://github.com/okou-ai/okou/issues/54247)) ([e3bf534](https://github.com/okou-ai/okou/commit/e3bf534406f6641a5ea2bdf1599a8df72539c76d))
* **platform:** consolidate markdown table styles ([#54244](https://github.com/okou-ai/okou/issues/54244)) ([f6692f3](https://github.com/okou-ai/okou/commit/f6692f39dd11c6f034c4d50cfbce8243ec9eaa91))
* **ui:** standardize platform scroll areas ([#54240](https://github.com/okou-ai/okou/issues/54240)) ([a0947b4](https://github.com/okou-ai/okou/commit/a0947b49357d54bab0ec524c999d3b618b0439b5))


### Performance Improvements

* **app:** defer voice-io quota check until recording starts ([#54248](https://github.com/okou-ai/okou/issues/54248)) ([65c0249](https://github.com/okou-ai/okou/commit/65c02496da3ad96bdcee340d9c1f160fe4c50b8d))
* **app:** read sidebar upgrade card tier from prefetched org ([#54251](https://github.com/okou-ai/okou/issues/54251)) ([34bef83](https://github.com/okou-ai/okou/commit/34bef83ccc0dadaf45d28f508e9a43d27d2ba9c0))
* **app:** remove sidebar slack scope badge and legacy growth entry ([#54237](https://github.com/okou-ai/okou/issues/54237)) ([acde968](https://github.com/okou-ai/okou/commit/acde968de8ce89f3b0394dae68ffac4310a3b5da))
* **app:** serve animated AVIF okou avatars and resize plan card images ([#54250](https://github.com/okou-ai/okou/issues/54250)) ([9c60180](https://github.com/okou-ai/okou/commit/9c6018072b8ad14c5b2e21a8b317b08c7a444ae9))
* **app:** serve built-in template catalogs via api ([#54238](https://github.com/okou-ai/okou/issues/54238)) ([3740421](https://github.com/okou-ai/okou/commit/37404210a3bcd62deb7e2ac18e14cfef7457d01c))
* **feature-switches:** add lightweight enabled and lab endpoints ([#54220](https://github.com/okou-ai/okou/issues/54220)) ([3e59279](https://github.com/okou-ai/okou/commit/3e5927993ef855b3f721b1c3822b115ba6faaa5f))
* **platform:** sync chat thread events and detail without waiting for realtime ([#54253](https://github.com/okou-ai/okou/issues/54253)) ([43680e5](https://github.com/okou-ai/okou/commit/43680e5ff4e4983cb600c0e2b581deb64af727a8))
* **realtime:** use prefetched ably jwt for web realtime auth ([#54246](https://github.com/okou-ai/okou/issues/54246)) ([952499b](https://github.com/okou-ai/okou/commit/952499b666fb0d39c96da4af00a49b0ea4af295d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.0
    * @okouai/core bumped to 8.915.0
    * @okouai/ui bumped to 1.25.8

## [0.1227.0](https://github.com/okou-ai/okou/compare/app-v0.1226.0...app-v0.1227.0) (2026-12-04)


### Features

* **app:** remove zip preview and gate direct download for unsupported chat files ([#54213](https://github.com/okou-ai/okou/issues/54213)) ([d7bb3f3](https://github.com/okou-ai/okou/commit/d7bb3f3b425ffee41840869dc7d606bb600e6f4c))
* roll out free-plan generation limits and remove their switches ([#54212](https://github.com/okou-ai/okou/issues/54212)) ([3206085](https://github.com/okou-ai/okou/commit/3206085a6a32c51e74cd7f404fd73b323e6213bb))


### Bug Fixes

* **app:** remove the for you header gradient ([#54216](https://github.com/okou-ai/okou/issues/54216)) ([896f581](https://github.com/okou-ai/okou/commit/896f581b57538f3e24ad1a8eba887cbff6a8f11c))
* **app:** route connector authorization through the app api ([#54218](https://github.com/okou-ai/okou/issues/54218)) ([c1bcfbc](https://github.com/okou-ai/okou/commit/c1bcfbc752272fae9146c3071c1f7daf9493d6b1))


### Performance Improvements

* **app:** load agentphone link status on demand instead of watching on homepage ([#54215](https://github.com/okou-ai/okou/issues/54215)) ([efabf2c](https://github.com/okou-ai/okou/commit/efabf2cdb4480a42294181e8b54939db2a489634))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.914.0
    * @okouai/ui bumped to 1.25.7

## [0.1226.0](https://github.com/okou-ai/okou/compare/app-v0.1225.1...app-v0.1226.0) (2026-12-04)


### Features

* **app:** add an image model picker to the composer ([#54194](https://github.com/okou-ai/okou/issues/54194)) ([c718469](https://github.com/okou-ai/okou/commit/c7184699b00a80e8c968d5da910b8ced8ca2a270))
* **core:** roll out follow-up placeholder to all users ([#54199](https://github.com/okou-ai/okou/issues/54199)) ([92cdb23](https://github.com/okou-ai/okou/commit/92cdb23aa567917f4e4e0c14b5465877c654e480))
* **platform:** lay out built-in tools as two-column cards ([#54187](https://github.com/okou-ai/okou/issues/54187)) ([5b6b9e9](https://github.com/okou-ai/okou/commit/5b6b9e9daa33dad25688d71ce5b6d1bd3fdd1b18))


### Bug Fixes

* **app:** keep the cuff separate on rated feedback thumbs ([#54204](https://github.com/okou-ai/okou/issues/54204)) ([b05c9bc](https://github.com/okou-ai/okou/commit/b05c9bc6dbce0905e22cb5d20221af2882834156))
* **org-invite:** limit free workspaces to three people ([#54175](https://github.com/okou-ai/okou/issues/54175)) ([5a05e2c](https://github.com/okou-ai/okou/commit/5a05e2c84fe8b78e371e50ba0da08a275d95cd3f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.3
    * @okouai/connectors bumped to 3.30.1
    * @okouai/core bumped to 8.913.0
    * @okouai/ui bumped to 1.25.6

## [0.1225.1](https://github.com/okou-ai/okou/compare/app-v0.1225.0...app-v0.1225.1) (2026-12-04)


### Bug Fixes

* **image:** retire gpt image 1 ([#54173](https://github.com/okou-ai/okou/issues/54173)) ([5374092](https://github.com/okou-ai/okou/commit/5374092d81cbbfb287aa9fb6a31ab4e2baf3fc9f))


### Refactoring

* remove chatLatestTurnScrollRoom feature switch ([#54183](https://github.com/okou-ai/okou/issues/54183)) ([76d3c94](https://github.com/okou-ai/okou/commit/76d3c9412000c418a7dde1b0c35ee2f055117d73))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.2
    * @okouai/core bumped to 8.912.1
    * @okouai/ui bumped to 1.25.5

## [0.1225.0](https://github.com/okou-ai/okou/compare/app-v0.1224.3...app-v0.1225.0) (2026-12-04)


### Features

* roll out the email integration and remove its feature switch ([#54165](https://github.com/okou-ai/okou/issues/54165)) ([b1db4ee](https://github.com/okou-ai/okou/commit/b1db4ee1c1732edabb36af5a48c77e8c3c1e5975))


### Bug Fixes

* handle unavailable attachment downloads ([#54157](https://github.com/okou-ai/okou/issues/54157)) ([154eee4](https://github.com/okou-ai/okou/commit/154eee4ebc611611c0e725d8d1f2a1d233ab246d))
* **platform:** handle foreground presence updates as best-effort ([#54171](https://github.com/okou-ai/okou/issues/54171)) ([e8cbbcc](https://github.com/okou-ai/okou/commit/e8cbbcc5dca76429644281d28bd77bf7cd05d9ea))


### Refactoring

* **app:** remove IntersectionObserver usages and ban DOM observers ([#54167](https://github.com/okou-ai/okou/issues/54167)) ([d8c538a](https://github.com/okou-ai/okou/commit/d8c538ade3ada7f21bad15e86ffaa4c35cf6e2c5))
* remove the artifact sharing roles feature switch ([#54163](https://github.com/okou-ai/okou/issues/54163)) ([2af2b01](https://github.com/okou-ai/okou/commit/2af2b01e3d3af29b56eeae906e5410b104017835))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.1
    * @okouai/core bumped to 8.912.0
    * @okouai/ui bumped to 1.25.4

## [0.1224.3](https://github.com/okou-ai/okou/compare/app-v0.1224.2...app-v0.1224.3) (2026-12-04)


### Bug Fixes

* **org-invite:** cap free invitations and remove their credit bonus ([#54140](https://github.com/okou-ai/okou/issues/54140)) ([7b360a1](https://github.com/okou-ai/okou/commit/7b360a1732a92eb7e7dad956370e8ac8b0ed7971))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.911.0
    * @okouai/ui bumped to 1.25.3

## [0.1224.2](https://github.com/okou-ai/okou/compare/app-v0.1224.1...app-v0.1224.2) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.0
    * @okouai/connectors bumped to 3.30.0
    * @okouai/core bumped to 8.910.1
    * @okouai/ui bumped to 1.25.2

## [0.1224.1](https://github.com/okou-ai/okou/compare/app-v0.1224.0...app-v0.1224.1) (2026-12-04)


### Bug Fixes

* allow lab overrides for four beta switches ([#54134](https://github.com/okou-ai/okou/issues/54134)) ([bcbe280](https://github.com/okou-ai/okou/commit/bcbe2800bf0175a8a513c0c7c4924d4524b3ab81))


### Refactoring

* **platform:** add bucketed throttle command and replace chat event sync loop ([#54139](https://github.com/okou-ai/okou/issues/54139)) ([9b32023](https://github.com/okou-ai/okou/commit/9b32023e812b7444f83c26d3096a12f1fbe42e9e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.910.0
    * @okouai/ui bumped to 1.25.1

## [0.1224.0](https://github.com/okou-ai/okou/compare/app-v0.1223.1...app-v0.1224.0) (2026-12-04)


### Features

* **app:** add upward hover card with unified actions for artifact links ([#53396](https://github.com/okou-ai/okou/issues/53396)) ([13fe90d](https://github.com/okou-ai/okou/commit/13fe90d5c59ea86afa159ed0c81b53b3eb31eca6))
* enforce the free presentation slide limit in chat ([#53384](https://github.com/okou-ai/okou/issues/53384)) ([4b89df8](https://github.com/okou-ai/okou/commit/4b89df8a91d45356d61887fa2f0a82d7b9ea0908))
* **image:** add opt-in paywall and default to gpt image 2 ([#53467](https://github.com/okou-ai/okou/issues/53467)) ([1d49156](https://github.com/okou-ai/okou/commit/1d491568147e99b10cbc47b5f1849e50c4d1e8c8))


### Bug Fixes

* **app:** keep drive account choices in a submenu ([#53460](https://github.com/okou-ai/okou/issues/53460)) ([353a9c1](https://github.com/okou-ai/okou/commit/353a9c132414ffa61338eb6a2a2c69cf7a45e48e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.164.0
    * @okouai/core bumped to 8.909.0
    * @okouai/ui bumped to 1.25.0

## [0.1223.1](https://github.com/okou-ai/okou/compare/app-v0.1223.0...app-v0.1223.1) (2026-12-03)


### Bug Fixes

* **app:** align usage rings across subscription accounts ([#53385](https://github.com/okou-ai/okou/issues/53385)) ([c110d5a](https://github.com/okou-ai/okou/commit/c110d5aeea342505dc7b02d1d5d58452a18c126e))


### Performance Improvements

* **app:** restore artifact tabs and defer favorite status ([#53315](https://github.com/okou-ai/okou/issues/53315)) ([3f60fcc](https://github.com/okou-ai/okou/commit/3f60fcc74ee8561bbf8d9d7cae1d6a6572568318))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.908.0
    * @okouai/ui bumped to 1.24.4

## [0.1223.0](https://github.com/okou-ai/okou/compare/app-v0.1222.1...app-v0.1223.0) (2026-12-03)


### Features

* record daily check-ins independently of reward delivery ([#52989](https://github.com/okou-ai/okou/issues/52989)) ([ffbbeca](https://github.com/okou-ai/okou/commit/ffbbeca2547db41401a49a5b3763408e9a28d9d6))


### Bug Fixes

* **app:** reuse saved google drive connections in picker ([#53252](https://github.com/okou-ai/okou/issues/53252)) ([07c7987](https://github.com/okou-ai/okou/commit/07c79873f0fbacf8c68e1d4eceaedd5a1ff05a4d))
* **app:** simplify the presentation slide count menu ([#53329](https://github.com/okou-ai/okou/issues/53329)) ([b7f8145](https://github.com/okou-ai/okou/commit/b7f814531ce7c16ff6a8f9f27b8f60b34e187400))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.163.0
    * @okouai/core bumped to 8.907.0
    * @okouai/ui bumped to 1.24.3

## [0.1222.1](https://github.com/okou-ai/okou/compare/app-v0.1222.0...app-v0.1222.1) (2026-12-03)


### Bug Fixes

* **app:** use the shared menu for artifact sharing roles ([#53320](https://github.com/okou-ai/okou/issues/53320)) ([a39be72](https://github.com/okou-ai/okou/commit/a39be721983363c67421df85cd2ba4887cefab58))

## [0.1222.0](https://github.com/okou-ai/okou/compare/app-v0.1221.0...app-v0.1222.0) (2026-12-03)


### Features

* add artifact library action to start a chat ([#53248](https://github.com/okou-ai/okou/issues/53248)) ([8a8b3fd](https://github.com/okou-ai/okou/commit/8a8b3fdcdb2265b8e8eedaf4e592b835f9429d9f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.162.0
    * @okouai/core bumped to 8.906.2
    * @okouai/ui bumped to 1.24.2

## [0.1221.0](https://github.com/okou-ai/okou/compare/app-v0.1220.0...app-v0.1221.0) (2026-12-03)


### Features

* **app:** show like and dislike inline on chat responses ([#53245](https://github.com/okou-ai/okou/issues/53245)) ([275a861](https://github.com/okou-ai/okou/commit/275a861b7d66214c74643c1527cc95dff04a48c1))


### Bug Fixes

* **app:** restore google drive picker account switching ([#53228](https://github.com/okou-ai/okou/issues/53228)) ([b81c76f](https://github.com/okou-ai/okou/commit/b81c76f3d028c37bf3ecaeed3eed383569295c9b))
* remove edit-original shortcuts from artifacts ([#53241](https://github.com/okou-ai/okou/issues/53241)) ([b1d9c58](https://github.com/okou-ai/okou/commit/b1d9c58d0628b01b3519518969afda014ec95423))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.1
    * @okouai/core bumped to 8.906.1
    * @okouai/ui bumped to 1.24.1

## [0.1220.0](https://github.com/okou-ai/okou/compare/app-v0.1219.1...app-v0.1220.0) (2026-12-03)


### Features

* add editor roles to artifact sharing ([#52938](https://github.com/okou-ai/okou/issues/52938)) ([f16f570](https://github.com/okou-ai/okou/commit/f16f570c9916945425775c06107b61be6f3a3623))
* **mail:** enable batch draft review for staff workspaces ([#53166](https://github.com/okou-ai/okou/issues/53166)) ([e82273f](https://github.com/okou-ai/okou/commit/e82273f842f45238941091cd6cabadfefd9e47d7))


### Bug Fixes

* **app:** prevent PPTX follow-up buttons from flickering ([#53156](https://github.com/okou-ai/okou/issues/53156)) ([b864511](https://github.com/okou-ai/okou/commit/b8645112c54d2cf0b6303c9c52539b9671320614))
* **mail:** refine web batch review ([#53159](https://github.com/okou-ai/okou/issues/53159)) ([f1103c2](https://github.com/okou-ai/okou/commit/f1103c2f420621011e3099af4858a1e44ff65c66))


### Refactoring

* remove the presentation convert feature switch ([#53167](https://github.com/okou-ai/okou/issues/53167)) ([c553383](https://github.com/okou-ai/okou/commit/c55338386f3fa3d72e17eb3ea64cae087aecfb81))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
    * @okouai/ui bumped to 1.24.0

## [0.1219.1](https://github.com/okou-ai/okou/compare/app-v0.1219.0...app-v0.1219.1) (2026-12-03)


### Refactoring

* scope connector account access to members ([#53107](https://github.com/okou-ai/okou/issues/53107)) ([dcbeba4](https://github.com/okou-ai/okou/commit/dcbeba49e771c5a8842b3acd927b25a7a30f13a5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.160.1
    * @okouai/core bumped to 8.905.1
    * @okouai/ui bumped to 1.23.12

## [0.1219.0](https://github.com/okou-ai/okou/compare/app-v0.1218.0...app-v0.1219.0) (2026-12-03)


### Features

* add account selection to the google drive picker ([#53103](https://github.com/okou-ai/okou/issues/53103)) ([413f7c1](https://github.com/okou-ai/okou/commit/413f7c17f3d0f287afd26b305085d3f34339524a))


### Bug Fixes

* **platform:** put the artifacts scope switch, search and view controls on one row ([#53122](https://github.com/okou-ai/okou/issues/53122)) ([28e9bbe](https://github.com/okou-ai/okou/commit/28e9bbe7a15f5c3e55ff73aac041143c344ffbe8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.160.0
    * @okouai/core bumped to 8.905.0
    * @okouai/ui bumped to 1.23.11

## [0.1218.0](https://github.com/okou-ai/okou/compare/app-v0.1217.0...app-v0.1218.0) (2026-12-03)


### Features

* review private marketing prefills before sending ([#52936](https://github.com/okou-ai/okou/issues/52936)) ([65374d2](https://github.com/okou-ai/okou/commit/65374d2f960208d93113f6ff27eb23d0796242db))


### Bug Fixes

* **app:** match response feedback icon tone to toolbar ([#53102](https://github.com/okou-ai/okou/issues/53102)) ([1b0b6f6](https://github.com/okou-ai/okou/commit/1b0b6f6d01f51a4a245ce1803e17401eea14529a))
* show retry guidance for rate-limited workspace invitations ([#53114](https://github.com/okou-ai/okou/issues/53114)) ([9310643](https://github.com/okou-ai/okou/commit/9310643aeb97191e27acb828491ef24babba3251))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.159.0
    * @okouai/core bumped to 8.904.0
    * @okouai/ui bumped to 1.23.10

## [0.1217.0](https://github.com/okou-ai/okou/compare/app-v0.1216.0...app-v0.1217.0) (2026-12-02)


### Features

* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))


### Bug Fixes

* **app:** preserve neutral initial feedback menu focus ([#53045](https://github.com/okou-ai/okou/issues/53045)) ([0da96e1](https://github.com/okou-ai/okou/commit/0da96e1605152606a884be7d355e6c7fec529460))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.903.0
    * @okouai/ui bumped to 1.23.9

## [0.1216.0](https://github.com/okou-ai/okou/compare/app-v0.1215.0...app-v0.1216.0) (2026-12-02)


### Features

* serve atom gifts with workspace-bound redemption ([#53012](https://github.com/okou-ai/okou/issues/53012)) ([c86bb13](https://github.com/okou-ai/okou/commit/c86bb13f08fc2792867ca1e8bc87ccd78a13b979))


### Performance Improvements

* **api,app,db:** optimize chat indicators queries and realtime triggers ([#52982](https://github.com/okou-ai/okou/issues/52982)) ([62952ff](https://github.com/okou-ai/okou/commit/62952ff0b6fd60ccc8fa081ab63942d12c52f5c9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.158.0
    * @okouai/core bumped to 8.902.0
    * @okouai/ui bumped to 1.23.8

## [0.1215.0](https://github.com/okou-ai/okou/compare/app-v0.1214.0...app-v0.1215.0) (2026-12-02)


### Features

* **platform:** add quick actions composer shell behind a feature switch ([#52932](https://github.com/okou-ai/okou/issues/52932)) ([039c35e](https://github.com/okou-ai/okou/commit/039c35e25637fa759525fd7e0c8a00b1d872b69f))


### Bug Fixes

* **api:** put thread id last in browser action urls ([#53030](https://github.com/okou-ai/okou/issues/53030)) ([f70ed1a](https://github.com/okou-ai/okou/commit/f70ed1a7fa7c45962e5f83a575f5025e8a0e82ed))
* **app:** stabilize response feedback and enable staff rollout ([#52913](https://github.com/okou-ai/okou/issues/52913)) ([beafb28](https://github.com/okou-ai/okou/commit/beafb28a7f82e071bcf6b068daaf9b0d3e5b78a9))
* **chat:** filter presentation actions by pptx content ([#52988](https://github.com/okou-ai/okou/issues/52988)) ([254a966](https://github.com/okou-ai/okou/commit/254a966f634801f4a96955b6a7cad6b5e79c758d))
* **platform:** align artifacts page with sibling main tabs and shared tile spec ([#52927](https://github.com/okou-ai/okou/issues/52927)) ([28f0377](https://github.com/okou-ai/okou/commit/28f03771eb6af309aed7c2858ff30a11aabdb5b3))
* **platform:** keep google drive picker selectable while it prepares ([#52910](https://github.com/okou-ai/okou/issues/52910)) ([1e6c134](https://github.com/okou-ai/okou/commit/1e6c134962f5ca2a2f8efdd6ca605058be4203fa))


### Performance Improvements

* **app:** throttle realtime threadListChanged refreshes ([#53024](https://github.com/okou-ai/okou/issues/53024)) ([fbb8e4d](https://github.com/okou-ai/okou/commit/fbb8e4d974150731f1ddd1937c5223691e48cbac))
* **chat:** coalesce in-flight chat event syncs and honor syncThroughSeqId ([#53029](https://github.com/okou-ai/okou/issues/53029)) ([e0534f5](https://github.com/okou-ai/okou/commit/e0534f501b587f65b9074100242e0a4975d5a1d3))
* **platform:** serialize cold-start snapshot recovery and stop redundant tail reads ([#53013](https://github.com/okou-ai/okou/issues/53013)) ([b4710e7](https://github.com/okou-ai/okou/commit/b4710e76bfb67f5caa4f20ad895b5fe8853b5245))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.157.1
    * @okouai/core bumped to 8.901.0
    * @okouai/ui bumped to 1.23.7

## [0.1214.0](https://github.com/okou-ai/okou/compare/app-v0.1213.1...app-v0.1214.0) (2026-12-02)


### Features

* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))
* enable presentation conversion and output format for all users ([#52886](https://github.com/okou-ai/okou/issues/52886)) ([d3eff2e](https://github.com/okou-ai/okou/commit/d3eff2e00c930677d87f65a5725d0e573b7f1f52))
* retire google slides artifact conversion ([#52896](https://github.com/okou-ai/okou/issues/52896)) ([8762912](https://github.com/okou-ai/okou/commit/8762912e0e8b9493fcc343b3ea4985d91df46f81))


### Bug Fixes

* upgrade clerk-js for clock skew, stop presence retries and log auth rejections ([#52862](https://github.com/okou-ai/okou/issues/52862)) ([92f7305](https://github.com/okou-ai/okou/commit/92f7305de00988b50fabc3fc8f4dc58c4c544289))


### Performance Improvements

* **app:** render only appended artifact pages and reuse locale formatters ([#52866](https://github.com/okou-ai/okou/issues/52866)) ([a6c0f3b](https://github.com/okou-ai/okou/commit/a6c0f3beea49c0238a3d616b8e3cf992ad7f548b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.157.0
    * @okouai/connectors bumped to 3.29.1
    * @okouai/core bumped to 8.900.0
    * @okouai/ui bumped to 1.23.6

## [0.1213.1](https://github.com/okou-ai/okou/compare/app-v0.1213.0...app-v0.1213.1) (2026-12-02)


### Bug Fixes

* **app:** consolidate response feedback into a circular menu ([#52871](https://github.com/okou-ai/okou/issues/52871)) ([7003e10](https://github.com/okou-ai/okou/commit/7003e1080c63698c0d13ff0ad1090d2c57fe381d))
* reuse connector authorization for google drive picker ([#52850](https://github.com/okou-ai/okou/issues/52850)) ([f430000](https://github.com/okou-ai/okou/commit/f430000dc0dd58781e3a82f22e685cd0d36a826b))


### Performance Improvements

* keep hidden threads out of chat search and the sidebar ([#52859](https://github.com/okou-ai/okou/issues/52859)) ([9b6bf20](https://github.com/okou-ai/okou/commit/9b6bf20786e46c5423f7c5daa4b6bcae8d7be55a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.156.1
    * @okouai/core bumped to 8.899.1
    * @okouai/ui bumped to 1.23.5

## [0.1213.0](https://github.com/okou-ai/okou/compare/app-v0.1212.0...app-v0.1213.0) (2026-12-02)


### Features

* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **platform:** simplify pptx follow-up suggestions ([#52838](https://github.com/okou-ai/okou/issues/52838)) ([031bd6b](https://github.com/okou-ai/okou/commit/031bd6b25ac8d25f2cb139aac2a97bfa4d3c99e8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.156.0
    * @okouai/core bumped to 8.899.0
    * @okouai/ui bumped to 1.23.4

## [0.1212.0](https://github.com/okou-ai/okou/compare/app-v0.1211.0...app-v0.1212.0) (2026-12-02)


### Features

* **api:** force app.vm0.ai clients to upgrade to v0.1211.0 ([#52858](https://github.com/okou-ai/okou/issues/52858)) ([6c7f718](https://github.com/okou-ai/okou/commit/6c7f718817450f0dc6059ff6cab673f365cecdab))
* authorize desktop shell through remote devices ([#52840](https://github.com/okou-ai/okou/issues/52840)) ([21263eb](https://github.com/okou-ai/okou/commit/21263eb4ddcf856b6b35cc06f4c58a61c35be922))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.155.0
    * @okouai/core bumped to 8.898.0
    * @okouai/ui bumped to 1.23.3

## [0.1211.0](https://github.com/okou-ai/okou/compare/app-v0.1210.2...app-v0.1211.0) (2026-12-02)


### Features

* **app:** add a persistent remote access guide ([#52350](https://github.com/okou-ai/okou/issues/52350)) ([2f06a2d](https://github.com/okou-ai/okou/commit/2f06a2d05685e473bd75fd78ce776cf89eeb4e98))
* **app:** attribute billing conversion entry points ([#52834](https://github.com/okou-ai/okou/issues/52834)) ([091f62f](https://github.com/okou-ai/okou/commit/091f62f3073b2983e62b26df2871419c53284c5b))


### Bug Fixes

* **billing:** use plan and usage packs for queue upgrades ([#52839](https://github.com/okou-ai/okou/issues/52839)) ([7d9fe5a](https://github.com/okou-ai/okou/commit/7d9fe5a8cdcfb1841da1144c72aa1fdefc9090b4))
* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))


### Refactoring

* **app:** remove legacy /activity redirect routes ([#52837](https://github.com/okou-ai/okou/issues/52837)) ([fb83bc6](https://github.com/okou-ai/okou/commit/fb83bc6c9327709eaf2b4ef23469c4aa2b113fca))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.2
    * @okouai/core bumped to 8.897.2
    * @okouai/ui bumped to 1.23.2

## [0.1210.2](https://github.com/okou-ai/okou/compare/app-v0.1210.1...app-v0.1210.2) (2026-12-02)


### Bug Fixes

* **app:** launch google drive picker directly from the add menu ([#52815](https://github.com/okou-ai/okou/issues/52815)) ([55cae47](https://github.com/okou-ai/okou/commit/55cae4739d1bb114ef950d6223a5bc31922faae3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.1
    * @okouai/core bumped to 8.897.1
    * @okouai/ui bumped to 1.23.1

## [0.1210.1](https://github.com/okou-ai/okou/compare/app-v0.1210.0...app-v0.1210.1) (2026-12-02)


### Bug Fixes

* **app:** continue sign-in with registration for new emails ([#52747](https://github.com/okou-ai/okou/issues/52747)) ([8270aec](https://github.com/okou-ai/okou/commit/8270aecdcc4d17854354066258684584c9db9503))

## [0.1210.0](https://github.com/okou-ai/okou/compare/app-v0.1209.0...app-v0.1210.0) (2026-12-02)


### Features

* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))


### Bug Fixes

* **app:** open sign-up for signed-out onboarding redeem links ([#52742](https://github.com/okou-ai/okou/issues/52742)) ([9bea541](https://github.com/okou-ai/okou/commit/9bea541ac510ba74f484f71ec85d26f2235d0702))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.0
    * @okouai/core bumped to 8.897.0
    * @okouai/ui bumped to 1.23.0

## [0.1209.0](https://github.com/okou-ai/okou/compare/app-v0.1208.1...app-v0.1209.0) (2026-12-01)


### Features

* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* **app:** add a gated official google drive picker demo ([#52346](https://github.com/okou-ai/okou/issues/52346)) ([316fb55](https://github.com/okou-ai/okou/commit/316fb5522020ed050feef971b22a061c284e5684))


### Refactoring

* consolidate feature switch cleanup and defaults ([#52495](https://github.com/okou-ai/okou/issues/52495)) ([1ddf4ca](https://github.com/okou-ai/okou/commit/1ddf4cae3dea85cb389042ed5bd17281923dd67f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.153.0
    * @okouai/core bumped to 8.896.0
    * @okouai/ui bumped to 1.22.80

## [0.1208.1](https://github.com/okou-ai/okou/compare/app-v0.1208.0...app-v0.1208.1) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.152.0
    * @okouai/core bumped to 8.895.1
    * @okouai/ui bumped to 1.22.79

## [0.1208.0](https://github.com/okou-ai/okou/compare/app-v0.1207.0...app-v0.1208.0) (2026-12-01)


### Features

* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.151.1
    * @okouai/core bumped to 8.895.0
    * @okouai/ui bumped to 1.22.78

## [0.1207.0](https://github.com/okou-ai/okou/compare/app-v0.1206.1...app-v0.1207.0) (2026-12-01)


### Features

* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* roll out hosted site custom domains ([#52342](https://github.com/okou-ai/okou/issues/52342)) ([8c0a526](https://github.com/okou-ai/okou/commit/8c0a526089f7d4d5b87247f027091a6866cb3f26))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.151.0
    * @okouai/core bumped to 8.894.0
    * @okouai/ui bumped to 1.22.77

## [0.1206.1](https://github.com/okou-ai/okou/compare/app-v0.1206.0...app-v0.1206.1) (2026-12-01)


### Bug Fixes

* **app:** trim presentation format setup menu ([#52320](https://github.com/okou-ai/okou/issues/52320)) ([d9d255b](https://github.com/okou-ai/okou/commit/d9d255b581a13762a2c69e2924c1c51caee544f1))
* **platform:** keep forwarded voice-only messages in the standalone player ([#52331](https://github.com/okou-ai/okou/issues/52331)) ([0d4173c](https://github.com/okou-ai/okou/commit/0d4173c790ab4fa2b40a75901bce4c8c3daab80f))


### Refactoring

* **platform:** remove subscription reload compensation ([#52310](https://github.com/okou-ai/okou/issues/52310)) ([4edf313](https://github.com/okou-ai/okou/commit/4edf3139346a01c49a601c440e2221adf1b8ed26))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.150.0
    * @okouai/core bumped to 8.893.1
    * @okouai/ui bumped to 1.22.76

## [0.1206.0](https://github.com/okou-ai/okou/compare/app-v0.1205.0...app-v0.1206.0) (2026-12-01)


### Features

* **app:** roll out zip artifact previews and retire the feature switch ([#52307](https://github.com/okou-ai/okou/issues/52307)) ([0785766](https://github.com/okou-ai/okou/commit/0785766a120f1d2a710fbad0cca1c5d92791d828))
* **connectors:** make custom connector cloudflare access generally available ([#52312](https://github.com/okou-ai/okou/issues/52312)) ([467908a](https://github.com/okou-ai/okou/commit/467908aace707f05efe0c7dfcc4ec14fa91f9d32))


### Bug Fixes

* **app:** keep remote access dialogs stable across setup steps ([#52324](https://github.com/okou-ai/okou/issues/52324)) ([537ac33](https://github.com/okou-ai/okou/commit/537ac336a5784c69c677266318b21260a031a19c))
* **app:** show authorized artifact actions in favorites ([#52302](https://github.com/okou-ai/okou/issues/52302)) ([966b92e](https://github.com/okou-ai/okou/commit/966b92ef7476061cb3218234f2b5edd9893e60ec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.4
    * @okouai/core bumped to 8.893.0
    * @okouai/ui bumped to 1.22.75

## [0.1205.0](https://github.com/okou-ai/okou/compare/app-v0.1204.9...app-v0.1205.0) (2026-12-01)


### Features

* **platform:** unify remote access management in connectors ([#52113](https://github.com/okou-ai/okou/issues/52113)) ([0e717f0](https://github.com/okou-ai/okou/commit/0e717f0faf3c837ec0d8df5a2057ffcb0a5f3052))


### Bug Fixes

* **app:** resolve embedded markdown artifact images ([#52287](https://github.com/okou-ai/okou/issues/52287)) ([1f8a15a](https://github.com/okou-ai/okou/commit/1f8a15a770ec802863883b8ffe2e5d9758f8f472))
* **platform:** theme and tighten the chat voice player ([#52243](https://github.com/okou-ai/okou/issues/52243)) ([110fc5b](https://github.com/okou-ai/okou/commit/110fc5b7c84e408929ca670dbfe0c0f7c0b3ce96))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.3
    * @okouai/core bumped to 8.892.6
    * @okouai/ui bumped to 1.22.74

## [0.1204.9](https://github.com/okou-ai/okou/compare/app-v0.1204.8...app-v0.1204.9) (2026-12-01)


### Bug Fixes

* **billing:** require a paid member package for legacy plan conversions ([#52239](https://github.com/okou-ai/okou/issues/52239)) ([cdf12f0](https://github.com/okou-ai/okou/commit/cdf12f0c35200a909b095471e680b581e4a0401e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.2
    * @okouai/core bumped to 8.892.5
    * @okouai/ui bumped to 1.22.73

## [0.1204.8](https://github.com/okou-ai/okou/compare/app-v0.1204.7...app-v0.1204.8) (2026-12-01)


### Bug Fixes

* **platform:** show expiry dates in credit additions ([#52240](https://github.com/okou-ai/okou/issues/52240)) ([bd624cb](https://github.com/okou-ai/okou/commit/bd624cbb9589216827166bc24a56cc452a3bb77b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.892.4
    * @okouai/ui bumped to 1.22.72

## [0.1204.7](https://github.com/okou-ai/okou/compare/app-v0.1204.6...app-v0.1204.7) (2026-12-01)


### Documentation

* rotate api and app changelogs for 2026-12 ([#52195](https://github.com/okou-ai/okou/issues/52195)) ([8bac3ee](https://github.com/okou-ai/okou/commit/8bac3ee3b97ca112d0eb7ceaa16b667132f355e2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.1
    * @okouai/core bumped to 8.892.3
    * @okouai/ui bumped to 1.22.71

## [0.1204.6](https://github.com/okou-ai/okou/compare/app-v0.1204.5...app-v0.1204.6) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.0
    * @okouai/core bumped to 8.892.2
    * @okouai/ui bumped to 1.22.70

## [0.1204.5](https://github.com/okou-ai/okou/compare/app-v0.1204.4...app-v0.1204.5) (2026-11-30)


### Bug Fixes

* **app:** fit artifact sidebar videos and small images to the panel ([#52128](https://github.com/okou-ai/okou/issues/52128)) ([8309e6b](https://github.com/okou-ai/okou/commit/8309e6b14c471f0ffcf5bec258193d8780e56b6f))
* **platform:** replace account name radios with a name field and preset chips ([#52095](https://github.com/okou-ai/okou/issues/52095)) ([499cf71](https://github.com/okou-ai/okou/commit/499cf71e4bad34fc9ecf927827fbbfbb5070919d))
* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))


### Refactoring

* **artifacts:** consolidate favorites under the library switch ([#52119](https://github.com/okou-ai/okou/issues/52119)) ([72c7375](https://github.com/okou-ai/okou/commit/72c73751a150668be57e7b1910183e1f1ddfe6b1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.148.5
    * @okouai/core bumped to 8.892.1
    * @okouai/ui bumped to 1.22.69
