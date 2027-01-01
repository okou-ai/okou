# Changelog - 2026-01

[Current changelog](../../CHANGELOG.md)

## [9.8.0](https://github.com/vm0-ai/vm0/compare/cli-v9.7.1...cli-v9.8.0) (2026-01-31)


### Features

* **cli:** add platform url output to logs command ([#2064](https://github.com/vm0-ai/vm0/issues/2064)) ([de6e1cb](https://github.com/vm0-ai/vm0/commit/de6e1cb4c24c7b3ea0788b4c41e0d0f20b8bbffd))

## [9.7.1](https://github.com/vm0-ai/vm0/compare/cli-v9.7.0...cli-v9.7.1) (2026-01-31)


### Bug Fixes

* **cli:** align todo list output with other tool formats ([#2050](https://github.com/vm0-ai/vm0/issues/2050)) ([b983655](https://github.com/vm0-ai/vm0/commit/b98365578c5516fbc2876591d60ad794d3b73b30))

## [9.7.0](https://github.com/vm0-ai/vm0/compare/cli-v9.6.2...cli-v9.7.0) (2026-01-31)


### Features

* **cli:** add grouped tool output and verbose mode for run commands ([#2007](https://github.com/vm0-ai/vm0/issues/2007)) ([4b29edc](https://github.com/vm0-ai/vm0/commit/4b29edc5b7b120ca8244c46439f4e9cf33c900c5))

## [9.6.2](https://github.com/vm0-ai/vm0/compare/cli-v9.6.1...cli-v9.6.2) (2026-01-31)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.5.0

## [9.6.1](https://github.com/vm0-ai/vm0/compare/cli-v9.6.0...cli-v9.6.1) (2026-01-31)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.4.2

## [9.6.0](https://github.com/vm0-ai/vm0/compare/cli-v9.5.1...cli-v9.6.0) (2026-01-31)


### Features

* **cli:** add claude plugin tip to init next steps ([#1963](https://github.com/vm0-ai/vm0/issues/1963)) ([850f590](https://github.com/vm0-ai/vm0/commit/850f590e103d2c112c3af20c55b18a2f97e12b1d))


### Bug Fixes

* **cli:** show correct next steps when skipping claude plugin in onboard ([#1965](https://github.com/vm0-ai/vm0/issues/1965)) ([519ff16](https://github.com/vm0-ai/vm0/commit/519ff16b8b0f76df0c0fef8f37743008f72a8358))

## [9.5.1](https://github.com/vm0-ai/vm0/compare/cli-v9.5.0...cli-v9.5.1) (2026-01-30)


### Bug Fixes

* **cli:** preserve color output in nested vm0 run from cook ([#1943](https://github.com/vm0-ai/vm0/issues/1943)) ([0ff302e](https://github.com/vm0-ai/vm0/commit/0ff302ef66ae9a310c4247b4cd0dd989a56727a9))
* **contracts:** use c.nobody() for 204 responses ([#1910](https://github.com/vm0-ai/vm0/issues/1910)) ([9ba5354](https://github.com/vm0-ai/vm0/commit/9ba5354aa76182540a398ced5e5e968d6c9878e2)), closes [#1902](https://github.com/vm0-ai/vm0/issues/1902)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.4.1

## [9.5.0](https://github.com/vm0-ai/vm0/compare/cli-v9.4.1...cli-v9.5.0) (2026-01-30)


### Features

* **cli:** add ascii art banner with orange gradient to onboard command ([#1880](https://github.com/vm0-ai/vm0/issues/1880)) ([749f057](https://github.com/vm0-ai/vm0/commit/749f0577801dd8022053a35c5e2cb91bdd36334d)), closes [#1878](https://github.com/vm0-ai/vm0/issues/1878)
* **cli:** implement progressive step reveal for onboard flow ([#1887](https://github.com/vm0-ai/vm0/issues/1887)) ([c153f41](https://github.com/vm0-ai/vm0/commit/c153f41fd2d9fb298554b29f92fa03428125bcef)), closes [#1886](https://github.com/vm0-ai/vm0/issues/1886)

## [9.4.1](https://github.com/vm0-ai/vm0/compare/cli-v9.4.0...cli-v9.4.1) (2026-01-29)


### Bug Fixes

* **web:** kill e2b sandbox when cancelling runs ([#1840](https://github.com/vm0-ai/vm0/issues/1840)) ([2af5ac7](https://github.com/vm0-ai/vm0/commit/2af5ac70ea95ec9b13364c922c14b717dedc9ae1))

## [9.4.0](https://github.com/vm0-ai/vm0/compare/cli-v9.3.1...cli-v9.4.0) (2026-01-29)


### Features

* **cli:** add `vm0 run list` and `vm0 run kill` commands ([#1826](https://github.com/vm0-ai/vm0/issues/1826)) ([7b42a47](https://github.com/vm0-ai/vm0/commit/7b42a47bba2da1bfe5ac59c9ce01b242e9c8524f))
* **cli:** replace embedded vm0-agent-builder with dynamic vm0-cli skill ([#1829](https://github.com/vm0-ai/vm0/issues/1829)) ([9fee458](https://github.com/vm0-ai/vm0/commit/9fee458e618964a31c9653d9fe18548a24a7b210))
* **cli:** show helpful hints when concurrent run limit exceeded ([#1839](https://github.com/vm0-ai/vm0/issues/1839)) ([99bce67](https://github.com/vm0-ai/vm0/commit/99bce67632334228ea51cabf3e857a8bbd2cc1b0))
* **cli:** use claude plugin marketplace for skill installation ([#1834](https://github.com/vm0-ai/vm0/issues/1834)) ([043a213](https://github.com/vm0-ai/vm0/commit/043a213d6f297b08f7c85a7f765b5e5dd5d6748f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.4.0

## [9.3.1](https://github.com/vm0-ai/vm0/compare/cli-v9.3.0...cli-v9.3.1) (2026-01-29)


### Bug Fixes

* **cli:** remove unnecessary confirmation prompt in onboard command ([#1820](https://github.com/vm0-ai/vm0/issues/1820)) ([71b8c7a](https://github.com/vm0-ai/vm0/commit/71b8c7afccb5e9a837d3c70d0f9719b1400f6967))

## [9.3.0](https://github.com/vm0-ai/vm0/compare/cli-v9.2.1...cli-v9.3.0) (2026-01-28)


### Features

* **cli:** redesign onboard command with interactive flow ([#1799](https://github.com/vm0-ai/vm0/issues/1799)) ([29ecbc0](https://github.com/vm0-ai/vm0/commit/29ecbc016e8de3cf0fa9e32ee9e36c3c71ba4b3a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.3.0

## [9.2.1](https://github.com/vm0-ai/vm0/compare/cli-v9.2.0...cli-v9.2.1) (2026-01-28)


### Bug Fixes

* **cli:** include cd instruction in onboard next step message ([#1791](https://github.com/vm0-ai/vm0/issues/1791)) ([126e8b7](https://github.com/vm0-ai/vm0/commit/126e8b7f2b2fce23427a6480ccd7d9255377fd95))

## [9.2.0](https://github.com/vm0-ai/vm0/compare/cli-v9.1.0...cli-v9.2.0) (2026-01-28)


### Features

* **cli:** auto-install cli globally in watch mode ([#1776](https://github.com/vm0-ai/vm0/issues/1776)) ([afc06fc](https://github.com/vm0-ai/vm0/commit/afc06fc21d616e2f924204076bb01bc294bf20ec))
* **cli:** improve onboard flow to call model-provider setup directly ([#1774](https://github.com/vm0-ai/vm0/issues/1774)) ([5097b45](https://github.com/vm0-ai/vm0/commit/5097b45b865a0b59c68b23a88f5a974b29693012))


### Bug Fixes

* **cli:** change npm link command from global to local installation ([#1779](https://github.com/vm0-ai/vm0/issues/1779)) ([83f0e38](https://github.com/vm0-ai/vm0/commit/83f0e38d40ca81ebc044b49b6876ef163ba41372))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.2.0

## [9.1.0](https://github.com/vm0-ai/vm0/compare/cli-v9.0.0...cli-v9.1.0) (2026-01-28)


### Features

* **cli:** add enable prompt and --enable flag to schedule setup ([#1736](https://github.com/vm0-ai/vm0/issues/1736)) ([43f35b8](https://github.com/vm0-ai/vm0/commit/43f35b8489b8e55b4198616923572c552e85a04a))
* **cli:** add vm0 onboard and setup-claude commands ([#1733](https://github.com/vm0-ai/vm0/issues/1733)) ([ee1c63f](https://github.com/vm0-ai/vm0/commit/ee1c63f2b238cc45835a19d2c9e982236187b1f1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.1.0

## [9.0.0](https://github.com/vm0-ai/vm0/compare/cli-v8.1.1...cli-v9.0.0) (2026-01-27)


### ⚠ BREAKING CHANGES

* **api:** All Public API v1 endpoints now use camelCase field names instead of snake_case. This affects request bodies, response bodies, and query parameters.

### Code Refactoring

* **api:** migrate public API v1 from snake_case to camelCase ([#1730](https://github.com/vm0-ai/vm0/issues/1730)) ([5dfcc28](https://github.com/vm0-ai/vm0/commit/5dfcc28597991f408a33bbd565b6619f47d6b92c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 7.0.0

## [8.1.1](https://github.com/vm0-ai/vm0/compare/cli-v8.1.0...cli-v8.1.1) (2026-01-27)


### Bug Fixes

* **cli:** add default msw handler for /api/scope endpoint ([#1709](https://github.com/vm0-ai/vm0/issues/1709)) ([c1ec2b3](https://github.com/vm0-ai/vm0/commit/c1ec2b3988977f63a9c067298b296dd9417eb184))
* **cli:** fix schedule setup secrets not sent for new schedules ([#1716](https://github.com/vm0-ai/vm0/issues/1716)) ([7d141b1](https://github.com/vm0-ai/vm0/commit/7d141b176edfc754930a46713f2dfbece210b0b3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 6.3.0

## [8.1.0](https://github.com/vm0-ai/vm0/compare/cli-v8.0.2...cli-v8.1.0) (2026-01-27)


### Features

* **docs:** trigger release for documentation updates ([#1697](https://github.com/vm0-ai/vm0/issues/1697)) ([c078287](https://github.com/vm0-ai/vm0/commit/c078287de06336abd3157fcaa056bdedcb47838d))


### Bug Fixes

* **schedule:** reject enabling past one-time schedules and default to disabled ([#1690](https://github.com/vm0-ai/vm0/issues/1690)) ([601fb06](https://github.com/vm0-ai/vm0/commit/601fb0653f71e1a1aae105a627110dd7979baa19))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 6.2.0

## [8.0.2](https://github.com/vm0-ai/vm0/compare/cli-v8.0.1...cli-v8.0.2) (2026-01-27)


### Bug Fixes

* preserve existing secrets when updating schedule ([#1682](https://github.com/vm0-ai/vm0/issues/1682)) ([4a6150a](https://github.com/vm0-ai/vm0/commit/4a6150a6b0b126e0bb2a58899e4eab8c68fa7007)), closes [#1679](https://github.com/vm0-ai/vm0/issues/1679)

## [8.0.1](https://github.com/vm0-ai/vm0/compare/cli-v8.0.0...cli-v8.0.1) (2026-01-26)


### Bug Fixes

* **cli:** vm0 agent status now displays environment variables correctly ([#1661](https://github.com/vm0-ai/vm0/issues/1661)) ([e67bac6](https://github.com/vm0-ai/vm0/commit/e67bac6904d4ce97b6243222ab14ea7e5dc93e38))
* **schedule:** validate required secrets/vars before schedule creation ([#1659](https://github.com/vm0-ai/vm0/issues/1659)) ([0c7908e](https://github.com/vm0-ai/vm0/commit/0c7908e0c673b741e7d4497326d9ed81151a9f14)), closes [#1650](https://github.com/vm0-ai/vm0/issues/1650)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 6.1.0

## [8.0.0](https://github.com/vm0-ai/vm0/compare/cli-v7.1.1...cli-v8.0.0) (2026-01-26)


### ⚠ BREAKING CHANGES

* The CLI no longer implicitly loads `.env` files from the current directory. Users must now explicitly specify `--env-file <path>` to load environment variables from a file.
* **cli:** All schedule commands now require agent name instead of schedule name. The schedule.yaml file is no longer used.
* The vm0 setup-github command has been removed. Users who need GitHub Actions workflows should set them up manually.

### Features

* **cli:** redesign schedule commands to be agent-centric ([#1633](https://github.com/vm0-ai/vm0/issues/1633)) ([ad70674](https://github.com/vm0-ai/vm0/commit/ad706745bc4bdb268014c404f53bd6bd8a32e255))
* remove setup-github command ([#1628](https://github.com/vm0-ai/vm0/issues/1628)) ([d82410e](https://github.com/vm0-ai/vm0/commit/d82410edd74e97a3218e30e6b185cd04a853fb91)), closes [#1625](https://github.com/vm0-ai/vm0/issues/1625)
* replace implicit .env loading with explicit --env-file flag ([#1637](https://github.com/vm0-ai/vm0/issues/1637)) ([a94e9ac](https://github.com/vm0-ai/vm0/commit/a94e9ac420458c46c275c2163e32dd7dc1f7774e))

## [7.1.1](https://github.com/vm0-ai/vm0/compare/cli-v7.1.0...cli-v7.1.1) (2026-01-24)


### Bug Fixes

* **cli:** refactor runner-validation tests to use it.each for isolation ([#1618](https://github.com/vm0-ai/vm0/issues/1618)) ([6259210](https://github.com/vm0-ai/vm0/commit/62592102cf3741b8db7637cdc95c492b7f8584da))

## [7.1.0](https://github.com/vm0-ai/vm0/compare/cli-v7.0.2...cli-v7.1.0) (2026-01-24)


### Features

* **cli:** improve cook command help text ([#1616](https://github.com/vm0-ai/vm0/issues/1616)) ([a294c49](https://github.com/vm0-ai/vm0/commit/a294c49a06da83a381c3034d95250afd05397075))

## [7.0.2](https://github.com/vm0-ai/vm0/compare/cli-v7.0.1...cli-v7.0.2) (2026-01-24)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 6.0.1

## [7.0.1](https://github.com/vm0-ai/vm0/compare/cli-v7.0.0...cli-v7.0.1) (2026-01-24)


### Bug Fixes

* **cli:** remove color from [tool_result] and [result] labels ([#1601](https://github.com/vm0-ai/vm0/issues/1601)) ([de84f7d](https://github.com/vm0-ai/vm0/commit/de84f7db63e41385828a75b35f070774d8add943)), closes [#1595](https://github.com/vm0-ai/vm0/issues/1595)

## [7.0.0](https://github.com/vm0-ai/vm0/compare/cli-v6.4.1...cli-v7.0.0) (2026-01-24)


### ⚠ BREAKING CHANGES

* The experimental_secrets and experimental_vars fields have been removed from the agent compose schema. Users must migrate to the environment syntax with ${{ secrets.X }} and ${{ vars.X }} patterns.

### Features

* **cli:** rename experimental-credential to credential ([#1582](https://github.com/vm0-ai/vm0/issues/1582)) ([499e605](https://github.com/vm0-ai/vm0/commit/499e605c046f7f048c96f3ca6d8b257189aca40c))


### Miscellaneous Chores

* remove experimental_secrets/vars syntax sugar ([#1588](https://github.com/vm0-ai/vm0/issues/1588)) ([7960555](https://github.com/vm0-ai/vm0/commit/79605555ec153c21a689d0b15e61ab40e05ad073))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 6.0.0

## [6.4.1](https://github.com/vm0-ai/vm0/compare/cli-v6.4.0...cli-v6.4.1) (2026-01-23)


### Bug Fixes

* unify terminology from llm to model provider ([#1580](https://github.com/vm0-ai/vm0/issues/1580)) ([dfe6a2c](https://github.com/vm0-ai/vm0/commit/dfe6a2c99f9b8a0de02cb3afc902ae2eb57cefd3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 5.5.0

## [6.4.0](https://github.com/vm0-ai/vm0/compare/cli-v6.3.1...cli-v6.4.0) (2026-01-23)


### Features

* **cli:** add help text for credential acquisition in model-provider setup ([#1562](https://github.com/vm0-ai/vm0/issues/1562)) ([3230f08](https://github.com/vm0-ai/vm0/commit/3230f0872227319519e473ecc53b053d4673f03a)), closes [#1558](https://github.com/vm0-ai/vm0/issues/1558)
* **cli:** add ls alias and remove --json from credential list ([#1563](https://github.com/vm0-ai/vm0/issues/1563)) ([bfd7dfb](https://github.com/vm0-ai/vm0/commit/bfd7dfb9cb6e10f6be08a4d743d89a906de942fc)), closes [#1560](https://github.com/vm0-ai/vm0/issues/1560)
* **cli:** improve vm0 init onboarding with model-provider setup ([#1571](https://github.com/vm0-ai/vm0/issues/1571)) ([e4e4c23](https://github.com/vm0-ai/vm0/commit/e4e4c23c7d5681965f573e1795b360b5cc3d07b1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 5.4.0

## [6.3.1](https://github.com/vm0-ai/vm0/compare/cli-v6.3.0...cli-v6.3.1) (2026-01-23)


### Bug Fixes

* **cli:** correct sequence gap detection to expect 1-based events ([#1526](https://github.com/vm0-ai/vm0/issues/1526)) ([1a4c2cd](https://github.com/vm0-ai/vm0/commit/1a4c2cdb97f6571de087c5414b6477fd698dfefd)), closes [#1525](https://github.com/vm0-ai/vm0/issues/1525)
* **cli:** detect bun/yarn package managers and show manual upgrade instructions ([#1534](https://github.com/vm0-ai/vm0/issues/1534)) ([805ef7a](https://github.com/vm0-ai/vm0/commit/805ef7a80f74a65b6afedae1a3ff631df0684a30))
* **cli:** resolve schedule by name globally for delete/enable/disable/status ([#1498](https://github.com/vm0-ai/vm0/issues/1498)) ([48d6275](https://github.com/vm0-ai/vm0/commit/48d62750589aac639d3e5120c2fd6114d5a34fea))


### Performance Improvements

* **e2e:** simplify model-provider tests to happy path only ([#1523](https://github.com/vm0-ai/vm0/issues/1523)) ([d58092b](https://github.com/vm0-ai/vm0/commit/d58092b9040684bfa57db1c0e5597e5421b29f6f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 5.3.1

## [6.3.0](https://github.com/vm0-ai/vm0/compare/cli-v6.2.1...cli-v6.3.0) (2026-01-22)


### Features

* add cyclomatic complexity checking to eslint ([#1502](https://github.com/vm0-ai/vm0/issues/1502)) ([d3b2859](https://github.com/vm0-ai/vm0/commit/d3b2859ca7374964c78fc5a4f0a76566c01551e3))
* **cli:** add --no-auto-update flag to vm0 cook command ([#1495](https://github.com/vm0-ai/vm0/issues/1495)) ([e3fdf4d](https://github.com/vm0-ai/vm0/commit/e3fdf4dd4947b6c1dd5cd617636a530dc3521e95)), closes [#1492](https://github.com/vm0-ai/vm0/issues/1492)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 5.3.0

## [6.2.1](https://github.com/vm0-ai/vm0/compare/cli-v6.2.0...cli-v6.2.1) (2026-01-22)


### Bug Fixes

* **cli:** update description to accurately reflect VM0's purpose ([#1483](https://github.com/vm0-ai/vm0/issues/1483)) ([dd7f41e](https://github.com/vm0-ai/vm0/commit/dd7f41ef3f0f3679ca5e86812b14588ecdfae17f))

## [6.2.0](https://github.com/vm0-ai/vm0/compare/cli-v6.1.0...cli-v6.2.0) (2026-01-22)


### Features

* **run:** integrate model provider with vm0 run command ([#1472](https://github.com/vm0-ai/vm0/issues/1472)) ([74c0a4c](https://github.com/vm0-ai/vm0/commit/74c0a4cfbc10683359065249dfbd9b8e282c2b84))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 5.2.0

## [6.1.0](https://github.com/vm0-ai/vm0/compare/cli-v6.0.0...cli-v6.1.0) (2026-01-21)


### Features

* add model provider entity and CLI commands ([#1452](https://github.com/vm0-ai/vm0/issues/1452)) ([86900d2](https://github.com/vm0-ai/vm0/commit/86900d2aa26420e1b940c039a87755c3feda531b))


### Bug Fixes

* **cli:** hide --debug-no-mock-claude option from help output ([#1459](https://github.com/vm0-ai/vm0/issues/1459)) ([a0dd095](https://github.com/vm0-ai/vm0/commit/a0dd095f879aaae993092d3405489be9c1f2b8cd)), closes [#1458](https://github.com/vm0-ai/vm0/issues/1458)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 5.1.0

## [6.0.0](https://github.com/vm0-ai/vm0/compare/cli-v5.10.0...cli-v6.0.0) (2026-01-21)


### ⚠ BREAKING CHANGES

* The `provider` field in vm0.yaml has been renamed to `framework`. Users must update their vm0.yaml files to use `framework` instead of `provider`.

### Features

* rename provider to framework in vm0.yaml configuration ([#1430](https://github.com/vm0-ai/vm0/issues/1430)) ([e2a242e](https://github.com/vm0-ai/vm0/commit/e2a242ef2b9c337b29dc992524abf6ebf2181804))


### Bug Fixes

* use message.name instead of data.type for realtime event handling ([#1434](https://github.com/vm0-ai/vm0/issues/1434)) ([50e368e](https://github.com/vm0-ai/vm0/commit/50e368e37ae885d3b7011ad5fa3cae9f69d64e2f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 5.0.0

## [5.10.0](https://github.com/vm0-ai/vm0/compare/cli-v5.9.1...cli-v5.10.0) (2026-01-21)


### Features

* **cli:** add experimental realtime event streaming with ably ([#1383](https://github.com/vm0-ai/vm0/issues/1383)) ([a37b177](https://github.com/vm0-ai/vm0/commit/a37b1776819c9c1653f214a513c206032e37af01))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.9.0

## [5.9.1](https://github.com/vm0-ai/vm0/compare/cli-v5.9.0...cli-v5.9.1) (2026-01-20)


### Bug Fixes

* update credential hint messages to use experimental-credential command ([#1348](https://github.com/vm0-ai/vm0/issues/1348)) ([3ac009a](https://github.com/vm0-ai/vm0/commit/3ac009a7db9af2dddc567d116c7e7f13628c1866))

## [5.9.0](https://github.com/vm0-ai/vm0/compare/cli-v5.8.0...cli-v5.9.0) (2026-01-20)


### Features

* **credentials:** add persistent credential management for third-party services ([#1303](https://github.com/vm0-ai/vm0/issues/1303)) ([ceff78a](https://github.com/vm0-ai/vm0/commit/ceff78a8285454f69ee3c25190c305795c6b327f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.8.0

## [5.8.0](https://github.com/vm0-ai/vm0/compare/cli-v5.7.2...cli-v5.8.0) (2026-01-20)


### Features

* add --debug-no-mock-claude flag for real Claude E2E tests ([#1324](https://github.com/vm0-ai/vm0/issues/1324)) ([f75cdb5](https://github.com/vm0-ai/vm0/commit/f75cdb5cc5f27b5979f4d8f882af5fdfdce9c07c))
* **cli:** add usage command to view daily run statistics ([#1301](https://github.com/vm0-ai/vm0/issues/1301)) ([1aaeaf1](https://github.com/vm0-ai/vm0/commit/1aaeaf1fed3fd07afaef8668bb92b09a7e9b3cdc))
* **cli:** rename `vm0 agents` command to `vm0 agent` ([#1299](https://github.com/vm0-ai/vm0/issues/1299)) ([9074358](https://github.com/vm0-ai/vm0/commit/907435824b3210f07bddc59aea1f011112e4d314)), closes [#1297](https://github.com/vm0-ai/vm0/issues/1297)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.7.0

## [5.7.2](https://github.com/vm0-ai/vm0/compare/cli-v5.7.1...cli-v5.7.2) (2026-01-19)


### Bug Fixes

* **cli:** simplify comment in index.ts ([#1323](https://github.com/vm0-ai/vm0/issues/1323)) ([604df37](https://github.com/vm0-ai/vm0/commit/604df37402ae2e0d11cfc852c94ef0275d46881a))

## [5.7.1](https://github.com/vm0-ai/vm0/compare/cli-v5.7.0...cli-v5.7.1) (2026-01-19)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.6.1

## [5.7.0](https://github.com/vm0-ai/vm0/compare/cli-v5.6.0...cli-v5.7.0) (2026-01-15)


### Features

* **cli:** auto-detect schedule name from schedule.yaml ([#1253](https://github.com/vm0-ai/vm0/issues/1253)) ([1509a08](https://github.com/vm0-ai/vm0/commit/1509a0847fc6ab32e23b30e892ac51101f76e92a)), closes [#1251](https://github.com/vm0-ai/vm0/issues/1251)

## [5.6.0](https://github.com/vm0-ai/vm0/compare/cli-v5.5.0...cli-v5.6.0) (2026-01-15)


### Features

* **cli:** improve schedule deploy output format for better readability ([#1249](https://github.com/vm0-ai/vm0/issues/1249)) ([ea92c39](https://github.com/vm0-ai/vm0/commit/ea92c395c16f8ca3c9b6a1502aa788d7d84731e0)), closes [#1247](https://github.com/vm0-ai/vm0/issues/1247)


### Bug Fixes

* **cli:** improve schedule date prompt tab completion ([#1248](https://github.com/vm0-ai/vm0/issues/1248)) ([be9d59d](https://github.com/vm0-ai/vm0/commit/be9d59d315ddc674b75f8975b9d308cce1979720))

## [5.5.0](https://github.com/vm0-ai/vm0/compare/cli-v5.4.0...cli-v5.5.0) (2026-01-15)


### Features

* **cli:** improve schedule status UX with local timezone and full run IDs ([#1245](https://github.com/vm0-ai/vm0/issues/1245)) ([ed167c2](https://github.com/vm0-ai/vm0/commit/ed167c23aa7118ca8137da34fa8365a6d36f6660)), closes [#1237](https://github.com/vm0-ai/vm0/issues/1237)

## [5.4.0](https://github.com/vm0-ai/vm0/compare/cli-v5.3.2...cli-v5.4.0) (2026-01-14)


### Features

* **schedule:** add api endpoint to view schedule run history ([#1204](https://github.com/vm0-ai/vm0/issues/1204)) ([c53f1a6](https://github.com/vm0-ai/vm0/commit/c53f1a664ecbf460727217364f62089eff1cc408))
* **schedule:** improve one-time schedule UX with contextual date hint ([#1200](https://github.com/vm0-ai/vm0/issues/1200)) ([09228a4](https://github.com/vm0-ai/vm0/commit/09228a41762635444c0ef4e906316a93769d772e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.6.0

## [5.3.2](https://github.com/vm0-ai/vm0/compare/cli-v5.3.1...cli-v5.3.2) (2026-01-14)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.5.0

## [5.3.1](https://github.com/vm0-ai/vm0/compare/cli-v5.3.0...cli-v5.3.1) (2026-01-14)


### Bug Fixes

* **schedule:** improve init wizard UX with default prompt and better messages ([#1194](https://github.com/vm0-ai/vm0/issues/1194)) ([1aeb7b6](https://github.com/vm0-ai/vm0/commit/1aeb7b600c15f747471ec693cf502c73507f2cee))

## [5.3.0](https://github.com/vm0-ai/vm0/compare/cli-v5.2.0...cli-v5.3.0) (2026-01-14)


### Features

* **schedule:** add vm0 schedule init interactive wizard ([#1189](https://github.com/vm0-ai/vm0/issues/1189)) ([586f022](https://github.com/vm0-ai/vm0/commit/586f022f997a6f36a99e49ffe4df1ebe01b29681))

## [5.2.0](https://github.com/vm0-ai/vm0/compare/cli-v5.1.3...cli-v5.2.0) (2026-01-14)


### Features

* **schedule:** add vm0 schedule command for automated agent runs ([#1105](https://github.com/vm0-ai/vm0/issues/1105)) ([ecdc2c5](https://github.com/vm0-ai/vm0/commit/ecdc2c5c01ea1340aefdc8ea20407fce1c264a34))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.4.0

## [5.1.3](https://github.com/vm0-ai/vm0/compare/cli-v5.1.2...cli-v5.1.3) (2026-01-13)


### Bug Fixes

* **cli:** quote version parameter to prevent scientific notation parsing ([#1155](https://github.com/vm0-ai/vm0/issues/1155)) ([792dbc1](https://github.com/vm0-ai/vm0/commit/792dbc15714fe788d9ae519dd7be0e8061046506))
* **docs:** trigger production deployment for cli reference updates ([#1173](https://github.com/vm0-ai/vm0/issues/1173)) ([57baf42](https://github.com/vm0-ai/vm0/commit/57baf42d83a19652c9db2881e48f50fd1a0054e6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.3.0

## [5.1.2](https://github.com/vm0-ai/vm0/compare/cli-v5.1.1...cli-v5.1.2) (2026-01-13)


### Bug Fixes

* **docs:** trigger production deployment for quick start updates ([#1142](https://github.com/vm0-ai/vm0/issues/1142)) ([f8fb029](https://github.com/vm0-ai/vm0/commit/f8fb029227bfc5151a5af30154a0cfb4bc28b480)), closes [#1118](https://github.com/vm0-ai/vm0/issues/1118)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.2.1

## [5.1.1](https://github.com/vm0-ai/vm0/compare/cli-v5.1.0...cli-v5.1.1) (2026-01-12)


### Bug Fixes

* limit lint concurrency to prevent OOM ([#1096](https://github.com/vm0-ai/vm0/issues/1096)) ([a3c7dde](https://github.com/vm0-ai/vm0/commit/a3c7dde4f74f50bb2d1a925393f7f430699e3980))

## [5.1.0](https://github.com/vm0-ai/vm0/compare/cli-v5.0.2...cli-v5.1.0) (2026-01-12)


### Features

* **lifecycle:** add postCreateCommand hook and hardcode working_dir ([#1077](https://github.com/vm0-ai/vm0/issues/1077)) ([86f7077](https://github.com/vm0-ai/vm0/commit/86f70777701d2d8715edec620e804c9ceeea0bad))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.2.0

## [5.0.2](https://github.com/vm0-ai/vm0/compare/cli-v5.0.1...cli-v5.0.2) (2026-01-11)


### Bug Fixes

* **runner:** support SNI-only mode network logs in experimental_firewall ([#1088](https://github.com/vm0-ai/vm0/issues/1088)) ([c8308ef](https://github.com/vm0-ai/vm0/commit/c8308ef3490b03069b2a65253ab2209c9ba30eac)), closes [#1063](https://github.com/vm0-ai/vm0/issues/1063)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.1.1

## [5.0.1](https://github.com/vm0-ai/vm0/compare/cli-v5.0.0...cli-v5.0.1) (2026-01-10)


### Bug Fixes

* **cli:** update network logs error message to reference experimental_runner ([#1066](https://github.com/vm0-ai/vm0/issues/1066)) ([3013ba2](https://github.com/vm0-ai/vm0/commit/3013ba2d13887e415c67501236dd58205f159da4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.1.0

## [5.0.0](https://github.com/vm0-ai/vm0/compare/cli-v4.38.2...cli-v5.0.0) (2026-01-10)


### ⚠ BREAKING CHANGES

* experimental_network_security field removed from agent compose schema

### Code Refactoring

* remove deprecated experimental_network_security feature ([#1057](https://github.com/vm0-ai/vm0/issues/1057)) ([457864b](https://github.com/vm0-ai/vm0/commit/457864bcea4665b302f9f0df265233aa3f9270d5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 4.0.0

## [4.38.2](https://github.com/vm0-ai/vm0/compare/cli-v4.38.1...cli-v4.38.2) (2026-01-10)


### Bug Fixes

* disable DTS generation in watch mode to prevent memory crashes ([#1048](https://github.com/vm0-ai/vm0/issues/1048)) ([a26bc34](https://github.com/vm0-ai/vm0/commit/a26bc34ace19fc6d6dec5d3300f5551a6ddf4b60)), closes [#1041](https://github.com/vm0-ai/vm0/issues/1041)

## [4.38.1](https://github.com/vm0-ai/vm0/compare/cli-v4.38.0...cli-v4.38.1) (2026-01-10)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 3.4.0

## [4.38.0](https://github.com/vm0-ai/vm0/compare/cli-v4.37.0...cli-v4.38.0) (2026-01-09)


### Features

* **cli:** add vm0 agents list and inspect commands ([#1003](https://github.com/vm0-ai/vm0/issues/1003)) ([a214d3b](https://github.com/vm0-ai/vm0/commit/a214d3b08e5cb78d27033dc6b5e23601993472bc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 3.3.0

## [4.37.0](https://github.com/vm0-ai/vm0/compare/cli-v4.36.1...cli-v4.37.0) (2026-01-09)


### Features

* **runner:** move network security proxy to runner host level ([#964](https://github.com/vm0-ai/vm0/issues/964)) ([6a77a51](https://github.com/vm0-ai/vm0/commit/6a77a51f8bec551b3ff8dec278456a2a53cd3aac))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 3.2.0

## [4.36.1](https://github.com/vm0-ai/vm0/compare/cli-v4.36.0...cli-v4.36.1) (2026-01-09)


### Bug Fixes

* **docs:** trigger release for documentation updates ([#993](https://github.com/vm0-ai/vm0/issues/993)) ([1f3e2be](https://github.com/vm0-ai/vm0/commit/1f3e2be18c74219b2954c0d98a6456bf35b055ca))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 3.1.1

## [4.36.0](https://github.com/vm0-ai/vm0/compare/cli-v4.35.3...cli-v4.36.0) (2026-01-08)


### Features

* replace custom image building with apps-based image selection ([#963](https://github.com/vm0-ai/vm0/issues/963)) ([231f9b0](https://github.com/vm0-ai/vm0/commit/231f9b0890b07baaa618be58a7da14cc52b0ec7d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 3.1.0

## [4.35.3](https://github.com/vm0-ai/vm0/compare/cli-v4.35.2...cli-v4.35.3) (2026-01-06)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 3.0.2

## [4.35.2](https://github.com/vm0-ai/vm0/compare/cli-v4.35.1...cli-v4.35.2) (2026-01-05)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 3.0.1

## [4.35.1](https://github.com/vm0-ai/vm0/compare/cli-v4.35.0...cli-v4.35.1) (2026-01-05)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 3.0.0

## [4.35.0](https://github.com/vm0-ai/vm0/compare/cli-v4.34.0...cli-v4.35.0) (2026-01-04)


### Features

* **cli:** setup-github respects git root directory when run from subdirectory ([#897](https://github.com/vm0-ai/vm0/issues/897)) ([d5bae12](https://github.com/vm0-ai/vm0/commit/d5bae12875e2ce2318681c7eeda3f9296f0a21b4))

## [4.34.0](https://github.com/vm0-ai/vm0/compare/cli-v4.33.0...cli-v4.34.0) (2026-01-04)


### Features

* **docs:** trigger release for product philosophy page ([#884](https://github.com/vm0-ai/vm0/issues/884)) ([45ec3a2](https://github.com/vm0-ai/vm0/commit/45ec3a296b4d4ac01b4ac1f0536692d1626c7551))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @vm0/core bumped to 2.6.0
