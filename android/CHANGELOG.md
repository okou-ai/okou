# Changelog

## [0.252.3](https://github.com/okou-ai/okou/compare/android-v0.252.2...android-v0.252.3) (2027-01-02)


### Bug Fixes

* **android:** balance fixed-height conversation cards across state changes ([#62300](https://github.com/okou-ai/okou/issues/62300)) ([114bf42](https://github.com/okou-ai/okou/commit/114bf42a7f2d53e6f82c674c60aa74ce21dba495))
* remove query completeness and fragment restrictions on action and auth links ([#62304](https://github.com/okou-ai/okou/issues/62304)) ([fe988f6](https://github.com/okou-ai/okou/commit/fe988f6a7a690c0dc2e654c76c012a1db49110b7))


### Refactoring

* **android:** move reply result cards and deliverables into artifacts ([#62284](https://github.com/okou-ai/okou/issues/62284)) ([10cc89e](https://github.com/okou-ai/okou/commit/10cc89e64d1dbe9db5c3b7455c5df322bad3f194))
* **android:** scope sync frontier coordination to the workspace ([#62285](https://github.com/okou-ai/okou/issues/62285)) ([3995b50](https://github.com/okou-ai/okou/commit/3995b50de1e981c0107d10cdc03ca12374207e31))
* **okou-node:** rename svc:fs tree transfer route and protocol to transfer ([#62286](https://github.com/okou-ai/okou/issues/62286)) ([f929438](https://github.com/okou-ai/okou/commit/f9294389fda9dbd3860f29867b4e6cd352418bf1))


### Performance Improvements

* **android:** defer attachment provider reads until after editor input ([#62274](https://github.com/okou-ai/okou/issues/62274)) ([1882af8](https://github.com/okou-ai/okou/commit/1882af8f0b1ff286470795d31c6434520d566fa8))
* **android:** reuse chat matches across composer edits and remote results ([#62270](https://github.com/okou-ai/okou/issues/62270)) ([8caa8fd](https://github.com/okou-ai/okou/commit/8caa8fd7a98270fc11768a247163857db5cf7801))
* **android:** reuse inbox rows across project metadata updates ([#62261](https://github.com/okou-ai/okou/issues/62261)) ([5fb7737](https://github.com/okou-ai/okou/commit/5fb773788c6144e2f4d3cebf4301053529dc96bc))
* **android:** reuse reply artwork when opening a chat ([#62269](https://github.com/okou-ai/okou/issues/62269)) ([c063e7a](https://github.com/okou-ai/okou/commit/c063e7a6ebe4b2cc659fb4f3f4b74a16f87c37b7))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.252.2](https://github.com/okou-ai/okou/compare/android-v0.252.1...android-v0.252.2) (2027-01-02)


### Bug Fixes

* **android:** separate approval verification from decision submission ([#62249](https://github.com/okou-ai/okou/issues/62249)) ([e1d9a0c](https://github.com/okou-ai/okou/commit/e1d9a0c4879e19c6df8b24c2efc94bfbc9e56233))
* **android:** stop queued default model saves when the choice becomes unavailable ([#62225](https://github.com/okou-ai/okou/issues/62225)) ([171ce4b](https://github.com/okou-ai/okou/commit/171ce4bade6f097f61434139c22b3cc65fd55027))


### Performance Improvements

* **android:** trace crash reporting and authentication at process startup ([#62273](https://github.com/okou-ai/okou/issues/62273)) ([d804601](https://github.com/okou-ai/okou/commit/d8046019b9494acd3e99efa4df1434a343bf0ae5))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.252.1](https://github.com/okou-ai/okou/compare/android-v0.252.0...android-v0.252.1) (2027-01-02)


### Bug Fixes

* **android:** distinguish expired approvals from unavailable requests ([#62229](https://github.com/okou-ai/okou/issues/62229)) ([581330a](https://github.com/okou-ai/okou/commit/581330a3327f0b07fc4eb44e9a1922c64af4e192))
* **android:** preserve credit and member read retries across foreground pauses ([#62233](https://github.com/okou-ai/okou/issues/62233)) ([67425ed](https://github.com/okou-ai/okou/commit/67425ed9698a553a93e0defe4f49139f1f4a5bc5))
* **android:** preserve for you summary and deck retry budgets across pauses ([#62228](https://github.com/okou-ai/okou/issues/62228)) ([ca660a3](https://github.com/okou-ai/okou/commit/ca660a31d514d49368ec3be4125fde1818941807))


### Performance Improvements

* **android:** limit row layout for large markdown tables in chat ([#62264](https://github.com/okou-ai/okou/issues/62264)) ([e67e67c](https://github.com/okou-ai/okou/commit/e67e67cffc1cfb38a210b00adeb77775ec76dbe0))
* **android:** move large workspace chat title searches off the main thread ([#62256](https://github.com/okou-ai/okou/issues/62256)) ([1bd90bb](https://github.com/okou-ai/okou/commit/1bd90bb61ae3fc36d90b093e3be49ce0fb3de112))
* **android:** prepare camera captures off the main thread ([#62259](https://github.com/okou-ai/okou/issues/62259)) ([69a5e0e](https://github.com/okou-ai/okou/commit/69a5e0ebb1f6c4d505f009ced3b59fc2f4ed6807))
* **android:** reduce ranking work for slash suggestions ([#62272](https://github.com/okou-ai/okou/issues/62272)) ([e47f165](https://github.com/okou-ai/okou/commit/e47f1654c05ea3bc229db5904297dd3ecbcb25d9))
* **android:** render feature switches lazily in settings ([#62265](https://github.com/okou-ai/okou/issues/62265)) ([3141cd5](https://github.com/okou-ai/okou/commit/3141cd5d9fad5a95c1ee24d3602354bbbd24fcbb))
* **android:** resolve chat day dividers only for composed rows ([#62255](https://github.com/okou-ai/okou/issues/62255)) ([8745518](https://github.com/okou-ai/okou/commit/8745518824c2de8b59e4926e13b1cd2248366f55))
* **android:** reuse computer directory order across searches and filters ([#62266](https://github.com/okou-ai/okou/issues/62266)) ([dd58425](https://github.com/okou-ai/okou/commit/dd584257fe6f49cd5f08ee83b08be0a2013d9c67))
* **android:** reuse connector sections and sort matched names once ([#62258](https://github.com/okou-ai/okou/issues/62258)) ([c716a50](https://github.com/okou-ai/okou/commit/c716a508726adb7496db51e91a8528d84e90d50f))
* **android:** reuse local day lookups across artifact catalog updates ([#62263](https://github.com/okou-ai/okou/issues/62263)) ([be6a9b8](https://github.com/okou-ai/okou/commit/be6a9b89213cb1b37f96468b1837f0b40349e504))
* **android:** reuse prepared chat turns for live output and local sends ([#62257](https://github.com/okou-ai/okou/issues/62257)) ([39e43d5](https://github.com/okou-ai/okou/commit/39e43d5d41604b9b0fa51159e17a69bffcf99cff))

## [0.252.0](https://github.com/okou-ai/okou/compare/android-v0.251.0...android-v0.252.0) (2027-01-02)


### Features

* expire old approvals and add mac desktop approval popup ([#62172](https://github.com/okou-ai/okou/issues/62172)) ([9576dd4](https://github.com/okou-ai/okou/commit/9576dd498acd79d00634582207daa0024def2ac3))


### Bug Fixes

* **android:** bind subscription sign-in actions to the displayed attempt ([#62222](https://github.com/okou-ai/okou/issues/62222)) ([077a019](https://github.com/okou-ai/okou/commit/077a019ef8a32f2065722409adcf7cbbe7ec95ae))
* **android:** keep background chat refresh failures quiet with cached data ([#62124](https://github.com/okou-ai/okou/issues/62124)) ([c5c8ce6](https://github.com/okou-ai/okou/commit/c5c8ce6c3eabb87944b9bee63528030ef7ae7781))
* **android:** keep usage retry budgets across foreground pauses ([#62223](https://github.com/okou-ai/okou/issues/62223)) ([ff0d950](https://github.com/okou-ai/okou/commit/ff0d950194c24eba98b615dc71e23eeb753e8fd0))
* **android:** preserve default model catalog retries across pauses and invalidations ([#62230](https://github.com/okou-ai/okou/issues/62230)) ([b2a0c3c](https://github.com/okou-ai/okou/commit/b2a0c3c5500f4a92aca745f36880355a1d32bcaf))
* **android:** preserve effective switch retries across chat and settings pauses ([#62234](https://github.com/okou-ai/okou/issues/62234)) ([4611f9b](https://github.com/okou-ai/okou/commit/4611f9b8f01664809e93cc3682d63b59be78cb80))
* **android:** refresh matching approvals on member resolution events ([#62224](https://github.com/okou-ai/okou/issues/62224)) ([9545eae](https://github.com/okou-ai/okou/commit/9545eae04679a94561c3dafbdf6810c5f2d29b0d))


### Refactoring

* **android:** isolate artifact sync decisions and share signed archive downloads ([#62205](https://github.com/okou-ai/okou/issues/62205)) ([16fd522](https://github.com/okou-ai/okou/commit/16fd5221c0c8099c58f23606dde93eccb1aed6ff))
* **android:** pass only paired sync decisions to the connector directory ([#62206](https://github.com/okou-ai/okou/issues/62206)) ([1ffab44](https://github.com/okou-ai/okou/commit/1ffab442f3da4343b48dfea25726f07b17fb2267))
* **android:** pass only the owned device sync decision to saved computers ([#62204](https://github.com/okou-ai/okou/issues/62204)) ([3fcf9fb](https://github.com/okou-ai/okou/commit/3fcf9fb254d234a7748d51991d37cabeee63b865))
* **android:** render inline reply media and galleries in artifacts ([#62207](https://github.com/okou-ai/okou/issues/62207)) ([044542c](https://github.com/okou-ai/okou/commit/044542c48589c40511f972aed818df1f07a73bc8))
* **android:** share attachment and reply result presentation in core media ([#62203](https://github.com/okou-ai/okou/issues/62203)) ([f2e59be](https://github.com/okou-ai/okou/commit/f2e59be23cff66612c7a98f6f655b71754416a4d))
* **android:** share reply artifact identity across cards, previews and return focus ([#62208](https://github.com/okou-ai/okou/issues/62208)) ([8c1ba72](https://github.com/okou-ai/okou/commit/8c1ba72427cddeac48a199f66bb3a47136032299))

## [0.251.0](https://github.com/okou-ai/okou/compare/android-v0.250.2...android-v0.251.0) (2027-01-02)


### Features

* **android:** render rich and multiline titles in collapsible chat sections ([#61921](https://github.com/okou-ai/okou/issues/61921)) ([2c560bd](https://github.com/okou-ai/okou/commit/2c560bdd6e0d632f43a5ec2c4a8dffdd746560d5))
* **android:** support grok subscriptions and chat models ([#62168](https://github.com/okou-ai/okou/issues/62168)) ([f4adb1e](https://github.com/okou-ai/okou/commit/f4adb1ed01cf6041b238180b69a24c4f84d1fa29))
* **api:** gate personal grok model routes and bind the active account ([#61908](https://github.com/okou-ai/okou/issues/61908)) ([eb1835a](https://github.com/okou-ai/okou/commit/eb1835a8582f2b570960b626eef4130dd9cab48b))
* **app:** redraw the product illustrations as one set ([#62186](https://github.com/okou-ai/okou/issues/62186)) ([f5fc950](https://github.com/okou-ai/okou/commit/f5fc9506e15a8c17c9fe2986bd4be3b9abfbbd31))
* **markdown:** render rich inline captions in image_list blocks ([#62147](https://github.com/okou-ai/okou/issues/62147)) ([e1785f5](https://github.com/okou-ai/okou/commit/e1785f5a2e99013ef258f34fd0395318e55596f4))


### Bug Fixes

* **android:** bound approval reads and refresh completed wallet receipts ([#62115](https://github.com/okou-ai/okou/issues/62115)) ([bb536aa](https://github.com/okou-ai/okou/commit/bb536aa5c1336b30779c7dc588fa39a873101f21))
* **mobile:** keep computer and connector cards stable during refresh ([#62067](https://github.com/okou-ai/okou/issues/62067)) ([68773db](https://github.com/okou-ai/okou/commit/68773dbcd2e67a9b59fc146789b94f15bd94a473))


### Refactoring

* **android:** move the entry page and chooser into workspace selection ([#62164](https://github.com/okou-ai/okou/issues/62164)) ([8d0fbdb](https://github.com/okou-ai/okou/commit/8d0fbdb051c0f115431f449a664496ea14541fae))
* remove expired deployment compatibility ([#62155](https://github.com/okou-ai/okou/issues/62155)) ([050282e](https://github.com/okou-ai/okou/commit/050282eb6fb7ba92d19276efb9fb6c40ef13f35b))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.250.2](https://github.com/okou-ai/okou/compare/android-v0.250.1...android-v0.250.2) (2027-01-01)


### Bug Fixes

* **android:** coordinate approval reviews and return focus to the opening control ([#62114](https://github.com/okou-ai/okou/issues/62114)) ([0618d7c](https://github.com/okou-ai/okou/commit/0618d7c8c7c5f65a72d2a8e385c4594e2ea7f81a))


### Refactoring

* **android:** consolidate sign-in, profile and reverification in the account feature ([#62130](https://github.com/okou-ai/okou/issues/62130)) ([842d8ec](https://github.com/okou-ai/okou/commit/842d8eca707e43525b0c4d86921b641f6a93dbf9))
* **android:** coordinate home screen publishing from confirmed inputs ([#62132](https://github.com/okou-ai/okou/issues/62132)) ([71aff71](https://github.com/okou-ai/okou/commit/71aff7180e6ab4b321310782a3957e07d7f9d69e))
* **android:** move explicit workspace actions into workspace selection ([#62131](https://github.com/okou-ai/okou/issues/62131)) ([8859304](https://github.com/okou-ai/okou/commit/88593049f7f45a0df1fe13c5fcc5bbabf94b4b95))
* **android:** move workspace discovery reads into workspace selection ([#62133](https://github.com/okou-ai/okou/issues/62133)) ([aa16077](https://github.com/okou-ai/okou/commit/aa16077802c6f6a14cc39a47d773bdcdbdeb87b2))


### Performance Improvements

* **app:** load sidebar connectors from connected endpoint and remove /ideas ([#62143](https://github.com/okou-ai/okou/issues/62143)) ([be768f0](https://github.com/okou-ai/okou/commit/be768f06b5d56e4d2a87bb98369cb433436a05d6))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.250.1](https://github.com/okou-ai/okou/compare/android-v0.250.0...android-v0.250.1) (2027-01-01)

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.250.0](https://github.com/okou-ai/okou/compare/android-v0.249.1...android-v0.250.0) (2027-01-01)


### Features

* **android:** replace unreachable posix writes with saf writes for svc:fs ([#62099](https://github.com/okou-ai/okou/issues/62099)) ([a7be67e](https://github.com/okou-ai/okou/commit/a7be67ebed903adf32b3ea21c49085739e2db979))
* unify composer input item chips across web, ios, and android ([#62104](https://github.com/okou-ai/okou/issues/62104)) ([9645c1b](https://github.com/okou-ai/okou/commit/9645c1bc24cb8d7c06a58d60e02ba643992133c2))


### Bug Fixes

* **android:** open chats at the saved position without a blank first view ([#62098](https://github.com/okou-ai/okou/issues/62098)) ([5682969](https://github.com/okou-ai/okou/commit/56829694c0029353f50705bf99c36a180bf72f03))


### Refactoring

* **android:** isolate home screen shortcut and widget publishing ([#62095](https://github.com/okou-ai/okou/issues/62095)) ([d656535](https://github.com/okou-ai/okou/commit/d65653576eacf01697d76883afac699fed49e9f8))
* remove skill import flow across api, app, onboarding, and android ([#62097](https://github.com/okou-ai/okou/issues/62097)) ([70f33b8](https://github.com/okou-ai/okou/commit/70f33b827a062d58e5bbc50f19b17a8851753197))
* retire twelve fully rolled out feature switches ([#62109](https://github.com/okou-ai/okou/issues/62109)) ([df60f03](https://github.com/okou-ai/okou/commit/df60f03026786afec5ab0d2b1db828d4d5bc1c90))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.249.1](https://github.com/okou-ai/okou/compare/android-v0.249.0...android-v0.249.1) (2027-01-01)


### Refactoring

* **android:** move workspace credentials and shared reverification into core auth ([#62094](https://github.com/okou-ai/okou/issues/62094)) ([0464d79](https://github.com/okou-ai/okou/commit/0464d7971210df6951d706056a58e3bf6f1045ac))

## [0.249.0](https://github.com/okou-ai/okou/compare/android-v0.248.0...android-v0.249.0) (2027-01-01)


### Features

* **api:** store and serve per-account grok plan usage ([#62076](https://github.com/okou-ai/okou/issues/62076)) ([d607cf2](https://github.com/okou-ai/okou/commit/d607cf2410094c7b5979a45f014d1c5cd9cd0e28))


### Bug Fixes

* **android:** keep saved computer titles in sync after confirmed changes ([#62072](https://github.com/okou-ai/okou/issues/62072)) ([528752a](https://github.com/okou-ai/okou/commit/528752a39cb3ca6ae7a7035a99fe4159b5eeab29))
* **android:** refresh computer mention suggestions after reconnect ([#62069](https://github.com/okou-ai/okou/issues/62069)) ([43974a6](https://github.com/okou-ai/okou/commit/43974a6589fe705b025174771d82d9b9e15368a5))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.248.0](https://github.com/okou-ai/okou/compare/android-v0.247.2...android-v0.248.0) (2027-01-01)


### Features

* unify global event sourcing sync frontier across clients ([#62053](https://github.com/okou-ai/okou/issues/62053)) ([86fba54](https://github.com/okou-ai/okou/commit/86fba54776b878e7df471e1f25a10ab0ef5a6c74))


### Refactoring

* **android:** move saved computer replay into remote devices ([#62040](https://github.com/okou-ai/okou/issues/62040)) ([69c65a7](https://github.com/okou-ai/okou/commit/69c65a7311acfdfee32908de86bc8405bd50a76d))

## [0.247.2](https://github.com/okou-ai/okou/compare/android-v0.247.1...android-v0.247.2) (2027-01-01)


### Refactoring

* **android:** move account and permission sync into connectors ([#62039](https://github.com/okou-ai/okou/issues/62039)) ([01da460](https://github.com/okou-ai/okou/commit/01da460238a2b77ff81dce5c5ac3a1ba4101b2fd))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.247.1](https://github.com/okou-ai/okou/compare/android-v0.247.0...android-v0.247.1) (2027-01-01)


### Bug Fixes

* **android:** share approval decisions across duplicate conversation cards ([#62044](https://github.com/okou-ai/okou/issues/62044)) ([f994c44](https://github.com/okou-ai/okou/commit/f994c447652ea839767aa98df43851d404747c34))


### Refactoring

* **android:** move artifact directory sync into the artifacts feature ([#62042](https://github.com/okou-ai/okou/issues/62042)) ([60a416e](https://github.com/okou-ai/okou/commit/60a416e75633c06ef73b50959ccffd45ddfe6212))

## [0.247.0](https://github.com/okou-ai/okou/compare/android-v0.246.4...android-v0.247.0) (2027-01-01)


### Features

* **okou-node:** support android tree transfers and check folder grants once per request ([#61854](https://github.com/okou-ai/okou/issues/61854)) ([a7cbb0b](https://github.com/okou-ai/okou/commit/a7cbb0bcc022223832b6fc86a2fe2652a974ac47))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.246.4](https://github.com/okou-ai/okou/compare/android-v0.246.3...android-v0.246.4) (2027-01-01)


### Refactoring

* **devices:** render owned devices from event sourcing and decouple shared and presence ([#62023](https://github.com/okou-ai/okou/issues/62023)) ([6c65397](https://github.com/okou-ai/okou/commit/6c653972525c9d1730288640c4e3500feff67df2))

## [0.246.3](https://github.com/okou-ai/okou/compare/android-v0.246.2...android-v0.246.3) (2027-01-01)


### Bug Fixes

* exclude firebase test lab from android feedback and template analytics ([#62024](https://github.com/okou-ai/okou/issues/62024)) ([e28b4cb](https://github.com/okou-ai/okou/commit/e28b4cb0f2f6e5778af5dc1aa61ed71182176073))

## [0.246.2](https://github.com/okou-ai/okou/compare/android-v0.246.1...android-v0.246.2) (2027-01-01)


### Refactoring

* **app:** unify device presence and resource stream loops ([#61991](https://github.com/okou-ai/okou/issues/61991)) ([af70e94](https://github.com/okou-ai/okou/commit/af70e945f4511f335e443370606fd274664601ba))

## [0.246.1](https://github.com/okou-ai/okou/compare/android-v0.246.0...android-v0.246.1) (2027-01-01)

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.246.0](https://github.com/okou-ai/okou/compare/android-v0.245.0...android-v0.246.0) (2026-12-31)


### Features

* **android:** allow screenshots and recents previews in remote sessions ([#61946](https://github.com/okou-ai/okou/issues/61946)) ([c0ad03c](https://github.com/okou-ai/okou/commit/c0ad03cd9977edfd4ffc64eb03134189d9de2259))


### Bug Fixes

* **android:** preserve mail draft and batch retry waits across pauses ([#61848](https://github.com/okou-ai/okou/issues/61848)) ([9293baf](https://github.com/okou-ai/okou/commit/9293baf9b644709b58db03ccdf9bc5eb18cb4a71))


### Performance Improvements

* **okou-node:** preserve independent file caches after uploads ([#61750](https://github.com/okou-ai/okou/issues/61750)) ([a324b4f](https://github.com/okou-ai/okou/commit/a324b4f7d1cb8b561b98de956475d446199ada46))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.245.0](https://github.com/okou-ai/okou/compare/android-v0.244.1...android-v0.245.0) (2026-12-31)


### Features

* **android:** render highlights and underlines in chat markdown ([#61897](https://github.com/okou-ai/okou/issues/61897)) ([d75e0ab](https://github.com/okou-ai/okou/commit/d75e0ab0cee55b6dcb3eaab011abd9a2c988859e))


### Bug Fixes

* **android:** keep chat card heights stable across request states ([#61872](https://github.com/okou-ai/okou/issues/61872)) ([e8be8bc](https://github.com/okou-ai/okou/commit/e8be8bcd6e7c7ea6d3d335df76fd07ba29cfedf4))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.244.1](https://github.com/okou-ai/okou/compare/android-v0.244.0...android-v0.244.1) (2026-12-31)

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.244.0](https://github.com/okou-ai/okou/compare/android-v0.243.2...android-v0.244.0) (2026-12-31)


### Features

* **android:** render collapsible details in chat replies ([#61574](https://github.com/okou-ai/okou/issues/61574)) ([13f93f5](https://github.com/okou-ai/okou/commit/13f93f5354ada25825345efbc622fdb1347cfb71))
* connect personal grok accounts with oauth device code behind a feature switch ([#61793](https://github.com/okou-ai/okou/issues/61793)) ([58d06c4](https://github.com/okou-ai/okou/commit/58d06c4930808b5e17f67f1f769a9d280c829b93))


### Bug Fixes

* **android:** preserve settings read deadlines across pauses and writes ([#61850](https://github.com/okou-ai/okou/issues/61850)) ([01c0a5b](https://github.com/okou-ai/okou/commit/01c0a5be175eb3255dcbaf28ab842db991a0c707))
* **android:** route external approval reviews through conversation links ([#61849](https://github.com/okou-ai/okou/issues/61849)) ([9a0046b](https://github.com/okou-ai/okou/commit/9a0046bbb1532fc979ade67bebb19963a32dd7eb))
* clarify chat approval status and connector permissions across clients ([#61871](https://github.com/okou-ai/okou/issues/61871)) ([f60ccbf](https://github.com/okou-ai/okou/commit/f60ccbf1090771d357804a9c5a07c4094693f65c))
* open chat links without retired approval routing rules ([#61873](https://github.com/okou-ai/okou/issues/61873)) ([3448363](https://github.com/okou-ai/okou/commit/344836325344fd9a236d563e6ef10ffb3f6d373c))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.243.2](https://github.com/okou-ai/okou/compare/android-v0.243.1...android-v0.243.2) (2026-12-31)


### Bug Fixes

* **android:** bind account disconnect actions to the reviewed prompt ([#61846](https://github.com/okou-ai/okou/issues/61846)) ([fa0a248](https://github.com/okou-ai/okou/commit/fa0a24877abe54df61297f33decd2c1df307a01d))
* **android:** preserve failed reply retry waits across short pauses ([#61845](https://github.com/okou-ai/okou/issues/61845)) ([fe30f4a](https://github.com/okou-ai/okou/commit/fe30f4af7c2dcd5ed059cc5f4b1282a126ebb124))
* **app:** show device access and controls on local agent mentions ([#61815](https://github.com/okou-ai/okou/issues/61815)) ([ff9d980](https://github.com/okou-ai/okou/commit/ff9d980232942511d5a6c7ddc85cb77d98d38bd3))
* **chat:** keep action links in new windows and route approvals through the server ([#61813](https://github.com/okou-ai/okou/issues/61813)) ([c150b77](https://github.com/okou-ai/okou/commit/c150b773ec8ee170b1e045b05048939ccdc2b4fe))


### Refactoring

* **android:** extract authorized workspace snapshot storage ([#61840](https://github.com/okou-ai/okou/issues/61840)) ([12f8dd5](https://github.com/okou-ai/okou/commit/12f8dd5169570e39bcf76f66a9d31ba7823bc46e))
* identify local agent sessions by device and name ([#61851](https://github.com/okou-ai/okou/issues/61851)) ([8c8c797](https://github.com/okou-ai/okou/commit/8c8c79759c0b9751524ccfa8c491043885cce801))
* retire composer voice dictation ([#61862](https://github.com/okou-ai/okou/issues/61862)) ([899e6c7](https://github.com/okou-ai/okou/commit/899e6c7ec46906c0e834594d104fa503d1c6cbd9))


### Performance Improvements

* **android:** move page slides off the layout path during chat entry ([#61786](https://github.com/okou-ai/okou/issues/61786)) ([2003117](https://github.com/okou-ai/okou/commit/2003117fee4d69d3a590ba6dbdd955b688c20547))
* **android:** prepare settled chat rows with the history snapshot ([#61801](https://github.com/okou-ai/okou/issues/61801)) ([b1ae9e0](https://github.com/okou-ai/okou/commit/b1ae9e0e428ff17d7b9fc68fa27a731ea5de0c58))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.243.1](https://github.com/okou-ai/okou/compare/android-v0.243.0...android-v0.243.1) (2026-12-31)


### Refactoring

* **android:** move chat approval decisions and receipts into conversation ([#61842](https://github.com/okou-ai/okou/issues/61842)) ([d2086dd](https://github.com/okou-ai/okou/commit/d2086ddd931b2dde9b399e7883072191ea06ac7b))
* **android:** move chrome profile picker requests into composer ([#61843](https://github.com/okou-ai/okou/issues/61843)) ([15d5c6b](https://github.com/okou-ai/okou/commit/15d5c6be3fb01e8c3d1f936a11e06e5cc72384e6))
* **android:** move foreground subscriptions and reconnect state into core realtime ([#61839](https://github.com/okou-ai/okou/issues/61839)) ([c261893](https://github.com/okou-ai/okou/commit/c261893e33dad3fe2f2ceb6fdb1501284f71610e))

## [0.243.0](https://github.com/okou-ai/okou/compare/android-v0.242.4...android-v0.243.0) (2026-12-31)


### Features

* **android:** hide the avatar dot for 24 hours after an app update ([#61803](https://github.com/okou-ai/okou/issues/61803)) ([547985f](https://github.com/okou-ai/okou/commit/547985fd025d2d00b54810b2fa20d2b2ea3f21aa))
* review google workspace actions missing from official mcp tools ([#61810](https://github.com/okou-ai/okou/issues/61810)) ([4ab3a19](https://github.com/okou-ai/okou/commit/4ab3a19c0f374afcddc3c5a9f2825731c662e4ac))


### Bug Fixes

* **chat:** release voice composers on optimistic send ([#61794](https://github.com/okou-ai/okou/issues/61794)) ([d5ba074](https://github.com/okou-ai/okou/commit/d5ba074da61fe194733ec433ead7094b24999168))
* close the retired device approval path and remove stale approval clients ([#61795](https://github.com/okou-ai/okou/issues/61795)) ([32ca78b](https://github.com/okou-ai/okou/commit/32ca78b87265bb639538d14666381d52c758339c))
* scope platform actions and drafts to their owners ([#61144](https://github.com/okou-ai/okou/issues/61144)) ([6be973c](https://github.com/okou-ai/okou/commit/6be973c1bdbe56b74e27cf7cc641fb96a720b00b))


### Refactoring

* retire the built-in connector sync feature switch ([#61811](https://github.com/okou-ai/okou/issues/61811)) ([8d694bb](https://github.com/okou-ai/okou/commit/8d694bb63d65a36580516d3064a6f910cebabd1d))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.242.4](https://github.com/okou-ai/okou/compare/android-v0.242.3...android-v0.242.4) (2026-12-31)


### CI

* **android:** retry interrupted sdk command-line tools downloads ([#61792](https://github.com/okou-ai/okou/issues/61792)) ([27d3ebc](https://github.com/okou-ai/okou/commit/27d3ebc8031b4652654c5b992844dabcc2e16ec5))


### Refactoring

* retire the personal device sync feature switch ([#61796](https://github.com/okou-ai/okou/issues/61796)) ([96ea30a](https://github.com/okou-ai/okou/commit/96ea30ad8e96457e3e8025944427d1cb6e56209b))


### Performance Improvements

* **android:** defer offscreen reply blocks without shortening page steps ([#61789](https://github.com/okou-ai/okou/issues/61789)) ([2751905](https://github.com/okou-ai/okou/commit/27519054d94c0fdf6b7ba481a597c6ac7144003b))
* **android:** skip idle list focus work when opening a chat ([#61785](https://github.com/okou-ai/okou/issues/61785)) ([f097888](https://github.com/okou-ai/okou/commit/f097888c1bf63803f1ce3346e30ea789480629a2))

## [0.242.3](https://github.com/okou-ai/okou/compare/android-v0.242.2...android-v0.242.3) (2026-12-31)


### Bug Fixes

* **android:** keep the glide to latest steady as replies change ([#61538](https://github.com/okou-ai/okou/issues/61538)) ([34d5e53](https://github.com/okou-ai/okou/commit/34d5e532b01bee85e3b98684d0d6086e4c422bad))
* show verified approval scope and decision receipts across chat clients ([#61772](https://github.com/okou-ai/okou/issues/61772)) ([42acb04](https://github.com/okou-ai/okou/commit/42acb0434cc15fb177bab3254b8b29422fae1859))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.242.2](https://github.com/okou-ai/okou/compare/android-v0.242.1...android-v0.242.2) (2026-12-31)


### Bug Fixes

* keep personal artifact favorite reads on the local directory ([#61766](https://github.com/okou-ai/okou/issues/61766)) ([210d564](https://github.com/okou-ai/okou/commit/210d56460e30b8c7d164a9f87f7c4b46338ff53b))


### Refactoring

* **chat:** roll out media galleries and retire the feature switch ([#61182](https://github.com/okou-ai/okou/issues/61182)) ([35b4f98](https://github.com/okou-ai/okou/commit/35b4f98260e577dc490ff593c7a21dd7583213aa))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.242.1](https://github.com/okou-ai/okou/compare/android-v0.242.0...android-v0.242.1) (2026-12-31)


### Refactoring

* retire legacy approval flows in favor of chat actions ([#61628](https://github.com/okou-ai/okou/issues/61628)) ([482cb96](https://github.com/okou-ai/okou/commit/482cb967bcc5e6df3d4bd22bfeffc509d0551153))
* use the existing iroh agent stream for session discovery ([#61761](https://github.com/okou-ai/okou/issues/61761)) ([095cc82](https://github.com/okou-ai/okou/commit/095cc8285d8d01d916e69d12e47948bd16c04568))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.242.0](https://github.com/okou-ai/okou/compare/android-v0.241.0...android-v0.242.0) (2026-12-31)


### Features

* enable personal device sync and rank shared computers alongside owned devices ([#61764](https://github.com/okou-ai/okou/issues/61764)) ([169b5c6](https://github.com/okou-ai/okou/commit/169b5c62b75c13fdaa2acea934c7587154af1e2c))

## [0.241.0](https://github.com/okou-ai/okou/compare/android-v0.240.0...android-v0.241.0) (2026-12-31)


### Features

* gate google calendar and contacts agent access on official mcp ([#61735](https://github.com/okou-ai/okou/issues/61735)) ([8aeabe1](https://github.com/okou-ai/okou/commit/8aeabe122e82aa32ebbd5dc917229cc155d0ba63))


### Performance Improvements

* **android:** defer distant markdown blocks in long replies ([#61483](https://github.com/okou-ai/okou/issues/61483)) ([b1c5717](https://github.com/okou-ai/okou/commit/b1c5717af85c1800e8ad9446a1e9f6446fc55ac0))

## [0.240.0](https://github.com/okou-ai/okou/compare/android-v0.239.0...android-v0.240.0) (2026-12-31)


### Features

* sync artifact favorites per workspace member across clients ([#61671](https://github.com/okou-ai/okou/issues/61671)) ([45be131](https://github.com/okou-ai/okou/commit/45be1318d1806d53b12d9dc61618cd4080b5f9b6))

## [0.239.0](https://github.com/okou-ai/okou/compare/android-v0.238.0...android-v0.239.0) (2026-12-31)


### Features

* **app:** show live local agent sessions in the workspace sidebar ([#61698](https://github.com/okou-ai/okou/issues/61698)) ([add1344](https://github.com/okou-ai/okou/commit/add13443c75efa5810d1e5f532dbb950e46d99f2))


### Performance Improvements

* **android:** limit settings overview layout to visible groups ([#61541](https://github.com/okou-ai/okou/issues/61541)) ([58ee259](https://github.com/okou-ai/okou/commit/58ee25907f8b5482fd9c15e98c8902d85cbdf500))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.238.0](https://github.com/okou-ai/okou/compare/android-v0.237.0...android-v0.238.0) (2026-12-31)


### Features

* rank local artifact mentions by chat, project and recent edits ([#61708](https://github.com/okou-ai/okou/issues/61708)) ([3ad9622](https://github.com/okou-ai/okou/commit/3ad96220b33e4d2f3808f65b5607941ecc7f6606))


### Refactoring

* join personal device checkpoints with live access across clients ([#61655](https://github.com/okou-ai/okou/issues/61655)) ([d7aca89](https://github.com/okou-ai/okou/commit/d7aca89889e1e930afed6d9643517201852e736a))

## [0.237.0](https://github.com/okou-ai/okou/compare/android-v0.236.0...android-v0.237.0) (2026-12-31)


### Features

* group approval details and submit approvals inline across clients ([#61666](https://github.com/okou-ai/okou/issues/61666)) ([eded9de](https://github.com/okou-ai/okou/commit/eded9de5d29251b107090e995306eaff4792d149))


### Bug Fixes

* **android:** keep the reading position inside a streaming reply ([#61706](https://github.com/okou-ai/okou/issues/61706)) ([bc47e18](https://github.com/okou-ai/okou/commit/bc47e18d617a107f9ebd3d786c11c7e6c95c8780))
* **android:** retire stale chat reset confirmations ([#61648](https://github.com/okou-ai/okou/issues/61648)) ([3913ffa](https://github.com/okou-ai/okou/commit/3913ffa474d00a9b1d9f1958f39d2f9457548e97))
* **android:** retire stale usage reset confirmations in settings ([#61709](https://github.com/okou-ai/okou/issues/61709)) ([9a2f288](https://github.com/okou-ai/okou/commit/9a2f288171db7d4a2dbd8ee852699e008f541669))


### Refactoring

* **android:** compose settings services in the workspace session ([#61644](https://github.com/okou-ai/okou/issues/61644)) ([3679834](https://github.com/okou-ai/okou/commit/3679834324d4273eaeb31405bf7b7e7d600e2b0f))
* **android:** isolate confirmed chat storage in :core:chat-cache ([#61645](https://github.com/okou-ai/okou/issues/61645)) ([8f049a3](https://github.com/okou-ai/okou/commit/8f049a3cce0707a73f1f7e06ce9ab9aa5a9299ba))
* unify the google rollout for gmail, drive and slides ([#61150](https://github.com/okou-ai/okou/issues/61150)) ([9eb6acb](https://github.com/okou-ai/okou/commit/9eb6acbb4c9427d21adfff0459774e1763c38a42))
* use the personal artifact directory on all clients ([#61629](https://github.com/okou-ai/okou/issues/61629)) ([9d49d67](https://github.com/okou-ai/okou/commit/9d49d67de77a5aa1ce5fc9dc359b849b55c46572))


### Performance Improvements

* **android:** prepare custom connector icons off the main thread ([#61692](https://github.com/okou-ai/okou/issues/61692)) ([0c9695d](https://github.com/okou-ai/okou/commit/0c9695d74a241dec46e42701f8af87f3d8ca4431))
* **android:** reuse replay order for chat pin actions ([#61695](https://github.com/okou-ai/okou/issues/61695)) ([4645930](https://github.com/okou-ai/okou/commit/4645930a427bf1b8dc8ab138f783a18f36d9c039))
* **android:** skip reparsing typed inline references when finding attachments ([#61691](https://github.com/okou-ai/okou/issues/61691)) ([49de01b](https://github.com/okou-ai/okou/commit/49de01ba2222c916bdcd6102c7ee8244289a1cc8))
* **android:** skip unchanged scroll edge animations on for you cards ([#61688](https://github.com/okou-ai/okou/issues/61688)) ([6a52b95](https://github.com/okou-ai/okou/commit/6a52b95b37ba9ee08e1b533b908ac4a1472300b3))
* **android:** update mail batch counts and selection from changed reviews ([#61693](https://github.com/okou-ai/okou/issues/61693)) ([19f6312](https://github.com/okou-ai/okou/commit/19f6312eacd0a3947fff7b11bd0a236cb0378137))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.236.0](https://github.com/okou-ai/okou/compare/android-v0.235.1...android-v0.236.0) (2026-12-31)


### Features

* sync built-in connector accounts and permissions from member event streams ([#61589](https://github.com/okou-ai/okou/issues/61589)) ([25308cb](https://github.com/okou-ai/okou/commit/25308cbed82a46608e0c0706d9b74cd867c3f120))
* sync personal remote devices across web, ios and android ([#61588](https://github.com/okou-ai/okou/issues/61588)) ([ae3fb69](https://github.com/okou-ai/okou/commit/ae3fb69504b780083d6b20b0b43502ddaf4e7ebe))


### Refactoring

* **android:** separate automatic workspace entry decisions from session effects ([#61643](https://github.com/okou-ai/okou/issues/61643)) ([84d626c](https://github.com/okou-ai/okou/commit/84d626c98474d327e7ea99c85afcbaea334feb4b))

## [0.235.1](https://github.com/okou-ai/okou/compare/android-v0.235.0...android-v0.235.1) (2026-12-31)


### Performance Improvements

* **android:** share page transitions and trim composer add sheet focus work ([#61537](https://github.com/okou-ai/okou/issues/61537)) ([554c206](https://github.com/okou-ai/okou/commit/554c206c4857e49cd2e9931158337451d5b1ef87))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.235.0](https://github.com/okou-ai/okou/compare/android-v0.234.1...android-v0.235.0) (2026-12-30)


### Features

* sync personal artifact lists across web, ios and android ([#61505](https://github.com/okou-ai/okou/issues/61505)) ([83eb526](https://github.com/okou-ai/okou/commit/83eb5260fae09f5cf79828e34debcd25bca24fa0))
* unify chat approval requests across clients ([#61503](https://github.com/okou-ai/okou/issues/61503)) ([f296456](https://github.com/okou-ai/okou/commit/f296456cdace080f9b03033093639b647bd74c79))
* use skill commands in agent instructions and clients with new web links ([#61540](https://github.com/okou-ai/okou/issues/61540)) ([304c674](https://github.com/okou-ai/okou/commit/304c674374192f4d1949373a20f61ddf94785276))


### Bug Fixes

* **android:** restore artifact mentions after an offline restart ([#61549](https://github.com/okou-ai/okou/issues/61549)) ([498a567](https://github.com/okou-ai/okou/commit/498a5676abd7c81a5b208c562c23591feaece53c))


### Performance Improvements

* **android:** batch folder permission cleanup when unlinking this phone ([#61569](https://github.com/okou-ai/okou/issues/61569)) ([b05d349](https://github.com/okou-ai/okou/commit/b05d3496ae9767877953865f87983576b93861ed))
* **android:** batch history cursor checks during warming writes ([#61564](https://github.com/okou-ai/okou/issues/61564)) ([05f2e00](https://github.com/okou-ai/okou/commit/05f2e00cc4ba685ff974f6a5109d9a1f01f25550))
* **android:** buffer remote folder and file search responses in segments ([#61566](https://github.com/okou-ai/okou/issues/61566)) ([e20e20a](https://github.com/okou-ai/okou/commit/e20e20a3c5781dc07e82f0a6f780ab953cb3762d))
* **android:** defer settings skeleton shimmer until reveal ([#61568](https://github.com/okou-ai/okou/issues/61568)) ([6f0eb44](https://github.com/okou-ai/okou/commit/6f0eb44d2bf17c2968ea01a19d656899060db44b))
* **android:** read persisted uri permissions once per phone folder refresh ([#61567](https://github.com/okou-ai/okou/issues/61567)) ([6587475](https://github.com/okou-ai/okou/commit/658747526c898144f3409ad1d8d42e2ef980be2e))
* **android:** share in-flight banking status reads across resumed cards ([#61565](https://github.com/okou-ai/okou/issues/61565)) ([75ea081](https://github.com/okou-ai/okou/commit/75ea0818f226ab383dc9e88333594259507a9655))
* **android:** share subscription reads across codex reset cards for one account ([#61573](https://github.com/okou-ai/okou/issues/61573)) ([ff126c8](https://github.com/okou-ai/okou/commit/ff126c85c317dd2cb16f63be39c11d4d45a077d6))
* **android:** stop inbox scans after the last unread candidate ([#61572](https://github.com/okou-ai/okou/issues/61572)) ([823271a](https://github.com/okou-ai/okou/commit/823271a4e5bc9dd57e12fb060a726537cfca3e43))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.234.1](https://github.com/okou-ai/okou/compare/android-v0.234.0...android-v0.234.1) (2026-12-30)


### Performance Improvements

* **android:** reduce workspace menu window and back handling overhead ([#61535](https://github.com/okou-ai/okou/issues/61535)) ([b484801](https://github.com/okou-ai/okou/commit/b484801f5144cbb527279107fd1631c2a0d8b9b0))
* **android:** reuse recent chats when switching search categories ([#61536](https://github.com/okou-ai/okou/issues/61536)) ([81d19cc](https://github.com/okou-ai/okou/commit/81d19ccaa180b5ac0056f3e4ac4e7ed83a99b1fb))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.234.0](https://github.com/okou-ai/okou/compare/android-v0.233.2...android-v0.234.0) (2026-12-30)


### Features

* **app:** save image preview mode in workspace member preferences ([#61510](https://github.com/okou-ai/okou/issues/61510)) ([917753d](https://github.com/okou-ai/okou/commit/917753d828cd5513775680fa40919ec4d49e3e02))

## [0.233.2](https://github.com/okou-ai/okou/compare/android-v0.233.1...android-v0.233.2) (2026-12-30)


### Bug Fixes

* **android:** animate follow-up suggestions with the composer ([#61410](https://github.com/okou-ai/okou/issues/61410)) ([386be7c](https://github.com/okou-ai/okou/commit/386be7c0e4dfc7ea24a69092bcada5f4e3f228cb))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.233.1](https://github.com/okou-ai/okou/compare/android-v0.233.0...android-v0.233.1) (2026-12-30)


### Refactoring

* retire nine fully rolled out feature switches ([#61433](https://github.com/okou-ai/okou/issues/61433)) ([7fbaef3](https://github.com/okou-ai/okou/commit/7fbaef3009b8f13a1f52335e321a19936b413709))


### Performance Improvements

* **android:** reuse event types during history projection ([#61482](https://github.com/okou-ai/okou/issues/61482)) ([1ccc31e](https://github.com/okou-ai/okou/commit/1ccc31e27b23c3de6a2955a8f7983bd3631de175))
* **android:** skip inline decoration for plain reply paragraphs and table cells ([#61491](https://github.com/okou-ai/okou/issues/61491)) ([adccdae](https://github.com/okou-ai/okou/commit/adccdae803a6b99fa330c6efa502129537a39f91))

## [0.233.0](https://github.com/okou-ai/okou/compare/android-v0.232.0...android-v0.233.0) (2026-12-30)


### Features

* **image:** replace qwen image 3 with qwen image 3.5 on fal ([#61445](https://github.com/okou-ai/okou/issues/61445)) ([450bdcc](https://github.com/okou-ai/okou/commit/450bdccfc660841f4a4b2be0884b4c9047a9ef7e))

## [0.232.0](https://github.com/okou-ai/okou/compare/android-v0.231.1...android-v0.232.0) (2026-12-30)


### Features

* **app:** customize keyboard shortcuts by installed desktop platform ([#61462](https://github.com/okou-ai/okou/issues/61462)) ([996c324](https://github.com/okou-ai/okou/commit/996c32476607f306c38cd0ac1267b3c997c6cb7f))
* **app:** gate the client rename from workflows to skills ([#61451](https://github.com/okou-ai/okou/issues/61451)) ([8e36cb0](https://github.com/okou-ai/okou/commit/8e36cb04f6dd1d7f5770033d13fc060f240cae02))


### Bug Fixes

* **android:** keep queued refreshes within the shared read retry budget ([#61391](https://github.com/okou-ai/okou/issues/61391)) ([5753d5c](https://github.com/okou-ai/okou/commit/5753d5c5cf094e7bdde8349e42cfd6bfcaebd31a))
* **android:** keep voice sends responsive and wait for all attachments ([#61467](https://github.com/okou-ai/okou/issues/61467)) ([3f8af8f](https://github.com/okou-ai/okou/commit/3f8af8fd7902471a3e1a8753a2b35195ba21e0c6))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.231.1](https://github.com/okou-ai/okou/compare/android-v0.231.0...android-v0.231.1) (2026-12-30)


### Bug Fixes

* **android:** retry identified workspace startup and harden entry recovery ([#61337](https://github.com/okou-ai/okou/issues/61337)) ([9fdb6dc](https://github.com/okou-ai/okou/commit/9fdb6dcf0fbe12d672ec356ab8388dd3821eb7a9))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.231.0](https://github.com/okou-ai/okou/compare/android-v0.230.4...android-v0.231.0) (2026-12-30)


### Features

* **android:** let voice recordings use the remaining message capacity ([#61393](https://github.com/okou-ai/okou/issues/61393)) ([ca50f6b](https://github.com/okou-ai/okou/commit/ca50f6b76e3d6c052594179cbeeee3683842ccce))
* render subscription sign-in with ghostty and release google ai ([#61400](https://github.com/okou-ai/okou/issues/61400)) ([17c4182](https://github.com/okou-ai/okou/commit/17c41824e801514dede69be069af40104d004720))


### Bug Fixes

* **android:** preserve reply credit retry delays when a chat resumes ([#61406](https://github.com/okou-ai/okou/issues/61406)) ([de35e7c](https://github.com/okou-ai/okou/commit/de35e7cb296f79f89eddb00eeac6082fee511f7a))


### Performance Improvements

* **ci:** stabilize ci runner, cli, and cargo versions to prevent release-please cache busts ([#61414](https://github.com/okou-ai/okou/issues/61414)) ([e057bf0](https://github.com/okou-ai/okou/commit/e057bf05a54975baa505e9a386d0972632b07341))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.230.4](https://github.com/okou-ai/okou/compare/android-v0.230.3...android-v0.230.4) (2026-12-30)


### Bug Fixes

* **android:** clear preselected bank accounts when access ends during editing ([#61389](https://github.com/okou-ai/okou/issues/61389)) ([e4f9c76](https://github.com/okou-ai/okou/commit/e4f9c76222b332bad500efbe707b810dfec39c4d))
* **android:** keep workflow retry deadlines and attempt limits across writes ([#61390](https://github.com/okou-ai/okou/issues/61390)) ([6c87311](https://github.com/okou-ai/okou/commit/6c873117f0e730fb66ad4fb66a3d7299f10a9ded))


### Refactoring

* **android:** move conversation gmail sign-in into connectors ([#61372](https://github.com/okou-ai/okou/issues/61372)) ([92b230c](https://github.com/okou-ai/okou/commit/92b230c62c6e4a705294e1caa8701ea09f628384))
* **android:** share model capability rules across settings and chat ([#61383](https://github.com/okou-ai/okou/issues/61383)) ([73247c8](https://github.com/okou-ai/okou/commit/73247c85464d83295ebc8bc8a7953f9ea2ad97e1))


### Performance Improvements

* **android:** overlap ci setup and index release mappings on demand ([#61369](https://github.com/okou-ai/okou/issues/61369)) ([638846e](https://github.com/okou-ai/okou/commit/638846e5ed68853d34a3d5145a019fd92407413d))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.230.3](https://github.com/okou-ai/okou/compare/android-v0.230.2...android-v0.230.3) (2026-12-30)


### Refactoring

* **android:** move subscription reset cards and quota details into settings ([#61371](https://github.com/okou-ai/okou/issues/61371)) ([e293418](https://github.com/okou-ai/okou/commit/e29341872a5089e19ab6533cb7124f01ed9ffd84))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.230.2](https://github.com/okou-ai/okou/compare/android-v0.230.1...android-v0.230.2) (2026-12-30)


### Bug Fixes

* **android:** show file unavailable for unreadable attachments ([#61335](https://github.com/okou-ai/okou/issues/61335)) ([81891fb](https://github.com/okou-ai/okou/commit/81891fb5f88557f885ee6b524ec4ce56669a56a5))
* explain regional restrictions when linking a codex subscription ([#61340](https://github.com/okou-ai/okou/issues/61340)) ([460ca13](https://github.com/okou-ai/okou/commit/460ca13c2f1818cd9ecee64a7250e463e2715a03))

## [0.230.1](https://github.com/okou-ai/okou/compare/android-v0.230.0...android-v0.230.1) (2026-12-30)


### Bug Fixes

* **android:** keep unavailable related chat peers hidden after cache eviction ([#61308](https://github.com/okou-ai/okou/issues/61308)) ([95e1142](https://github.com/okou-ai/okou/commit/95e1142a805bcbb54263c87f132ce12fda3e1640))
* **android:** preserve retry deadlines and attempt limits for workflow reads ([#61300](https://github.com/okou-ai/okou/issues/61300)) ([a8df49b](https://github.com/okou-ai/okou/commit/a8df49bcd5360871a391891d6136aa1d1831388a))
* **android:** renew token-expired write 401s and verify auth before retiring workspace ([#61315](https://github.com/okou-ai/okou/issues/61315)) ([cf8f688](https://github.com/okou-ai/okou/commit/cf8f68802fb4123b9638aa090fa3fa33250c039c))

## [0.230.0](https://github.com/okou-ai/okou/compare/android-v0.229.4...android-v0.230.0) (2026-12-30)


### Features

* **app:** remember sidebar recents per workspace member ([#61296](https://github.com/okou-ai/okou/issues/61296)) ([32a7a7e](https://github.com/okou-ai/okou/commit/32a7a7e4f2c0703da55fd4221cda83a4c2f2edd7))


### Bug Fixes

* **android:** bound conversation input and gmail attachment status reads ([#61301](https://github.com/okou-ai/okou/issues/61301)) ([e229356](https://github.com/okou-ai/okou/commit/e229356e3b9bac9de1a911dc41efe8b0249d940a))
* **android:** expose range step base for cloud browser ranges without min ([#61317](https://github.com/okou-ai/okou/issues/61317)) ([c4d8741](https://github.com/okou-ai/okou/commit/c4d87414f639c40f51363c60eb02ea0b2084349c))
* **android:** honor chat list and indicator retry-after across visits ([#61241](https://github.com/okou-ai/okou/issues/61241)) ([3b15511](https://github.com/okou-ai/okou/commit/3b15511b1f7120b72585fda3b29a1d94fdb3b9d3))
* **android:** invalidate automation delete confirmation when trigger changes ([#61299](https://github.com/okou-ai/okou/issues/61299)) ([034f690](https://github.com/okou-ai/okou/commit/034f6906633e845c6ba773e423bc0b42ea90a526))
* **android:** negotiate native google consent with server ([#61306](https://github.com/okou-ai/okou/issues/61306)) ([d694cbc](https://github.com/okou-ai/okou/commit/d694cbc59e631b01ef71925c4a3d79c3298402b5))
* **android:** preserve play update failures across windows during verification ([#61232](https://github.com/okou-ai/okou/issues/61232)) ([6acfb42](https://github.com/okou-ai/okou/commit/6acfb42bc58390f6aecb2c503bbfe7aa1dd6d1fe))
* **android:** preserve queued chat resource withdrawals across workspace retirement ([#61312](https://github.com/okou-ai/okou/issues/61312)) ([8f1484f](https://github.com/okou-ai/okou/commit/8f1484f5d7f347a3b16e13964724be9a23b1790a))
* **android:** preserve scroll position when restoring gated settings pages ([#61307](https://github.com/okou-ai/okou/issues/61307)) ([1de425c](https://github.com/okou-ai/okou/commit/1de425c1d0017f6c64cb6cda36f162c0191ae61c))
* **android:** remove withdrawn chats from search results during ime composition ([#61313](https://github.com/okou-ai/okou/issues/61313)) ([1e913b1](https://github.com/okou-ai/okou/commit/1e913b1d932c99776cd7877a3403e8bef1a1befb))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.229.4](https://github.com/okou-ai/okou/compare/android-v0.229.3...android-v0.229.4) (2026-12-30)


### Refactoring

* **android:** move browser and reset link parsing into their features ([#61159](https://github.com/okou-ai/okou/issues/61159)) ([06e222b](https://github.com/okou-ai/okou/commit/06e222bf4f0075f647563fb956a0dc105c077da0))

## [0.229.3](https://github.com/okou-ai/okou/compare/android-v0.229.2...android-v0.229.3) (2026-12-30)


### Bug Fixes

* **android:** keep withdrawn chat origins hidden until related access recovers ([#61233](https://github.com/okou-ai/okou/issues/61233)) ([0526b6f](https://github.com/okou-ai/okou/commit/0526b6f661628cd2edff41cfa003e52b76d612cc))
* **android:** match chromium precision for cloud browser range inputs ([#61231](https://github.com/okou-ai/okou/issues/61231)) ([5c405e8](https://github.com/okou-ai/okou/commit/5c405e84e84f51707eebd5e84dd5d66f11e9eb60))
* **android:** preserve browser card retry budgets across resume and resync ([#61240](https://github.com/okou-ai/okou/issues/61240)) ([6a35804](https://github.com/okou-ai/okou/commit/6a358048f0ff2fd9a7aefba1ad1d3386ba2cd8c2))
* **android:** preserve connector card retry limits across pause and resync ([#61243](https://github.com/okou-ai/okou/issues/61243)) ([d331a14](https://github.com/okou-ai/okou/commit/d331a14897a3b5aeeadc052f375b540141052727))


### Refactoring

* **node:** require endpoint registration for device hosts ([#61197](https://github.com/okou-ai/okou/issues/61197)) ([707a651](https://github.com/okou-ai/okou/commit/707a6511cbe4a1032c5220d7a9fe38b73e7fa6b5))


### Performance Improvements

* **android:** avoid a second full write when caching preview downloads ([#61246](https://github.com/okou-ai/okou/issues/61246)) ([b0b6b2b](https://github.com/okou-ai/okou/commit/b0b6b2b96ab6214f2fdebec44342611a359d47dd))
* **android:** prioritize visible replies when retrying credit usage ([#61242](https://github.com/okou-ai/okou/issues/61242)) ([5d1db03](https://github.com/okou-ai/okou/commit/5d1db0370a5056d9535ca61fa2a4191027aad530))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.229.2](https://github.com/okou-ai/okou/compare/android-v0.229.1...android-v0.229.2) (2026-12-30)


### Bug Fixes

* **android:** preserve composer picker retry limits on resume and resync ([#61244](https://github.com/okou-ai/okou/issues/61244)) ([3386e42](https://github.com/okou-ai/okou/commit/3386e42196fd3d3bf96792a8baf01fd267bf9818))
* **android:** preserve connector retry waits and settle exhausted reads ([#61239](https://github.com/okou-ai/okou/issues/61239)) ([7b15163](https://github.com/okou-ai/okou/commit/7b15163c311233b8ef007dbbe355e4df0703556d))
* **android:** respect chromium step tolerance for cloud browser number inputs ([#61230](https://github.com/okou-ai/okou/issues/61230)) ([ae34881](https://github.com/okou-ai/okou/commit/ae34881db9b0c037c19be445afc72b7ff80f99bb))


### Performance Improvements

* **android:** coalesce workspace resyncs during the initial ably handshake ([#61238](https://github.com/okou-ai/okou/issues/61238)) ([4cbf612](https://github.com/okou-ai/okou/commit/4cbf6126f769c66569a775528a95df5c66818ac8))
* **android:** compose credit usage rows on demand ([#61245](https://github.com/okou-ai/okou/issues/61245)) ([033a4b6](https://github.com/okou-ai/okou/commit/033a4b66760be88047070758a64b1940f93c4033))
* **android:** limit artifact catalog append deduplication to incoming ids ([#61235](https://github.com/okou-ai/okou/issues/61235)) ([d219562](https://github.com/okou-ai/okou/commit/d219562723222a9d38c776ce39520c7bd1c505e8))

## [0.229.1](https://github.com/okou-ai/okou/compare/android-v0.229.0...android-v0.229.1) (2026-12-30)


### Bug Fixes

* **android:** accept zero-padded exponents in cloud browser inputs ([#61227](https://github.com/okou-ai/okou/issues/61227)) ([7532906](https://github.com/okou-ai/okou/commit/753290647423c671548fca5674660be8ce5e6c37))
* **android:** respect presentation template formats in the composer ([#61229](https://github.com/okou-ai/okou/issues/61229)) ([7ae9c7c](https://github.com/okou-ai/okou/commit/7ae9c7c4a208011fa2e25414877abfa82a8fc271))
* **android:** stop queued detail refreshes from restarting exhausted retries ([#61226](https://github.com/okou-ai/okou/issues/61226)) ([d833723](https://github.com/okou-ai/okou/commit/d8337230597888046f8f7d7d016e19b39277abb0))


### Performance Improvements

* **android:** bound chat title matches in the all search preview ([#61228](https://github.com/okou-ai/okou/issues/61228)) ([d09a370](https://github.com/okou-ai/okou/commit/d09a3702732b349772eeb9a81fa8fe2dc955387a))
* **android:** limit chat resources lookups to referenced conversations ([#61236](https://github.com/okou-ai/okou/issues/61236)) ([49d308a](https://github.com/okou-ai/okou/commit/49d308ae1ce30ed4efcb0f585f4787b32ac03ed9))
* **android:** reuse the workspace storage key across draft edits ([#61234](https://github.com/okou-ai/okou/issues/61234)) ([64c3583](https://github.com/okou-ai/okou/commit/64c35835000f90cabb7224ed7faf75cc5a763b30))

## [0.229.0](https://github.com/okou-ai/okou/compare/android-v0.228.3...android-v0.229.0) (2026-12-29)


### Features

* **app:** show paired agent sessions above the home composer ([#60981](https://github.com/okou-ai/okou/issues/60981)) ([00c6802](https://github.com/okou-ai/okou/commit/00c6802eb88d2f0ee6152eb3c98d5777a3e38b1d))
* **connectors:** support google postmaster tools oauth ([#61108](https://github.com/okou-ai/okou/issues/61108)) ([ecee44b](https://github.com/okou-ai/okou/commit/ecee44b242b3786789476350dfb5d0b1f31c8fed))
* **node:** bind device registrations to the live iroh endpoint ([#61164](https://github.com/okou-ai/okou/issues/61164)) ([b697908](https://github.com/okou-ai/okou/commit/b697908e163b89ad35be51c463e8edd7bdd44d17))
* order sidebar recents by latest run end ([#61181](https://github.com/okou-ai/okou/issues/61181)) ([2fdb528](https://github.com/okou-ai/okou/commit/2fdb5286c94423eeba848659ef570202288962a9))


### Bug Fixes

* **android:** block repeat saves when automation creation is uncertain ([#61176](https://github.com/okou-ai/okou/issues/61176)) ([8b24bd9](https://github.com/okou-ai/okou/commit/8b24bd98dc2cf00969d49c74bd05c0900eec0792))
* **android:** clear rejected and revoked options from cards and text ([#61174](https://github.com/okou-ai/okou/issues/61174)) ([05fd585](https://github.com/okou-ai/okou/commit/05fd5855286014aaa968118b9ee4107b83a7edc8))
* **android:** keep uncertain gmail attachment submissions pending across chats ([#61177](https://github.com/okou-ai/okou/issues/61177)) ([3c50ec6](https://github.com/okou-ai/okou/commit/3c50ec6ce845e8c0ac7debbb370052e35159f7bd))
* **android:** keep withdrawn chat resources hidden across cache reopens ([#61122](https://github.com/okou-ai/okou/issues/61122)) ([4781b89](https://github.com/okou-ai/okou/commit/4781b89d884fd5cc49cce700c7386cff2a41c2ba))
* **android:** preserve retry deadlines and attempt limits for settings reads ([#61178](https://github.com/okou-ai/okou/issues/61178)) ([da7e545](https://github.com/okou-ai/okou/commit/da7e545c9a4a3d232a8298fdea6f4b88bce57ace))
* **android:** refresh widget timestamps when the local day or clock settings change ([#61062](https://github.com/okou-ai/okou/issues/61062)) ([bdbe99e](https://github.com/okou-ai/okou/commit/bdbe99ecf7687c580ca5ef6fc6e17bcdc87d89d0))


### CI

* **android:** validate the gradle wrapper once per verification run ([#61142](https://github.com/okou-ai/okou/issues/61142)) ([4b2f845](https://github.com/okou-ai/okou/commit/4b2f845bd248f22a99491232156767ecd8a60623))


### Refactoring

* **android:** derive workspace conversation and composer targets consistently ([#61162](https://github.com/okou-ai/okou/issues/61162)) ([2b39380](https://github.com/okou-ai/okou/commit/2b393805001f43e5a4af8937d61bf9e3a47238c6))
* **android:** keep workflow draft handoffs in the workspace ([#61156](https://github.com/okou-ai/okou/issues/61156)) ([7fc6233](https://github.com/okou-ai/okou/commit/7fc6233103ab7d1b018488538a0ed1aa851dfcb3))
* **android:** move gmail trigger review and confirmation rules into workflows ([#61160](https://github.com/okou-ai/okou/issues/61160)) ([c5023a6](https://github.com/okou-ai/okou/commit/c5023a6d9c0041efc278158b1383f257f7c4e041))
* **android:** move settings overview and page composition into the settings feature ([#61161](https://github.com/okou-ai/okou/issues/61161)) ([1faffa7](https://github.com/okou-ai/okou/commit/1faffa7fbabd8c055acbb64b1991f9b065bdcae8))
* **android:** require service policies for computer card approvals ([#61112](https://github.com/okou-ai/okou/issues/61112)) ([940b2e1](https://github.com/okou-ai/okou/commit/940b2e1c8d550a0e52029a0907ca0ab34b75227b))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.228.3](https://github.com/okou-ai/okou/compare/android-v0.228.2...android-v0.228.3) (2026-12-29)


### Bug Fixes

* **android:** cap queued computer card and connector permission retries ([#60975](https://github.com/okou-ai/okou/issues/60975)) ([459197e](https://github.com/okou-ai/okou/commit/459197eaa5df156c58b0b7eb7982faad5f5b6839))
* **android:** keep automation enable confirmation when reminder dismissal fails ([#61074](https://github.com/okou-ai/okou/issues/61074)) ([1a3b1db](https://github.com/okou-ai/okou/commit/1a3b1db01b9dd564dd4fa4b7b7a125de97530a80))
* **android:** resolve debug access when restoring feature switches ([#60998](https://github.com/okou-ai/okou/issues/60998)) ([102ad65](https://github.com/okou-ai/okou/commit/102ad65d7668ec23e446f7cf687aec9324ce2441))
* **android:** retire project creation receipts after a confirmed deletion ([#61065](https://github.com/okou-ai/okou/issues/61065)) ([f5b79f7](https://github.com/okou-ai/okou/commit/f5b79f776cc71f0108749db8c0dc3ca4f1a69625))
* **android:** show loading feedback while restoring gated settings pages ([#61105](https://github.com/okou-ai/okou/issues/61105)) ([f57974f](https://github.com/okou-ai/okou/commit/f57974fe85b400f5ecd34493bd6b129387f73dd5))
* **android:** stop late artifact resyncs from restarting rate-limited reads ([#61071](https://github.com/okou-ai/okou/issues/61071)) ([74c18c2](https://github.com/okou-ai/okou/commit/74c18c2fa56537be25a8beed0f8ada0a968391ec))
* **android:** wait for the latest gmail mailbox check before approving triggers ([#61075](https://github.com/okou-ai/okou/issues/61075)) ([6bb3e7b](https://github.com/okou-ai/okou/commit/6bb3e7b98fbe7a6164b78b329ef46c3afb3f6b68))
* **app:** reflect codex quota resets and available subscription actions in models ([#61118](https://github.com/okou-ai/okou/issues/61118)) ([85ab10f](https://github.com/okou-ai/okou/commit/85ab10fbcf2869a4829e8174d19d185dd698d4aa))
* **mobile:** show use at the end of expanded follow-up suggestions ([#61081](https://github.com/okou-ai/okou/issues/61081)) ([442c0ab](https://github.com/okou-ai/okou/commit/442c0ab460ea6ff86b66cd44c70b1c0abead4956))


### Refactoring

* **android:** centralize shared artifact resources and catalog access loss ([#61069](https://github.com/okou-ai/okou/issues/61069)) ([2e3e052](https://github.com/okou-ai/okou/commit/2e3e052ae84522f1d56306622a3beb0cf1743905))
* **android:** extract shared conversation action cards ([#61072](https://github.com/okou-ai/okou/issues/61072)) ([0cf4cbc](https://github.com/okou-ai/okou/commit/0cf4cbc442d96a88c96f22bea79fa9c3db79f807))
* **api:** retire project-scoped artifact lookups after the ios upgrade ([#61033](https://github.com/okou-ai/okou/issues/61033)) ([dcc3cfe](https://github.com/okou-ai/okou/commit/dcc3cfe3594a3ddaf40fdebeeaf7b2c98ac15fd7))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.228.2](https://github.com/okou-ai/okou/compare/android-v0.228.1...android-v0.228.2) (2026-12-29)


### Bug Fixes

* **android:** keep queued for you refreshes within the read retry budget ([#61058](https://github.com/okou-ai/okou/issues/61058)) ([81ac428](https://github.com/okou-ai/okou/commit/81ac4286359631448a8a53b3fbe963d8fa45e7a7))
* **android:** keep queued personal instructions refreshes within the retry budget ([#61078](https://github.com/okou-ai/okou/issues/61078)) ([f77a763](https://github.com/okou-ai/okou/commit/f77a7636b19dc80d394df5f63bab085445de0bc2))
* **android:** keep slow storage providers from blocking folder revocation ([#61084](https://github.com/okou-ai/okou/issues/61084)) ([cbe0638](https://github.com/okou-ai/okou/commit/cbe0638833b86f472d31e0aaf47a44a6565fda9c))
* **android:** preserve gmail card retry deadlines across pauses ([#61082](https://github.com/okou-ai/okou/issues/61082)) ([3879c1c](https://github.com/okou-ai/okou/commit/3879c1cec16b37e2de0120b937ae11f713f11ee9))
* **android:** preserve scheduled built-in tools retries across pauses ([#61077](https://github.com/okou-ai/okou/issues/61077)) ([36e3867](https://github.com/okou-ai/okou/commit/36e3867fd7a11985d2a774b077cde20921d342d4))
* **android:** refresh computer approval choices after a policy rejection ([#61059](https://github.com/okou-ai/okou/issues/61059)) ([47c0c20](https://github.com/okou-ai/okou/commit/47c0c20b3f066addf978fcd2aa928718bac702a3))
* **android:** require active projects for grouped chats on the home screen ([#61068](https://github.com/okou-ai/okou/issues/61068)) ([7282e59](https://github.com/okou-ai/okou/commit/7282e59cce65ed3f5abe129a2ecfe207c7575d13))
* open uploaded artifacts in google drive from the download menu ([#61061](https://github.com/okou-ai/okou/issues/61061)) ([b3de2c1](https://github.com/okou-ai/okou/commit/b3de2c1c192bdaa38bdc59ced7f39505cce81c52))


### Refactoring

* **android:** move assistant recovery account and quota decisions into settings ([#61073](https://github.com/okou-ai/okou/issues/61073)) ([00b41ed](https://github.com/okou-ai/okou/commit/00b41eda0e2bb6266ac33aa80b09fd3297d36bf7))
* **android:** narrow workspace rendering snapshots by pane ([#61076](https://github.com/okou-ai/okou/issues/61076)) ([604be4b](https://github.com/okou-ai/okou/commit/604be4b740dc9076467be8782c7a249c52d0fa79))
* **android:** parse approval links in the remote devices feature ([#61066](https://github.com/okou-ai/okou/issues/61066)) ([5a11d4c](https://github.com/okou-ai/okou/commit/5a11d4c8653d2dd41cd8eb76e668e272398a34d4))


### Performance Improvements

* **android:** reduce allocations when reading custom connector icons ([#61050](https://github.com/okou-ai/okou/issues/61050)) ([e1f7b9d](https://github.com/okou-ai/okou/commit/e1f7b9de9320a047d5a20e461a487529fce7bf8e))
* **android:** reuse localized number formats on the model usage page ([#61063](https://github.com/okou-ai/okou/issues/61063)) ([844c6da](https://github.com/okou-ai/okou/commit/844c6da363c09c1036e82706d55b20093a6475bc))
* **android:** reuse message lookups within a conversation find visit ([#61067](https://github.com/okou-ai/okou/issues/61067)) ([831349f](https://github.com/okou-ai/okou/commit/831349fdebe76f78747fdfa031afe1f39a6d4337))
* **android:** skip project move checks when composing inbox rows ([#61060](https://github.com/okou-ai/okou/issues/61060)) ([1f2d2ec](https://github.com/okou-ai/okou/commit/1f2d2ec4897746064ef2d2d460e8dbf4edbdab54))

## [0.228.1](https://github.com/okou-ai/okou/compare/android-v0.228.0...android-v0.228.1) (2026-12-29)


### Bug Fixes

* align connector authorization and permission reviews across clients ([#60909](https://github.com/okou-ai/okou/issues/60909)) ([b6abcf7](https://github.com/okou-ai/okou/commit/b6abcf7da3239482d52b58840d1fc6b561c26e36)) [#60754](https://github.com/okou-ai/okou/issues/60754)

## [0.228.0](https://github.com/okou-ai/okou/compare/android-v0.227.7...android-v0.228.0) (2026-12-29)


### Features

* remove remote device and workspace member caps ([#60969](https://github.com/okou-ai/okou/issues/60969)) ([9d64d60](https://github.com/okou-ai/okou/commit/9d64d600f022debed7a1abd5cd7713f43419b0bb))
* show for you reflections as open letters on web and mobile ([#60936](https://github.com/okou-ai/okou/issues/60936)) ([697568e](https://github.com/okou-ai/okou/commit/697568e1ff0c9b251e5202dd10d7d677d663c173))


### Refactoring

* **android:** consume selected workspace models directly in compose ([#60972](https://github.com/okou-ai/okou/issues/60972)) ([7897d1f](https://github.com/okou-ai/okou/commit/7897d1f443585531588ad4dd551074718d6ad5e6))
* **android:** extract workspace preparation and metadata retry ([#60974](https://github.com/okou-ai/okou/issues/60974)) ([f7dc565](https://github.com/okou-ai/okou/commit/f7dc5652f93a3170571ebb6b942c08366f0dc81d))
* **android:** move page availability and return focus decisions into settings ([#60973](https://github.com/okou-ai/okou/issues/60973)) ([bd58ad8](https://github.com/okou-ai/okou/commit/bd58ad852d1ada6ce76c8eca609a2c653e3e1a68))

## [0.227.7](https://github.com/okou-ai/okou/compare/android-v0.227.6...android-v0.227.7) (2026-12-29)


### Bug Fixes

* **android:** recheck computer card permissions and duration before approval ([#60790](https://github.com/okou-ai/okou/issues/60790)) ([55e82fa](https://github.com/okou-ai/okou/commit/55e82faec36d3db2b5795a6fbe59f618b33a35a4))


### Refactoring

* **android:** share draft and message voice playback in core media ([#60785](https://github.com/okou-ai/okou/issues/60785)) ([aa57c4c](https://github.com/okou-ai/okou/commit/aa57c4c55576e855732b9c5091bd3390709dccd4))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.227.6](https://github.com/okou-ai/okou/compare/android-v0.227.5...android-v0.227.6) (2026-12-29)

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.227.5](https://github.com/okou-ai/okou/compare/android-v0.227.4...android-v0.227.5) (2026-12-29)

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.227.4](https://github.com/okou-ai/okou/compare/android-v0.227.3...android-v0.227.4) (2026-12-29)


### Bug Fixes

* **android:** place the reply overflow menu after credit usage ([#60795](https://github.com/okou-ai/okou/issues/60795)) ([dc82498](https://github.com/okou-ai/okou/commit/dc82498287ffc2fcf0c25f146bb10c44f42ab302))
* separate drive mcp file actions from member oauth ([#60689](https://github.com/okou-ai/okou/issues/60689)) ([bbdab9f](https://github.com/okou-ai/okou/commit/bbdab9f5b30ebc12748d33c4359167f9c7735d2a))

## [0.227.3](https://github.com/okou-ai/okou/compare/android-v0.227.2...android-v0.227.3) (2026-12-29)


### Bug Fixes

* **android:** reject stale artifact link saves after draft or access changes ([#60789](https://github.com/okou-ai/okou/issues/60789)) ([c648e79](https://github.com/okou-ai/okou/commit/c648e792184a33b2946807344d7c28a5ce64ff82))
* **android:** reject stale project confirmations after editor or folder changes ([#60791](https://github.com/okou-ai/okou/issues/60791)) ([b4215d3](https://github.com/okou-ai/okou/commit/b4215d308ab3e0323f10173272876ae4ff4c0cd4))
* keep the privacy screen active during remote desktop handoff ([#60541](https://github.com/okou-ai/okou/issues/60541)) ([c57cca3](https://github.com/okou-ai/okou/commit/c57cca3188b6d281d6c75a80a2efc3ca3f2daa03))


### Documentation

* **mobile:** split core chat design chapters and consolidate shared rules ([#60718](https://github.com/okou-ai/okou/issues/60718)) ([13482b8](https://github.com/okou-ai/okou/commit/13482b81a5961bcdb7f01c083dd952dc91e2b23b))


### Refactoring

* **android:** coordinate manual and automatic chat read writes ([#60786](https://github.com/okou-ai/okou/issues/60786)) ([6cc0a5f](https://github.com/okou-ai/okou/commit/6cc0a5f65b9d7d3198fd1621af37f644132689f1))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.227.2](https://github.com/okou-ai/okou/compare/android-v0.227.1...android-v0.227.2) (2026-12-29)


### Bug Fixes

* **android:** bind chat sharing to the reviewed messages and audience ([#60787](https://github.com/okou-ai/okou/issues/60787)) ([1be4e38](https://github.com/okou-ai/okou/commit/1be4e387ee997c74cecaf32ea3570f75d07c29bf))
* **android:** preserve catalog retry deadlines after local permission resets ([#60792](https://github.com/okou-ai/okou/issues/60792)) ([f16e91d](https://github.com/okou-ai/okou/commit/f16e91d9912843f188e4fc9eb252285458d77b7e))
* **android:** preserve chat rule retry timing when a workflow run changes its target ([#60788](https://github.com/okou-ai/okou/issues/60788)) ([0e956e6](https://github.com/okou-ai/okou/commit/0e956e634f6ceed221f85512385225fb2ff48e35))
* **android:** preserve computer read deadlines and retry budgets across resume and resync ([#60745](https://github.com/okou-ai/okou/issues/60745)) ([61af209](https://github.com/okou-ai/okou/commit/61af2091eb3d28c50489c8b9547740dabb4f942c))
* **android:** preserve permission and model account retry deadlines after writes ([#60749](https://github.com/okou-ai/okou/issues/60749)) ([c7f003f](https://github.com/okou-ai/okou/commit/c7f003fec4805ebdfcea48c3679933349d7a8fea))
* **android:** preserve realtime retry deadlines across foreground returns ([#60744](https://github.com/okou-ai/okou/issues/60744)) ([60981c2](https://github.com/okou-ai/okou/commit/60981c20f895b55d64436bccf070dab1193f731e))
* **android:** recheck computer actions after reverification and before retries ([#60747](https://github.com/okou-ai/okou/issues/60747)) ([4aca551](https://github.com/okou-ai/okou/commit/4aca5517f465b6ff53d2daec4c54099e7a383e17))
* **android:** reject stale rename actions after edits or editor replacement ([#60746](https://github.com/okou-ai/okou/issues/60746)) ([64b8fba](https://github.com/okou-ai/okou/commit/64b8fba75ac530383e31e0bd0da0fd52cc65d4c9)) [#60737](https://github.com/okou-ai/okou/issues/60737)
* **android:** retry connector account renames only after proven non-execution ([#60748](https://github.com/okou-ai/okou/issues/60748)) ([a708f6a](https://github.com/okou-ai/okou/commit/a708f6a260cc5ac47246fe4351c917a792a5d388))


### Refactoring

* **android:** centralize settings page hierarchy and back navigation ([#60782](https://github.com/okou-ai/okou/issues/60782)) ([4afac52](https://github.com/okou-ai/okou/commit/4afac5227614f02f88bf13e69130e4fcb368640e))
* **android:** move codex reset card state and tests into settings ([#60783](https://github.com/okou-ai/okou/issues/60783)) ([d54be8f](https://github.com/okou-ai/okou/commit/d54be8fc42acb35e668c82d7773c0af77653d01b))
* **android:** select workspace models by startup stage ([#60784](https://github.com/okou-ai/okou/issues/60784)) ([d3cab28](https://github.com/okou-ai/okou/commit/d3cab28642678f65af5f836292c61ae8d4e0bb56))

## [0.227.1](https://github.com/okou-ai/okou/compare/android-v0.227.0...android-v0.227.1) (2026-12-28)


### Refactoring

* **android:** isolate unread, workflow and reading position cache files ([#60730](https://github.com/okou-ai/okou/issues/60730)) ([6cb03df](https://github.com/okou-ai/okou/commit/6cb03dff26993d4ece58f5a3924b3d2cf705edc4))
* **android:** isolate workspace conversation opening and linked returns ([#60731](https://github.com/okou-ai/okou/issues/60731)) ([12864c6](https://github.com/okou-ai/okou/commit/12864c6b68025655b5ae84ba31cc2483d2ac1a3f))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.227.0](https://github.com/okou-ai/okou/compare/android-v0.226.2...android-v0.227.0) (2026-12-28)


### Features

* **android:** control mac privacy screens and change quality without reconnecting ([#60675](https://github.com/okou-ai/okou/issues/60675)) ([474fd42](https://github.com/okou-ai/okou/commit/474fd42d88f654c5dc2f1b63f73ddd9561e528c9))
* connect mcp agents to approved devices and connector apis ([#60711](https://github.com/okou-ai/okou/issues/60711)) ([1db3620](https://github.com/okou-ai/okou/commit/1db3620bb67fb2f8c3689cdef587913e809c7d80))


### Bug Fixes

* **android:** match api whitespace and unicode limits for computer and account names ([#60701](https://github.com/okou-ai/okou/issues/60701)) ([a3e25ee](https://github.com/okou-ai/okou/commit/a3e25ee1855314f2b837041baa5fccf08eaa2562))
* **android:** match the mouse text selection menu to the active theme ([#60643](https://github.com/okou-ai/okou/issues/60643)) ([011dd81](https://github.com/okou-ai/okou/commit/011dd81d79290fbdf51f946e5549c79369c5c298))
* **android:** pause automatic message delivery retries in the background ([#60619](https://github.com/okou-ai/okou/issues/60619)) ([b275f93](https://github.com/okou-ai/okou/commit/b275f93fc7cbc9510a385d2280d37ea3933e2813))
* **android:** preserve computer directory retry timing after writes ([#60699](https://github.com/okou-ai/okou/issues/60699)) ([e788323](https://github.com/okou-ai/okou/commit/e788323d992fcff8256d08c4b45290bb03e98395))
* **android:** recover sharing member reads while the panel is open ([#60704](https://github.com/okou-ai/okou/issues/60704)) ([0eb31e5](https://github.com/okou-ai/okou/commit/0eb31e52bdaacffca3844b31faacfb3486eab6ad))
* **app:** keep optional client work from blocking uploads and chat actions ([#60715](https://github.com/okou-ai/okou/issues/60715)) ([7aca701](https://github.com/okou-ai/okou/commit/7aca70109cbb61012592d2d7ade2e8f866706d87))
* **mobile:** align sharing and banking, retire shell cards and clarify gmail errors ([#60700](https://github.com/okou-ai/okou/issues/60700)) ([8c9b9c5](https://github.com/okou-ai/okou/commit/8c9b9c5ad4ea85758cc461d819cd4ccff9dfafbe))


### Refactoring

* **android:** separate artifact catalog mapping from chat cache storage ([#60696](https://github.com/okou-ai/okou/issues/60696)) ([066d353](https://github.com/okou-ai/okou/commit/066d353135f3e7ae3a3daeb6d6709a0f18d0c136))
* **android:** unify workspace search and directory detail navigation ([#60697](https://github.com/okou-ai/okou/issues/60697)) ([68e685b](https://github.com/okou-ai/okou/commit/68e685b94d8766d20df3cbfd35a51373009dd17a))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.226.2](https://github.com/okou-ai/okou/compare/android-v0.226.1...android-v0.226.2) (2026-12-28)


### Bug Fixes

* **android:** reject incomplete folder name checks during listing ([#60649](https://github.com/okou-ai/okou/issues/60649)) ([ff01373](https://github.com/okou-ai/okou/commit/ff01373a294a2e279483f9db35852042b71b1276))
* **mobile:** keep mixed gallery photos and video posters aligned ([#60656](https://github.com/okou-ai/okou/issues/60656)) ([bbd3a01](https://github.com/okou-ai/okou/commit/bbd3a012e4b4db944efc4d575109cdf9726f27ba))

## [0.226.1](https://github.com/okou-ai/okou/compare/android-v0.226.0...android-v0.226.1) (2026-12-28)


### Bug Fixes

* **android:** recover release smoke logcat after an adb disconnect ([#60563](https://github.com/okou-ai/okou/issues/60563)) ([5741a81](https://github.com/okou-ai/okou/commit/5741a81bb8da5aa708d1827f2944405bf9999f22))
* **android:** require a current impact check before disconnecting a connector account ([#60620](https://github.com/okou-ai/okou/issues/60620)) ([73c8566](https://github.com/okou-ai/okou/commit/73c856614dcca2f3d583612a84b532fa389cd5ff))


### Refactoring

* **android:** derive workspace search results outside compose ([#60603](https://github.com/okou-ai/okou/issues/60603)) ([12289d6](https://github.com/okou-ai/okou/commit/12289d60d643d9d57a2b2a21f6ed1f91bd690ce6))
* **android:** move workspace message search into conversation ([#60595](https://github.com/okou-ai/okou/issues/60595)) ([519e128](https://github.com/okou-ai/okou/commit/519e128bf65120bf5b03a188fbf1369a10b9b807))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.226.0](https://github.com/okou-ai/okou/compare/android-v0.225.1...android-v0.226.0) (2026-12-28)


### Features

* **connectors:** isolate drive and slides rollouts and unify gmail access ([#60518](https://github.com/okou-ai/okou/issues/60518)) ([72c9d23](https://github.com/okou-ai/okou/commit/72c9d23481fb71cbb3b9308486483fea1ba70080))


### Bug Fixes

* **android:** preserve queued chat effort across model switches ([#60387](https://github.com/okou-ai/okou/issues/60387)) ([166aa7a](https://github.com/okou-ai/okou/commit/166aa7a673332161490a8ddc647207c168e13d8a))
* **api-contracts:** count unicode code points in kotlin query validation ([#60622](https://github.com/okou-ai/okou/issues/60622)) ([7b500c5](https://github.com/okou-ai/okou/commit/7b500c567f390f8e314d7c569e46c05d10a41d64))


### Refactoring

* **android:** prepare the startup chat list in the workspace ([#60594](https://github.com/okou-ai/okou/issues/60594)) ([02e0b1d](https://github.com/okou-ai/okou/commit/02e0b1d7d2a2bbc78469702df4814f94e80cecc7))

## [0.225.1](https://github.com/okou-ai/okou/compare/android-v0.225.0...android-v0.225.1) (2026-12-28)


### Bug Fixes

* **chat:** restart attachment uploads on the last transfer attempt ([#60531](https://github.com/okou-ai/okou/issues/60531)) ([eb5e753](https://github.com/okou-ai/okou/commit/eb5e7537d7f121fb1ff7d5b85db4b487c24b6ee2)) [#60445](https://github.com/okou-ai/okou/issues/60445)


### Refactoring

* remove markdown html preview feature switch ([#60592](https://github.com/okou-ai/okou/issues/60592)) ([bd29e06](https://github.com/okou-ai/okou/commit/bd29e06a95a07e232beb11d91da97ab305778fa1))


### Performance Improvements

* **okou-node:** reuse android directory snapshots across pages ([#60538](https://github.com/okou-ai/okou/issues/60538)) ([ddc944b](https://github.com/okou-ai/okou/commit/ddc944bdbf37650533a0cb8be321ca039b771402))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.225.0](https://github.com/okou-ai/okou/compare/android-v0.224.3...android-v0.225.0) (2026-12-28)


### Features

* **presentation:** lock html-only built-in templates to web slides and verify pptx conversion ([#60543](https://github.com/okou-ai/okou/issues/60543)) ([b6b923f](https://github.com/okou-ai/okou/commit/b6b923fadb97823c87702dc8d25ea59cbcb4f0eb))

## [0.224.3](https://github.com/okou-ai/okou/compare/android-v0.224.2...android-v0.224.3) (2026-12-28)

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.224.2](https://github.com/okou-ai/okou/compare/android-v0.224.1...android-v0.224.2) (2026-12-28)


### Bug Fixes

* **android:** honor history retry delays across visits and queued updates ([#60389](https://github.com/okou-ai/okou/issues/60389)) ([915ef79](https://github.com/okou-ai/okou/commit/915ef795d96ff2056c9ebdc8d7bda10477063679))
* **android:** retire acknowledged chat edits after snapshot compaction ([#60385](https://github.com/okou-ai/okou/issues/60385)) ([fe8f0f9](https://github.com/okou-ai/okou/commit/fe8f0f9f45e1d6ccd89fe921e0965accee148873))

## [0.224.1](https://github.com/okou-ai/okou/compare/android-v0.224.0...android-v0.224.1) (2026-12-28)


### Bug Fixes

* **android:** recheck conflicting mail batch summaries after viewing a draft ([#60310](https://github.com/okou-ai/okou/issues/60310)) ([0e438e7](https://github.com/okou-ai/okou/commit/0e438e7d1a56ac5b43940d65203eb319f10cbfa8))


### Performance Improvements

* **android:** share api 32 clipboard setup across jvm tests ([#60472](https://github.com/okou-ai/okou/issues/60472)) ([d3688ff](https://github.com/okou-ai/okou/commit/d3688ff1e4186d90a54af3db139716775529d5d1))

## [0.224.0](https://github.com/okou-ai/okou/compare/android-v0.223.1...android-v0.224.0) (2026-12-28)


### Features

* **node:** add portable file management to the v3 file service ([#60242](https://github.com/okou-ai/okou/issues/60242)) ([9f5f2b5](https://github.com/okou-ai/okou/commit/9f5f2b5954348e60e5d5e21087928d9ecd1d6095))


### Bug Fixes

* **android:** keep newer connector accounts when a directory response arrives late ([#60388](https://github.com/okou-ai/okou/issues/60388)) ([af6c3b0](https://github.com/okou-ai/okou/commit/af6c3b06615f48b807571da63fb62d71b19b1e2c))
* **android:** keep text colors stable during selection ([#60392](https://github.com/okou-ai/okou/issues/60392)) ([04d2c52](https://github.com/okou-ai/okou/commit/04d2c52385046ef345fd4997d3551b7946c37066))
* **android:** refresh workflow connections without resetting retry delays ([#60379](https://github.com/okou-ai/okou/issues/60379)) ([3d4b849](https://github.com/okou-ai/okou/commit/3d4b849d2add63179c7020e11de5093707f7e742))
* **android:** revoke stale web sessions and stop push work on required updates ([#60341](https://github.com/okou-ai/okou/issues/60341)) ([207a46f](https://github.com/okou-ai/okou/commit/207a46f77f0658360b6d3ac01c08a65cc7d7eea5))


### Performance Improvements

* **android:** allocate voice recording buffers one second at a time ([#60380](https://github.com/okou-ai/okou/issues/60380)) ([fa600e0](https://github.com/okou-ai/okou/commit/fa600e02df393f8d3be1d7a55b567d1560037da2))
* **android:** count bounded sqlite overview rows in a single step ([#60381](https://github.com/okou-ai/okou/issues/60381)) ([8f8a386](https://github.com/okou-ai/okou/commit/8f8a38608f33b8342b56ac8da871ea9a006074ca))
* **android:** index tab expansion once for document source jumps ([#60382](https://github.com/okou-ai/okou/issues/60382)) ([685b981](https://github.com/okou-ai/okou/commit/685b981dec14603a6a16e0a9b42d5c356b02db0a))
* **android:** reuse parsed prefixes and oauth scopes in the connector editor ([#60393](https://github.com/okou-ai/okou/issues/60393)) ([7a69022](https://github.com/okou-ai/okou/commit/7a690225bda89333ac32ca84101cbd423aa215de))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.223.1](https://github.com/okou-ai/okou/compare/android-v0.223.0...android-v0.223.1) (2026-12-28)


### Bug Fixes

* **android:** count project names in unicode code points ([#60378](https://github.com/okou-ai/okou/issues/60378)) ([e73ba28](https://github.com/okou-ai/okou/commit/e73ba28f4e677faf2bdd119b3a6149d74de10404))
* **android:** invalidate stale custom connector account reads after authorization ([#60386](https://github.com/okou-ai/okou/issues/60386)) ([0809a26](https://github.com/okou-ai/okou/commit/0809a26f28667e84edba80cace764588b3e7a8e4))
* **android:** wrap stop banner actions when the labels do not fit ([#60374](https://github.com/okou-ai/okou/issues/60374)) ([84e3c2f](https://github.com/okou-ai/okou/commit/84e3c2f95b4fefee9cd9449678b0cf132548be51))


### Performance Improvements

* **android:** cut repeated compose test steps and rebalance jvm shards ([#60377](https://github.com/okou-ai/okou/issues/60377)) ([740b1c1](https://github.com/okou-ai/okou/commit/740b1c1dc7ee447f89e1a10b3ab6d253df0534d2))
* **android:** reuse phone file buffers after short reads ([#60376](https://github.com/okou-ai/okou/issues/60376)) ([bfe289f](https://github.com/okou-ai/okou/commit/bfe289f48168ee7000f6fe535e7b9f8c47b721ca))

## [0.223.0](https://github.com/okou-ai/okou/compare/android-v0.222.0...android-v0.223.0) (2026-12-28)


### Features

* **android:** use workspace accents for material controls and text actions ([#60321](https://github.com/okou-ai/okou/issues/60321)) ([0f625aa](https://github.com/okou-ai/okou/commit/0f625aac814178e38704191011f1b8d33c8122bd))
* open local coding agents from the device panel ([#60333](https://github.com/okou-ai/okou/issues/60333)) ([8e37dba](https://github.com/okou-ai/okou/commit/8e37dba992b3cd4fcf68e9ee0478399b7d7dc1f5))


### Bug Fixes

* **android:** align loading skeletons with their content layouts ([#60292](https://github.com/okou-ai/okou/issues/60292)) ([020f4ec](https://github.com/okou-ai/okou/commit/020f4ecb0d66330bc21fb6d2f3e2d2061993cd76))
* **android:** match the native text selection toolbar to app appearance ([#60342](https://github.com/okou-ai/okou/issues/60342)) ([17074c7](https://github.com/okou-ai/okou/commit/17074c78ec17b702b0f3773e4a527d3adfd72351))
* **android:** reuse workspace activation across replacement chat requests ([#60318](https://github.com/okou-ai/okou/issues/60318)) ([a38ef2d](https://github.com/okou-ai/okou/commit/a38ef2ddd4de262bbf01b2e51f33992da283f8ce))


### CI

* **android:** raise the r2 gradle cache entry limit to 192 mib ([#60348](https://github.com/okou-ai/okou/issues/60348)) ([37bf798](https://github.com/okou-ai/okou/commit/37bf798c172a4908ab26977ec07b343bf467d343))


### Refactoring

* **android:** move history and run requests into the conversation service ([#60368](https://github.com/okou-ai/okou/issues/60368)) ([e66408b](https://github.com/okou-ai/okou/commit/e66408bcc50775e5234fc2564f0b6ca9f28bb094))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.222.0](https://github.com/okou-ai/okou/compare/android-v0.221.0...android-v0.222.0) (2026-12-27)


### Features

* **chat:** upload compressed voice messages while recording ([#60277](https://github.com/okou-ai/okou/issues/60277)) ([00a714c](https://github.com/okou-ai/okou/commit/00a714c487b0d290b92b5b7e359d322972c73905))
* **mobile:** choose a computer folder when creating a project ([#60155](https://github.com/okou-ai/okou/issues/60155)) ([4dae77f](https://github.com/okou-ai/okou/commit/4dae77f33d5c228d8b1636914ae4d0d8cf86725b))


### Bug Fixes

* **android:** block first send after losing access to the saved computer ([#60309](https://github.com/okou-ai/okou/issues/60309)) ([d6a4161](https://github.com/okou-ai/okou/commit/d6a4161505a984eb0b3f4a4d53da0a623a86f35d))
* **android:** block stale banking revocations during grant verification ([#60313](https://github.com/okou-ai/okou/issues/60313)) ([ed46c87](https://github.com/okou-ai/okou/commit/ed46c87c29f21a24452217ead954f800f9d75961))
* **android:** check the displayed run from the unconfirmed stop banner ([#60314](https://github.com/okou-ai/okou/issues/60314)) ([437d426](https://github.com/okou-ai/okou/commit/437d426cc2123afaa3694862adec9afbbb9fe644))
* **android:** coalesce gmail card and artifact refreshes across retries ([#60258](https://github.com/okou-ai/okou/issues/60258)) ([5477336](https://github.com/okou-ai/okou/commit/54773369de82cc8803601522af3d73a7769e4f8c))
* **android:** fade in replacement cloud browser screenshots ([#60307](https://github.com/okou-ai/okou/issues/60307)) ([4cd7454](https://github.com/okou-ai/okou/commit/4cd7454fe013ce7ed4150875e555734d61a7257e))
* **android:** harden cold-boot art verification logcat and restore avd snapshot refreshes ([#60323](https://github.com/okou-ai/okou/issues/60323)) ([fc95868](https://github.com/okou-ai/okou/commit/fc958689b2dbbe9454ba79cf353127c78ba6c623))
* **android:** invalidate stale confirmations and restore editing after discard prompts ([#60257](https://github.com/okou-ai/okou/issues/60257)) ([31c7063](https://github.com/okou-ai/okou/commit/31c70635869983c5ead61b769d4f72233f38b70d))
* **android:** preserve concurrent drafts when autosaving after a rejected send ([#60180](https://github.com/okou-ai/okou/issues/60180)) ([8138874](https://github.com/okou-ai/okou/commit/81388746a3b19881a0ed331d34b0ed4c07d4c9eb))
* **android:** preserve confirmed saves when a feed refresh is queued ([#60302](https://github.com/okou-ai/okou/issues/60302)) ([3a73ab4](https://github.com/okou-ai/okou/commit/3a73ab43f4305f53f1b2665970ab51506954db70))
* **android:** preserve the open action for the latest reply fork ([#60301](https://github.com/okou-ai/okou/issues/60301)) ([8db57a8](https://github.com/okou-ai/okou/commit/8db57a8f1dce0821c3d273b6ac8b7c614fcc4bf8))
* **android:** reserve queued mail drafts across individual and batch writes ([#60141](https://github.com/okou-ai/okou/issues/60141)) ([23cb4e0](https://github.com/okou-ai/okou/commit/23cb4e08f93d2b3eb9a42a2f939b133958e7c611))
* **android:** restore modal focus and guard sheet back navigation ([#60255](https://github.com/okou-ai/okou/issues/60255)) ([de4c9f6](https://github.com/okou-ai/okou/commit/de4c9f6e3d219296c1efadc76e442581e36fb347))
* **android:** resume account refreshes after cancelling connector authorization ([#60312](https://github.com/okou-ai/okou/issues/60312)) ([f6fb487](https://github.com/okou-ai/okou/commit/f6fb4875a9eabf6280f289562c8b18bd13d4797b))
* **api:** bind connector oauth completion to the initiating user and client ([#60271](https://github.com/okou-ai/okou/issues/60271)) ([157a17e](https://github.com/okou-ai/okou/commit/157a17ecc628283a3b3c4c354631802300dcb35a))
* **connectors:** finish oauth in the originating browser or app ([#60311](https://github.com/okou-ai/okou/issues/60311)) ([0ad2f66](https://github.com/okou-ai/okou/commit/0ad2f6680222a2503a8936e14724eb17749ba383))


### Refactoring

* **android:** move chat list and project requests into the list feature ([#60316](https://github.com/okou-ai/okou/issues/60316)) ([82e32b0](https://github.com/okou-ai/okou/commit/82e32b047f8e9107004c33f82762218ff73ce75d))
* **android:** move draft and message requests into the composer service ([#60317](https://github.com/okou-ai/okou/issues/60317)) ([ab958f5](https://github.com/okou-ai/okou/commit/ab958f528006a00146dec2be3eec45788b09dfe3))
* **android:** separate cached workspace startup from access verification ([#60239](https://github.com/okou-ai/okou/issues/60239)) ([ca3f4f8](https://github.com/okou-ai/okou/commit/ca3f4f800f7ecf459651d8147c4f04a682f4c29a))
* **platform:** keep api clients out of query state ([#60216](https://github.com/okou-ai/okou/issues/60216)) ([eb82d92](https://github.com/okou-ai/okou/commit/eb82d92ec14c0226780586176cea88afbf57fd10))


### Performance Improvements

* **android:** cut redundant test navigation, api 32 startup and activity recreation ([#60331](https://github.com/okou-ai/okou/issues/60331)) ([1ff9bb8](https://github.com/okou-ai/okou/commit/1ff9bb8dfc1573c2fec27804dc7340495193bce0))
* **android:** fill bounded text preview buffers directly ([#60304](https://github.com/okou-ai/okou/issues/60304)) ([cbcd27c](https://github.com/okou-ai/okou/commit/cbcd27c3446d56d73e849decbab328cf0084bfc5))
* **android:** group adjacent unified diff backgrounds ([#60308](https://github.com/okou-ai/okou/issues/60308)) ([6b0a1a7](https://github.com/okou-ai/okou/commit/6b0a1a7483769b3841ddb4a5a133091f86e566b3))
* **android:** read only the fields needed for cached history pages ([#60300](https://github.com/okou-ai/okou/issues/60300)) ([db1a559](https://github.com/okou-ai/okou/commit/db1a559e8ee74d736ff6eb02bc904b2a40979d18))
* **android:** reduce repeated test setup and restore emulator snapshot refresh ([#60322](https://github.com/okou-ai/okou/issues/60322)) ([7d58333](https://github.com/okou-ai/okou/commit/7d58333b24c0c7beb6bfd9eca9d359cbde9c027a))
* **android:** reuse chat rows when a send preserves recency order ([#60305](https://github.com/okou-ai/okou/issues/60305)) ([55c69d0](https://github.com/okou-ai/okou/commit/55c69d0f5957e9e3d980f12fa0fce05afd86439b))
* **android:** reuse preview text and match spans during find navigation ([#60303](https://github.com/okou-ai/okou/issues/60303)) ([56f55d0](https://github.com/okou-ai/okou/commit/56f55d04e65962bee72161ffc774366c96e576a9))
* **android:** skip unchanged proactive cache writes and batch feed confirmations ([#60306](https://github.com/okou-ai/okou/issues/60306)) ([ffdf190](https://github.com/okou-ai/okou/commit/ffdf1905696983d3d24377d1965c57e309481223))
* **android:** use 8-core merge_group runners and 10 balanced jvm shards ([#60281](https://github.com/okou-ai/okou/issues/60281)) ([4cb93f2](https://github.com/okou-ai/okou/commit/4cb93f2a650f04dda8fb91515434009cee24ad84))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.221.0](https://github.com/okou-ai/okou/compare/android-v0.220.0...android-v0.221.0) (2026-12-27)


### Features

* add a voice-only recording option to chat composers ([#60237](https://github.com/okou-ai/okou/issues/60237)) ([96e09b5](https://github.com/okou-ai/okou/commit/96e09b510e3365f090bf8213d47c04e85680c2b4))
* **android:** lift the outgoing text bubble out of the composer ([#60164](https://github.com/okou-ai/okou/issues/60164)) ([0786d26](https://github.com/okou-ai/okou/commit/0786d264417b46f758fc820117c0efede723173f))
* **app:** hide okou avatars in chat replies behind an alpha switch ([#60221](https://github.com/okou-ai/okou/issues/60221)) ([21ac5b0](https://github.com/okou-ai/okou/commit/21ac5b01d01267ca478af2db5518563e8e1ada75))


### Bug Fixes

* **android:** align all workspace color themes with web ([#60184](https://github.com/okou-ai/okou/issues/60184)) ([49568e9](https://github.com/okou-ai/okou/commit/49568e99bbee9862991e155eee059dc136280013))
* **android:** cover mixed-direction inline code with its background ([#60223](https://github.com/okou-ai/okou/issues/60223)) ([0d2e664](https://github.com/okou-ai/okou/commit/0d2e6641c5e16abf32c923ec10a6958f9973e6af))
* **android:** honor retry-after when connector device codes expire ([#60235](https://github.com/okou-ai/okou/issues/60235)) ([e68e84b](https://github.com/okou-ai/okou/commit/e68e84b1154b9935b761271d5f0ffd474874b8b1))
* **android:** keep banking changes effective across follow-up attempts ([#60230](https://github.com/okou-ai/okou/issues/60230)) ([0ae91ce](https://github.com/okou-ai/okou/commit/0ae91ceade1fb24552dff1f249e59f7ccc0caf25))
* **android:** keep input typed while restoring quoted drafts ([#60226](https://github.com/okou-ai/okou/issues/60226)) ([957c5d2](https://github.com/okou-ai/okou/commit/957c5d299e2661b922e51f58ac32ea846347563c))
* **android:** keep successful draft retries after reconnect ([#60225](https://github.com/okou-ai/okou/issues/60225)) ([893d1d2](https://github.com/okou-ai/okou/commit/893d1d24084f110966e538a37307959ea1a93567))
* **android:** preserve read backoff and recover settings on resync ([#60256](https://github.com/okou-ai/okou/issues/60256)) ([408942e](https://github.com/okou-ai/okou/commit/408942e161880b67749389a9e9fe837756a92887))
* **android:** recheck queued default model effort before saving ([#60232](https://github.com/okou-ai/okou/issues/60232)) ([2c00ff4](https://github.com/okou-ai/okou/commit/2c00ff4edd2eb976e44501cec96f1e0f77b47449))
* **android:** reload connector grants when the permission catalog recovers ([#60224](https://github.com/okou-ai/okou/issues/60224)) ([425265b](https://github.com/okou-ai/okou/commit/425265b1b113b3bd98ccb72a5ac64a9959fc8618))
* **android:** restore navigation focus using the input mode when controls are ready ([#60253](https://github.com/okou-ai/okou/issues/60253)) ([a4ab0b9](https://github.com/okou-ai/okou/commit/a4ab0b9406b1a12276c1ffa57729d2cf79849955))
* **android:** resume pending attachments after upload cancellation ([#60234](https://github.com/okou-ai/okou/issues/60234)) ([3de8061](https://github.com/okou-ai/okou/commit/3de806175cb53d3e517924c1a175bbb7c2f4f981))
* **android:** show fast mode without a usage multiplier ([#60267](https://github.com/okou-ai/okou/issues/60267)) ([40cdb42](https://github.com/okou-ai/okou/commit/40cdb42d74efef59ea6148d2a74d5d42bc402091))
* **android:** stop model account retries when sign-in expires ([#60233](https://github.com/okou-ai/okou/issues/60233)) ([274a187](https://github.com/okou-ai/okou/commit/274a187bcac3c80b4961e9394571d715bf4834ff))
* **android:** surface link failures and align shared controls, copy and state ([#60254](https://github.com/okou-ai/okou/issues/60254)) ([ebeadd3](https://github.com/okou-ai/okou/commit/ebeadd31f3ede8a3f0b84b4e83722d5149e693bd))


### Performance Improvements

* **android:** avoid copying inline mail images through a byte array ([#60231](https://github.com/okou-ai/okou/issues/60231)) ([6d1d185](https://github.com/okou-ai/okou/commit/6d1d185ab8c1b23988814227d48e662fe754a972))
* **android:** bound home screen chat ranking by the display limit ([#60228](https://github.com/okou-ai/okou/issues/60228)) ([9bec3eb](https://github.com/okou-ai/okou/commit/9bec3eb005c77389d1928b58aad7c88b0963abed))
* **android:** bound managed image expansion in html previews ([#60227](https://github.com/okou-ai/okou/issues/60227)) ([ab4a07f](https://github.com/okou-ai/okou/commit/ab4a07f4043c5479b6f29239772d6e4a7c6448e7))
* **android:** resolve shared content providers once per delivery ([#60229](https://github.com/okou-ai/okou/issues/60229)) ([a385e5b](https://github.com/okou-ai/okou/commit/a385e5b940582574bbbcb0c857aacbccf6858b8c))
* **android:** reuse live inbox groups during swipe exits ([#60236](https://github.com/okou-ai/okou/issues/60236)) ([5ccd0c0](https://github.com/okou-ai/okou/commit/5ccd0c0239d2d97f4ef91af879bf9aa0efc4ae76))
* **android:** reuse the reconciled run for streamed output ([#60222](https://github.com/okou-ai/okou/issues/60222)) ([501a46e](https://github.com/okou-ai/okou/commit/501a46e190949ab7857f95d8f9371d56b096e0cf))

## [0.220.0](https://github.com/okou-ai/okou/compare/android-v0.219.0...android-v0.220.0) (2026-12-27)


### Features

* show sandbox cli versions in the model picker on web, ios and android ([#60217](https://github.com/okou-ai/okou/issues/60217)) ([8c1cfcd](https://github.com/okou-ai/okou/commit/8c1cfcd2a2d807fb2dd1fc5ee5943fc66d7a36df))


### Bug Fixes

* **android:** coalesce handoff, proactive and recovery reads across retry delays ([#60071](https://github.com/okou-ai/okou/issues/60071)) ([e9e0355](https://github.com/okou-ai/okou/commit/e9e03559cb8aeee52b93eec555fe62e0a666ddf1))
* **android:** coalesce mail draft refreshes across retries and stop on access loss ([#60069](https://github.com/okou-ai/okou/issues/60069)) ([c3326cf](https://github.com/okou-ai/okou/commit/c3326cf4df94552c80ede1e4789cdfb688420894))
* **android:** derive the debug catalog avatar initial from the displayed account ([#60167](https://github.com/okou-ai/okou/issues/60167)) ([2ee28d6](https://github.com/okou-ai/okou/commit/2ee28d613ccaa1c1d6b2c4752bd31cdc8a02b0e4))
* **android:** isolate quick actions from the exported launcher ([#60171](https://github.com/okou-ai/okou/issues/60171)) ([db6955a](https://github.com/okou-ai/okou/commit/db6955a43522739541612ee39fc42a49f1682cd5))
* **android:** keep retyped drafts visible during send motion ([#60173](https://github.com/okou-ai/okou/issues/60173)) ([f4d91bf](https://github.com/okou-ai/okou/commit/f4d91bfa3ac5cf8ffb50b4183ce233c6830b0216))
* **android:** keep site sharing permissions current across link sources ([#60100](https://github.com/okou-ai/okou/issues/60100)) ([12a5d7b](https://github.com/okou-ai/okou/commit/12a5d7bf37ca5d98178da6e81f25b7180d6db664)) [#60041](https://github.com/okou-ai/okou/issues/60041)
* **android:** mark codex usage reset confirmations as destructive ([#60174](https://github.com/okou-ai/okou/issues/60174)) ([a9342cb](https://github.com/okou-ai/okou/commit/a9342cbfc70cda3d894ab0d0de2a06f1d85f6ce8))
* **android:** preserve newer thread drafts when retrying rejected messages ([#60146](https://github.com/okou-ai/okou/issues/60146)) ([a396d8e](https://github.com/okou-ai/okou/commit/a396d8e58f69aa40fa3d152914dca61085c1ca97))
* **android:** preserve replenished codex credits on reset replay ([#60169](https://github.com/okou-ai/okou/issues/60169)) ([d6b28e0](https://github.com/okou-ai/okou/commit/d6b28e03457672db3dab4f534a5cf2e39d0dc15d))
* **android:** stabilize cold optimized apk and aab builds in ci ([#60172](https://github.com/okou-ai/okou/issues/60172)) ([2ffb74a](https://github.com/okou-ai/okou/commit/2ffb74a9b5fa45984a67930175e204eb07767a7d))
* **android:** validate native file and media picker results before reading ([#60170](https://github.com/okou-ai/okou/issues/60170)) ([5db2c14](https://github.com/okou-ai/okou/commit/5db2c14368b11abae546caaa92fa28957c9f285c))


### Refactoring

* **android:** extract for you into :feature:for-you ([#60162](https://github.com/okou-ai/okou/issues/60162)) ([5f7efaa](https://github.com/okou-ai/okou/commit/5f7efaa02bae72a15cc3eb5ebb7419faf77742d9))
* **android:** isolate for you actions and model tests from workspace services ([#60158](https://github.com/okou-ai/okou/issues/60158)) ([2f2c6b9](https://github.com/okou-ai/okou/commit/2f2c6b9d21d2948c5ffa80d6ef500cd3f0669b67))
* **android:** read ordered for you reminders directly on android and web ([#60165](https://github.com/okou-ai/okou/issues/60165)) ([cc4069c](https://github.com/okou-ai/okou/commit/cc4069c3904a9635ff4c7d7636df8095bfda6e26))
* **android:** remove unused ConversationCardTracker.launchCoalesced ([#60182](https://github.com/okou-ai/okou/issues/60182)) ([9fc1dbf](https://github.com/okou-ai/okou/commit/9fc1dbf75dceee48a63c5d08163faa6ca939c2f8))
* **android:** separate workspace model assembly from session transitions ([#60181](https://github.com/okou-ai/okou/issues/60181)) ([699bbae](https://github.com/okou-ai/okou/commit/699bbae1ec7e1ba79d761096382208e98c5cc298))
* **node:** unify file service behavior across desktop and android ([#60116](https://github.com/okou-ai/okou/issues/60116)) ([6091b5a](https://github.com/okou-ai/okou/commit/6091b5a4fdf642ad7de0e56d12814f716f882a03))


### Performance Improvements

* **android:** compose archive directory rows on demand ([#60144](https://github.com/okou-ai/okou/issues/60144)) ([f4a678e](https://github.com/okou-ai/okou/commit/f4a678ea8d9d51a550424059e2d08c12de4cbbe0))
* **android:** fold the composer on the send animation clock ([#60147](https://github.com/okou-ai/okou/issues/60147)) ([be9d8a7](https://github.com/okou-ai/okou/commit/be9d8a7d510316f856aaafde5190b6424c060dc1))
* **android:** tune ci gradle heap and expand app-jvm-tests to 8 shards ([#60161](https://github.com/okou-ai/okou/issues/60161)) ([37cf86c](https://github.com/okou-ai/okou/commit/37cf86ccde1ef7e6b99833a3b828170b1049c0b1))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.219.0](https://github.com/okou-ai/okou/compare/android-v0.218.1...android-v0.219.0) (2026-12-26)


### Features

* **mobile:** show this phone top section on android and add phone artwork ([#59944](https://github.com/okou-ai/okou/issues/59944)) ([968aeb6](https://github.com/okou-ai/okou/commit/968aeb6144bf6ae53e24e7710685b7b9c5445787))


### Bug Fixes

* **android:** align elicitation uri validation with shared validator ([#59983](https://github.com/okou-ai/okou/issues/59983)) ([a7b937f](https://github.com/okou-ai/okou/commit/a7b937fea13ecb21fdcc586b9f7dde8fd9fe0907))
* **android:** bound initial desktop clipboard capability wait ([#59977](https://github.com/okou-ai/okou/issues/59977)) ([5513d9f](https://github.com/okou-ai/okou/commit/5513d9f5db456bfb4771e6606e3e07e8c3dce2b2))
* **android:** cancel pending covers on artifact eviction and revocation ([#59995](https://github.com/okou-ai/okou/issues/59995)) ([f17ced8](https://github.com/okou-ai/okou/commit/f17ced8393da76406336555c0c1e9b1837e99fa6))
* **android:** clear stale apk update errors when the current record is saved ([#60094](https://github.com/okou-ai/okou/issues/60094)) ([98995b0](https://github.com/okou-ai/okou/commit/98995b0b78776ed2c2e19caeeee1b8e2383e03e6))
* **android:** coalesce browser card refreshes and clear state on access loss ([#60070](https://github.com/okou-ai/okou/issues/60070)) ([1162164](https://github.com/okou-ai/okou/commit/116216408b4534dce9de4b497b9beecc18d537ae))
* **android:** coalesce connector card retries and clear revoked reviews ([#60065](https://github.com/okou-ai/okou/issues/60065)) ([dd135c6](https://github.com/okou-ai/okou/commit/dd135c6581195bd6a8d0c3b1316cf8bbaf5b5c70))
* **android:** coalesce device, banking and member card refreshes across retries ([#60073](https://github.com/okou-ai/okou/issues/60073)) ([f1f035b](https://github.com/okou-ai/okou/commit/f1f035b61e3446a6798ed4c2250ed379264659bf))
* **android:** coalesce subscription refreshes during codex reset retries ([#59998](https://github.com/okou-ai/okou/issues/59998)) ([f20119f](https://github.com/okou-ai/okou/commit/f20119fb7b11253b2941dc0a4956324d4df18dd2))
* **android:** deduplicate computer prefill mentions across draft by uuid ([#59982](https://github.com/okou-ai/okou/issues/59982)) ([3021dbd](https://github.com/okou-ai/okou/commit/3021dbd68b400a1f082a0a148ddc8776354a26d2))
* **android:** handle host clipboard changes during transfers ([#59986](https://github.com/okou-ai/okou/issues/59986)) ([5f9bd25](https://github.com/okou-ai/okou/commit/5f9bd2556faf46698fc81a552a92cb46af0e7a87))
* **android:** ignore stale entries in unit-test-shard-weights.properties ([#60114](https://github.com/okou-ai/okou/issues/60114)) ([715972e](https://github.com/okou-ai/okou/commit/715972e025d67c67ab1ff316f8199e39638da689))
* **android:** ignore unsupported clipboard file offers without disabling helper ([#59976](https://github.com/okou-ai/okou/issues/59976)) ([57e1d98](https://github.com/okou-ai/okou/commit/57e1d98f92affa860872dc0200e5c11f669d7cad))
* **android:** keep mail attachment saves bound to the original message during reload ([#60098](https://github.com/okou-ai/okou/issues/60098)) ([a1a23d8](https://github.com/okou-ai/okou/commit/a1a23d81f8bb8d9903900b0bd047668671a92828))
* **android:** keep reply credits fetched after a change during retry backoff ([#60089](https://github.com/okou-ai/okou/issues/60089)) ([a3fece8](https://github.com/okou-ai/okou/commit/a3fece86fff5395672897c4365d6c666063be72d))
* **android:** keep video controls and page count stable as duration loads ([#60142](https://github.com/okou-ai/okou/issues/60142)) ([af2325f](https://github.com/okou-ai/okou/commit/af2325f6096b6c75a280cecae2a738fac3ce2cb0))
* **android:** let members send saved decisions from workspace approval cards ([#60096](https://github.com/okou-ai/okou/issues/60096)) ([ee983e4](https://github.com/okou-ai/okou/commit/ee983e4313af29f23390d1f627f74f230c3c714a))
* **android:** limit sqlite previews to stored table values ([#60138](https://github.com/okou-ai/okou/issues/60138)) ([6ff9695](https://github.com/okou-ai/okou/commit/6ff96952fc4c9689b1034dfad3d8b5c4d404d403))
* **android:** preserve chat metadata when replaying retired host updates ([#60090](https://github.com/okou-ai/okou/issues/60090)) ([836e5da](https://github.com/okou-ai/okou/commit/836e5da5243c7024b3fccfbcb77484f9dc93c14c))
* **android:** preserve narrowed presence, two-pane handoff, and hardware keyboard ([#59949](https://github.com/okou-ai/okou/issues/59949)) ([be3ba65](https://github.com/okou-ai/okou/commit/be3ba6548dfdb73361fe596b5905300e7d73d43e))
* **android:** preserve playback when a staged attachment switches to its stream ([#60140](https://github.com/okou-ai/okou/issues/60140)) ([471863d](https://github.com/okou-ai/okou/commit/471863d5787f1452387f52770b2adc405188e2a4))
* **android:** prevent overlapping settings sections with column scopes ([#60143](https://github.com/okou-ai/okou/issues/60143)) ([2790379](https://github.com/okou-ai/okou/commit/279037976caaff591e33a5ba2e757640f593d987))
* **android:** queue pending incoming shares in arrival order ([#59996](https://github.com/okou-ai/okou/issues/59996)) ([2a154f0](https://github.com/okou-ai/okou/commit/2a154f0c3a9693824cadbdcf62a84fb11b8d2eae))
* **android:** reconfirm account identity before resetting codex usage in settings ([#60060](https://github.com/okou-ai/okou/issues/60060)) ([e988cf5](https://github.com/okou-ai/okou/commit/e988cf542b1137f94ab623f96ccd0985b34c80a7))
* **android:** restore inbox and queue focus using the input mode at return ([#60063](https://github.com/okou-ai/okou/issues/60063)) ([904eeed](https://github.com/okou-ai/okou/commit/904eeeda6e5115d097d25698cb4613eb30fddc82))
* **android:** restore navigation focus using the input mode at return ([#60064](https://github.com/okou-ai/okou/issues/60064)) ([0c09f34](https://github.com/okou-ai/okou/commit/0c09f348cf5eb5462eef3f112fed2efb22aeae1c))
* **android:** restore subscription reset focus using the input mode on return ([#60104](https://github.com/okou-ai/okou/issues/60104)) ([d745ff7](https://github.com/okou-ai/okou/commit/d745ff77e294de5773c37d0673a49d4c73d6258e))
* **android:** resume created gmail trigger with multiple mailboxes ([#59978](https://github.com/okou-ai/okou/issues/59978)) ([d1ffb4b](https://github.com/okou-ai/okou/commit/d1ffb4bb3ec3c6a2e69961c9635f77e25d4440d8))
* **android:** scope cancelled history read cleanup to active read attempt ([#59994](https://github.com/okou-ai/okou/issues/59994)) ([293a6fd](https://github.com/okou-ai/okou/commit/293a6fdd1a3a9919f4b659b75208d4dffb41a3b1))
* **android:** use refreshed credits for successful codex reset retries ([#60136](https://github.com/okou-ai/okou/issues/60136)) ([86a86db](https://github.com/okou-ai/okou/commit/86a86db1dbceecf6524f363e0c5cc3664ad14f21))
* **android:** validate authenticated webview file chooser results ([#60135](https://github.com/okou-ai/okou/issues/60135)) ([e5a712f](https://github.com/okou-ai/okou/commit/e5a712fe7d8d8d8e537b5b8b94603f45defc4400))
* **app:** show 100% remaining after a subscription window resets ([#59997](https://github.com/okou-ai/okou/issues/59997)) ([8293698](https://github.com/okou-ai/okou/commit/8293698d4c6f48805ad3d68f15140fb244d65dd6))
* **mobile:** count visible projects when deciding whether the inbox is empty ([#60025](https://github.com/okou-ai/okou/issues/60025)) ([1621b7e](https://github.com/okou-ai/okou/commit/1621b7edfb192ec4d3c4dec0bcaee3083d4ddad9))
* **node:** share file search and ranking across desktop and android ([#60022](https://github.com/okou-ai/okou/issues/60022)) ([1dda8fd](https://github.com/okou-ai/okou/commit/1dda8fdefc4a6680f6c428692f0dc97addec6cd7))


### Documentation

* **android:** align robolectric coverage and locale guidance with api 28 ([#60085](https://github.com/okou-ai/okou/issues/60085)) ([be93b13](https://github.com/okou-ai/okou/commit/be93b13d5654e87ac1f19429b45bdea8ffd6ca45))
* **android:** clarify module ownership for conversation reads and workspace state ([#60087](https://github.com/okou-ai/okou/issues/60087)) ([30a2fac](https://github.com/okou-ai/okou/commit/30a2facb4e8d21632ef0f17de7eb482499898c54))
* **android:** clarify realtime indicator and read-cursor refreshes ([#60084](https://github.com/okou-ai/okou/issues/60084)) ([c294d0d](https://github.com/okou-ai/okou/commit/c294d0d7ccba33860127ebf2bce16320d62f7005))
* **android:** clarify the profile avatar email fallback ([#60077](https://github.com/okou-ai/okou/issues/60077)) ([dcf7389](https://github.com/okou-ai/okou/commit/dcf73892388a3f1d3419ad21e5b1c9aeeba1951c))
* **android:** clarify when the api transport replays a request after http 401 ([#60079](https://github.com/okou-ai/okou/issues/60079)) ([d01ca53](https://github.com/okou-ai/okou/commit/d01ca53a2e45f6273563bfb5672b2ef3256f9b41))
* **android:** correct the inbox settings entry point and update dot location ([#60081](https://github.com/okou-ai/okou/issues/60081)) ([6fb50e1](https://github.com/okou-ai/okou/commit/6fb50e1592baedf30e9baec517a8d520b1d67fa0))


### Refactoring

* **android:** decouple for you page restoration and shared artwork ([#60020](https://github.com/okou-ai/okou/issues/60020)) ([cfd97c8](https://github.com/okou-ai/okou/commit/cfd97c87c03ca12f69662fc046051b00eb300363))
* **android:** distinguish ultrafast from standard in chat speed picker ([#59993](https://github.com/okou-ai/okou/issues/59993)) ([a76e64f](https://github.com/okou-ai/okou/commit/a76e64f0a51d9b1497ff615550e31065816e2a72))
* **android:** extract native sign-in and registration into :feature:sign-in ([#60019](https://github.com/okou-ai/okou/issues/60019)) ([f96f57c](https://github.com/okou-ai/okou/commit/f96f57c3eb30a7a1b1ec22f1af427f9b765f09e5))
* **android:** keep widget snapshot deduplication consistent across cancelled writes ([#59991](https://github.com/okou-ai/okou/issues/59991)) ([32ddcd5](https://github.com/okou-ai/okou/commit/32ddcd59b77f8931d855cc7298fcd311438d7d69))
* **android:** preserve queued default-model effort across a model round trip ([#59992](https://github.com/okou-ai/okou/issues/59992)) ([bc9d9ea](https://github.com/okou-ai/okou/commit/bc9d9ea55c3b7b5f411a6b71c8ad68a673e662c4))
* **android:** share draft message and attachment wire rules in :core:chat ([#60016](https://github.com/okou-ai/okou/issues/60016)) ([ea1e109](https://github.com/okou-ai/okou/commit/ea1e10972080cd745acfff48bc51846b15eb6108))
* **okou-node:** share svc:fs request handling across desktop and android ([#59975](https://github.com/okou-ai/okou/issues/59975)) ([69eea00](https://github.com/okou-ai/okou/commit/69eea00fc45745647b0f92751e24e449291344c9))


### Performance Improvements

* **android:** avoid copying visible card keys for single-key checks ([#59984](https://github.com/okou-ai/okou/issues/59984)) ([b939551](https://github.com/okou-ai/okou/commit/b93955148b10cea40a60794f4422f5da315903f7))
* **android:** avoid per-byte formatting for scope and image cache keys ([#60092](https://github.com/okou-ai/okou/issues/60092)) ([4d089e0](https://github.com/okou-ai/okou/commit/4d089e0b31f3037d182eca891af86b23c0cfe6e3))
* **android:** avoid scanning chat groups and ordinary row positions during swipe exits ([#59985](https://github.com/okou-ai/okou/issues/59985)) ([1e256f1](https://github.com/okou-ai/okou/commit/1e256f1c260846f1bc5231f3fb3b37fbf2068633))
* **android:** bound initial csv and tsv preview composition ([#60101](https://github.com/okou-ai/okou/issues/60101)) ([e9cfe34](https://github.com/okou-ai/okou/commit/e9cfe348bede2a42c3672cdfc50be3757962228c))
* **android:** check shared required keys once per composite union ([#60145](https://github.com/okou-ai/okou/issues/60145)) ([59bf3da](https://github.com/okou-ai/okou/commit/59bf3dad7a6f19851027db0fc385ae146a0802fa))
* **android:** compile only per-shard app unit tests with lpt and 3 forks ([#59937](https://github.com/okou-ai/okou/issues/59937)) ([8f5e2c5](https://github.com/okou-ai/okou/commit/8f5e2c5f6edd07a6a99c5640b7cfd0153d5bfe0b))
* **android:** compute collapsed project activity lazily per header ([#59988](https://github.com/okou-ai/okou/issues/59988)) ([50b4c1b](https://github.com/okou-ai/okou/commit/50b4c1bcc2da6c5e8a30e1730fa7d6fac03f2915))
* **android:** evict uploaded previews in one memory cache scan ([#60093](https://github.com/okou-ai/okou/issues/60093)) ([7bebae1](https://github.com/okou-ai/okou/commit/7bebae1370c7129f423ab901318f42c311c2e294))
* **android:** parse user message web links once per projection ([#60148](https://github.com/okou-ai/okou/issues/60148)) ([f6e5373](https://github.com/okou-ai/okou/commit/f6e53738083249dc2997d5350c3ee41034d0040a))
* **android:** reuse animated image decision in active viewer ([#59987](https://github.com/okou-ai/okou/issues/59987)) ([20fbf11](https://github.com/okou-ai/okou/commit/20fbf11a83b4c016e5feea21c29f5aefb6a0b66c))
* **android:** reuse skip buffer while indexing tar.gz previews ([#59981](https://github.com/okou-ai/okou/issues/59981)) ([f9fcf53](https://github.com/okou-ai/okou/commit/f9fcf535894f16b9b3b4ad9950dcfff4a809b4cf))
* **android:** reuse workflow file completeness checks while typing ([#60097](https://github.com/okou-ai/okou/issues/60097)) ([fdf22ef](https://github.com/okou-ai/okou/commit/fdf22efa4f9636123530b8029abd0a69742f0140))
* **android:** reuse workflow file validation across upload path edits ([#60095](https://github.com/okou-ai/okou/issues/60095)) ([a4cf9ab](https://github.com/okou-ai/okou/commit/a4cf9ab08692c6653da2e1ab2b80eeaf2baf976e))
* **android:** skip queued list resolution for visible for you destinations ([#59990](https://github.com/okou-ai/okou/issues/59990)) ([e8e8aa4](https://github.com/okou-ai/okou/commit/e8e8aa4dafac1b8ac08c4970cbd4de024c5dc39e))
* **android:** update the remote desktop zoom tool only when crossing 1x ([#60137](https://github.com/okou-ai/okou/issues/60137)) ([9b0d371](https://github.com/okou-ai/okou/commit/9b0d37171cbb01ea970eeb430dbce3eb0125b034))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.218.1](https://github.com/okou-ai/okou/compare/android-v0.218.0...android-v0.218.1) (2026-12-26)


### Bug Fixes

* **android:** clear cached codex reset account data on read access loss ([#59934](https://github.com/okou-ai/okou/issues/59934)) ([8b2bda4](https://github.com/okou-ai/okou/commit/8b2bda440d0058b68f43a4947dd02aebe502c440))
* **android:** show matching claude model renewal time on failed replies ([#59931](https://github.com/okou-ai/okou/issues/59931)) ([e54b3b6](https://github.com/okou-ai/okou/commit/e54b3b63494b3ca08e557804e53521b5c79fdf49))


### Refactoring

* **android:** hoist remote session ownership out of panes ([#59936](https://github.com/okou-ai/okou/issues/59936)) ([ddcc0bb](https://github.com/okou-ai/okou/commit/ddcc0bb3974b4e9e642c0eac134c321b3e5680fc))


### Performance Improvements

* **android:** bypass serial node job via direct r2 restore and speed up instrumentation ([#59933](https://github.com/okou-ai/okou/issues/59933)) ([6d52df1](https://github.com/okou-ai/okou/commit/6d52df1de638bce9f98913ce538bcae655d67d02))
* **android:** enable r2 gradle build cache for core and feature jvm tests ([#59929](https://github.com/okou-ai/okou/issues/59929)) ([8716f35](https://github.com/okou-ai/okou/commit/8716f35d25f45f0a593155472f2f3fb5c12cfa2f))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.218.0](https://github.com/okou-ai/okou/compare/android-v0.217.0...android-v0.218.0) (2026-12-26)


### Features

* **android:** share selected phone folders through the node file service ([#59825](https://github.com/okou-ai/okou/issues/59825)) ([73164d1](https://github.com/okou-ai/okou/commit/73164d12517587d65879433fcc4dc0a140a8432f))


### Bug Fixes

* **android:** coalesce browser session refreshes across retry delays ([#59927](https://github.com/okou-ai/okou/issues/59927)) ([c9a1a58](https://github.com/okou-ai/okou/commit/c9a1a58023db8e33b0961977194dfb5dfa45edc3))
* **android:** drop queued browser file pick on same-field edit ([#59882](https://github.com/okou-ai/okou/issues/59882)) ([632c261](https://github.com/okou-ai/okou/commit/632c261da8d2f0b2ec54232503fa1fc53de81978))
* **android:** fix entry-point visibility gates and hub teardown state leaks ([#59851](https://github.com/okou-ai/okou/issues/59851)) ([bea15cf](https://github.com/okou-ai/okou/commit/bea15cf92eb97ad2fa6c10a0b15c00039840c3c1))
* **android:** preempt queued refresh when cancelling browser input ([#59884](https://github.com/okou-ai/okou/issues/59884)) ([40ab408](https://github.com/okou-ai/okou/commit/40ab40845af05991a420eb6f4e124bb52e8f2c2a))
* **android:** reconfirm reviewed account when codex recovery details change ([#59932](https://github.com/okou-ai/okou/issues/59932)) ([bddd403](https://github.com/okou-ai/okou/commit/bddd40302d1636000a1ea164a7df0f9f970e4b43))
* **android:** retire previous sign-in timer on reentry ([#59883](https://github.com/okou-ai/okou/issues/59883)) ([435957e](https://github.com/okou-ai/okou/commit/435957e48be523ec834498954c99c5db26c5d6d0))


### Refactoring

* **android:** clear cached chat result cards when artifact access is revoked ([#59880](https://github.com/okou-ai/okou/issues/59880)) ([5dc7da8](https://github.com/okou-ai/okou/commit/5dc7da8f8618f5fb57545f8ec5e4efb381e06e8c))
* **android:** extract the conversation experience into :feature:conversation ([#59873](https://github.com/okou-ai/okou/issues/59873)) ([9c55331](https://github.com/okou-ai/okou/commit/9c55331c5dcd650a0fa86c0b156f786de41ea8fb))
* **android:** handle safe runtime config changes in app activities ([#59899](https://github.com/okou-ai/okou/issues/59899)) ([286b359](https://github.com/okou-ai/okou/commit/286b359f35bb6695f2f72bb9a988b870f10100be))
* **android:** invalidate workflow rows across chats when workspace access changes ([#59879](https://github.com/okou-ai/okou/issues/59879)) ([bef9251](https://github.com/okou-ai/okou/commit/bef92519b5b496e170ffa4a70e01471e047a0200))
* **android:** preserve apk identity rejections across updater restarts ([#59875](https://github.com/okou-ai/okou/issues/59875)) ([3463ea1](https://github.com/okou-ai/okou/commit/3463ea13863e6226ec4c4b8d40c08b5f53ed91c5))


### Performance Improvements

* **android:** avoid copying streaming reply on every chunk ([#59874](https://github.com/okou-ai/okou/issues/59874)) ([043419e](https://github.com/okou-ai/okou/commit/043419e4f4fd434605d40fdd58c200d657c04b46))
* **android:** avoid probing unchanged hosts twice on check connection ([#59876](https://github.com/okou-ai/okou/issues/59876)) ([fe250ec](https://github.com/okou-ai/okou/commit/fe250ecdca006adfce502bf45b1fddf163a2d230))
* **android:** stabilize ci versioncode across test jobs and skip test-source lint ([#59926](https://github.com/okou-ai/okou/issues/59926)) ([a0605a5](https://github.com/okou-ai/okou/commit/a0605a5242bf07d25922adc9f699b4ea2abd86e0))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.217.0](https://github.com/okou-ai/okou/compare/android-v0.216.0...android-v0.217.0) (2026-12-26)


### Features

* enable uniform capability-driven android host support across clients ([#59855](https://github.com/okou-ai/okou/issues/59855)) ([8a5ea73](https://github.com/okou-ai/okou/commit/8a5ea73ea3656ddcc836e17a4b477f76ff900e38))


### Bug Fixes

* **android:** coalesce input status resyncs across retries and defer errors ([#59844](https://github.com/okou-ai/okou/issues/59844)) ([dacbae1](https://github.com/okou-ai/okou/commit/dacbae121da90b644b42857a8ca05f1a271ef52f))
* **android:** keep cached text documents when caching metadata-only previews ([#59858](https://github.com/okou-ai/okou/issues/59858)) ([f8dddc3](https://github.com/okou-ai/okou/commit/f8dddc3486f94fa60376b91d3fa936e731a0d4a0))
* **android:** preserve computer directory resync refresh across deletion ([#59881](https://github.com/okou-ai/okou/issues/59881)) ([402aa7a](https://github.com/okou-ai/okou/commit/402aa7af203272bccb956a96bddbf7925e193261))
* **android:** restore conversation focus using current input mode when ready ([#59847](https://github.com/okou-ai/okou/issues/59847)) ([17118fd](https://github.com/okou-ai/okou/commit/17118fdb6b7c1f67db62e6172ed41949a119e17c))
* **android:** track all unread and working thread ids in widget snapshot ([#59813](https://github.com/okou-ai/okou/issues/59813)) ([9a8e6a7](https://github.com/okou-ai/okou/commit/9a8e6a771b65688e5a76621d5701a0742c8583c7))


### Performance Improvements

* **android:** avoid indexing the entire chat list on blank search ([#59878](https://github.com/okou-ai/okou/issues/59878)) ([38010b1](https://github.com/okou-ai/okou/commit/38010b146d57c127030106faa3047124500da0f3))
* **android:** avoid rebuilding prior credit usage breakdowns on page append ([#59877](https://github.com/okou-ai/okou/issues/59877)) ([c8f8483](https://github.com/okou-ai/okou/commit/c8f84837a5cc79c3d1bf73a1792dd66a440f2b25))

## [0.216.0](https://github.com/okou-ai/okou/compare/android-v0.215.0...android-v0.216.0) (2026-12-25)


### Features

* **android:** animate chat list row trailing status marks ([#59800](https://github.com/okou-ai/okou/issues/59800)) ([4a47f4d](https://github.com/okou-ai/okou/commit/4a47f4d365e3da3850ae024251160890f96797d8))
* **android:** unify hosted website and presentation previews in isolated webview ([#59830](https://github.com/okou-ai/okou/issues/59830)) ([e24e8bf](https://github.com/okou-ai/okou/commit/e24e8bf63dd5d4758bbbd6b6ab8d386633e6c7cb))


### Bug Fixes

* **android:** clear denied assistant recovery details on in-place refresh ([#59815](https://github.com/okou-ai/okou/issues/59815)) ([4ecff33](https://github.com/okou-ai/okou/commit/4ecff3396024ba6c49fc4e3f557e6c38e96b55bb))
* **android:** follow custom connector sharing updates after clean selection ([#59845](https://github.com/okou-ai/okou/issues/59845)) ([3e61cf2](https://github.com/okou-ai/okou/commit/3e61cf2e9003563f6e94ff8803f0f92d65b7ea2d))
* **android:** preserve latest image model choice when plan changes during save ([#59841](https://github.com/okou-ai/okou/issues/59841)) ([809c937](https://github.com/okou-ai/okou/commit/809c937dfd0bbdfbd1c2685acce643f1bef5f72f))
* **android:** reconcile push-modified widget on authoritative refresh ([#59819](https://github.com/okou-ai/okou/issues/59819)) ([c78190c](https://github.com/okou-ai/okou/commit/c78190c2a523e953263b199852c5ad22a37b1bec))
* **android:** retry rate-limited launcher shortcut updates ([#59816](https://github.com/okou-ai/okou/issues/59816)) ([a2c5c80](https://github.com/okou-ai/okou/commit/a2c5c80d731ba89f040d95396a25587cda6c8e6d))
* **android:** serialize home-screen widget updates with publisher state ([#59818](https://github.com/okou-ai/okou/issues/59818)) ([08a5771](https://github.com/okou-ai/okou/commit/08a57711048287ba93b3de73ec2bc2a8cd1709bc))


### Refactoring

* **android:** bind computers sessions to the viewer that opened them ([#59822](https://github.com/okou-ai/okou/issues/59822)) ([bae1b33](https://github.com/okou-ai/okou/commit/bae1b33550ca33e0c36dd27e3226a39e51472125))
* **android:** drive loading mark from shared animation clock and narrow allowlist ([#59790](https://github.com/okou-ai/okou/issues/59790)) ([cea2e02](https://github.com/okou-ai/okou/commit/cea2e028a881173333bf62368cbe5fbf42e1af8e))
* **android:** isolate conversation state from chat list and composer models ([#59786](https://github.com/okou-ai/okou/issues/59786)) ([4451960](https://github.com/okou-ai/okou/commit/44519609f4a2ff1fceadd45eec376220a2891f92))
* **android:** keep for you destination verification and chat metadata in sync ([#59820](https://github.com/okou-ai/okou/issues/59820)) ([251b4c9](https://github.com/okou-ai/okou/commit/251b4c95669adb46391bb08aa4ba0fe8a9380c8d))
* **android:** remove external feature types from conversation rendering ([#59791](https://github.com/okou-ai/okou/issues/59791)) ([13b2eac](https://github.com/okou-ai/okou/commit/13b2eacda3c386181f4ae16f5ba665309a10cb6c))
* **android:** validate For You source taps against the current suggestion ([#59814](https://github.com/okou-ai/okou/issues/59814)) ([569d086](https://github.com/okou-ai/okou/commit/569d0861ca475effec6f18c95550a3ce8ee8ffd5))


### Performance Improvements

* **ci:** decouple mobile design-doc audit and tighten docs/native ci routing ([#59810](https://github.com/okou-ai/okou/issues/59810)) ([7acd92f](https://github.com/okou-ai/okou/commit/7acd92f52bec388b04455bc105fe06ede75a7445))

## [0.215.0](https://github.com/okou-ai/okou/compare/android-v0.214.16...android-v0.215.0) (2026-12-25)


### Features

* **android:** control timed phone node sessions from computers ([#59632](https://github.com/okou-ai/okou/issues/59632)) ([3dae897](https://github.com/okou-ai/okou/commit/3dae897e3c913ee36b163cf155d9eba1d424d7e8))
* **android:** use native google sign-in with browser oauth fallback ([#59783](https://github.com/okou-ai/okou/issues/59783)) ([bfca5ba](https://github.com/okou-ai/okou/commit/bfca5ba960680487bb12aa4879407a4a7e30adef))


### Bug Fixes

* **android:** defer related chat and workflow refresh errors until final refresh ([#59724](https://github.com/okou-ai/okou/issues/59724)) ([e5318e0](https://github.com/okou-ai/okou/commit/e5318e0ce9b93301a063e449e14695c4dd582b4a))
* **android:** fix attachment upload timeouts, retries, and progress ([#59785](https://github.com/okou-ai/okou/issues/59785)) ([2877f54](https://github.com/okou-ai/okou/commit/2877f5449aebac41cd938c10ff00cb98ec31c6e0))
* **android:** recheck pending member confirmations on resume and resync ([#59725](https://github.com/okou-ai/okou/issues/59725)) ([4cbe48f](https://github.com/okou-ai/okou/commit/4cbe48f136550f4d3cb9043761eb05e3b576331d))


### Refactoring

* **android:** use standard page slide-over transitions for previews ([#59782](https://github.com/okou-ai/okou/issues/59782)) ([127f3c1](https://github.com/okou-ai/okou/commit/127f3c1e6c0471c58835432369cf715514de45ba))


### Performance Improvements

* **android:** avoid cumulative pdf find copies and full-result highlight scans ([#59775](https://github.com/okou-ai/okou/issues/59775)) ([d11d547](https://github.com/okou-ai/okou/commit/d11d54742fe94f666729176938eefed0aee24d88))
* **android:** avoid duplicate apk update state writes when the minimum version rises ([#59774](https://github.com/okou-ai/okou/issues/59774)) ([0fea7ce](https://github.com/okou-ai/okou/commit/0fea7cefb5d247f4c8862abc89f5e346ee30a3eb))
* **android:** avoid rereading successful connector groups on permission batch retry ([#59780](https://github.com/okou-ai/okou/issues/59780)) ([c17b081](https://github.com/okou-ai/okou/commit/c17b081ccf5c267d7371d2951f25bba59d02be73))
* **android:** fetch one custom connector by id for chat actions ([#59776](https://github.com/okou-ai/okou/issues/59776)) ([104c407](https://github.com/okou-ai/okou/commit/104c407edd4f82f6a26c7b7aa4c34d97f0167f08))
* **android:** prune redundant instrumentation tests and lint native test inefficiencies ([#59755](https://github.com/okou-ai/okou/issues/59755)) ([5289a0c](https://github.com/okou-ai/okou/commit/5289a0c843be7b7d0219219c900fd72f367eaa1d))

## [0.214.16](https://github.com/okou-ai/okou/compare/android-v0.214.15...android-v0.214.16) (2026-12-25)


### Bug Fixes

* **android:** schedule reset credit expiry clock without active quotas ([#59721](https://github.com/okou-ai/okou/issues/59721)) ([2dc9e50](https://github.com/okou-ai/okou/commit/2dc9e50994460e99b9aa60d31bf2113733553f9f))


### Documentation

* **android:** update authentication docs for first-party native sign-in flow ([#59762](https://github.com/okou-ai/okou/issues/59762)) ([b1b46e6](https://github.com/okou-ai/okou/commit/b1b46e66ff5c8f648ed70b4ae56a09bf84bdc63f))


### Refactoring

* **android:** extract the chat composer into :feature:composer ([#59664](https://github.com/okou-ai/okou/issues/59664)) ([e375c54](https://github.com/okou-ai/okou/commit/e375c54ca02eba6d12c3109f22803f0946761335))


### Performance Improvements

* **android:** avoid quadratic update work while streaming mail batch reviews ([#59700](https://github.com/okou-ai/okou/issues/59700)) ([94d10b6](https://github.com/okou-ai/okou/commit/94d10b69a5c39423d8f63bfd6d9b8b68a1b7897f))
* **android:** reuse streaming timeline order and usage anchors on text-only updates ([#59701](https://github.com/okou-ai/okou/issues/59701)) ([a209d69](https://github.com/okou-ai/okou/commit/a209d694c0dd9a0eeed3932459c49addcd1ba1b2))

## [0.214.15](https://github.com/okou-ai/okou/compare/android-v0.214.14...android-v0.214.15) (2026-12-25)


### Bug Fixes

* **android:** check current input mode when returning to reply actions and composer options ([#59729](https://github.com/okou-ai/okou/issues/59729)) ([b27f27b](https://github.com/okou-ai/okou/commit/b27f27bad81a5d597e353270885a7b6df425166d))


### Refactoring

* **android:** recheck mail batch member availability before sending or discarding ([#59689](https://github.com/okou-ai/okou/issues/59689)) ([f251dbf](https://github.com/okou-ai/okou/commit/f251dbf42fa68b60d1c5f1f6fd34af393051f59a))


### Performance Improvements

* **android:** prepare time zone options off the main thread ([#59702](https://github.com/okou-ai/okou/issues/59702)) ([5f1bc09](https://github.com/okou-ai/okou/commit/5f1bc0908c6198426d4f774e0e8a90ffd2361677))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.214.14](https://github.com/okou-ai/okou/compare/android-v0.214.13...android-v0.214.14) (2026-12-25)


### Bug Fixes

* **android:** follow computer sharing updates after edits return to saved audience ([#59727](https://github.com/okou-ai/okou/issues/59727)) ([1344711](https://github.com/okou-ai/okou/commit/1344711da0a61eb96fb11133ea381d69215ba94f))


### Refactoring

* **android:** guard remote approval refresh failures against newer directory results ([#59688](https://github.com/okou-ai/okou/issues/59688)) ([975d384](https://github.com/okou-ai/okou/commit/975d384d3da875bad600cecfba776f361cc22ada))


### Performance Improvements

* **android:** reuse page widths across overlapping pdf scroll viewports ([#59691](https://github.com/okou-ai/okou/issues/59691)) ([b5e1b80](https://github.com/okou-ai/okou/commit/b5e1b8067d76c16d975827ebe8422752cf868c43))
* **android:** split module-tests into core and feature ci jobs ([#59735](https://github.com/okou-ai/okou/issues/59735)) ([a818a62](https://github.com/okou-ai/okou/commit/a818a628e820f0bc2af520a549c48775b57fbb8e))

## [0.214.13](https://github.com/okou-ai/okou/compare/android-v0.214.12...android-v0.214.13) (2026-12-25)


### Bug Fixes

* **android:** support space-separated datetime-local bounds ([#59620](https://github.com/okou-ai/okou/issues/59620)) ([5614d31](https://github.com/okou-ai/okou/commit/5614d31c39e9b0ba42507fbb976770bff6520d84))


### Performance Improvements

* **android:** key chat snapshot rows by scope and position ([#59693](https://github.com/okou-ai/okou/issues/59693)) ([03aa9c5](https://github.com/okou-ai/okou/commit/03aa9c5e1cb2058c3fff1963840a0cd052de43be))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.214.12](https://github.com/okou-ai/okou/compare/android-v0.214.11...android-v0.214.12) (2026-12-25)


### Bug Fixes

* **android:** count remote approval reasons in unicode code points ([#59697](https://github.com/okou-ai/okou/issues/59697)) ([23b6cdc](https://github.com/okou-ai/okou/commit/23b6cdc06163ec3aa75a338b6d52591be1d7803c))
* **android:** keep My usage pages in the same period across rollover ([#59696](https://github.com/okou-ai/okou/issues/59696)) ([c4be9f2](https://github.com/okou-ai/okou/commit/c4be9f2f38e524822d0ce4ddca3fd782a8083b0a))
* **android:** match Chrome picker devices and saved profiles by UUID regardless of case ([#59698](https://github.com/okou-ai/okou/issues/59698)) ([db1b7a5](https://github.com/okou-ai/okou/commit/db1b7a5552ed044d5718859fb6740c9cab2b975f))
* **android:** only clear composer focus on ime dismiss when editor holds focus ([#59684](https://github.com/okou-ai/okou/issues/59684)) ([8501a91](https://github.com/okou-ai/okou/commit/8501a91529ddf77b0db81b3cbdc82c1d26385941))
* **android:** upload gradle remote cache puts asynchronously to r2 ([#59652](https://github.com/okou-ai/okou/issues/59652)) ([df21e24](https://github.com/okou-ai/okou/commit/df21e24bb362ca75c82b6b7f6c36e9c816e50b51))


### Refactoring

* **android:** retain matching connector changes during the first mail draft read ([#59687](https://github.com/okou-ai/okou/issues/59687)) ([975f08c](https://github.com/okou-ai/okou/commit/975f08ce88dfaff22cbf743f64a9002e1dab9dc5))

## [0.214.11](https://github.com/okou-ai/okou/compare/android-v0.214.10...android-v0.214.11) (2026-12-25)


### Bug Fixes

* **android:** bound and stream remote desktop paste input without disconnecting ([#59627](https://github.com/okou-ai/okou/issues/59627)) ([baec3bb](https://github.com/okou-ai/okou/commit/baec3bb7a4936b861c59dca92c1158251533e3bd))


### Refactoring

* **android:** store reply ratings locally and send changes to posthog ([#59656](https://github.com/okou-ai/okou/issues/59656)) ([6dfa0d6](https://github.com/okou-ai/okou/commit/6dfa0d60e8e999ccf0c0ed9da6a136bf1915430a))

## [0.214.10](https://github.com/okou-ai/okou/compare/android-v0.214.9...android-v0.214.10) (2026-12-25)


### Bug Fixes

* align multilingual greeting segmentation, typography, and entrance performance ([#59610](https://github.com/okou-ai/okou/issues/59610)) ([4b81183](https://github.com/okou-ai/okou/commit/4b8118332269424d31cdb449d4e8ab9e73d2cf78))
* **android:** round fractional date/time steps to match Chromium ([#59617](https://github.com/okou-ai/okou/issues/59617)) ([c41b0fd](https://github.com/okou-ai/okou/commit/c41b0fdc29a8657ffd30e96adde371b0b77642e8))


### Performance Improvements

* **android:** avoid rebuilding mention catalog on open and selection ([#59611](https://github.com/okou-ai/okou/issues/59611)) ([0aea3ee](https://github.com/okou-ai/okou/commit/0aea3ee544ca6e526d5820dc0400b7b894de1d6b))

## [0.214.9](https://github.com/okou-ai/okou/compare/android-v0.214.8...android-v0.214.9) (2026-12-25)


### Bug Fixes

* **android:** send one return keystroke for a crlf line break ([#59615](https://github.com/okou-ai/okou/issues/59615)) ([9555683](https://github.com/okou-ai/okou/commit/95556836ccf5bbebcd2c91d3100166bef861f3ff))
* **chat:** simplify gmail approval cards across clients ([#59544](https://github.com/okou-ai/okou/issues/59544)) ([fb8ae1e](https://github.com/okou-ai/okou/commit/fb8ae1e5ec5bcf6d80fccebdd19ee20649d616b0))


### Refactoring

* **android:** derive open credit usage breakdowns from current snapshot ([#59623](https://github.com/okou-ai/okou/issues/59623)) ([b814c31](https://github.com/okou-ai/okou/commit/b814c3174503664b8b8b18b25df69ccad8f67fb7))
* **android:** preserve computer directory invalidations across device writes ([#59621](https://github.com/okou-ai/okou/issues/59621)) ([d1fef71](https://github.com/okou-ai/okou/commit/d1fef71d5bfb3a8ef61bce3b7aa5c8a3504f04c6))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.214.8](https://github.com/okou-ai/okou/compare/android-v0.214.7...android-v0.214.8) (2026-12-25)


### Refactoring

* **android:** isolate editor controls, attachment previews and project selection ([#59571](https://github.com/okou-ai/okou/issues/59571)) ([069bfd9](https://github.com/okou-ai/okou/commit/069bfd95d79c42b019cffe861812f9c953308521))

## [0.214.7](https://github.com/okou-ai/okou/compare/android-v0.214.6...android-v0.214.7) (2026-12-25)


### Bug Fixes

* **android:** cap covered list pane lifecycle when wide detail expands ([#59575](https://github.com/okou-ai/okou/issues/59575)) ([981b649](https://github.com/okou-ai/okou/commit/981b649c492ea669355d2ff1bb4ac11c18d5d849))
* **api:** distinguish loop triggers from actual runs ([#59614](https://github.com/okou-ai/okou/issues/59614)) ([a95f3ad](https://github.com/okou-ai/okou/commit/a95f3ada148e43f459db07c339bcd08bb77a79bd))


### Performance Improvements

* **android:** defer animation reads, cache nav shadow brushes, and fix page-pull reduced motion ([#59593](https://github.com/okou-ai/okou/issues/59593)) ([d2fb996](https://github.com/okou-ai/okou/commit/d2fb996112df81569cd8fe1ec2960f95f452830d))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.214.6](https://github.com/okou-ai/okou/compare/android-v0.214.5...android-v0.214.6) (2026-12-25)


### Performance Improvements

* **android:** overlap membership and invitation reads on initial workspace entry ([#59597](https://github.com/okou-ai/okou/issues/59597)) ([6bf27e7](https://github.com/okou-ai/okou/commit/6bf27e71ee1655fc55bab61d26fe75276cedac2e))
* **android:** reuse fuzzy query tokens across slash suggestions ([#59602](https://github.com/okou-ai/okou/issues/59602)) ([ded3ca1](https://github.com/okou-ai/okou/commit/ded3ca1bbe290cf358e89314904e9aba329d66ef))
* **android:** reuse provider mime lookups when staging pasted or dropped attachments ([#59600](https://github.com/okou-ai/okou/issues/59600)) ([3780440](https://github.com/okou-ai/okou/commit/3780440b9b16bcbe60d9dafce47cf9cd8e0624ed))

## [0.214.5](https://github.com/okou-ai/okou/compare/android-v0.214.4...android-v0.214.5) (2026-12-25)


### Refactoring

* **android:** remove unused OkouMediaThumbnail and OkouSelectionMark ([#59586](https://github.com/okou-ai/okou/issues/59586)) ([a9fe770](https://github.com/okou-ai/okou/commit/a9fe770d71fb68a5b093dd48badbf4f6857972bf))

## [0.214.4](https://github.com/okou-ai/okou/compare/android-v0.214.3...android-v0.214.4) (2026-12-25)


### Documentation

* **mobile:** finish mobile/design unification, shared ci, and ios reconnect copy ([#59471](https://github.com/okou-ai/okou/issues/59471)) ([5ee3899](https://github.com/okou-ai/okou/commit/5ee3899cf73a925797f72a29eac235d24bf331b5))


### Refactoring

* **android:** replace scalar saved-state wrappers with bounded primitives ([#59568](https://github.com/okou-ai/okou/issues/59568)) ([e182a5b](https://github.com/okou-ai/okou/commit/e182a5b4767d3b4cc6cf47405f30e2df26465828))

## [0.214.3](https://github.com/okou-ai/okou/compare/android-v0.214.2...android-v0.214.3) (2026-12-25)


### Bug Fixes

* **platform:** refine local panel agent lifecycle, subscriptions, and ui primitives ([#59468](https://github.com/okou-ai/okou/issues/59468)) ([8c43267](https://github.com/okou-ai/okou/commit/8c4326756c2ae5c5e90367e6c1c9c13aad624254))


### Performance Improvements

* **android:** defer button pressed fill animation to draw phase ([#59534](https://github.com/okou-ai/okou/issues/59534)) ([7240482](https://github.com/okou-ai/okou/commit/7240482d6f1477e2a83a46efa333913f812a9e92))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.214.2](https://github.com/okou-ai/okou/compare/android-v0.214.1...android-v0.214.2) (2026-12-25)


### Performance Improvements

* **android:** defer workspace search ground animation to draw phase and sync with transition ([#59530](https://github.com/okou-ai/okou/issues/59530)) ([9376c7b](https://github.com/okou-ai/okou/commit/9376c7bcd2723889a85872eebab33c5a8a40a808))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.214.1](https://github.com/okou-ai/okou/compare/android-v0.214.0...android-v0.214.1) (2026-12-24)


### Bug Fixes

* **android:** pre-rasterize thinking mark sweep and report lost instrumentation ([#59521](https://github.com/okou-ai/okou/issues/59521)) ([c13758f](https://github.com/okou-ai/okou/commit/c13758f6795cf5719517434417ae2ebfb12bd358))


### Refactoring

* **android:** align animations, voice playback, and page transitions ([#59505](https://github.com/okou-ai/okou/issues/59505)) ([a2cc82a](https://github.com/okou-ai/okou/commit/a2cc82a928e0a21acf6de570bcfa0d66d8bbc2fb))
* **android:** consolidate chat card button and unify shared animation clock ([#59531](https://github.com/okou-ai/okou/issues/59531)) ([f789a46](https://github.com/okou-ai/okou/commit/f789a466966eeaa182393e8bf6bc6b890fb98d82))
* **android:** decouple computer mentions and chrome profile selection from remote device models ([#59490](https://github.com/okou-ai/okou/issues/59490)) ([1197506](https://github.com/okou-ai/okou/commit/11975061f5828dfad061cc5c0c19392fec45a20c))
* **android:** extract chat list and projects into :feature:chat-list ([#59504](https://github.com/okou-ai/okou/issues/59504)) ([e3e27ef](https://github.com/okou-ai/okou/commit/e3e27ef815656ba24d5686861c648f7cf057d4a1))
* **android:** isolate slash workflow suggestions from workflow repository ([#59487](https://github.com/okou-ai/okou/issues/59487)) ([c16babf](https://github.com/okou-ai/okou/commit/c16babf61df3f74a8eb81ba9c6ea535492e5ecab))
* **android:** prune stale check-compose-effects allowlists and add stale-entry check ([#59516](https://github.com/okou-ai/okou/issues/59516)) ([eb3148e](https://github.com/okou-ai/okou/commit/eb3148e8a87409ecd2f9236a03e094c168c2566f))
* **android:** remove avoidable lint suppressions for Scaffold, FirebaseInitProvider, and thinking_texture ([#59493](https://github.com/okou-ai/okou/issues/59493)) ([46e2f7c](https://github.com/okou-ai/okou/commit/46e2f7c44d908c66b2b15a3a007651d7ed6dfbe0))
* **android:** remove redundant unused-resource ignores and enforce cross-module usage check ([#59462](https://github.com/okou-ai/okou/issues/59462)) ([ddc5248](https://github.com/okou-ai/okou/commit/ddc5248055fdaef983433b5781c0196239b70ac2))


### Performance Improvements

* **android:** add background single-archive l1 seed to r2 gradle build cache proxy ([#59427](https://github.com/okou-ai/okou/issues/59427)) ([f992837](https://github.com/okou-ai/okou/commit/f9928373609ccb522682649be68721410de2b02e))
* **android:** eliminate thinking mark offscreen layer and pause underlay clock ([#59470](https://github.com/okou-ai/okou/issues/59470)) ([36d47c6](https://github.com/okou-ai/okou/commit/36d47c662475572a197243be3ab4aaa872ad539b))
* **android:** isolate conversation route scroll recompositions and lazily mount work disclosure ([#59489](https://github.com/okou-ai/okou/issues/59489)) ([56b1d0f](https://github.com/okou-ai/okou/commit/56b1d0fb26cb443d5ec258581b5a3c0ab2b9cf1f))
* **android:** replace androidview avatar avd with scroll-pausing compose canvas ([#59426](https://github.com/okou-ai/okou/issues/59426)) ([2e949c3](https://github.com/okou-ai/okou/commit/2e949c3b728df97a214bdfe6c8eeac44117d9053))
* **ci:** add background single-archive l1 seed to r2 sccache proxy ([#59511](https://github.com/okou-ai/okou/issues/59511)) ([8eeb068](https://github.com/okou-ai/okou/commit/8eeb068ff1d9108ed78d6c7cb1056e86c2b7cc9d))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.214.0](https://github.com/okou-ai/okou/compare/android-v0.213.3...android-v0.214.0) (2026-12-24)


### Features

* add svc:local-agent and local panel coding agent status and approvals ([#59411](https://github.com/okou-ai/okou/issues/59411)) ([945e959](https://github.com/okou-ai/okou/commit/945e959145ee75cf48a445d5e6e954ea2ecb4b11))
* **android:** animate chat list project folder badges and concentric cutouts ([#59412](https://github.com/okou-ai/okou/issues/59412)) ([009aba7](https://github.com/okou-ai/okou/commit/009aba7fa87d934b93a63f361c0a4cc1c4b5dada))
* **android:** select and preserve chrome profiles on computer mentions ([#59362](https://github.com/okou-ai/okou/issues/59362)) ([ad014d6](https://github.com/okou-ai/okou/commit/ad014d6fd4d6d96baf8ded636ef5da4b0deaf88d))
* **android:** select workspace skills alongside slash workflows ([#59077](https://github.com/okou-ai/okou/issues/59077)) ([a57b3b6](https://github.com/okou-ai/okou/commit/a57b3b6fabecb2c00165426d033cea159a88b4c2))
* sort computers by recent personal access on web, ios and android ([#59347](https://github.com/okou-ai/okou/issues/59347)) ([f9b2694](https://github.com/okou-ai/okou/commit/f9b2694aa01582d64884694ea2eba8fd04e4841d))


### Bug Fixes

* **android:** align reply cards and tables symmetrically to page inset ([#59381](https://github.com/okou-ai/okou/issues/59381)) ([9cb1307](https://github.com/okou-ai/okou/commit/9cb1307ad16f29e9b6e9c9768e0a584bc19f3c41))
* **android:** eliminate maven mirror stats and single-flight races ([#59351](https://github.com/okou-ai/okou/issues/59351)) ([a895c9c](https://github.com/okou-ai/okou/commit/a895c9c7e7a68ae1efa8fef0c2df63f75da4322d))
* **android:** let lists run on behind floating bars and add a way back to the chat ([#59176](https://github.com/okou-ai/okou/issues/59176)) ([ddad7fa](https://github.com/okou-ai/okou/commit/ddad7fa78e6e6a9f25b839341f14c6334f440a92))
* **android:** move preview-only status into details across media viewers ([#59266](https://github.com/okou-ai/okou/issues/59266)) ([28214aa](https://github.com/okou-ai/okou/commit/28214aac249e2a032b7780b4dd51cea4b41be7dc))
* **android:** unify system bar styling and theme content color across windows ([#59401](https://github.com/okou-ai/okou/issues/59401)) ([2c3f82a](https://github.com/okou-ai/okou/commit/2c3f82a36965935891cbb196762c0e8e351d5460))
* **chat:** fit tall phone screenshots in inline galleries ([#59338](https://github.com/okou-ai/okou/issues/59338)) ([c4d8495](https://github.com/okou-ai/okou/commit/c4d8495aa536e9c223c95bc51d68a2b46cd32040))
* **chat:** preserve inline media and render explicit image layouts across clients ([#59410](https://github.com/okou-ai/okou/issues/59410)) ([bb203e0](https://github.com/okou-ai/okou/commit/bb203e0165408d7dc0d673be68bbc73ed2d1cc78))
* **chat:** reuse full-size previews when switching gallery images ([#59400](https://github.com/okou-ai/okou/issues/59400)) ([5bd3628](https://github.com/okou-ai/okou/commit/5bd3628d01ac76d0be6840950e1bf640fea95127))
* **chat:** scope unread indicators to the requested project ([#59342](https://github.com/okou-ai/okou/issues/59342)) ([0a27ac0](https://github.com/okou-ai/okou/commit/0a27ac0a34b55f97d03b3ab8360741407e8d5e64))
* **ios:** keep gmail drafts readable during send confirmation ([#59276](https://github.com/okou-ai/okou/issues/59276)) ([596155c](https://github.com/okou-ai/okou/commit/596155c9643261a0c208355cfd13ba79ca851945))


### CI

* **android:** require full checks for android releases in the merge queue ([#59409](https://github.com/okou-ai/okou/issues/59409)) ([96d583d](https://github.com/okou-ai/okou/commit/96d583d933cc9903737615516a9efd106818571a))


### Documentation

* **android:** fix adaptive panel components link in composer design doc ([#59449](https://github.com/okou-ai/okou/issues/59449)) ([bc8ac85](https://github.com/okou-ai/okou/commit/bc8ac85e7cd04bb3fcb3614725172088bc2e74df))
* **android:** fix catalog memory cache link in composer design doc ([#59417](https://github.com/okou-ai/okou/issues/59417)) ([b73119e](https://github.com/okou-ai/okou/commit/b73119e74dc87b2a5bd53835b6a3d45471b4ccc2))
* **mobile:** migrate settings, models, credits, and notifications specs to mobile/design/features ([#59425](https://github.com/okou-ai/okou/issues/59425)) ([e4dfdbf](https://github.com/okou-ai/okou/commit/e4dfdbf8ecadd0e43cb614ad9279a3142164eee7))
* **mobile:** unify shared layout, navigation, and components specs in mobile/design/shared ([#59386](https://github.com/okou-ai/okou/issues/59386)) ([92db0df](https://github.com/okou-ai/okou/commit/92db0dfd05ff3445ef576bd2c2cd064710111238))
* **mobile:** unify shared state, caching, retry, and feedback rules in mobile/design/shared ([#59325](https://github.com/okou-ai/okou/issues/59325)) ([c969c3f](https://github.com/okou-ai/okou/commit/c969c3f78567d4f54664c451b21cbd4896ff9bfe))


### Refactoring

* **android:** isolate chat list reads and tests from composer and workspace state ([#59369](https://github.com/okou-ai/okou/issues/59369)) ([51406c9](https://github.com/okou-ai/okou/commit/51406c98e408ee010d5d7a903c4471e601fd0a17))
* **android:** isolate composer dependencies on history and workspace services ([#59364](https://github.com/okou-ai/okou/issues/59364)) ([bd21f0d](https://github.com/okou-ai/okou/commit/bd21f0d2832feecf10502942e69a0f7221e098f1))
* **android:** migrate app shortcut icons from material symbols to lucide ([#59459](https://github.com/okou-ai/okou/issues/59459)) ([4df38fa](https://github.com/okou-ai/okou/commit/4df38faa6c8a915d316838846838c2c00ca67a84))
* **android:** rename misleading build and build-test ci jobs ([#59336](https://github.com/okou-ai/okou/issues/59336)) ([04f4943](https://github.com/okou-ai/okou/commit/04f4943fa546a8b35a9f51abae444df3bcc81628))
* omit placeholder rows for empty expanded projects on web, ios, and android ([#59275](https://github.com/okou-ai/okou/issues/59275)) ([1b3cf34](https://github.com/okou-ai/okou/commit/1b3cf34125ccd1247da498cd500d12f23f35f849))


### Performance Improvements

* **android:** audit infinite animation frame loops in static compose checks ([#59376](https://github.com/okou-ai/okou/issues/59376)) ([97f2d38](https://github.com/okou-ai/okou/commit/97f2d3884837d328f7b43705fccaf77eb0f6182f))
* **android:** ban modifier.composed in static compose checks ([#59374](https://github.com/okou-ai/okou/issues/59374)) ([fdcdc42](https://github.com/okou-ai/okou/commit/fdcdc426e751e90edab1c7f552cd2373139aa6a2))
* **android:** cache inline code chips geometry and prewarm geist typefaces ([#59380](https://github.com/okou-ai/okou/issues/59380)) ([af66ade](https://github.com/okou-ai/okou/commit/af66ade6ee5f43b3e5313af35bd4c72f855b946a))
* **android:** eliminate per-frame draw allocations, per-word blur overhead, and 60fps voice polling ([#59378](https://github.com/okou-ai/okou/issues/59378)) ([dc5d823](https://github.com/okou-ai/okou/commit/dc5d823c4873310d7e191f593974bbf4c1e7a57c))
* **android:** optimize for you card layers, intrinsic layout, and ground ([#59365](https://github.com/okou-ai/okou/issues/59365)) ([52f3707](https://github.com/okou-ai/okou/commit/52f3707605ffcb7a9812938734fb67f5c681f664))
* **android:** reduce per-row modifier, effect, and badge overhead in chat lists and result cards ([#59366](https://github.com/okou-ai/okou/issues/59366)) ([74d92ea](https://github.com/okou-ai/okou/commit/74d92eac555c016c50c10961901d3d6b1da92de9))
* **android:** remove draw-phase text layout and pre-scroll in send motion ([#59367](https://github.com/okou-ai/okou/issues/59367)) ([a5095a3](https://github.com/okou-ai/okou/commit/a5095a3039e41136eb17ae2b31661c82bc1d834f))
* **android:** restrict jni cache key to reachable non-dev crate inputs ([#59324](https://github.com/okou-ai/okou/issues/59324)) ([82e1288](https://github.com/okou-ai/okou/commit/82e1288602dd25416d024100e75616e165203969))
* **android:** right-size message artifact covers and computer drawables ([#59383](https://github.com/okou-ai/okou/issues/59383)) ([d2e6b0f](https://github.com/okou-ai/okou/commit/d2e6b0fa95e5032de3e219f54a3111071838434a))
* **android:** seed robolectric jars and eliminate maven-central-v1 head 404 ([#59315](https://github.com/okou-ai/okou/issues/59315)) ([e05d80b](https://github.com/okou-ai/okou/commit/e05d80b8eb583af4a796c8941b001d3fa0f9712b))
* **android:** share shimmer animation clock and stop reduced-motion loops ([#59237](https://github.com/okou-ai/okou/issues/59237)) ([af5f51e](https://github.com/okou-ai/okou/commit/af5f51e0af1b70749066dcd194a1c3fba32cb479))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.213.3](https://github.com/okou-ai/okou/compare/android-v0.213.2...android-v0.213.3) (2026-12-24)


### Bug Fixes

* **app:** clarify which gmail inbox a workflow will watch ([#59290](https://github.com/okou-ai/okou/issues/59290)) ([fa334a6](https://github.com/okou-ai/okou/commit/fa334a6aea6f9c8cc19d09226733b84de63b6964))


### Performance Improvements

* **android:** add session-scoped lru cache for settled reply markdown ([#59274](https://github.com/okou-ai/okou/issues/59274)) ([4f093a5](https://github.com/okou-ai/okou/commit/4f093a5e82d513b00ebb55e519a874f5ff813272))
* **android:** disable duplicate gradle build cache pushes on non-zero shards ([#59310](https://github.com/okou-ai/okou/issues/59310)) ([7d765bf](https://github.com/okou-ai/okou/commit/7d765bff106722173e17eb6bf7a23e0fccdd855d))
* **android:** fix markdown table sizing, cjk wrapping, and width measurement jank ([#59269](https://github.com/okou-ai/okou/issues/59269)) ([a451358](https://github.com/okou-ai/okou/commit/a451358e411b755db18c38133faf3d36981402b2))
* **android:** split chat composer below art jit limit and optimize surface layout ([#59289](https://github.com/okou-ai/okou/issues/59289)) ([6a2aebf](https://github.com/okou-ai/okou/commit/6a2aebfa8c240a5f1f3a75eb7484042fd75431fd))

## [0.213.2](https://github.com/okou-ai/okou/compare/android-v0.213.1...android-v0.213.2) (2026-12-24)


### Documentation

* **mobile:** migrate shared foundations and motion specs to mobile/design/shared ([#59267](https://github.com/okou-ai/okou/issues/59267)) ([94daacc](https://github.com/okou-ai/okou/commit/94daaccec0d2a232a59b5d68314866d0f790da9d))


### Performance Improvements

* **android:** rebalance device shards, stabilize lint ci version, and sparse-checkout node builds ([#59273](https://github.com/okou-ai/okou/issues/59273)) ([8dfbd08](https://github.com/okou-ai/okou/commit/8dfbd08d89bff648027b9070dca929e6df4dbb6e))

## [0.213.1](https://github.com/okou-ai/okou/compare/android-v0.213.0...android-v0.213.1) (2026-12-24)


### Refactoring

* **android:** host chat, reply fork and for you input in the workspace ([#59051](https://github.com/okou-ai/okou/issues/59051)) ([2d67ef1](https://github.com/okou-ai/okou/commit/2d67ef15950a7506761e7db2b2c331f50d748a36))

## [0.213.0](https://github.com/okou-ai/okou/compare/android-v0.212.0...android-v0.213.0) (2026-12-24)


### Features

* **android:** keep financial links inline in the play build ([#59203](https://github.com/okou-ai/okou/issues/59203)) ([8e7708c](https://github.com/okou-ai/okou/commit/8e7708cf641353c120eb518b7adeea35be8f758c))


### Performance Improvements

* **android:** cache thinking mark texture bitmap and sweep brush ([#59230](https://github.com/okou-ai/okou/issues/59230)) ([ddec378](https://github.com/okou-ai/okou/commit/ddec3789364587012fad4da1787bbf2117242b47))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.212.0](https://github.com/okou-ai/okou/compare/android-v0.211.0...android-v0.212.0) (2026-12-24)


### Features

* **android:** insert configured generation templates from chat options ([#59076](https://github.com/okou-ai/okou/issues/59076)) ([1745dc0](https://github.com/okou-ai/okou/commit/1745dc0c86004f2ff31a10de7605caed30962b4e))


### Bug Fixes

* **android:** align badge cutouts with unread dot and spinner in rtl ([#59171](https://github.com/okou-ai/okou/issues/59171)) ([b16ec37](https://github.com/okou-ai/okou/commit/b16ec371cb400a78f295d0933a6de21219763655))
* **android:** mirror maven central artifacts through the r2 ci proxy ([#59185](https://github.com/okou-ai/okou/issues/59185)) ([fa3c1f7](https://github.com/okou-ai/okou/commit/fa3c1f7c9b14298f0419461d4a917eee96e5478d))
* **chat:** fit gallery previews to images and group similar heights ([#59157](https://github.com/okou-ai/okou/issues/59157)) ([4fb3e38](https://github.com/okou-ai/okou/commit/4fb3e38c1bdf2cd4bbde781689a8fb27ca857e2c))


### CI

* **android:** check capture cache access earlier and handle the system ui startup dialog ([#59175](https://github.com/okou-ai/okou/issues/59175)) ([b6bdeb5](https://github.com/okou-ai/okou/commit/b6bdeb5d6b962f6363f07922a179392fc0f6f209))


### Documentation

* **mobile:** establish mobile/design with unified principles, linter, and ci routing ([#59228](https://github.com/okou-ai/okou/issues/59228)) ([2f84a22](https://github.com/okou-ai/okou/commit/2f84a22e3d8a056a0a54f9842bb7ffcd5f52e6e6))

## [0.211.0](https://github.com/okou-ai/okou/compare/android-v0.210.0...android-v0.211.0) (2026-12-24)


### Features

* **app:** shorten onboarding for developer landing page visitors ([#58962](https://github.com/okou-ai/okou/issues/58962)) ([26c5ed0](https://github.com/okou-ai/okou/commit/26c5ed026e621d97d10e69d384db63d7c4125e62))


### Documentation

* align android and ios design docs around shared mobile contracts ([#59163](https://github.com/okou-ai/okou/issues/59163)) ([57122b7](https://github.com/okou-ai/okou/commit/57122b790082595e109998eb301938d9450a9364))

## [0.210.0](https://github.com/okou-ai/okou/compare/android-v0.209.0...android-v0.210.0) (2026-12-24)


### Features

* **android:** mention computers and project artifacts in chat ([#59080](https://github.com/okou-ai/okou/issues/59080)) ([72bb5e6](https://github.com/okou-ai/okou/commit/72bb5e6964440817034336c829e6e03200eb96ba))


### Bug Fixes

* **android:** keep the project folder in lucide throughout the fold ([#59143](https://github.com/okou-ai/okou/issues/59143)) ([d515132](https://github.com/okou-ai/okou/commit/d51513278cf47ab08b8d41f5cb87fcd9cea86ddb))
* **android:** show connector fields before setup instructions ([#59137](https://github.com/okou-ai/okou/issues/59137)) ([b32f8e5](https://github.com/okou-ai/okou/commit/b32f8e563738b23eb07d3b6277783a9dc96b5037))


### Refactoring

* retire legacy remote device directory readers outside ios ([#59084](https://github.com/okou-ai/okou/issues/59084)) ([15d99fc](https://github.com/okou-ai/okou/commit/15d99fc818fd9e52e07d3bfa4eae8adf90827e96))

## [0.209.0](https://github.com/okou-ai/okou/compare/android-v0.208.0...android-v0.209.0) (2026-12-24)


### Features

* **android:** mention workspace files and folders in project chats ([#59075](https://github.com/okou-ai/okou/issues/59075)) ([b1372aa](https://github.com/okou-ai/okou/commit/b1372aaa9289a4760b4ba85c41ff1d970696cd4c))
* **android:** open bound references and links in user messages ([#59078](https://github.com/okou-ai/okou/issues/59078)) ([97855db](https://github.com/okou-ai/okou/commit/97855db6ada1aca5ced9634b8355ea9de00ca56a))
* **android:** show reply thumbnails below the preview ([#59082](https://github.com/okou-ai/okou/issues/59082)) ([1dcc1c8](https://github.com/okou-ai/okou/commit/1dcc1c86615f64e95ebcfa065430cb0a04304d2e))
* **android:** unify app updates for google play and website installs ([#58995](https://github.com/okou-ai/okou/issues/58995)) ([d7ac819](https://github.com/okou-ai/okou/commit/d7ac819203eb3e697d22397fdcc02b821e313747))


### Performance Improvements

* **android:** reuse conversation day labels while streaming replies ([#59128](https://github.com/okou-ai/okou/issues/59128)) ([348c264](https://github.com/okou-ai/okou/commit/348c264c95779ef2c302bd53d7df656644d97c1f))

## [0.208.0](https://github.com/okou-ai/okou/compare/android-v0.207.0...android-v0.208.0) (2026-12-24)


### Features

* **android:** enable timed run debug logs in developer options ([#59022](https://github.com/okou-ai/okou/issues/59022)) ([3d3d423](https://github.com/okou-ai/okou/commit/3d3d4237afa91c3a2f909ead95afdeb7c752a5bb))

## [0.207.0](https://github.com/okou-ai/okou/compare/android-v0.206.0...android-v0.207.0) (2026-12-23)


### Features

* **android:** align the app with the ios design and add a design system ([#58782](https://github.com/okou-ai/okou/issues/58782)) ([a5b7def](https://github.com/okou-ai/okou/commit/a5b7deff5427ea97b27c61f621973027ebc2525e))
* **android:** review and approve gmail workflow triggers in chat ([#59024](https://github.com/okou-ai/okou/issues/59024)) ([7c5aeca](https://github.com/okou-ai/okou/commit/7c5aecaf06830ba3484ad91e537a39251f9c7fe6))


### Bug Fixes

* **android:** count draft reference names and paths in unicode code points ([#59058](https://github.com/okou-ai/okou/issues/59058)) ([032b8b0](https://github.com/okou-ai/okou/commit/032b8b0144176d9fe04be79b6261b14e399d72d4))
* **android:** finish artifact paging and report only the final refresh failure ([#59048](https://github.com/okou-ai/okou/issues/59048)) ([077a34d](https://github.com/okou-ai/okou/commit/077a34dce633d9ea0251f574b0e0b6d15fc8e6a5))
* **android:** keep reply galleries stable while media loads and streams ([#59026](https://github.com/okou-ai/okou/issues/59026)) ([2237dcc](https://github.com/okou-ai/okou/commit/2237dcc6db4474489faf4a14d7dad21c49f8f741))
* **android:** protect annotated images and run-only attachments ([#58953](https://github.com/okou-ai/okou/issues/58953)) ([4074b5c](https://github.com/okou-ai/okou/commit/4074b5c98680c8d161f0d3480149ed3638afbcc9))
* **android:** refresh the active draft on foreground reconnect ([#59046](https://github.com/okou-ai/okou/issues/59046)) ([8f42cf1](https://github.com/okou-ai/okou/commit/8f42cf1dd0180272cd1300c7cb1ab28a063fc2f4))


### Refactoring

* **android:** own selected conversation history in the workspace ([#59052](https://github.com/okou-ai/okou/issues/59052)) ([ffc93d1](https://github.com/okou-ai/okou/commit/ffc93d104113741a408d9df4c291ca9876c43159))
* retire the vm6.ai preview domain ([#59067](https://github.com/okou-ai/okou/issues/59067)) ([525723d](https://github.com/okou-ai/okou/commit/525723d518938fcd6b2bdefaa4a9bf374f9f8358))


### Performance Improvements

* **android:** use parallel gc for release and play ci builds ([#59057](https://github.com/okou-ai/okou/issues/59057)) ([56e2e98](https://github.com/okou-ai/okou/commit/56e2e98394aca8a5fd1d9e41a71e63a6ef89de74))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.206.0](https://github.com/okou-ai/okou/compare/android-v0.205.0...android-v0.206.0) (2026-12-23)


### Features

* **android:** choose and display visualization preferences in chat ([#58950](https://github.com/okou-ai/okou/issues/58950)) ([48927f6](https://github.com/okou-ai/okou/commit/48927f6eff6dce802dec1950e8364746c6b56fee))
* **android:** show inline reference types across the composer and user messages ([#58954](https://github.com/okou-ai/okou/issues/58954)) ([52a7066](https://github.com/okou-ai/okou/commit/52a7066839c6f6531a62f7ae7b3722e5507cca30))


### Bug Fixes

* **android:** check the current input mode when restoring action focus ([#59042](https://github.com/okou-ai/okou/issues/59042)) ([c0899dd](https://github.com/okou-ai/okou/commit/c0899dd59421e0fe037f277ef40a63cd16bf59d9))
* **android:** detect saved-state calls in kotlin string templates ([#59040](https://github.com/okou-ai/okou/issues/59040)) ([70fe5df](https://github.com/okou-ai/okou/commit/70fe5df3e217241481e08446e7bdbb0ecc7f3840))
* **android:** preserve loaded credit usage and reading position on refresh ([#59049](https://github.com/okou-ai/okou/issues/59049)) ([5a4ed2b](https://github.com/okou-ai/okou/commit/5a4ed2bae576826aed4d52729e16a083f55053f8))
* **android:** refresh open computer approval cards when grants expire ([#59044](https://github.com/okou-ai/okou/issues/59044)) ([21ac0cb](https://github.com/okou-ai/okou/commit/21ac0cbdea07acd745f0d059f575e261174c04ff))
* **android:** render static html in conversation share previews ([#59023](https://github.com/okou-ai/okou/issues/59023)) ([cc3c8fb](https://github.com/okou-ai/okou/commit/cc3c8fb183d345235e536ab78776f7d9e9b4ccb4))
* **android:** show readable html previews in workspace search ([#59025](https://github.com/okou-ai/okou/issues/59025)) ([7a19824](https://github.com/okou-ai/okou/commit/7a19824002b4c16d9ebc456fb3c3c2efbf7c1e85))
* **android:** update gmail attachment cards when another device approves ([#59021](https://github.com/okou-ai/okou/issues/59021)) ([7572280](https://github.com/okou-ai/okou/commit/7572280a378907816ebae57358de1dcdbcae69a8))


### Refactoring

* **android:** share computer policy mapping between the directory and approvals ([#59043](https://github.com/okou-ai/okou/issues/59043)) ([15ce009](https://github.com/okou-ai/okou/commit/15ce009d3d35cf5b7d347cc63fbe27ee10dabbdd))
* **android:** share tab sizing and keyboard navigation for workflows and credit usage ([#59045](https://github.com/okou-ai/okou/issues/59045)) ([3bece9a](https://github.com/okou-ai/okou/commit/3bece9a0db72ec8268a101c0364636a9e590862e))
* **runner:** remove http header and body capture from network logs ([#58978](https://github.com/okou-ai/okou/issues/58978)) ([371bd82](https://github.com/okou-ai/okou/commit/371bd82682bd6faf4f44267b83af02f34b3250d6))


### Performance Improvements

* **android:** reuse gradle initialization outputs in the r2 dependency cache ([#59018](https://github.com/okou-ai/okou/issues/59018)) ([6eac108](https://github.com/okou-ai/okou/commit/6eac108c70bf3cfcb0abbcb104f72aab20abf4fe))

## [0.205.0](https://github.com/okou-ai/okou/compare/android-v0.204.0...android-v0.205.0) (2026-12-23)


### Features

* **android:** import desktop skills into the workflow catalog ([#58993](https://github.com/okou-ai/okou/issues/58993)) ([5fab1da](https://github.com/okou-ai/okou/commit/5fab1dad862ceaa5dd7a010ed1fc690cd845a014))


### Bug Fixes

* **android:** show notification switch failures in the active pane ([#58908](https://github.com/okou-ai/okou/issues/58908)) ([d787f1b](https://github.com/okou-ai/okou/commit/d787f1b147a17536408dfc1235dbf951b1ec3a59))


### Refactoring

* **chat:** remove composer image annotation ([#58964](https://github.com/okou-ai/okou/issues/58964)) ([1f729c5](https://github.com/okou-ai/okou/commit/1f729c59278a9bb25692cf4e91a583c41b36e720))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.204.0](https://github.com/okou-ai/okou/compare/android-v0.203.1...android-v0.204.0) (2026-12-23)


### Features

* **android:** add the shared design system components ([#58809](https://github.com/okou-ai/okou/issues/58809)) ([02617de](https://github.com/okou-ai/okou/commit/02617deaeb9c239c529e0c85e77960160b077394))
* **android:** manage workflow sharing, deletion and supporting files ([#58853](https://github.com/okou-ai/okou/issues/58853)) ([7f02b16](https://github.com/okou-ai/okou/commit/7f02b16578b72e98b9126255ff28408e9aac7469))
* **chat:** show inline images and videos in responsive galleries ([#58781](https://github.com/okou-ai/okou/issues/58781)) ([4eaa644](https://github.com/okou-ai/okou/commit/4eaa6445e343b636a4ead5a5991ceccdb2a2bcb5))


### Bug Fixes

* **android:** refresh organization details and visible credits on realtime updates ([#58905](https://github.com/okou-ai/okou/issues/58905)) ([c7b1305](https://github.com/okou-ai/okou/commit/c7b130543d7ddf675e530ccb90d89e0a522a695b))
* **android:** refresh workflows and chat automations on realtime changes ([#58872](https://github.com/okou-ai/okou/issues/58872)) ([96270d0](https://github.com/okou-ai/okou/commit/96270d059dd59898fb3b23603d14a56e1a72930a))


### CI

* **android:** publish to google play internal testing with release please ([#58968](https://github.com/okou-ai/okou/issues/58968)) ([5985703](https://github.com/okou-ai/okou/commit/598570321a35ca00ced40483a1edf37030097b3f))


### Refactoring

* **android:** decouple the composer from chat list state and callbacks ([#58956](https://github.com/okou-ai/okou/issues/58956)) ([251063c](https://github.com/okou-ai/okou/commit/251063ca62c7ba05665bec3c1bd0089d829f82cc))

## [0.203.1](https://github.com/okou-ai/okou/compare/android-v0.203.0...android-v0.203.1) (2026-12-23)


### Bug Fixes

* **android:** end hosted presentation loads on certificate errors ([#58897](https://github.com/okou-ai/okou/issues/58897)) ([e22b06e](https://github.com/okou-ai/okou/commit/e22b06e8563a85019ceb08d40285885c207d61c2))
* **android:** give clerk security and account details the full available height ([#58907](https://github.com/okou-ai/okou/issues/58907)) ([a0ab06e](https://github.com/okou-ai/okou/commit/a0ab06eb38b6ec2d6b0c5fe22ae3d519f851ac1e))
* **android:** preserve cross-device references in chat drafts ([#58501](https://github.com/okou-ai/okou/issues/58501)) ([1f7a30a](https://github.com/okou-ai/okou/commit/1f7a30af79a8ed4ac4315480fadc8d93f1fc4e69))
* **android:** refresh instructions and model preferences on member changes ([#58904](https://github.com/okou-ai/okou/issues/58904)) ([64807be](https://github.com/okou-ai/okou/commit/64807be748a6333cbf60a4c971b3950481274a55))
* **android:** remove speculative notices and clarify save failures ([#58882](https://github.com/okou-ai/okou/issues/58882)) ([96a5a49](https://github.com/okou-ai/okou/commit/96a5a49a3fe915d2239b36e2898bc8c4ee047753))


### CI

* **android:** preserve jni cache hits and move source checks to lint ([#58893](https://github.com/okou-ai/okou/issues/58893)) ([694b54f](https://github.com/okou-ai/okou/commit/694b54f0c132db1dc05440a934d7ad4bbadad07d))


### Refactoring

* **android:** move chat history warming to the workspace ([#58955](https://github.com/okou-ai/okou/issues/58955)) ([4297757](https://github.com/okou-ai/okou/commit/42977570ad3be52bd44954541c349d5fc4ec5953))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.203.0](https://github.com/okou-ai/okou/compare/android-v0.202.1...android-v0.203.0) (2026-12-23)


### Features

* support both remote device kind formats across clients ([#58877](https://github.com/okou-ai/okou/issues/58877)) ([dd2aafc](https://github.com/okou-ai/okou/commit/dd2aafc0a6287cf153965e2fda3db78d192781a4))


### Bug Fixes

* **android:** keep connector permission choices and apply stable during back navigation ([#58896](https://github.com/okou-ai/okou/issues/58896)) ([a91132a](https://github.com/okou-ai/okou/commit/a91132a186f3843ba2d4a8f56f07c0c9bb828d1b))
* limit batch chat history sync to web startup and mobile foreground entry ([#58889](https://github.com/okou-ai/okou/issues/58889)) ([eec6b2d](https://github.com/okou-ai/okou/commit/eec6b2dce7d5fb5b11bd5f9ff87a9db393085b9c))
* **workflows:** confirm the gmail mailbox before activating triggers ([#58821](https://github.com/okou-ai/okou/issues/58821)) ([4399804](https://github.com/okou-ai/okou/commit/43998043b0735c0a3bb562db5a2b58aec3d931ce))


### Performance Improvements

* **android:** remove redundant device test waits and rebalance shards ([#58892](https://github.com/okou-ai/okou/issues/58892)) ([d70e4ec](https://github.com/okou-ai/okou/commit/d70e4ecf616e34855ef741fe1c772344c123e22b))

## [0.202.1](https://github.com/okou-ai/okou/compare/android-v0.202.0...android-v0.202.1) (2026-12-23)


### Refactoring

* **android:** isolate external conversation actions and overlays ([#58876](https://github.com/okou-ai/okou/issues/58876)) ([98b7b41](https://github.com/okou-ai/okou/commit/98b7b413f741fc0f8ee153dffb9a4427a9125b34))

## [0.202.0](https://github.com/okou-ai/okou/compare/android-v0.201.1...android-v0.202.0) (2026-12-23)


### Features

* **mobile:** review gmail attachments inline and resume chat once ([#58808](https://github.com/okou-ai/okou/issues/58808)) ([7c61351](https://github.com/okou-ai/okou/commit/7c61351e00337fbffa8de8263124e76e7fa8d3fb))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.201.1](https://github.com/okou-ai/okou/compare/android-v0.201.0...android-v0.201.1) (2026-12-23)


### Bug Fixes

* **android:** refresh the open workspace artifact catalog on realtime changes ([#58848](https://github.com/okou-ai/okou/issues/58848)) ([f96c360](https://github.com/okou-ai/okou/commit/f96c360bf43fdbb0f342e2d7030278c3d81b6020))


### CI

* **android:** reuse r8 cache entries across version bumps ([#58852](https://github.com/okou-ai/okou/issues/58852)) ([fd0890d](https://github.com/okou-ai/okou/commit/fd0890d92f3d7727d3c6508cbec0f2029689be1e))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.201.0](https://github.com/okou-ai/okou/compare/android-v0.200.0...android-v0.201.0) (2026-12-23)


### Features

* **android:** manage schedules, gmail filters and automation deletion ([#58832](https://github.com/okou-ai/okou/issues/58832)) ([c7629df](https://github.com/okou-ai/okou/commit/c7629df30d2f7b0b1ddaedf90489bfba3ff74741))


### Refactoring

* **android:** move conversation cards and policy into the connectors feature ([#58679](https://github.com/okou-ai/okou/issues/58679)) ([20f8581](https://github.com/okou-ai/okou/commit/20f85817f02e6e343539e18730ddad3c9d6d7672))

## [0.200.0](https://github.com/okou-ai/okou/compare/android-v0.199.1...android-v0.200.0) (2026-12-23)


### Features

* **android:** wire embedded node host jni bridge, kotlin bindings and session runtime ([#58702](https://github.com/okou-ai/okou/issues/58702)) ([7ceb446](https://github.com/okou-ai/okou/commit/7ceb446b52ab541a2d1aea3e0422f057803b6ca8))


### Bug Fixes

* **android:** share workflow commands across search, detail and chat ([#58724](https://github.com/okou-ai/okou/issues/58724)) ([94884af](https://github.com/okou-ai/okou/commit/94884afa229e93e6e71552651bce0d756db1d034))


### Performance Improvements

* **android:** stabilize ci versioncode and cache r8 outputs in r2 ([#58801](https://github.com/okou-ai/okou/issues/58801)) ([483f7eb](https://github.com/okou-ai/okou/commit/483f7ebe459bf541093fbce7e06ce5dbebeedd82))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.199.1](https://github.com/okou-ai/okou/compare/android-v0.199.0...android-v0.199.1) (2026-12-23)


### Bug Fixes

* **android:** disable language splits for the google play bundle ([#58792](https://github.com/okou-ai/okou/issues/58792)) ([be24951](https://github.com/okou-ai/okou/commit/be249518117c67c8d97c6ba53184a0dc5118b2e1))

## [0.199.0](https://github.com/okou-ai/okou/compare/android-v0.198.1...android-v0.199.0) (2026-12-23)


### Features

* **android:** isolate google play updates from the website apk updater ([#58729](https://github.com/okou-ai/okou/issues/58729)) ([1b9e921](https://github.com/okou-ai/okou/commit/1b9e9211efe13dc5575550e034f67050bfc0b843))


### CI

* **android:** retry an unreadable emulator archive once in device tests ([#58768](https://github.com/okou-ai/okou/issues/58768)) ([6a6fab4](https://github.com/okou-ai/okou/commit/6a6fab4403f5061ee2a2360a92e1090727075666))


### Performance Improvements

* **android:** expand build-test from 3 to 6 shards ([#58778](https://github.com/okou-ai/okou/issues/58778)) ([47eadd7](https://github.com/okou-ai/okou/commit/47eadd76ed63d85799ed0817c54a626611d739ba))

## [0.198.1](https://github.com/okou-ai/okou/compare/android-v0.198.0...android-v0.198.1) (2026-12-23)


### Bug Fixes

* **android:** use readable html preview text in copy reply and conversation find ([#58662](https://github.com/okou-ai/okou/issues/58662)) ([dac39f0](https://github.com/okou-ai/okou/commit/dac39f03ef0309d9caa33147d3ebeb446fad0411))


### Performance Improvements

* **android:** look up android ci r2 caches directly ([#58707](https://github.com/okou-ai/okou/issues/58707)) ([db73391](https://github.com/okou-ai/okou/commit/db73391ef748cba6c275a841c5693fe747885518))

## [0.198.0](https://github.com/okou-ai/okou/compare/android-v0.197.1...android-v0.198.0) (2026-12-22)


### Features

* **android:** add mac trackpad gestures to remote desktop ([#58688](https://github.com/okou-ai/okou/issues/58688)) ([bcc4990](https://github.com/okou-ai/okou/commit/bcc49906fad0234e1341047efa63f1c1519be67a))
* **android:** build the google play bundle separately from the website apk ([#58619](https://github.com/okou-ai/okou/issues/58619)) ([bacdc81](https://github.com/okou-ai/okou/commit/bacdc81ac0f7641e06e700756bf020884364c6b7))
* **android:** manage artifact favorites and delete owned artifacts ([#58575](https://github.com/okou-ai/okou/issues/58575)) ([bcf854d](https://github.com/okou-ai/okou/commit/bcf854d97aff4a2828733706e952ad8ec5ffdaec))
* **subscriptions:** collect usage during runs and report codex credit expiry ([#58597](https://github.com/okou-ai/okou/issues/58597)) ([fdb6294](https://github.com/okou-ai/okou/commit/fdb62946143731b195b7423f51ec597e0b08d8eb))


### Bug Fixes

* **android:** align account profile colors and keep actions together ([#58680](https://github.com/okou-ai/okou/issues/58680)) ([d99d3e2](https://github.com/okou-ai/okou/commit/d99d3e2f57281690915872b7423e98ac99656687))
* **android:** keep controls visually stable during back and paging transitions ([#58699](https://github.com/okou-ai/okou/issues/58699)) ([4ab8251](https://github.com/okou-ai/okou/commit/4ab825102109e67269e8c71ba5ca52ad4f762d66))
* **android:** warn about incomplete options share previews ([#58663](https://github.com/okou-ai/okou/issues/58663)) ([057e3ef](https://github.com/okou-ai/okou/commit/057e3ef9697005cb7d0b3ea34326e26d7719dcfd))


### Refactoring

* **android:** route chat artifact changes through the workspace ([#58675](https://github.com/okou-ai/okou/issues/58675)) ([88376a0](https://github.com/okou-ai/okou/commit/88376a0aa8b9c8ccda2468271bca4c4086e9e745))
* **android:** route for you refreshes through the workspace ([#58673](https://github.com/okou-ai/okou/issues/58673)) ([a8aa34c](https://github.com/okou-ai/okou/commit/a8aa34ce43907c7856dbf55b44536ff4a3390393))
* remove expired deployment compatibility ([#58731](https://github.com/okou-ai/okou/issues/58731)) ([e4c47bf](https://github.com/okou-ai/okou/commit/e4c47bf5141f75e12d828adf842e26029063e3bf))


### Performance Improvements

* **android:** remove non-android false triggers from ci-changed.sh ([#58692](https://github.com/okou-ai/okou/issues/58692)) ([e89af84](https://github.com/okou-ai/okou/commit/e89af84ea9432b972d276a6743d2e92f95c0df40))
* **android:** skip managed device snapshot refresh after warm boots ([#58712](https://github.com/okou-ai/okou/issues/58712)) ([024065d](https://github.com/okou-ai/okou/commit/024065de8ba6c91ef79efd335f49593b9dd14ec1))

## [0.197.1](https://github.com/okou-ai/okou/compare/android-v0.197.0...android-v0.197.1) (2026-12-22)


### Bug Fixes

* **android:** clarify how to keep advanced connector credentials ([#58625](https://github.com/okou-ai/okou/issues/58625)) ([8da0868](https://github.com/okou-ai/okou/commit/8da0868db08a003afc50f3f3ff2d4b6bcbfd6c7c))
* **android:** keep card source out of workspace search excerpts ([#58661](https://github.com/okou-ai/okou/issues/58661)) ([4088e28](https://github.com/okou-ai/okou/commit/4088e2824f000f8a706701122fa3067e59142636))


### Refactoring

* **android:** decouple chat list ordering and receipts from composer payloads ([#58649](https://github.com/okou-ai/okou/issues/58649)) ([dd0ad01](https://github.com/okou-ai/okou/commit/dd0ad01c697435c9f1b2ecd1495346025ba71cc5))
* **android:** decouple per-chat model edits from settings ([#58650](https://github.com/okou-ai/okou/issues/58650)) ([ddb8425](https://github.com/okou-ai/okou/commit/ddb84251851551fdcee68a8303332433721ace14))
* **android:** derive draft indicators outside the chat list ([#58653](https://github.com/okou-ai/okou/issues/58653)) ([92df4b8](https://github.com/okou-ai/okou/commit/92df4b84eded07a32b616ec40610b2574b073e57))
* **android:** let the workspace own the shared chat cache lease ([#58678](https://github.com/okou-ai/okou/issues/58678)) ([3143b09](https://github.com/okou-ai/okou/commit/3143b09c1be1c1f27a9f34d6dfdcafb9dd134f87))
* **android:** route connector permission changes through the workspace ([#58652](https://github.com/okou-ai/okou/issues/58652)) ([62c0cc4](https://github.com/okou-ai/okou/commit/62c0cc46c09f6dc0dcc4c6977da95e685676e2cd))
* **android:** separate chat list, selected history and warming services ([#58654](https://github.com/okou-ai/okou/issues/58654)) ([bc61b79](https://github.com/okou-ai/okou/commit/bc61b796470d418df1f3b2a0638cbe284fdef5f9))


### Performance Improvements

* **android:** bring android capture workflow to full ci cache parity ([#58651](https://github.com/okou-ai/okou/issues/58651)) ([7da3a53](https://github.com/okou-ai/okou/commit/7da3a53fa1202f4a22c820411ced7e26b74916d9))
* **android:** ship the release apk for arm64 only ([#58676](https://github.com/okou-ai/okou/issues/58676)) ([db267a7](https://github.com/okou-ai/okou/commit/db267a7601b76886b038dd0b21c4f7ba7a189ed8))


### Reverts

* **android:** remove automatic reopening after in-app updates ([#58671](https://github.com/okou-ai/okou/issues/58671)) ([acfd3af](https://github.com/okou-ai/okou/commit/acfd3af6e1ae95657a22f298eb0486d3f11b9ec3))

## [0.197.0](https://github.com/okou-ai/okou/compare/android-v0.196.4...android-v0.197.0) (2026-12-22)


### Features

* **android:** support markdown footnotes in replies and document previews ([#58496](https://github.com/okou-ai/okou/issues/58496)) ([976b39c](https://github.com/okou-ai/okou/commit/976b39c58b578377cc888c21d99a270739ac9e57))
* **android:** support write-in answers for chat choice questions ([#58594](https://github.com/okou-ai/okou/issues/58594)) ([ef2b0cf](https://github.com/okou-ai/okou/commit/ef2b0cfb0a259adb8ce99f9d8a45b469d667d1d2))


### Bug Fixes

* **android:** open the native clerk profile from account and security ([#58537](https://github.com/okou-ai/okou/issues/58537)) ([de25aab](https://github.com/okou-ai/okou/commit/de25aaba14c7599a4b94aa0083cc0abb401bf4a2))
* **android:** use bundled webpki roots for iroh relay connections ([#58588](https://github.com/okou-ai/okou/issues/58588)) ([13d866a](https://github.com/okou-ai/okou/commit/13d866a0b05e6fd21a139054c1a5f5861dfc311e))


### Performance Improvements

* **android:** share per-entry gradle build cache via r2 ([#58528](https://github.com/okou-ai/okou/issues/58528)) ([16b9495](https://github.com/okou-ai/okou/commit/16b949552002d6c92732a969378f25700e4e276b))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.196.4](https://github.com/okou-ai/okou/compare/android-v0.196.3...android-v0.196.4) (2026-12-22)


### Refactoring

* **android:** move chat resource projection into core chat ([#58553](https://github.com/okou-ai/okou/issues/58553)) ([befdecf](https://github.com/okou-ai/okou/commit/befdecf48b4698f5821ef87d334baee26b301ac5))
* **android:** share single-text preview find and reserve full match counter ([#58559](https://github.com/okou-ai/okou/issues/58559)) ([f6ea044](https://github.com/okou-ai/okou/commit/f6ea044be5792846d4a3b3aeaccd5eba717116f7))

## [0.196.3](https://github.com/okou-ai/okou/compare/android-v0.196.2...android-v0.196.3) (2026-12-22)


### Bug Fixes

* skip unfunded auto cron slots and show the last trigger outcome ([#58493](https://github.com/okou-ai/okou/issues/58493)) ([5fac48d](https://github.com/okou-ai/okou/commit/5fac48dbff8f42e3136470cbcacc553f5adb5965))


### Performance Improvements

* **android:** parallelize native libraries for signed release apks ([#58525](https://github.com/okou-ai/okou/issues/58525)) ([756c0cd](https://github.com/okou-ai/okou/commit/756c0cdaa5707f2aa6d50ff17c88e1395a8408b1))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.196.2](https://github.com/okou-ai/okou/compare/android-v0.196.1...android-v0.196.2) (2026-12-22)


### Bug Fixes

* **chat:** keep mobile mcp approvals native and clarify permissions across clients ([#58395](https://github.com/okou-ai/okou/issues/58395)) ([019611e](https://github.com/okou-ai/okou/commit/019611e86ec3101ca42bf472e12e0c017e4b4c0a))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.196.1](https://github.com/okou-ai/okou/compare/android-v0.196.0...android-v0.196.1) (2026-12-22)


### Bug Fixes

* **android:** align design specs, read-failure code, and doc guardrails ([#58436](https://github.com/okou-ai/okou/issues/58436)) ([a8aea43](https://github.com/okou-ai/okou/commit/a8aea4321491982faf4e8bea4b70615095481994))
* **android:** align for-you, workflow, instructions, and chat models on 403 eviction and coalescing ([#58456](https://github.com/okou-ai/okou/issues/58456)) ([1873ee9](https://github.com/okou-ai/okou/commit/1873ee978f009d0fa1b8266dce12450c0ce40ad2))

## [0.196.0](https://github.com/okou-ai/okou/compare/android-v0.195.0...android-v0.196.0) (2026-12-22)


### Features

* **mail:** preview emails and move drafts to trash through gmail mcp ([#58489](https://github.com/okou-ai/okou/issues/58489)) ([c3b5bd4](https://github.com/okou-ai/okou/commit/c3b5bd4687fc9b6036c24d3fc61a9893391d4993))


### Bug Fixes

* **android:** clarify the warning when turning off developer options ([#58511](https://github.com/okou-ai/okou/issues/58511)) ([382a057](https://github.com/okou-ai/okou/commit/382a05717013fedf8af23f5dbd14e63c81659a0f))
* **android:** shorten chat menus by grouping management actions ([#58478](https://github.com/okou-ai/okou/issues/58478)) ([c03be4b](https://github.com/okou-ai/okou/commit/c03be4b50fc9f8ad182318b1a0c35eadae705b21))
* **android:** skip recommended follow-ups for replies with options cards ([#58502](https://github.com/okou-ai/okou/issues/58502)) ([ef311ea](https://github.com/okou-ai/okou/commit/ef311ea1014f48cac9f7cfb43d50e9ff66ec020b))


### Refactoring

* **auth:** keep only conditional permissions in run tokens ([#58481](https://github.com/okou-ai/okou/issues/58481)) ([f7c1a21](https://github.com/okou-ai/okou/commit/f7c1a2191a937a2ae5641cdcfac0f18a4212c72f))

## [0.195.0](https://github.com/okou-ai/okou/compare/android-v0.194.0...android-v0.195.0) (2026-12-22)


### Features

* **android:** show playback progress in tappable voice bubbles ([#58453](https://github.com/okou-ai/okou/issues/58453)) ([b48748e](https://github.com/okou-ai/okou/commit/b48748e3454ba266e7f8a3eea4fda0983db68426))
* recognize restricted android node hosts across device directories ([#58417](https://github.com/okou-ai/okou/issues/58417)) ([35c7303](https://github.com/okou-ai/okou/commit/35c7303e6c0ef5cbfcd4bad4930e6d0d62d5253d))


### Refactoring

* **android:** consolidate shared utilities, resources and module dependencies ([#58475](https://github.com/okou-ai/okou/issues/58475)) ([4522c18](https://github.com/okou-ai/okou/commit/4522c18f355e9ff5ffce74d773890e6440a073b6))


### Performance Improvements

* **android:** enable r2 sccache and tighten cache key for node ci job ([#58503](https://github.com/okou-ai/okou/issues/58503)) ([50eb940](https://github.com/okou-ai/okou/commit/50eb9408ac2c92b9ece28f5474a2c9313319afce))

## [0.194.0](https://github.com/okou-ai/okou/compare/android-v0.193.0...android-v0.194.0) (2026-12-22)


### Features

* **android:** add collapsible structure views to document previews ([#58332](https://github.com/okou-ai/okou/issues/58332)) ([c378c8f](https://github.com/okou-ai/okou/commit/c378c8f7d0029a6f96264cf6d5fb60b55597b771))
* **android:** open the new project form on long press of new chat ([#58466](https://github.com/okou-ai/okou/issues/58466)) ([bec25dd](https://github.com/okou-ai/okou/commit/bec25dde31d0ce9af12d6d6b236c561478e8186a))


### Bug Fixes

* **android:** ignore r8 class-file markers when validating release mappings ([#58433](https://github.com/okou-ai/okou/issues/58433)) ([d9b1e3a](https://github.com/okou-ai/okou/commit/d9b1e3aa74600f45882a96d99d3a6185a0089178))
* **android:** keep inline options json out of copy, find and share previews ([#58412](https://github.com/okou-ai/okou/issues/58412)) ([500d9aa](https://github.com/okou-ai/okou/commit/500d9aa26c4172a35fe095439e2156f168f2ff52))
* **android:** remove the retired computers feature switch ([#58428](https://github.com/okou-ai/okou/issues/58428)) ([1118ed8](https://github.com/okou-ai/okou/commit/1118ed8563bd8ff34d54cfde3908ce12a7e0015f))
* **runner:** preserve sandbox dns and confirmed agent oom failure reasons ([#58423](https://github.com/okou-ai/okou/issues/58423)) ([e3850b6](https://github.com/okou-ai/okou/commit/e3850b68f289813fabbea1a7502673ca9043056f)) [#58416](https://github.com/okou-ai/okou/issues/58416)

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.193.0](https://github.com/okou-ai/okou/compare/android-v0.192.0...android-v0.193.0) (2026-12-22)


### Features

* **android:** reopen okou after a successful in-app update ([#58394](https://github.com/okou-ai/okou/issues/58394)) ([8767412](https://github.com/okou-ai/okou/commit/8767412c8b4f79aa9682c37eb32029445eb9e4b0))


### Refactoring

* **android:** migrate connector and remote-device read slots onto coalesced read ([#58413](https://github.com/okou-ai/okou/issues/58413)) ([b167c56](https://github.com/okou-ai/okou/commit/b167c56bb77b58ada8b71783e4ea80499b2bd085))
* **android:** move document preview overlays and actions into the artifacts feature ([#58409](https://github.com/okou-ai/okou/issues/58409)) ([5933ab2](https://github.com/okou-ai/okou/commit/5933ab2e85d434271c92152947e0e67f81c3eb90))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.192.0](https://github.com/okou-ai/okou/compare/android-v0.191.0...android-v0.192.0) (2026-12-22)


### Features

* **android:** share one iroh library between the viewer and embedded node ([#58331](https://github.com/okou-ai/okou/issues/58331)) ([4665a14](https://github.com/okou-ai/okou/commit/4665a1418f6df7444f8c0584050b9d2ffcb05f8e))
* switch displays in live remote desktop sessions ([#58294](https://github.com/okou-ai/okou/issues/58294)) ([af57176](https://github.com/okou-ai/okou/commit/af571769e2510e3222a4be8b5cc419a45743a78c))


### Bug Fixes

* **android:** retry card status reads and lock options and questions on access loss ([#58359](https://github.com/okou-ai/okou/issues/58359)) ([467f092](https://github.com/okou-ai/okou/commit/467f092c6adb45cc1f92fc9ba6a47a119e4e30ef))


### Refactoring

* **android:** migrate settings read slots onto coalesced read ([#58351](https://github.com/okou-ai/okou/issues/58351)) ([6754f43](https://github.com/okou-ai/okou/commit/6754f43f7ce380a07012e9714bbb56307d7286a7))
* **android:** move remote preview paging and rendering into the artifacts feature ([#58358](https://github.com/okou-ai/okou/issues/58358)) ([c46675f](https://github.com/okou-ai/okou/commit/c46675fc0541651235da1ea4d9420b87210521b3))


### Performance Improvements

* **android:** rebalance debug jvm unit test shard overrides ([#58350](https://github.com/okou-ai/okou/issues/58350)) ([8401d3c](https://github.com/okou-ai/okou/commit/8401d3c4c2f4041e2cceea54070c76a6c6987fc3))

### Release Dependencies

* Release of `crates/okou-node-android`

## [0.191.0](https://github.com/okou-ai/okou/compare/android-v0.190.0...android-v0.191.0) (2026-12-22)


### Features

* **android:** block remote grants for confirmed offline desktops ([#58317](https://github.com/okou-ai/okou/issues/58317)) ([5de6af7](https://github.com/okou-ai/okou/commit/5de6af739c532935c30aac8fba2bc6be639f2bb9))
* **android:** rate chat replies and explain downvotes ([#58208](https://github.com/okou-ai/okou/issues/58208)) ([522a1ad](https://github.com/okou-ai/okou/commit/522a1ad226b75976dc9e6f03346c9b42a2a0304d))
* **desktop:** control selected chrome profiles through okou desktop ([#58272](https://github.com/okou-ai/okou/issues/58272)) ([7f1b4ce](https://github.com/okou-ai/okou/commit/7f1b4ce7da156d72b1eede6aa092b63bb0b9ed7e))


### Bug Fixes

* **android:** keep reply actions stable while opening panels ([#58310](https://github.com/okou-ai/okou/issues/58310)) ([103f256](https://github.com/okou-ai/okou/commit/103f25677776032ccbfab462337ca32b398f60a7))
* **android:** restore animated image playback in the shared image loader ([#58282](https://github.com/okou-ai/okou/issues/58282)) ([7d8be28](https://github.com/okou-ai/okou/commit/7d8be28729d5d82db35d3d7531b7b8df1c149620))


### Refactoring

* **android:** add single-coroutine coalesced read primitive ([#58315](https://github.com/okou-ai/okou/issues/58315)) ([29764fe](https://github.com/okou-ai/okou/commit/29764fe179045a91a821126d0a49d73433062b6f))
* **android:** move local file previews into the artifacts feature ([#58324](https://github.com/okou-ai/okou/issues/58324)) ([5ca72b6](https://github.com/okou-ai/okou/commit/5ca72b613531af47c557c3a46b6be55d04817643))
* remove mail batch send and bounce status feature switches ([#58094](https://github.com/okou-ai/okou/issues/58094)) ([11d16d6](https://github.com/okou-ai/okou/commit/11d16d6c1055b23c762a57ff08b96cee2a68a7d7))


### Performance Improvements

* **android:** parallel-install emulator and reuse r2 snapshot for instrumentation ([#58309](https://github.com/okou-ai/okou/issues/58309)) ([31ea418](https://github.com/okou-ai/okou/commit/31ea41878c37f1650b0813682c694eaf8dec3551))

## [0.190.0](https://github.com/okou-ai/okou/compare/android-v0.189.0...android-v0.190.0) (2026-12-21)


### Features

* **android:** animate project folder and chevron with chat list expansion ([#58290](https://github.com/okou-ai/okou/issues/58290)) ([47479b1](https://github.com/okou-ai/okou/commit/47479b1551abe1f01ba9aa692465b7fd78aae3d4))


### Bug Fixes

* **android:** report update storage failures separately from download errors ([#58257](https://github.com/okou-ai/okou/issues/58257)) ([76e69df](https://github.com/okou-ai/okou/commit/76e69df0d5165ea9853a4f67d37ffa1ff0b0e6d6))

## [0.189.0](https://github.com/okou-ai/okou/compare/android-v0.188.0...android-v0.189.0) (2026-12-21)


### Features

* **android:** center workspace search directory card contents ([#58242](https://github.com/okou-ai/okou/issues/58242)) ([4a5d13a](https://github.com/okou-ai/okou/commit/4a5d13a4ba5f21441aa8a759814ebe3de5e984ef))
* **android:** connect computers and add desktop tools, system usage and device chats ([#58207](https://github.com/okou-ai/okou/issues/58207)) ([73f76da](https://github.com/okou-ai/okou/commit/73f76dab9f328544044e953567886dca89baf1ee))
* **android:** set and clear chat status emoji ([#58206](https://github.com/okou-ai/okou/issues/58206)) ([58a3bf9](https://github.com/okou-ai/okou/commit/58a3bf941f03ad4d9145fc9d0db5f36b004dafae))
* **android:** show original image details and embedded photo metadata ([#58239](https://github.com/okou-ai/okou/issues/58239)) ([a30cd06](https://github.com/okou-ai/okou/commit/a30cd061dfbae1073fd4779504ccd706905a0ca1))


### Bug Fixes

* **android:** apply required updates while verifying a cached apk ([#58256](https://github.com/okou-ai/okou/issues/58256)) ([9cfd441](https://github.com/okou-ai/okou/commit/9cfd441e4ed3729df57b87728221bb695318d9d5))
* **android:** preserve options selections and readable confirmations across clients ([#58250](https://github.com/okou-ai/okou/issues/58250)) ([618e0e5](https://github.com/okou-ai/okou/commit/618e0e536d0c87c0a2f4eac2eab8ee758664555e))
* simplify mobile batch email cards and show provider logos ([#58150](https://github.com/okou-ai/okou/issues/58150)) ([b1c414a](https://github.com/okou-ai/okou/commit/b1c414a63ba20b42a93a93482d4b3b09de0e56cf))


### Refactoring

* **android:** move archive entry previews into the artifacts feature ([#58237](https://github.com/okou-ai/okou/issues/58237)) ([03e761f](https://github.com/okou-ai/okou/commit/03e761f7b1d10111b347817c79c27ddacd7726e0))
* **node:** replace host polling with permission, session and output events ([#58115](https://github.com/okou-ai/okou/issues/58115)) ([b36b68b](https://github.com/okou-ai/okou/commit/b36b68bd48f627edd0a32455d1c4fc34e91e75d0))
* retire seven feature switches including computers at full rollout ([#58202](https://github.com/okou-ai/okou/issues/58202)) ([f250e28](https://github.com/okou-ai/okou/commit/f250e281ae81e9eaa40d9ba6ce5500fb65ef22b4))


### Performance Improvements

* **android:** enable gradle parallel execution and 4 workers in ci ([#58215](https://github.com/okou-ai/okou/issues/58215)) ([6ba221b](https://github.com/okou-ai/okou/commit/6ba221ba53f0842ad5b6093d3a662e17b6564175))

## [0.188.0](https://github.com/okou-ai/okou/compare/android-v0.187.1...android-v0.188.0) (2026-12-21)


### Features

* **android:** review gmail draft sends and resume google approvals ([#58101](https://github.com/okou-ai/okou/issues/58101)) ([81b36bc](https://github.com/okou-ai/okou/commit/81b36bc5f96cadc4c0f73d396e4f4a3d192d032c))


### Bug Fixes

* **runner:** report control heartbeat failures on run completion ([#58129](https://github.com/okou-ai/okou/issues/58129)) ([8bc00e1](https://github.com/okou-ai/okou/commit/8bc00e119d8bd7bf851d60492b507cd08f9e33e3))

## [0.187.1](https://github.com/okou-ai/okou/compare/android-v0.187.0...android-v0.187.1) (2026-12-21)


### Refactoring

* **android:** project history order and run controls in core chat ([#58168](https://github.com/okou-ai/okou/issues/58168)) ([cdc9e22](https://github.com/okou-ai/okou/commit/cdc9e221a5e44786d4b9fd21b7267656e164be08))

## [0.187.0](https://github.com/okou-ai/okou/compare/android-v0.186.0...android-v0.187.0) (2026-12-21)


### Features

* **android:** open native remote desktop and terminal sessions from computers ([#57999](https://github.com/okou-ai/okou/issues/57999)) ([9a25844](https://github.com/okou-ai/okou/commit/9a258445b19af7e3c25d0d8782877bb3da8b13e1))


### Refactoring

* **android:** move conversation history synchronization into core chat ([#58131](https://github.com/okou-ai/okou/issues/58131)) ([62e01a4](https://github.com/okou-ai/okou/commit/62e01a4d40124f2f8f7a9d3a7bea32ba931e0474))
* **android:** reconcile local chat list edits in core chat ([#58020](https://github.com/okou-ai/okou/issues/58020)) ([62d3cfc](https://github.com/okou-ai/okou/commit/62d3cfc184ace2c792c89aae43f86a5bb8a8a22a))

## [0.186.0](https://github.com/okou-ai/okou/compare/android-v0.185.0...android-v0.186.0) (2026-12-21)


### Features

* **app:** add seven styles to the 3d & technical image category ([#57592](https://github.com/okou-ai/okou/issues/57592)) ([f0c7782](https://github.com/okou-ai/okou/commit/f0c7782edcd6499e1ca1bee60d3466d4bbb09f17))

## [0.185.0](https://github.com/okou-ai/okou/compare/android-v0.184.0...android-v0.185.0) (2026-12-21)


### Features

* **app:** add six material finish styles to product & material ([#57650](https://github.com/okou-ai/okou/issues/57650)) ([a8e3cb4](https://github.com/okou-ai/okou/commit/a8e3cb499917f45c5af9cbd4349ccd6e90327896))

## [0.184.0](https://github.com/okou-ai/okou/compare/android-v0.183.0...android-v0.184.0) (2026-12-21)


### Features

* **android:** connect, reconnect and disconnect model subscription accounts ([#57975](https://github.com/okou-ai/okou/issues/57975)) ([c3fdd59](https://github.com/okou-ai/okou/commit/c3fdd59a61b38d7ac5519692b991a08027753c18))
* **android:** copy text previews, recognize developer files and wrap long lines ([#58084](https://github.com/okou-ai/okou/issues/58084)) ([2c42e66](https://github.com/okou-ai/okou/commit/2c42e667bb501272974b451a0b69edfdfebcd75c))

## [0.183.0](https://github.com/okou-ai/okou/compare/android-v0.182.1...android-v0.183.0) (2026-12-21)


### Features

* **android:** sync official template previews from core ([#58028](https://github.com/okou-ai/okou/issues/58028)) ([bcae9a9](https://github.com/okou-ai/okou/commit/bcae9a96c1bc62c8371aebd1d702905a84ded644))


### CI

* **android:** retry an unreadable release emulator image once ([#58025](https://github.com/okou-ai/okou/issues/58025)) ([c334c86](https://github.com/okou-ai/okou/commit/c334c862edfc9054b94c8288042dc8c66bbce621))


### Refactoring

* **android:** defer settings exit reset until transition completes ([#58029](https://github.com/okou-ai/okou/issues/58029)) ([4ec4339](https://github.com/okou-ai/okou/commit/4ec43398ef158a4c52ee32d06026105caabb05dc))

## [0.182.1](https://github.com/okou-ai/okou/compare/android-v0.182.0...android-v0.182.1) (2026-12-21)


### Refactoring

* **android:** remove duplicate credit usage entry from credit balance ([#58027](https://github.com/okou-ai/okou/issues/58027)) ([8fa1473](https://github.com/okou-ai/okou/commit/8fa147388762aeaf57cea4c369ddab6c5f886d1e))
* **android:** share archive and sqlite inspection and preview navigation ([#57969](https://github.com/okou-ai/okou/issues/57969)) ([305cb33](https://github.com/okou-ai/okou/commit/305cb334f14125530e8bcbb331f0d3094095169d))

## [0.182.0](https://github.com/okou-ai/okou/compare/android-v0.181.0...android-v0.182.0) (2026-12-20)


### Features

* **android:** render saved workflow recaps in conversations ([#57958](https://github.com/okou-ai/okou/issues/57958)) ([12221fc](https://github.com/okou-ai/okou/commit/12221fcfed85e1f091b0968aab543d0b8bf0c4fd))


### Refactoring

* **android:** move the chat resources screen into :feature:artifacts ([#58005](https://github.com/okou-ai/okou/issues/58005)) ([eb047bf](https://github.com/okou-ai/okou/commit/eb047bf838417f8d70c901652169f7cc7c25ddcb))
* **android:** resolve conversation artifact links in the catalog model ([#58013](https://github.com/okou-ai/okou/issues/58013)) ([9877e64](https://github.com/okou-ai/okou/commit/9877e647407b210c32031759fa325cf613b34a40))
* **android:** reuse shared strict uuid helper in push destination ([#58017](https://github.com/okou-ai/okou/issues/58017)) ([deab94b](https://github.com/okou-ai/okou/commit/deab94bc8e8c071edeb70339404f7900682b1432))
* **android:** share monogram avatars and simplify credit settings layouts ([#57995](https://github.com/okou-ai/okou/issues/57995)) ([8e79f24](https://github.com/okou-ai/okou/commit/8e79f2487d98bfb8edbd9201261fd5907f20edea))
* **android:** share settings read lifecycle and derive balance notices from visible data ([#57997](https://github.com/okou-ai/okou/issues/57997)) ([cbfc491](https://github.com/okou-ai/okou/commit/cbfc49109ab267f6f930bd3eadda7fb593d35e18))
* **android:** tighten gradle abis, centralize build defaults, and clean up helpers ([#58009](https://github.com/okou-ai/okou/issues/58009)) ([921ca92](https://github.com/okou-ai/okou/commit/921ca92862c205f94d56901e42d30ace0e80bf66))
* require current node, desktop and web clients and retire quic stream pairing ([#58008](https://github.com/okou-ai/okou/issues/58008)) ([706aaf4](https://github.com/okou-ai/okou/commit/706aaf469a4435acf8d63e5edabb1befcafc1073))

## [0.181.0](https://github.com/okou-ai/okou/compare/android-v0.180.0...android-v0.181.0) (2026-12-20)


### Features

* **android:** show full read-only credit balance, member balances, and credit usage in settings ([#57843](https://github.com/okou-ai/okou/issues/57843)) ([b546e2f](https://github.com/okou-ai/okou/commit/b546e2fa5495c50a19e46a4cac3302fd39d9d130))


### Bug Fixes

* **android:** preserve active selection during code syntax highlighting ([#57990](https://github.com/okou-ai/okou/issues/57990)) ([68828a1](https://github.com/okou-ai/okou/commit/68828a11fd49af37daa9ab53a99f7004cb6d53ec))

## [0.180.0](https://github.com/okou-ai/okou/compare/android-v0.179.0...android-v0.180.0) (2026-12-20)


### Features

* **android:** add column sorting, tabular numerals, and sqlite row filtering ([#57935](https://github.com/okou-ai/okou/issues/57935)) ([71aba93](https://github.com/okou-ai/okou/commit/71aba937754e9dbc4d20c64f11bc107ecbdde641))
* **android:** find text in markdown artifact previews ([#57965](https://github.com/okou-ai/okou/issues/57965)) ([5a369bd](https://github.com/okou-ai/okou/commit/5a369bd6b4146acd1893b1cb6d1947f0dd0bb971))


### Bug Fixes

* **android:** close recent feature drift across cards, connectors, hub, widgets, and fork ([#57959](https://github.com/okou-ai/okou/issues/57959)) ([ab83213](https://github.com/okou-ai/okou/commit/ab83213572d5794d7eb4c25a798d67409680be21))


### Refactoring

* **android:** move mcp member confirmation transport into connectors ([#57962](https://github.com/okou-ai/okou/issues/57962)) ([bb45762](https://github.com/okou-ai/okou/commit/bb457622d81f1205a4d391bdd0ad093c6e0f937d))


### Performance Improvements

* load system guides on demand instead of mounting startup skills ([#57967](https://github.com/okou-ai/okou/issues/57967)) ([a85b883](https://github.com/okou-ai/okou/commit/a85b883f6be35516bf40996d1e388b88ca7f8701))

## [0.179.0](https://github.com/okou-ai/okou/compare/android-v0.178.0...android-v0.179.0) (2026-12-20)


### Features

* **android:** handle presentation paywall upgrade links in conversation replies ([#57934](https://github.com/okou-ai/okou/issues/57934)) ([c66cb1d](https://github.com/okou-ai/okou/commit/c66cb1d2a6bb142dad5126afbd7e4c5d84d9758e))


### Bug Fixes

* **android:** preserve connector naming identity and baseline across state restoration ([#57940](https://github.com/okou-ai/okou/issues/57940)) ([cf85f7c](https://github.com/okou-ai/okou/commit/cf85f7c868ca3e4c3112e0336a3578de7f1c1206))
* **android:** preserve export save action when promoting neighbor archive ([#57938](https://github.com/okou-ai/okou/issues/57938)) ([3603433](https://github.com/okou-ai/okou/commit/3603433af899e1af6a7d7f68abe9416cbf1892db))


### Refactoring

* **android:** extract generic markdown rendering and links engine into :core:markdown ([#57929](https://github.com/okou-ai/okou/issues/57929)) ([90e6bfe](https://github.com/okou-ai/okou/commit/90e6bfe56b03f4dc0be41a5d67c3b75576c917c2))
* **android:** move composer workflow access into the workflows feature ([#57956](https://github.com/okou-ai/okou/issues/57956)) ([26b56fe](https://github.com/okou-ai/okou/commit/26b56fea6a9c891b2eb8d048104b64864ecb09ec))
* **android:** unify root time revision, date formatting, and expiry clock ([#57937](https://github.com/okou-ai/okou/issues/57937)) ([d0733c7](https://github.com/okou-ai/okou/commit/d0733c7b0582b875c3487feb23341ab5c4cd7836))

## [0.178.0](https://github.com/okou-ai/okou/compare/android-v0.177.0...android-v0.178.0) (2026-12-20)


### Features

* **android:** support elicitation input status checks and structured Q&A receipts ([#57917](https://github.com/okou-ai/okou/issues/57917)) ([64465ad](https://github.com/okou-ai/okou/commit/64465adbd38447ab78aafb4ff34654181c0701e2))


### Bug Fixes

* **android:** enforce 403 eviction, coalescing refreshes, and realtime settings sync ([#57915](https://github.com/okou-ai/okou/issues/57915)) ([72c2a3e](https://github.com/okou-ai/okou/commit/72c2a3e268c721dbc5c8885af535d5daab4a5d0a))
* **android:** set WebView MATCH_PARENT layout params and dark-mode Surface in authenticated web screen ([#57920](https://github.com/okou-ai/okou/issues/57920)) ([429f747](https://github.com/okou-ai/okou/commit/429f747045d374bf976f714241fff611f582571b))


### Refactoring

* **android:** extract :feature:updates module from :app ([#57910](https://github.com/okou-ai/okou/issues/57910)) ([7acc6a0](https://github.com/okou-ai/okou/commit/7acc6a0e6ccd8b394a93cba2cf1c4e458273bacd))

## [0.177.0](https://github.com/okou-ai/okou/compare/android-v0.176.0...android-v0.177.0) (2026-12-20)


### Features

* **android:** add open browser action to conversation overflow menu ([#57901](https://github.com/okou-ai/okou/issues/57901)) ([8b50a8a](https://github.com/okou-ai/okou/commit/8b50a8a00a09bea5febaba903dfe095227238f0b))

## [0.176.0](https://github.com/okou-ai/okou/compare/android-v0.175.0...android-v0.176.0) (2026-12-20)


### Features

* **android:** add read-only sqlite database preview ([#57840](https://github.com/okou-ai/okou/issues/57840)) ([0f0b6c6](https://github.com/okou-ai/okou/commit/0f0b6c65f62cc6ae4c53387b2f5a2c9fe2830c31))
* **android:** open cloud browser in authenticated in-app webview via clerk sso ([#57773](https://github.com/okou-ai/okou/issues/57773)) ([5e8d4f5](https://github.com/okou-ai/okou/commit/5e8d4f5110efd1ca6344c15b72af48e479c2d870))


### Bug Fixes

* **android:** unify action buttons and restore keyboard focus outlines ([#57833](https://github.com/okou-ai/okou/issues/57833)) ([ce900eb](https://github.com/okou-ai/okou/commit/ce900eb475bb14430b437434718075858b42fcf3))


### Refactoring

* **android:** move code, mermaid, and html viewers to :core:markdown and :feature:artifacts ([#57885](https://github.com/okou-ai/okou/issues/57885)) ([ce20040](https://github.com/okou-ai/okou/commit/ce20040647f8718e10e640195e55454ea78d9e1e))

## [0.175.0](https://github.com/okou-ai/okou/compare/android-v0.174.0...android-v0.175.0) (2026-12-20)


### Features

* **android:** add unified find and filter inside artifact previews ([#57836](https://github.com/okou-ai/okou/issues/57836)) ([062809d](https://github.com/okou-ai/okou/commit/062809d16cdb2f00b9f0143190238ff5b4afef33))
* **android:** support gmail attachment picker chat card ([#57860](https://github.com/okou-ai/okou/issues/57860)) ([87e2e2c](https://github.com/okou-ai/okou/commit/87e2e2c05a36e5d1a7aeb4343582b51454ea0556))


### Bug Fixes

* **android:** isolate full-viewport pager bring-into-view, focus, and settlement ([#57844](https://github.com/okou-ai/okou/issues/57844)) ([4886ba1](https://github.com/okou-ai/okou/commit/4886ba11b72ce7156d27415342db02c46d550705))

## [0.174.0](https://github.com/okou-ai/okou/compare/android-v0.173.0...android-v0.174.0) (2026-12-19)


### Features

* **android,api:** support native app authorization for strava ([#57834](https://github.com/okou-ai/okou/issues/57834)) ([2033ba3](https://github.com/okou-ai/okou/commit/2033ba340f97fc01d38e2f3355a2ea0f8f5f5e9a))
* **android:** animate unread mark-read and in-filter chat list swipes ([#57822](https://github.com/okou-ai/okou/issues/57822)) ([2854e50](https://github.com/okou-ai/okou/commit/2854e5059c635bc5f55c1ab1172c0c9252b5f9d4))
* **android:** prompt to name newly connected connector accounts ([#57799](https://github.com/okou-ai/okou/issues/57799)) ([2f37fbe](https://github.com/okou-ai/okou/commit/2f37fbebfc0472598f089f68d46e397888ba526d))
* **android:** support native options preview and confirmation chat card ([#57802](https://github.com/okou-ai/okou/issues/57802)) ([e605f70](https://github.com/okou-ai/okou/commit/e605f7062ce4456926041783b464283bc5e69e16))


### Bug Fixes

* **android:** align computers directory and detail flows with design principles ([#57808](https://github.com/okou-ai/okou/issues/57808)) ([f26dc0d](https://github.com/okou-ai/okou/commit/f26dc0da228f08e9c5df7831fda0716f8ed768ca))


### Refactoring

* **android:** extract :feature:banking and :core:api-banking from :app ([#57837](https://github.com/okou-ai/okou/issues/57837)) ([0abcbe7](https://github.com/okou-ai/okou/commit/0abcbe7e7e75a315a14497c9e2581440616937c4))
* **android:** extract :feature:browser and :core:api-browser from :app ([#57789](https://github.com/okou-ai/okou/issues/57789)) ([5e7c1af](https://github.com/okou-ai/okou/commit/5e7c1af0ea4d8ddf029d003b19ceeeb2757eeae6))
* **android:** unify date formatting, expand guardrails, and clean up copy and leftovers ([#57784](https://github.com/okou-ai/okou/issues/57784)) ([a986832](https://github.com/okou-ai/okou/commit/a986832dc8dd26062f71fba589d0a2e4e380b74f))
* **chat:** remove instant mode and its stored data ([#57793](https://github.com/okou-ai/okou/issues/57793)) ([e0653a8](https://github.com/okou-ai/okou/commit/e0653a8bc2198d1ba017d8a23f9562c7c2fe1ddb))
* **node:** make tunnel v3 the only transport ([#57767](https://github.com/okou-ai/okou/issues/57767)) ([48c9af8](https://github.com/okou-ai/okou/commit/48c9af8ece6abbfaae13172686da0d2495260c80))
* remove expired deployment compatibility ([#57872](https://github.com/okou-ai/okou/issues/57872)) ([3bedc5d](https://github.com/okou-ai/okou/commit/3bedc5d776f7a9c689bcf2781fe61279833d568e))

## [0.173.0](https://github.com/okou-ai/okou/compare/android-v0.172.1...android-v0.173.0) (2026-12-19)


### Features

* **android,api:** support google authorizationclient native oauth ([#57669](https://github.com/okou-ai/okou/issues/57669)) ([d13aa42](https://github.com/okou-ai/okou/commit/d13aa42c92977235446b1b90687ba1d0e5a82871))
* **android:** add computers directory in workspace hub ([#57681](https://github.com/okou-ai/okou/issues/57681)) ([02a29a2](https://github.com/okou-ai/okou/commit/02a29a2cd946b7b89dba16dc7ed6c0cdd49728a3))
* **android:** prioritize quote and fork in conversation text-selection menu ([#57769](https://github.com/okou-ai/okou/issues/57769)) ([4951141](https://github.com/okou-ai/okou/commit/4951141263022874761a95084ba0f9b65fe0ad69))
* **android:** support mcp member confirmation elicitation natively ([#57764](https://github.com/okou-ai/okou/issues/57764)) ([71fe7b8](https://github.com/okou-ai/okou/commit/71fe7b8e0cc70ec0ba0625a47683f81455ef564e))


### Refactoring

* **android:** extract :feature:mail and :core:api-mail from :app ([#57746](https://github.com/okou-ai/okou/issues/57746)) ([5d736f8](https://github.com/okou-ai/okou/commit/5d736f8309ba70b3e13780c98155426c67ee1c6b))
* **android:** harden saved-state redaction and deduplicate preview pipelines ([#57765](https://github.com/okou-ai/okou/issues/57765)) ([807418d](https://github.com/okou-ai/okou/commit/807418d659b7206ae61dd3c7dc8ec0dfe62d2da5))

## [0.172.1](https://github.com/okou-ai/okou/compare/android-v0.172.0...android-v0.172.1) (2026-12-19)


### Bug Fixes

* **android:** align remote device, duration, mail review, and elicitation chat cards with design ([#57747](https://github.com/okou-ai/okou/issues/57747)) ([9bb96b4](https://github.com/okou-ai/okou/commit/9bb96b4fc6c8e942c4bdf187b481a168964bfc63))
* **android:** polish custom connector oauth errors, editor security, and validation ([#57741](https://github.com/okou-ai/okou/issues/57741)) ([5450778](https://github.com/okou-ai/okou/commit/5450778e9a02f06461d352a11c1e49e6c0a688e2))
* **android:** unify action button focus/ripples, contrast, and icon tints ([#57748](https://github.com/okou-ai/okou/issues/57748)) ([7b45051](https://github.com/okou-ai/okou/commit/7b45051a41b8c8d442da9368277e9b4d001451c1))

## [0.172.0](https://github.com/okou-ai/okou/compare/android-v0.171.0...android-v0.172.0) (2026-12-19)


### Features

* **android:** support creating and editing http and mcp custom connectors ([#57699](https://github.com/okou-ai/okou/issues/57699)) ([de68b9d](https://github.com/okou-ai/okou/commit/de68b9d16574a080986b6868f1637e6988c003ca))
* review remote permissions in batches and choose grant durations ([#57698](https://github.com/okou-ai/okou/issues/57698)) ([f8a4517](https://github.com/okou-ai/okou/commit/f8a4517addf30e0762f371198e6d663f7985648f))


### Bug Fixes

* **android:** evict model usage cache on 403 and align connector retry and clocks ([#57594](https://github.com/okou-ai/okou/issues/57594)) ([1ddab80](https://github.com/okou-ai/okou/commit/1ddab803153326a60f0fe4fd4a661b254637a994))
* **android:** match chat list filter heading height to for you and list rows ([#57732](https://github.com/okou-ai/okou/issues/57732)) ([63a3983](https://github.com/okou-ai/okou/commit/63a3983fac44280a43806fc274de1a76d60b5dec))
* **android:** preserve image viewer zoom across transform setup and transitions ([#57731](https://github.com/okou-ai/okou/issues/57731)) ([5b19b0a](https://github.com/okou-ai/okou/commit/5b19b0a86f25ae126d1ab62be5f2bdd442ea8ccf))


### Refactoring

* **android:** extract :core:realtime and isolate ably sdk ([#57728](https://github.com/okou-ai/okou/issues/57728)) ([29d4b3b](https://github.com/okou-ai/okou/commit/29d4b3b9a518dbf1278bbb7ad9f8dcaec9e8f024))

## [0.171.0](https://github.com/okou-ai/okou/compare/android-v0.170.1...android-v0.171.0) (2026-12-19)


### Features

* **android:** align mail review with gmail timeout retry and streaming batch headers ([#57670](https://github.com/okou-ai/okou/issues/57670)) ([d86fb81](https://github.com/okou-ai/okou/commit/d86fb8156985e98ce9badc5c7da04c0782d743a8))


### Bug Fixes

* **android:** warm robolectric jniconstants on api 35+ native sandboxes ([#57682](https://github.com/okou-ai/okou/issues/57682)) ([0738f98](https://github.com/okou-ai/okou/commit/0738f983158072e02dc8114c22e88bd1f4f1fd5f))
* restore live plan updates and scope member events by workspace ([#57697](https://github.com/okou-ai/okou/issues/57697)) ([fedf570](https://github.com/okou-ai/okou/commit/fedf570f6bc9b2e8c5143425a95daa35cd2f0c5d))


### Refactoring

* **android:** extract :core:api-settings and isolate :feature:settings ([#57677](https://github.com/okou-ai/okou/issues/57677)) ([488af80](https://github.com/okou-ai/okou/commit/488af806c18f7f5cc5ebf5fb08ecccb52c164798))

## [0.170.1](https://github.com/okou-ai/okou/compare/android-v0.170.0...android-v0.170.1) (2026-12-19)


### Bug Fixes

* **android:** align chat action cards and review sheets with design specs ([#57679](https://github.com/okou-ai/okou/issues/57679)) ([5cd3fc6](https://github.com/okou-ai/okou/commit/5cd3fc67fca62775f03572d6bcad023ca3a13e52))

## [0.170.0](https://github.com/okou-ai/okou/compare/android-v0.169.0...android-v0.170.0) (2026-12-18)


### Features

* **android:** add playback speed and mute controls for video and audio previews ([#57616](https://github.com/okou-ai/okou/issues/57616)) ([67daf21](https://github.com/okou-ai/okou/commit/67daf21cda0b70160e23bcd1fe15caa57b5f2ea2))
* **android:** allow opening apk packages with install confirmation ([#57652](https://github.com/okou-ai/okou/issues/57652)) ([858ad8b](https://github.com/okou-ai/okou/commit/858ad8b4c8180ccbd318ee3dc9c6ab0914ff3ecb))
* **android:** display custom connectors in catalog, detail, reconnect, and accounts ([#57617](https://github.com/okou-ai/okou/issues/57617)) ([f73b508](https://github.com/okou-ai/okou/commit/f73b508851e8f659f6cb78a9a413f2fb0a488920))
* **android:** support os-native media formats and unify animated badge to gif ([#57643](https://github.com/okou-ai/okou/issues/57643)) ([e9caa52](https://github.com/okou-ai/okou/commit/e9caa52d6e8192670cafb8b00e44aecd1dfdfe74))
* **android:** support sharing and deleting custom connectors ([#57660](https://github.com/okou-ai/okou/issues/57660)) ([edec02c](https://github.com/okou-ai/okou/commit/edec02c36d809f3339abd02555de00ddf7cb2f34))
* **android:** support standalone gzip, zip-container packages, and tar edge cases ([#57649](https://github.com/okou-ai/okou/issues/57649)) ([0cb89df](https://github.com/okou-ai/okou/commit/0cb89dfcf462de0b787ca1a975242bdd0c406985))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))


### Refactoring

* **android:** extract :core:api-workflows and isolate :feature:workflows ([#57651](https://github.com/okou-ai/okou/issues/57651)) ([544022d](https://github.com/okou-ai/okou/commit/544022dd634e3cf2415630b5c0b1d11ed0cdca7c))

## [0.169.0](https://github.com/okou-ai/okou/compare/android-v0.168.0...android-v0.169.0) (2026-12-18)


### Features

* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))
* **android:** add recursive tar, tar.gz, and tgz archive preview ([#57615](https://github.com/okou-ai/okou/issues/57615)) ([0501d12](https://github.com/okou-ai/okou/commit/0501d12bbbe290a6ee691de616d13019a315bcf8))
* **android:** unify status and chats widget into compact scrollable list ([#57612](https://github.com/okou-ai/okou/issues/57612)) ([eabf270](https://github.com/okou-ai/okou/commit/eabf270d6c2a1e9e6adb85389aa92245f598ce18))


### Refactoring

* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))

## [0.168.0](https://github.com/okou-ai/okou/compare/android-v0.167.3...android-v0.168.0) (2026-12-18)


### Features

* **android:** play animated gif and webp in image viewer with badges ([#57608](https://github.com/okou-ai/okou/issues/57608)) ([76bb507](https://github.com/okou-ai/okou/commit/76bb507921cdc56547db0feb0fbe1b9853e6b515))
* **android:** support truncated preview for oversized text documents ([#57624](https://github.com/okou-ai/okou/issues/57624)) ([d34d668](https://github.com/okou-ai/okou/commit/d34d66873b56cf827b527fb4a599480e5b3fe1e3))

## [0.167.3](https://github.com/okou-ai/okou/compare/android-v0.167.2...android-v0.167.3) (2026-12-18)


### Bug Fixes

* **android:** align chat list filter heading sizing with project rows ([#57588](https://github.com/okou-ai/okou/issues/57588)) ([b8844d9](https://github.com/okou-ai/okou/commit/b8844d9fbd7f404561c8eca55cac98328e209543))
* **android:** reorganize android/design and align credit balance and chat settings copy ([#57548](https://github.com/okou-ai/okou/issues/57548)) ([ecbb501](https://github.com/okou-ai/okou/commit/ecbb50115b69c35abc5286a76004366f1b8492bf))


### Refactoring

* **android:** extract :core:api-artifacts and isolate :feature:artifacts ([#57572](https://github.com/okou-ai/okou/issues/57572)) ([dda32cf](https://github.com/okou-ai/okou/commit/dda32cf5d5a638efb1813cf1b60298915478ad60))

## [0.167.2](https://github.com/okou-ai/okou/compare/android-v0.167.1...android-v0.167.2) (2026-12-18)


### Bug Fixes

* **android:** offload widget/shortcut sync and align entry/widget behavior ([#57534](https://github.com/okou-ai/okou/issues/57534)) ([137de5f](https://github.com/okou-ai/okou/commit/137de5fa5f7b11a7578ab8d31dfb76015d49ab62))

## [0.167.1](https://github.com/okou-ai/okou/compare/android-v0.167.0...android-v0.167.1) (2026-12-18)


### Refactoring

* **android:** extract :core:api-connectors and isolate :feature:connectors ([#57524](https://github.com/okou-ai/okou/issues/57524)) ([aaf9e04](https://github.com/okou-ai/okou/commit/aaf9e04fd23b3f687389a808e7b455c0d6e3530d))

## [0.167.0](https://github.com/okou-ai/okou/compare/android-v0.166.0...android-v0.167.0) (2026-12-18)


### Features

* **android,app-worker:** enable credential asset links and clerk passkey reverification ([#57484](https://github.com/okou-ai/okou/issues/57484)) ([a866021](https://github.com/okou-ai/okou/commit/a866021f23800c1307513bcf9a6f0dd9f95b02f0))


### Bug Fixes

* **android:** stop rendering input.rejected error marker in user bubble ([#57531](https://github.com/okou-ai/okou/issues/57531)) ([17f0838](https://github.com/okou-ai/okou/commit/17f08389daecc5c7598027b60368de97de060722))
* **connectors:** preserve manual secret spaces and expand web manual auth config ([#57488](https://github.com/okou-ai/okou/issues/57488)) ([2df8118](https://github.com/okou-ai/okou/commit/2df8118062f763ae48dfd3526f04768fc550243b))

## [0.166.0](https://github.com/okou-ai/okou/compare/android-v0.165.2...android-v0.166.0) (2026-12-18)


### Features

* **android:** add home screen widgets, app shortcuts, and quick settings tiles ([#57408](https://github.com/okou-ai/okou/issues/57408)) ([5448b9b](https://github.com/okou-ai/okou/commit/5448b9b7cc5a968137caf0383af59da0516059d4))
* **android:** add open-with external-app handoff for remote and viewer files ([#57421](https://github.com/okou-ai/okou/issues/57421)) ([fbe8190](https://github.com/okou-ai/okou/commit/fbe8190f73b8137b4e39064c8aecb27bef9ebdcb))


### Refactoring

* **android:** split kotlin-bindings domains and isolate push and remote-devices ([#57452](https://github.com/okou-ai/okou/issues/57452)) ([35e5d7e](https://github.com/okou-ai/okou/commit/35e5d7e6c41be6afde7e10555865ba95b4890031))

## [0.165.2](https://github.com/okou-ai/okou/compare/android-v0.165.1...android-v0.165.2) (2026-12-18)


### Refactoring

* **android:** extract shared filter chip, contract copy, and deduplicate strings ([#57461](https://github.com/okou-ai/okou/issues/57461)) ([8a2415f](https://github.com/okou-ai/okou/commit/8a2415f0ad90c41a2698b7c9b6964b0ed0bdd26e))

## [0.165.1](https://github.com/okou-ai/okou/compare/android-v0.165.0...android-v0.165.1) (2026-12-18)


### Refactoring

* **android:** finish connectors boundaries and group app parameters ([#57418](https://github.com/okou-ai/okou/issues/57418)) ([a2bd144](https://github.com/okou-ai/okou/commit/a2bd144259f977ffe7d668dfbc3e8be369d9644f))

## [0.165.0](https://github.com/okou-ai/okou/compare/android-v0.164.1...android-v0.165.0) (2026-12-17)


### Features

* **android:** add code and config file preview with syntax highlighting ([#57402](https://github.com/okou-ai/okou/issues/57402)) ([7952966](https://github.com/okou-ai/okou/commit/7952966e406f0cca686fd591166da77c5c63e45a))
* **android:** remove connectors from chat options ([#57390](https://github.com/okou-ai/okou/issues/57390)) ([9dd8201](https://github.com/okou-ai/okou/commit/9dd82013188b1e61726f9d7e2065ef871411d978))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))


### Bug Fixes

* **android:** align chat card sheets and resource cards with design rules ([#57407](https://github.com/okou-ai/okou/issues/57407)) ([1710cee](https://github.com/okou-ai/okou/commit/1710ceea4e1ce73fc89ea4ac11bb2d336b792691))
* **android:** unify cache freshness and write predicates ([#57396](https://github.com/okou-ai/okou/issues/57396)) ([62db312](https://github.com/okou-ai/okou/commit/62db3122edf11e41d10a8706e848ae4891e708c2))


### Refactoring

* **android:** extract :core:network and decouple core modules from :core:api ([#57409](https://github.com/okou-ai/okou/issues/57409)) ([6cad0b2](https://github.com/okou-ai/okou/commit/6cad0b2cbdc2109eb8bee2e5e41eab1d0b509102))
* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))

## [0.164.1](https://github.com/okou-ai/okou/compare/android-v0.164.0...android-v0.164.1) (2026-12-17)


### Refactoring

* **android:** extract :feature:artifacts module from :app ([#57379](https://github.com/okou-ai/okou/issues/57379)) ([4ea8588](https://github.com/okou-ai/okou/commit/4ea858812f7141fb1947b600346659475aa4c45b))
* **android:** use standard slide-over motion for conversation find ([#57394](https://github.com/okou-ai/okou/issues/57394)) ([110179c](https://github.com/okou-ai/okou/commit/110179cde8981f1791a3a8b7ddb9f71f4e9b33b8))

## [0.164.0](https://github.com/okou-ai/okou/compare/android-v0.163.0...android-v0.164.0) (2026-12-17)


### Features

* **android:** enable voice input in forks, for you and pending chat drafts ([#57267](https://github.com/okou-ai/okou/issues/57267)) ([695236e](https://github.com/okou-ai/okou/commit/695236e5fa7bd782cd5fc5313f76bb12aad6d32b))
* **android:** support quote, multi-quote drafts, and selection quote/fork ([#57361](https://github.com/okou-ai/okou/issues/57361)) ([428627f](https://github.com/okou-ai/okou/commit/428627f268d26d423205fae28643988bde8a2cfc))


### Bug Fixes

* **android:** align chat card actions, focus, and copy with design rules ([#57353](https://github.com/okou-ai/okou/issues/57353)) ([ba5fbc9](https://github.com/okou-ai/okou/commit/ba5fbc99015d0760a98792ff4da80fbeae7519dc))
* **android:** align snackbar, progress, focus, voice, and swipe conformance with static guardrails ([#57366](https://github.com/okou-ai/okou/issues/57366)) ([d5c3004](https://github.com/okou-ai/okou/commit/d5c30042ba8fe968cb39054a3bd2b9886c35cd82))
* **android:** avoid duplicate read after denied connector policies ([#57369](https://github.com/okou-ai/okou/issues/57369)) ([8a3376f](https://github.com/okou-ai/okou/commit/8a3376fc9a1064627b1a5df17bab429a1db74478))


### Refactoring

* **android:** unify outlined text fields and guardrails ([#57386](https://github.com/okou-ai/okou/issues/57386)) ([18c88c9](https://github.com/okou-ai/okou/commit/18c88c9f55958eac9a1922853f7ce9f492076c5e))
* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))

## [0.163.0](https://github.com/okou-ai/okou/compare/android-v0.162.3...android-v0.163.0) (2026-12-17)


### Features

* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))

## [0.162.3](https://github.com/okou-ai/okou/compare/android-v0.162.2...android-v0.162.3) (2026-12-17)


### Refactoring

* **android:** extract :feature:workflows module from :app ([#57316](https://github.com/okou-ai/okou/issues/57316)) ([8777651](https://github.com/okou-ai/okou/commit/877765153958f9bee159e3c9563e0519d6474565))
* **android:** restore 25% underlay parallax during pop page transitions ([#57364](https://github.com/okou-ai/okou/issues/57364)) ([bbe59a6](https://github.com/okou-ai/okou/commit/bbe59a6b5c3ac74ea28eaae9c396af583392ae8a))

## [0.162.2](https://github.com/okou-ai/okou/compare/android-v0.162.1...android-v0.162.2) (2026-12-17)


### CI

* **android:** split debug lint from build checks ([#57325](https://github.com/okou-ai/okou/issues/57325)) ([ed27a68](https://github.com/okou-ai/okou/commit/ed27a68c99b65b2b5f21747791db12752d17b50c))


### Refactoring

* **android:** decompose root okou app navigation actions and pane hosts ([#57266](https://github.com/okou-ai/okou/issues/57266)) ([bbfbe5b](https://github.com/okou-ai/okou/commit/bbfbe5bb5b4e098aa9a2cf3059bd89fe4cefca36))

## [0.162.1](https://github.com/okou-ai/okou/compare/android-v0.162.0...android-v0.162.1) (2026-12-17)


### Bug Fixes

* **android:** clear platform dialog window animations on settings modal ([#57296](https://github.com/okou-ai/okou/issues/57296)) ([a8e13d5](https://github.com/okou-ai/okou/commit/a8e13d5af317fa7d56ae1553148280819bd445c9))
* **android:** clear stale rectmanager offset on predictive-back layout detach ([#57287](https://github.com/okou-ai/okou/issues/57287)) ([fdb05f7](https://github.com/okou-ai/okou/commit/fdb05f742d320389d5c3b286b7a484ea4d566c6c))
* **android:** include table links and appended cards in reply previews ([#57259](https://github.com/okou-ai/okou/issues/57259)) ([7db47d8](https://github.com/okou-ai/okou/commit/7db47d8398d86a5b4a727c0b6546f028a4c2d5ad))


### CI

* **android:** rebalance jvm and device test shards ([#57308](https://github.com/okou-ai/okou/issues/57308)) ([1aadd16](https://github.com/okou-ai/okou/commit/1aadd163f9be0224436a9f894a6b72a340c4136a))

## [0.162.0](https://github.com/okou-ai/okou/compare/android-v0.161.1...android-v0.162.0) (2026-12-17)


### Features

* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))


### Refactoring

* **android:** extract :core:media module for image, video, audio, and export viewers ([#57272](https://github.com/okou-ai/okou/issues/57272)) ([d10ad59](https://github.com/okou-ai/okou/commit/d10ad59bc851ff8b0bf12418b00a79b10da65ecf))
* **android:** use 10% underlay parallax during pop page transitions ([#57300](https://github.com/okou-ai/okou/issues/57300)) ([4014459](https://github.com/okou-ai/okou/commit/4014459afd83f90f367af00b237edc30978363bb))

## [0.161.1](https://github.com/okou-ai/okou/compare/android-v0.161.0...android-v0.161.1) (2026-12-17)


### Bug Fixes

* **android:** order debug lint analysis after debug unit tests ([#57285](https://github.com/okou-ai/okou/issues/57285)) ([d8bb6fc](https://github.com/okou-ai/okou/commit/d8bb6fc2c26a3ea1a66ae08870c772bc8aa31e3a))

## [0.161.0](https://github.com/okou-ai/okou/compare/android-v0.160.2...android-v0.161.0) (2026-12-17)


### Features

* version pro cloud computer limits by stripe price ([#57246](https://github.com/okou-ai/okou/issues/57246)) ([79e6e07](https://github.com/okou-ai/okou/commit/79e6e07dca566fe0741ced8cb3cf82aae319b760))

## [0.160.2](https://github.com/okou-ai/okou/compare/android-v0.160.1...android-v0.160.2) (2026-12-17)


### Bug Fixes

* **android:** hand off horizontal scroll boundaries to preview pager ([#57260](https://github.com/okou-ai/okou/issues/57260)) ([aa3c484](https://github.com/okou-ai/okou/commit/aa3c484c3ed28ca66768e574c35bbca88024b050))

## [0.160.1](https://github.com/okou-ai/okou/compare/android-v0.160.0...android-v0.160.1) (2026-12-17)


### Refactoring

* **android:** extract :feature:settings module ([#57231](https://github.com/okou-ai/okou/issues/57231)) ([91c045b](https://github.com/okou-ai/okou/commit/91c045b7e8355de16333bcb5d481824e3e59c279))

## [0.160.0](https://github.com/okou-ai/okou/compare/android-v0.159.1...android-v0.160.0) (2026-12-17)


### Features

* **android:** reveal voice recording from the microphone button ([#57228](https://github.com/okou-ai/okou/issues/57228)) ([ac91caf](https://github.com/okou-ai/okou/commit/ac91caf382f09563422565d7ac2d011dcef79175))


### Bug Fixes

* **android:** align remaining chat card motion, skeleton, focus, layout, and live regions ([#57256](https://github.com/okou-ai/okou/issues/57256)) ([11cbdc0](https://github.com/okou-ai/okou/commit/11cbdc01370d64bf9f9498f55555d0ab77d3aeae))


### Refactoring

* **android:** consolidate auth predicates, segmented rows, feedback, skeletons, and clock ([#57247](https://github.com/okou-ai/okou/issues/57247)) ([df0b3c9](https://github.com/okou-ai/okou/commit/df0b3c9564580fee23dbc5a1a0c4efd0e1d60798))

## [0.159.1](https://github.com/okou-ai/okou/compare/android-v0.159.0...android-v0.159.1) (2026-12-17)


### Bug Fixes

* apply org overdrafts directly to the grant that pays them off ([#57156](https://github.com/okou-ai/okou/issues/57156)) ([3f9ed3c](https://github.com/okou-ai/okou/commit/3f9ed3c5f07a32a0edf2490e14385b2561cce039))


### Refactoring

* **android:** enforce reduced-motion content-size helper and unify alert dialogs ([#57227](https://github.com/okou-ai/okou/issues/57227)) ([c0d7a5e](https://github.com/okou-ai/okou/commit/c0d7a5e71a76bfa47045015891d5ac85b4bfcee5))
* **android:** replace shared-axis page motion with opaque slide-over ([#57197](https://github.com/okou-ai/okou/issues/57197)) ([b084f59](https://github.com/okou-ai/okou/commit/b084f594aee6636390235a6ce0fb28aebd3f7079))

## [0.159.0](https://github.com/okou-ai/okou/compare/android-v0.158.0...android-v0.159.0) (2026-12-17)


### Features

* **android:** add csv/tsv table and formatted json document previews ([#57200](https://github.com/okou-ai/okou/issues/57200)) ([53d4b95](https://github.com/okou-ai/okou/commit/53d4b95dac273ef0f4629153ec07f6651d0c9143))


### Refactoring

* **android:** extract :feature:connectors module ([#57191](https://github.com/okou-ai/okou/issues/57191)) ([e880e4d](https://github.com/okou-ai/okou/commit/e880e4d67d5aff601cd41b91a22c511584b039d7))

## [0.158.0](https://github.com/okou-ai/okou/compare/android-v0.157.1...android-v0.158.0) (2026-12-17)


### Features

* **android:** animate anchored workspace menus and composer suggestion popups ([#57175](https://github.com/okou-ai/okou/issues/57175)) ([eab5365](https://github.com/okou-ai/okou/commit/eab536528be3aee7914f6130cb51b1f9d5216b0d))


### Bug Fixes

* **android:** align chat card progress, copy, focus, and motion with design spec ([#57185](https://github.com/okou-ai/okou/issues/57185)) ([481ff7f](https://github.com/okou-ai/okou/commit/481ff7f922541ee4f34d960b1205ffc0b133bda8))
* **android:** align preview feedback, states, accessibility, and draft routing ([#57138](https://github.com/okou-ai/okou/issues/57138)) ([5e38616](https://github.com/okou-ai/okou/commit/5e386163732710206b52c4e8343b3d58de69a800))
* **android:** hide the keyboard on voice hold and animate the mic and send icons ([#57158](https://github.com/okou-ai/okou/issues/57158)) ([0323e6a](https://github.com/okou-ai/okou/commit/0323e6a6d438b5110609a9f0c42b8e6b43959f70))
* **android:** propagate voice session failures and reject upgrade required in chat row edits ([#57188](https://github.com/okou-ai/okou/issues/57188)) ([d1c9a11](https://github.com/okou-ai/okou/commit/d1c9a1126aaf05a5a09a823ee75e695a2d6be262))


### Refactoring

* **android:** extract :core:push module ([#57168](https://github.com/okou-ai/okou/issues/57168)) ([fce0e54](https://github.com/okou-ai/okou/commit/fce0e542b7fc9cfabc0abaa8efd227da9114a422))


### Performance Improvements

* **android:** run build and lint checks in parallel ([#57174](https://github.com/okou-ai/okou/issues/57174)) ([e7fa0cb](https://github.com/okou-ai/okou/commit/e7fa0cb8ca5654b31732dc4a63119b928c6d02ee))

## [0.157.1](https://github.com/okou-ai/okou/compare/android-v0.157.0...android-v0.157.1) (2026-12-16)


### Refactoring

* **android:** expand :core:ui with shared shell chrome and multi-module saved-state boundary ([#57116](https://github.com/okou-ai/okou/issues/57116)) ([7cbc758](https://github.com/okou-ai/okou/commit/7cbc758f4906d5abe41a58041d4eaae36df1e487))
* **android:** restore 30dp shared-axis transitions and edge-only drag ([#57110](https://github.com/okou-ai/okou/issues/57110)) ([705788f](https://github.com/okou-ai/okou/commit/705788fab94d18226c97104c8cb885a6d6ec49ad))


### Performance Improvements

* **android:** load inline html cards during sustained chat scrolling ([#57141](https://github.com/okou-ai/okou/issues/57141)) ([fd5990e](https://github.com/okou-ai/okou/commit/fd5990ea4d071fb985d3393a7b25e5bdfb22df01))

## [0.157.0](https://github.com/okou-ai/okou/compare/android-v0.156.1...android-v0.157.0) (2026-12-16)


### Features

* **android:** add chat dictation and voice messages ([#56920](https://github.com/okou-ai/okou/issues/56920)) ([e299d23](https://github.com/okou-ai/okou/commit/e299d233336fd266dfb84e5acaea3141a1ccf151))

## [0.156.1](https://github.com/okou-ai/okou/compare/android-v0.156.0...android-v0.156.1) (2026-12-16)


### Performance Improvements

* **android:** warm gradle compilation caches independently on main ([#57107](https://github.com/okou-ai/okou/issues/57107)) ([0a288fe](https://github.com/okou-ai/okou/commit/0a288fe0227326410d80a92d84a7992ad671aaf1))

## [0.156.0](https://github.com/okou-ai/okou/compare/android-v0.155.0...android-v0.156.0) (2026-12-16)


### Features

* **android:** render html-preview blocks in markdown report previews ([#57044](https://github.com/okou-ai/okou/issues/57044)) ([d6a47c2](https://github.com/okou-ai/okou/commit/d6a47c212d87041129bf805d67766d50db0c910b))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))

## [0.155.0](https://github.com/okou-ai/okou/compare/android-v0.154.2...android-v0.155.0) (2026-12-16)


### Features

* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))


### Bug Fixes

* **android:** anchor animated sheet and snackbar content at top and refine subpage clipping ([#57065](https://github.com/okou-ai/okou/issues/57065)) ([da7980e](https://github.com/okou-ai/okou/commit/da7980edf72d9724e0ee1401255b62fd60a7a19f))


### Refactoring

* **android:** align remaining preview surfaces with design principles ([#57074](https://github.com/okou-ai/okou/issues/57074)) ([306597f](https://github.com/okou-ai/okou/commit/306597f8b5f6512fcbdd65e1cd92172194a8221c))
* **android:** extract :core:markdown module for markdown, math, mermaid, and html engines ([#57085](https://github.com/okou-ai/okou/issues/57085)) ([8ba2aa2](https://github.com/okou-ai/okou/commit/8ba2aa2f6c12dbc7f45658ac37a710629d75ad35))

## [0.154.2](https://github.com/okou-ai/okou/compare/android-v0.154.1...android-v0.154.2) (2026-12-16)


### Performance Improvements

* **android:** shorten inline html waits on entry and after scrolling ([#57050](https://github.com/okou-ai/okou/issues/57050)) ([cefde50](https://github.com/okou-ai/okou/commit/cefde5024362c43ecea78f332492c988b483bbc9))

## [0.154.1](https://github.com/okou-ai/okou/compare/android-v0.154.0...android-v0.154.1) (2026-12-16)


### Refactoring

* **android:** extract :core:ui module for shared design system and ui foundations ([#57018](https://github.com/okou-ai/okou/issues/57018)) ([ae8dcc4](https://github.com/okou-ai/okou/commit/ae8dcc4e5f92e422f5a762a7a7406551b690bcce))
* **android:** fix remaining conversation card design and ccstate violations ([#57000](https://github.com/okou-ai/okou/issues/57000)) ([80215dc](https://github.com/okou-ai/okou/commit/80215dc6a80ed3785fe2606f492eeee444194114))

## [0.154.0](https://github.com/okou-ai/okou/compare/android-v0.153.2...android-v0.154.0) (2026-12-16)


### Features

* **presentation:** refresh precision-minimal, bold-signal, and editorial-luxury preview assets ([#56999](https://github.com/okou-ai/okou/issues/56999)) ([fba4652](https://github.com/okou-ai/okou/commit/fba465251be24d2ae65a63cdbb0b279b245e2e55))
* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))


### Refactoring

* **android:** align preview components with design principles and deduplicate shared helpers ([#56994](https://github.com/okou-ai/okou/issues/56994)) ([3d8f7a7](https://github.com/okou-ai/okou/commit/3d8f7a70b4c0caf9d85a9eeca3322c6e1162c0d0))
* **android:** replace shrink-card back motion with horizontal slide and retain exiting chrome ([#56984](https://github.com/okou-ai/okou/issues/56984)) ([be2f556](https://github.com/okou-ai/okou/commit/be2f55651b638472712362d067a7ea883c0932c3))

## [0.153.2](https://github.com/okou-ai/okou/compare/android-v0.153.1...android-v0.153.2) (2026-12-16)


### Bug Fixes

* **android:** stabilize inline html cards on chat entry and fast scrolling ([#56924](https://github.com/okou-ai/okou/issues/56924)) ([8875b77](https://github.com/okou-ai/okou/commit/8875b77e7ba5dd097f836bfcb7c289ca0ad6ac25))

## [0.153.1](https://github.com/okou-ai/okou/compare/android-v0.153.0...android-v0.153.1) (2026-12-16)


### Refactoring

* **android:** align conversation cards with design principles and ccstate rules ([#56914](https://github.com/okou-ai/okou/issues/56914)) ([ae9e734](https://github.com/okou-ai/okou/commit/ae9e73409dfb3e70d4dddffb2205084a53612f3b))
* **android:** simplify artifact preview store state and recovery paths ([#56843](https://github.com/okou-ai/okou/issues/56843)) ([159f64f](https://github.com/okou-ai/okou/commit/159f64fd04fa5feba17643fc1e721294bf9bf90e))
* **android:** simplify page and sheet motion transitions ([#56932](https://github.com/okou-ai/okou/issues/56932)) ([e15f169](https://github.com/okou-ai/okou/commit/e15f16970276090d717c5ef698fe0714538e1769))

## [0.153.0](https://github.com/okou-ai/okou/compare/android-v0.152.1...android-v0.153.0) (2026-12-16)


### Features

* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))


### Performance Improvements

* **android:** publish separate gradle caches from test shards ([#56901](https://github.com/okou-ai/okou/issues/56901)) ([54e6f22](https://github.com/okou-ai/okou/commit/54e6f22a09930e604ec0aa14068d6952df0e8323))

## [0.152.1](https://github.com/okou-ai/okou/compare/android-v0.152.0...android-v0.152.1) (2026-12-16)


### Refactoring

* **android:** adopt official navdisplay, real nav3 back stacks, and cross-thread back ([#56778](https://github.com/okou-ai/okou/issues/56778)) ([f96ad61](https://github.com/okou-ai/okou/commit/f96ad611c031a5bf5a892b430ee6a4b24aa810c7))

## [0.152.0](https://github.com/okou-ai/okou/compare/android-v0.151.7...android-v0.152.0) (2026-12-16)


### Features

* **presentation:** add mediterranean presentation template ([#56678](https://github.com/okou-ai/okou/issues/56678)) ([a7f05f3](https://github.com/okou-ai/okou/commit/a7f05f3abc6955727db8e2133e99a6804ab47492))


### Refactoring

* **android:** name the gradle dependency cache directory in r2 ([#56846](https://github.com/okou-ai/okou/issues/56846)) ([5e6bd90](https://github.com/okou-ai/okou/commit/5e6bd90d4d890467ecbdc40f2f587bb19020b3b1))

## [0.151.7](https://github.com/okou-ai/okou/compare/android-v0.151.6...android-v0.151.7) (2026-12-16)


### Bug Fixes

* **android:** keep the reply avatar visible through the first send ([#56809](https://github.com/okou-ai/okou/issues/56809)) ([468f0e9](https://github.com/okou-ai/okou/commit/468f0e901af084e68c020a7abb9b50f66910318e))


### Refactoring

* **android:** simplify conversation card failure handling, overlays, and connector stores ([#56747](https://github.com/okou-ai/okou/issues/56747)) ([f09f01a](https://github.com/okou-ai/okou/commit/f09f01a6c9a6cf291bc3a19c1cf76900e4a68ab6))

## [0.151.6](https://github.com/okou-ai/okou/compare/android-v0.151.5...android-v0.151.6) (2026-12-16)


### Refactoring

* **android:** simplify android preview architecture ([#56750](https://github.com/okou-ai/okou/issues/56750)) ([699cf2f](https://github.com/okou-ai/okou/commit/699cf2fc73e0b2d2de88c1a8138d57caa31f8ad0))


### Performance Improvements

* **android:** reuse a clean emulator snapshot for release smoke ([#56808](https://github.com/okou-ai/okou/issues/56808)) ([dcab3eb](https://github.com/okou-ai/okou/commit/dcab3eb24cde961d5b2010602b8d2153311233f3))

## [0.151.5](https://github.com/okou-ai/okou/compare/android-v0.151.4...android-v0.151.5) (2026-12-15)


### Bug Fixes

* keep agent access open and group device permissions by control and network ([#56799](https://github.com/okou-ai/okou/issues/56799)) ([6328047](https://github.com/okou-ai/okou/commit/6328047b6934606e4e21de715fefa8a7b9efd974))

## [0.151.4](https://github.com/okou-ai/okou/compare/android-v0.151.3...android-v0.151.4) (2026-12-15)


### Performance Improvements

* **android:** reuse app kotlin compilation across version bumps ([#56789](https://github.com/okou-ai/okou/issues/56789)) ([7b0767e](https://github.com/okou-ai/okou/commit/7b0767e7fbe21e59492a22961d4a4264207476fa))

## [0.151.3](https://github.com/okou-ai/okou/compare/android-v0.151.2...android-v0.151.3) (2026-12-15)


### CI

* **android:** skip the r8 configuration analyzer report in release smoke builds ([#56765](https://github.com/okou-ai/okou/issues/56765)) ([987eadc](https://github.com/okou-ai/okou/commit/987eadc041e01ec5246aefd65eb4e496916719e3))

## [0.151.2](https://github.com/okou-ai/okou/compare/android-v0.151.1...android-v0.151.2) (2026-12-15)


### Bug Fixes

* **android:** move the caret across mentions ending in multi-unit characters ([#56714](https://github.com/okou-ai/okou/issues/56714)) ([3dee93d](https://github.com/okou-ai/okou/commit/3dee93d03776c6c7814ac4a51145af6423f979ba))
* **android:** retire model usage reads when the feature is disabled ([#56700](https://github.com/okou-ai/okou/issues/56700)) ([c135b72](https://github.com/okou-ai/okou/commit/c135b7258a24da1bda460d15172aa303a0649488))
* **android:** use the confirmed member time zone for model usage ([#56694](https://github.com/okou-ai/okou/issues/56694)) ([072b464](https://github.com/okou-ai/okou/commit/072b464eb6c13ceac4b782c7edcfefae975421dc))


### CI

* **android:** reuse verified gradle compilation outputs across validation runs ([#56703](https://github.com/okou-ai/okou/issues/56703)) ([d147978](https://github.com/okou-ai/okou/commit/d147978c74cbf3279b48e392fd2774a52468b2a1))


### Documentation

* **android:** specify the choice panel for partially enabled suggestions ([#56692](https://github.com/okou-ai/okou/issues/56692)) ([b1450c7](https://github.com/okou-ai/okou/commit/b1450c77324f1551ed03c6dc921d16ca34e00433))


### Refactoring

* **android:** migrate workspace and two-pane navigation to navigation 3 ([#56634](https://github.com/okou-ai/okou/issues/56634)) ([88cf885](https://github.com/okou-ai/okou/commit/88cf885d6b48f92f7115673fc8e8d95391d4a7cd))
* **android:** retire the aggregate artifact catalog flow ([#56705](https://github.com/okou-ai/okou/issues/56705)) ([d26719d](https://github.com/okou-ai/okou/commit/d26719d5ee54625c782376db9120191883a7b8c8))


### Performance Improvements

* **android:** batch history cursor reads before chat catch-up ([#56696](https://github.com/okou-ai/okou/issues/56696)) ([a470d0a](https://github.com/okou-ai/okou/commit/a470d0a97c7d5d5b3a17de42471b89a5b4747cfc))
* **android:** let media3 create the playback cache directory off main ([#56693](https://github.com/okou-ai/okou/issues/56693)) ([b052e6d](https://github.com/okou-ai/okou/commit/b052e6d559ad9a1ead31329e09f68fab3032b9c8))
* **android:** read hosted presentation scroll only when creating the webview ([#56702](https://github.com/okou-ai/okou/issues/56702)) ([1991c44](https://github.com/okou-ai/okou/commit/1991c441eabe791d2ea4655977688c3489eb9f5e))
* **android:** reuse settled conversation rows during streaming ([#56713](https://github.com/okou-ai/okou/issues/56713)) ([69f4762](https://github.com/okou-ai/okou/commit/69f476288e1ccbbc04e9ea487f1816aa5a644a3e))

## [0.151.1](https://github.com/okou-ai/okou/compare/android-v0.151.0...android-v0.151.1) (2026-12-15)


### Bug Fixes

* **android:** bound reply credit revisions to cached runs and active reads ([#56637](https://github.com/okou-ai/okou/issues/56637)) ([f52126e](https://github.com/okou-ai/okou/commit/f52126e5b82108885cd08c38e1dd8d075e269359))
* **android:** invalidate artifact search results on catalog refresh and denial ([#56636](https://github.com/okou-ai/okou/issues/56636)) ([29f148a](https://github.com/okou-ai/okou/commit/29f148a760f979e6b1ceb2c7354302913acc6f1f))
* **android:** keep automatic reads active when a chat reopens during mark unread ([#56631](https://github.com/okou-ai/okou/issues/56631)) ([fe7e79f](https://github.com/okou-ai/okou/commit/fe7e79f705c24467bed3eb81d6ea44272c734399))
* **android:** skip stale unread undo failures after a confirmed read ([#56635](https://github.com/okou-ai/okou/issues/56635)) ([534e8b8](https://github.com/okou-ai/okou/commit/534e8b805d284bef7368e2ed99a8f653b482ce18))


### Documentation

* **android:** clarify data tools catalog expiry on reentry ([#56687](https://github.com/okou-ai/okou/issues/56687)) ([df14085](https://github.com/okou-ai/okou/commit/df140850d4f4ed697ed7f7d3f264576393b08323))
* **android:** clarify when cached unread snapshots are usable ([#56684](https://github.com/okou-ai/okou/issues/56684)) ([1d4b3f1](https://github.com/okou-ai/okou/commit/1d4b3f133e74b08468c351755ada3aac1d4c0937))
* **android:** clarify which composer drafts sync with web ([#56685](https://github.com/okou-ai/okou/issues/56685)) ([0b550aa](https://github.com/okou-ai/okou/commit/0b550aa1dddb3767139934aac3b36dffe7cd43c5))
* **android:** correct composer draft patch retry guidance ([#56686](https://github.com/okou-ai/okou/issues/56686)) ([1d74ee4](https://github.com/okou-ai/okou/commit/1d74ee478a23198a960c258d6b69baede69d1ab0))
* **android:** correct the realtime token request and renewal description ([#56681](https://github.com/okou-ai/okou/issues/56681)) ([cbc7026](https://github.com/okou-ai/okou/commit/cbc7026bc468a410542ff2f0849ae4bb5a5ffeaf))
* **android:** update the conversation reader overview for native rendering and viewers ([#56682](https://github.com/okou-ai/okou/issues/56682)) ([84727af](https://github.com/okou-ai/okou/commit/84727af047367d94745b051f5b5d40de544e9bae))
* consolidate coding practices and retire repository agent skills ([#56676](https://github.com/okou-ai/okou/issues/56676)) ([1d311e8](https://github.com/okou-ai/okou/commit/1d311e8572ba2c70d3b0541fb181a3f3c3d7d615))


### Refactoring

* **android:** extract shared preview export, feedback, and focus primitives ([#56661](https://github.com/okou-ai/okou/issues/56661)) ([cfc073f](https://github.com/okou-ai/okou/commit/cfc073f19170f24a2d0a0de4c9ff2824ffbc1fe7))

## [0.151.0](https://github.com/okou-ai/okou/compare/android-v0.150.2...android-v0.151.0) (2026-12-15)


### Features

* reverify sensitive grants and audit web terminal and desktop access ([#56554](https://github.com/okou-ai/okou/issues/56554)) ([1d86393](https://github.com/okou-ai/okou/commit/1d863930f12a16bac46893eb9fde3fc80c307529))


### Bug Fixes

* **android:** fix local preview share errors, document mime, and mail sheet ([#56585](https://github.com/okou-ai/okou/issues/56585)) ([ec013c8](https://github.com/okou-ai/okou/commit/ec013c8d14fdd52ccb3890340d14ce9c15e28d55))
* **android:** serialize firebase message deduplication across service instances ([#56572](https://github.com/okou-ai/okou/issues/56572)) ([e4d7641](https://github.com/okou-ai/okou/commit/e4d7641211648d6bdd93a17b6d683e0a96142592))


### Refactoring

* **android:** host conversation card overlays outside message rows ([#56558](https://github.com/okou-ai/okou/issues/56558)) ([f3e29b0](https://github.com/okou-ai/okou/commit/f3e29b081e10e3e16026c66b8d98efb01f607d30))


### Performance Improvements

* **android:** pin the ndk to strip native libraries in apk builds ([#56612](https://github.com/okou-ai/okou/issues/56612)) ([1840ffa](https://github.com/okou-ai/okou/commit/1840ffa44d241b2a998f30791c4ced1c45ef56e7))

## [0.150.2](https://github.com/okou-ai/okou/compare/android-v0.150.1...android-v0.150.2) (2026-12-15)


### Refactoring

* **android:** simplify local and shared preview architecture ([#56464](https://github.com/okou-ai/okou/issues/56464)) ([8179c96](https://github.com/okou-ai/okou/commit/8179c969ca2f37512d5903ddad275b3e091f5297))

## [0.150.1](https://github.com/okou-ai/okou/compare/android-v0.150.0...android-v0.150.1) (2026-12-15)


### Refactoring

* **android:** consolidate workspace action card viewmodels and invalidations ([#56418](https://github.com/okou-ai/okou/issues/56418)) ([c151555](https://github.com/okou-ai/okou/commit/c151555afb036df4b6138ccefa6346bbedd8f155))

## [0.150.0](https://github.com/okou-ai/okou/compare/android-v0.149.0...android-v0.150.0) (2026-12-15)


### Features

* **app:** render static html previews in chat replies under the markdown switch ([#56327](https://github.com/okou-ai/okou/issues/56327)) ([d77f705](https://github.com/okou-ai/okou/commit/d77f70565a82c7131786d9a3b38391cbf34863b0))


### Bug Fixes

* classify antigravity account verification failures ([#56381](https://github.com/okou-ai/okou/issues/56381)) ([8096cdd](https://github.com/okou-ai/okou/commit/8096cdd5c8b246bc6c6b133e1b509220c906eff7))

## [0.149.0](https://github.com/okou-ai/okou/compare/android-v0.148.0...android-v0.149.0) (2026-12-15)


### Features

* **android:** eliminate new-chat title flash and animate chat title changes ([#56398](https://github.com/okou-ai/okou/issues/56398)) ([97bc78c](https://github.com/okou-ai/okou/commit/97bc78c0a29d778c2dbc75139791dc1f9874047b))
* **android:** open previewable local composer draft attachments in full-screen viewers ([#56400](https://github.com/okou-ai/okou/issues/56400)) ([7ce72c9](https://github.com/okou-ai/okou/commit/7ce72c9db9b416126e3b979821f9dd8d9d698dbb))


### Refactoring

* **android:** move composable side effects to resumed lifecycle boundaries ([#56383](https://github.com/okou-ai/okou/issues/56383)) ([933ff00](https://github.com/okou-ai/okou/commit/933ff0081d4ca60f1dfa429c5c1e5ff0beae114a))
* **android:** simplify card write states and retire in-memory action recovery ([#56382](https://github.com/okou-ai/okou/issues/56382)) ([2a135b6](https://github.com/okou-ai/okou/commit/2a135b6aa4506354e37d18f15eeda7836457eff9))

## [0.148.0](https://github.com/okou-ai/okou/compare/android-v0.147.0...android-v0.148.0) (2026-12-15)


### Features

* **android:** add monochrome provider and vendor icons to model pickers and accounts ([#56380](https://github.com/okou-ai/okou/issues/56380)) ([8560cc5](https://github.com/okou-ai/okou/commit/8560cc5db13e8ce3094b0b944644cd433138edbc))
* **android:** show browsing scope titles in chat, draft and document previews ([#56389](https://github.com/okou-ai/okou/issues/56389)) ([1df20f5](https://github.com/okou-ai/okou/commit/1df20f578cfae00591c2e6ec44d9417c3049596d))


### Refactoring

* **android:** extract :core:auth module for auth contracts and clerk adapter ([#56392](https://github.com/okou-ai/okou/issues/56392)) ([dd72e48](https://github.com/okou-ai/okou/commit/dd72e48f693e453a1e0ced9c9a0d3fba29524971))
* **android:** simplify preview architecture and wide expand ([#56388](https://github.com/okou-ai/okou/issues/56388)) ([3271d3f](https://github.com/okou-ai/okou/commit/3271d3f5e6e1ad2d3b2df4e367f7a8e7872d354b))

## [0.147.0](https://github.com/okou-ai/okou/compare/android-v0.146.0...android-v0.147.0) (2026-12-14)


### Features

* **android:** support workspace invitations and creation on sign-in and workspace switcher ([#56324](https://github.com/okou-ai/okou/issues/56324)) ([e921634](https://github.com/okou-ai/okou/commit/e9216349f90216033b5c20dd734ee73e6f661efb))
* **android:** unify preview framing, full-viewport presentations, and video avatars ([#56300](https://github.com/okou-ai/okou/issues/56300)) ([741e898](https://github.com/okou-ai/okou/commit/741e8982f547bcd56c7bc9c2bcbb670ff03f6e53))


### Performance Improvements

* speed up resource cold starts with realtime signaling and trickle ice ([#56360](https://github.com/okou-ai/okou/issues/56360)) ([24b9d13](https://github.com/okou-ai/okou/commit/24b9d132d5475258c36676377a9215ee0108bc9b))

## [0.146.0](https://github.com/okou-ai/okou/compare/android-v0.145.0...android-v0.146.0) (2026-12-14)


### Features

* **android:** support native custom connector conversation cards ([#56346](https://github.com/okou-ai/okou/issues/56346)) ([5cb1b7e](https://github.com/okou-ai/okou/commit/5cb1b7e16412be81d07aab65f470ec1da35d6d5a))


### Bug Fixes

* **android:** store gradle r2 dependency cache archives by content hash ([#56339](https://github.com/okou-ai/okou/issues/56339)) ([8268255](https://github.com/okou-ai/okou/commit/82682554f7ae67744398dfeae066194722d7b26b))


### CI

* **android:** reuse the debug apk from device shard 2 ([#56353](https://github.com/okou-ai/okou/issues/56353)) ([ae7e644](https://github.com/okou-ai/okou/commit/ae7e644948750f147bb1c149becc0250f31aa696))

## [0.145.0](https://github.com/okou-ai/okou/compare/android-v0.144.0...android-v0.145.0) (2026-12-14)


### Features

* **android:** display model-scoped weekly subscription usage windows ([#56325](https://github.com/okou-ai/okou/issues/56325)) ([2f8079c](https://github.com/okou-ai/okou/commit/2f8079cc5493e5243b3358ffc43a210591e61557))


### Bug Fixes

* **android:** harden pdf preview isolated process, theme, and saved state ([#56338](https://github.com/okou-ai/okou/issues/56338)) ([ada9690](https://github.com/okou-ai/okou/commit/ada9690fd66516bd981f61abf5f26f3fa8e40dd9))
* **android:** preserve gradle cache inputs fingerprint and log phase timings ([#56316](https://github.com/okou-ai/okou/issues/56316)) ([cd122bc](https://github.com/okou-ai/okou/commit/cd122bc63ecaef01c457fc017414ec5a7f2d2a09))
* **android:** preserve sent attachment images across local-to-remote handoff ([#56279](https://github.com/okou-ai/okou/issues/56279)) ([aca2f81](https://github.com/okou-ai/okou/commit/aca2f8100f0f5d8a65a2f797067fa29a22be0501))


### CI

* **android:** install the release emulator image during apk assembly ([#56335](https://github.com/okou-ai/okou/issues/56335)) ([f0fe6d1](https://github.com/okou-ai/okou/commit/f0fe6d122e046f86ee5c4670853920e2868a4b65))


### Refactoring

* **android:** extract :core:database module to isolate room and ksp from :app ([#56332](https://github.com/okou-ai/okou/issues/56332)) ([6539f0d](https://github.com/okou-ai/okou/commit/6539f0d97e0dfde734a9a27ea81e823ad5f53956))
* **android:** migrate settings sheet to live transitions and delete snapshot engine ([#56344](https://github.com/okou-ai/okou/issues/56344)) ([8ddf2ce](https://github.com/okou-ai/okou/commit/8ddf2cefc0189f426e70273667e112f511111200))

## [0.144.0](https://github.com/okou-ai/okou/compare/android-v0.143.0...android-v0.144.0) (2026-12-14)


### Features

* parse and display claude model-scoped weekly subscription usage ([#56286](https://github.com/okou-ai/okou/issues/56286)) ([3101410](https://github.com/okou-ai/okou/commit/31014100a8e8974885de46bb94495c190e2034de))


### Refactoring

* **android:** make conversation history and artifact catalog state key-addressed ([#56143](https://github.com/okou-ai/okou/issues/56143)) ([63411bb](https://github.com/okou-ai/okou/commit/63411bbd6db09f55a9db4f45f3840dcb3f5cdcb9))

## [0.143.0](https://github.com/okou-ai/okou/compare/android-v0.142.0...android-v0.143.0) (2026-12-14)


### Features

* **android:** add filtering and bulk actions to mail batch review ([#56246](https://github.com/okou-ai/okou/issues/56246)) ([de4adbc](https://github.com/okou-ai/okou/commit/de4adbc4956107583a9bdc6da054cf53e5936780))
* clarify mcp form responses and streamline choice cards ([#56240](https://github.com/okou-ai/okou/issues/56240)) ([4bc0475](https://github.com/okou-ai/okou/commit/4bc04758bf6a5a61a66140a5ef98aaca6d5ac3ed))


### CI

* **android:** retire the legacy gradle dependency archive restore ([#56288](https://github.com/okou-ai/okou/issues/56288)) ([f9f831e](https://github.com/okou-ai/okou/commit/f9f831e5dbd840f8f83ecdab546659820b1b4188))


### Documentation

* **android:** skip local android sdk checks when sdk is absent ([#56287](https://github.com/okou-ai/okou/issues/56287)) ([a5952c4](https://github.com/okou-ai/okou/commit/a5952c4c5a2114a9c6bba4e9be54f0096616be57))

## [0.142.0](https://github.com/okou-ai/okou/compare/android-v0.141.0...android-v0.142.0) (2026-12-14)


### Features

* show workflow recap cards in chat and workflow details ([#56200](https://github.com/okou-ai/okou/issues/56200)) ([8ff091b](https://github.com/okou-ai/okou/commit/8ff091bc2a193344b141b06f4c6f679ea6aec8b5))


### CI

* **android:** share compatible gradle dependencies through private r2 ([#56228](https://github.com/okou-ai/okou/issues/56228)) ([492786c](https://github.com/okou-ai/okou/commit/492786c8e8a81c4374c5dda66b291a58c4e8e525))


### Performance Improvements

* **android:** adapt local gradle heap, reuse daemon, and clarify sandbox verification ([#56259](https://github.com/okou-ai/okou/issues/56259)) ([b5d45d3](https://github.com/okou-ai/okou/commit/b5d45d3deb5bc120250ee76af5f4a81ab7620174))

## [0.141.0](https://github.com/okou-ai/okou/compare/android-v0.140.1...android-v0.141.0) (2026-12-14)


### Features

* **android:** add native pdf basic reading across artifacts, chat, and composer drafts ([#56114](https://github.com/okou-ai/okou/issues/56114)) ([12c9645](https://github.com/okou-ai/okou/commit/12c9645086490bafb3eb7a98c25b99179024541d))

## [0.140.1](https://github.com/okou-ai/okou/compare/android-v0.140.0...android-v0.140.1) (2026-12-14)


### Refactoring

* **android:** finish followup migration and share workspace switches and overlay auth ([#56197](https://github.com/okou-ai/okou/issues/56197)) ([a8e049a](https://github.com/okou-ai/okou/commit/a8e049a9f8b9acd94a46e591ca360aad50a7a5ca))


### Performance Improvements

* **android:** reduce direct-distribution release apk size ([#56209](https://github.com/okou-ai/okou/issues/56209)) ([92cbc89](https://github.com/okou-ai/okou/commit/92cbc893e972c6a635ded6945acb821b9ab8fa16))

## [0.140.0](https://github.com/okou-ai/okou/compare/android-v0.139.1...android-v0.140.0) (2026-12-14)


### Features

* batch mac access changes while enforcing individual service grants ([#56187](https://github.com/okou-ai/okou/issues/56187)) ([20081dc](https://github.com/okou-ai/okou/commit/20081dcd4b965dadbd0cfeb4237125c000637617))

## [0.139.1](https://github.com/okou-ai/okou/compare/android-v0.139.0...android-v0.139.1) (2026-12-14)


### Bug Fixes

* **android:** preserve 404 confirmation when background detail checks overlap history deletion ([#56166](https://github.com/okou-ai/okou/issues/56166)) ([76502a8](https://github.com/okou-ai/okou/commit/76502a8e2bfcfd8fb3504697ba61f37dd034e1cc))

## [0.139.0](https://github.com/okou-ai/okou/compare/android-v0.138.0...android-v0.139.0) (2026-12-14)


### Features

* **android:** migrate chat composer to text field state and receive content ([#56106](https://github.com/okou-ai/okou/issues/56106)) ([a708ad2](https://github.com/okou-ai/okou/commit/a708ad2d192da39c64d04d5cccb7fe4ef91d2f79))
* **android:** prefetch and cache artifact link access ([#56133](https://github.com/okou-ai/okou/issues/56133)) ([9763dd7](https://github.com/okou-ai/okou/commit/9763dd7b85ae6183c86186fb908e3c4173e28c33))
* open remote terminals and desktops in sidebars ([#56152](https://github.com/okou-ai/okou/issues/56152)) ([aff001a](https://github.com/okou-ai/okou/commit/aff001a376087cd7da56138b48c3c5e56d5ec00a))

## [0.138.0](https://github.com/okou-ai/okou/compare/android-v0.137.0...android-v0.138.0) (2026-12-13)


### Features

* **android:** support camera photo capture in chat composer attachments ([#56096](https://github.com/okou-ai/okou/issues/56096)) ([9511b1e](https://github.com/okou-ai/okou/commit/9511b1ef41b56c21b031cf24a0bd5be90e49ae66))


### Bug Fixes

* **android:** support unified mac access and simplify remote device action model ([#56130](https://github.com/okou-ai/okou/issues/56130)) ([6018470](https://github.com/okou-ai/okou/commit/601847030199ec17016f899b0bcd8c13db9725a3))
* **android:** use breathing ring with exhale ripple for chat list running indicator ([#56118](https://github.com/okou-ai/okou/issues/56118)) ([62576d0](https://github.com/okou-ai/okou/commit/62576d03cd18e06d7b0c1f26265fd87fab362c7d))


### Refactoring

* make 17 chat, model and remote features permanent ([#56097](https://github.com/okou-ai/okou/issues/56097)) ([759a6a7](https://github.com/okou-ai/okou/commit/759a6a74f5960e8663214832346cce9d9b83b458))

## [0.137.0](https://github.com/okou-ai/okou/compare/android-v0.136.0...android-v0.137.0) (2026-12-13)


### Features

* add shared web terminals and direct node tunnels ([#56095](https://github.com/okou-ai/okou/issues/56095)) ([db12e6e](https://github.com/okou-ai/okou/commit/db12e6e25526725623acc09a1d9fed33a8e7960d))
* unify agent access on mac desktop across chats and device settings ([#56098](https://github.com/okou-ai/okou/issues/56098)) ([228e2fa](https://github.com/okou-ai/okou/commit/228e2fa8e485ec794a726713b30bea7d373abb33))


### Bug Fixes

* **android:** keep archive swipes smooth at project and pin boundaries ([#55929](https://github.com/okou-ai/okou/issues/55929)) ([72d9d46](https://github.com/okou-ai/okou/commit/72d9d46dfe18c1bad33bf00542b7f671ff3ab0bc))
* **android:** retire the legacy computer-use authorization handoff ([#56087](https://github.com/okou-ai/okou/issues/56087)) ([7d2a2e9](https://github.com/okou-ai/okou/commit/7d2a2e9957add1dfde72b5cffab081b640681d24))
* **android:** support remote connection and per-service device approvals ([#56060](https://github.com/okou-ai/okou/issues/56060)) ([185f93b](https://github.com/okou-ai/okou/commit/185f93b260955869ec47d23a46d64c395e5aba6c))


### Refactoring

* **android:** render live detail and tool pages during predictive back ([#55972](https://github.com/okou-ai/okou/issues/55972)) ([7a386ca](https://github.com/okou-ai/okou/commit/7a386caf19fe253511e50fda779615a06cf7e242))
* **android:** unify omnibox hub feedback, cache expiry, skeletons, and detail chrome ([#56062](https://github.com/okou-ai/okou/issues/56062)) ([513f963](https://github.com/okou-ai/okou/commit/513f963a0f41fad989fffe23adc559102bab1591))

## [0.136.0](https://github.com/okou-ai/okou/compare/android-v0.135.0...android-v0.136.0) (2026-12-13)


### Features

* separate owner tunnels from agent grants and stream node resources ([#56069](https://github.com/okou-ai/okou/issues/56069)) ([e6f5e05](https://github.com/okou-ai/okou/commit/e6f5e05318c30c060e8d73069726f1e6b0fd10b0))

## [0.135.0](https://github.com/okou-ai/okou/compare/android-v0.134.0...android-v0.135.0) (2026-12-13)


### Features

* **android:** show subscription model token usage in settings ([#56036](https://github.com/okou-ai/okou/issues/56036)) ([653ab6d](https://github.com/okou-ai/okou/commit/653ab6d33a46d3822f1ab69601b13c5c3dd65de2))
* share remote nodes with scoped relay access and run-owned sandbox nodes ([#56055](https://github.com/okou-ai/okou/issues/56055)) ([ba2669a](https://github.com/okou-ai/okou/commit/ba2669a9b1089778fa76cb57c244370e584d07f2))


### Bug Fixes

* **android:** align built-in tool settings with web ([#56024](https://github.com/okou-ai/okou/issues/56024)) ([c06a789](https://github.com/okou-ai/okou/commit/c06a789eec889c71662313acc66f44dead371e80))
* **android:** place turn actions above activity and refine textless turn ownership ([#56029](https://github.com/okou-ai/okou/issues/56029)) ([0765be5](https://github.com/okou-ai/okou/commit/0765be56d32875818ecceec396f68ace96774f26))


### Performance Improvements

* **android:** coalesce draft writes and unblock chat cache reads ([#55852](https://github.com/okou-ai/okou/issues/55852)) ([83a4c29](https://github.com/okou-ai/okou/commit/83a4c2960acc304dfbf02dcf3658e0d72c4874df))

## [0.134.0](https://github.com/okou-ai/okou/compare/android-v0.133.6...android-v0.134.0) (2026-12-13)


### Features

* **android:** improve code cards, diagram exports and tables in chat ([#55926](https://github.com/okou-ai/okou/issues/55926)) ([2fc1a2b](https://github.com/okou-ai/okou/commit/2fc1a2b901e2903ee6cbdb930da5baef333b252f))
* manage remote computer permissions by service ([#56022](https://github.com/okou-ai/okou/issues/56022)) ([1b07bbd](https://github.com/okou-ai/okou/commit/1b07bbd92f4b16eb43c36ce31899e169fedcab6e))

## [0.133.6](https://github.com/okou-ai/okou/compare/android-v0.133.5...android-v0.133.6) (2026-12-13)


### Bug Fixes

* **android:** use dual ripples for chat list running indicator ([#56003](https://github.com/okou-ai/okou/issues/56003)) ([2cdc418](https://github.com/okou-ai/okou/commit/2cdc4180f6c16e37bc71f56192a19ee4aa3c3290))

## [0.133.5](https://github.com/okou-ai/okou/compare/android-v0.133.4...android-v0.133.5) (2026-12-13)


### Bug Fixes

* **android:** preserve retrofit response types in optimized releases ([#55994](https://github.com/okou-ai/okou/issues/55994)) ([5a83034](https://github.com/okou-ai/okou/commit/5a830346b05d3f31610c02621a60b2b1264e445d))

## [0.133.4](https://github.com/okou-ai/okou/compare/android-v0.133.3...android-v0.133.4) (2026-12-13)


### Refactoring

* **android:** use neutral workflow labels and solid primary palette previews ([#55989](https://github.com/okou-ai/okou/issues/55989)) ([dc7b7e1](https://github.com/okou-ai/okou/commit/dc7b7e1223c536c88998ed386eb8c3a94daf2153))

## [0.133.3](https://github.com/okou-ai/okou/compare/android-v0.133.2...android-v0.133.3) (2026-12-13)


### Bug Fixes

* **android:** preserve whole urls in share preview title warnings ([#55922](https://github.com/okou-ai/okou/issues/55922)) ([493c18d](https://github.com/okou-ai/okou/commit/493c18de890c6637aff84d872a287e6c4aa2664f))


### Refactoring

* retire private networks and standalone remote hosts ([#55982](https://github.com/okou-ai/okou/issues/55982)) ([13d3bc8](https://github.com/okou-ai/okou/commit/13d3bc8a62de0d57bd97b02ef3416e0ef69fe314))

## [0.133.2](https://github.com/okou-ai/okou/compare/android-v0.133.1...android-v0.133.2) (2026-12-13)


### Bug Fixes

* **android:** warn about r2 links with port zero in share previews ([#55960](https://github.com/okou-ai/okou/issues/55960)) ([fdc7f25](https://github.com/okou-ai/okou/commit/fdc7f25fdc1e5ace26e49ee804038432f9aed71f))

## [0.133.1](https://github.com/okou-ai/okou/compare/android-v0.133.0...android-v0.133.1) (2026-12-13)


### Bug Fixes

* **android:** distinguish running status from unread ([#55927](https://github.com/okou-ai/okou/issues/55927)) ([400c3df](https://github.com/okou-ai/okou/commit/400c3df25ca2e926b41db43313d3b59b72b3bcef))
* **android:** keep workspace labels literal in share previews ([#55916](https://github.com/okou-ai/okou/issues/55916)) ([092f736](https://github.com/okou-ai/okou/commit/092f73685e8a6516fb7de7d03abe4e0cbb9416b7))
* **android:** replace primary workspace snapshots with live transitions ([#55652](https://github.com/okou-ai/okou/issues/55652)) ([ee9dcc3](https://github.com/okou-ai/okou/commit/ee9dcc31b97653b87ac8ee5a7093f317d81f505a))

## [0.133.0](https://github.com/okou-ai/okou/compare/android-v0.132.2...android-v0.133.0) (2026-12-12)


### Features

* **android:** fade in reply credit usage without a skeleton ([#55864](https://github.com/okou-ai/okou/issues/55864)) ([9f480f0](https://github.com/okou-ai/okou/commit/9f480f026cbb1b2296c03dbb602629c3df4671f2))


### Bug Fixes

* **android:** clarify the chat header and fit project and model names ([#55889](https://github.com/okou-ai/okou/issues/55889)) ([d1045e7](https://github.com/okou-ai/okou/commit/d1045e7642ff5e94f1b7e021f70a9e7e30e03deb))
* **android:** distinguish the running pulse from unread chats ([#55906](https://github.com/okou-ai/okou/issues/55906)) ([812e63b](https://github.com/okou-ai/okou/commit/812e63b9400eb5a7efca9e4ce51152b154000364))
* **android:** refresh cached reply credits on return after realtime resync ([#55915](https://github.com/okou-ai/okou/issues/55915)) ([01ba198](https://github.com/okou-ai/okou/commit/01ba198cb84f1ffd069d946571be4f217082f0e8))
* **chat:** deduplicate card follow-ups across web and android and preserve delivery outcomes ([#55806](https://github.com/okou-ai/okou/issues/55806)) ([9ea0dde](https://github.com/okou-ai/okou/commit/9ea0dded305a147df9bbb5b7e913d63d97cc5692))

## [0.132.2](https://github.com/okou-ai/okou/compare/android-v0.132.1...android-v0.132.2) (2026-12-12)


### Bug Fixes

* **android:** align the reply fork input with the chat composer ([#55888](https://github.com/okou-ai/okou/issues/55888)) ([d5208ed](https://github.com/okou-ai/okou/commit/d5208eddef8f5ebe166ed9f45ddf7a736e7dac45))
* **android:** distinguish workflow automation sources and conditions ([#55856](https://github.com/okou-ai/okou/issues/55856)) ([ddebdbf](https://github.com/okou-ai/okou/commit/ddebdbf7a6cf846952d512dd59828a95726dfdd3))
* **android:** keep banking account selection explicit and expire visible grants ([#55813](https://github.com/okou-ai/okou/issues/55813)) ([8bb5009](https://github.com/okou-ai/okou/commit/8bb50093565e58b52fd17bf91cbfb84062d3a267))

## [0.132.1](https://github.com/okou-ai/okou/compare/android-v0.132.0...android-v0.132.1) (2026-12-12)


### Bug Fixes

* **android:** align chat and project swipe actions with list rows ([#55869](https://github.com/okou-ai/okou/issues/55869)) ([9efef17](https://github.com/okou-ai/okou/commit/9efef17150d1e4a81efd88b84b1c28632eacb581))
* **android:** keep the running dot readable throughout the pulse ([#55858](https://github.com/okou-ai/okou/issues/55858)) ([6d00eb2](https://github.com/okou-ai/okou/commit/6d00eb24af43ceceaa38a543ec6a4af6d780ef6c))
* **android:** match workspace references and file disclosures in share previews ([#55788](https://github.com/okou-ai/okou/issues/55788)) ([019f451](https://github.com/okou-ai/okou/commit/019f4511794b3919aa5a85a3eb69307ebeb7c4e0))
* **android:** show active media loading labels when animations are disabled ([#55860](https://github.com/okou-ai/okou/issues/55860)) ([4aa67fa](https://github.com/okou-ai/okou/commit/4aa67fabaaad9386cd6d8ceb37436566f74d82aa))

## [0.132.0](https://github.com/okou-ai/okou/compare/android-v0.131.2...android-v0.132.0) (2026-12-12)


### Features

* **android:** fork a chat from a specific assistant reply ([#55794](https://github.com/okou-ai/okou/issues/55794)) ([bb31905](https://github.com/okou-ai/okou/commit/bb319052bac152415e276530e7ca31f3dd55d092))
* **android:** show recipient bounce details and bounced email counts in mail review ([#55797](https://github.com/okou-ai/okou/issues/55797)) ([5a2ab20](https://github.com/okou-ai/okou/commit/5a2ab20a3eb12135a0028714baec3d0cab23d479))
* **android:** show the selected model in new and existing chat app bars ([#55786](https://github.com/okou-ai/okou/issues/55786)) ([87ef507](https://github.com/okou-ai/okou/commit/87ef507307fb573e95532d3520deacc89b53706b))


### Bug Fixes

* **android:** avoid rollback claims for unconfirmed changes ([#55819](https://github.com/okou-ai/okou/issues/55819)) ([4c399a8](https://github.com/okou-ai/okou/commit/4c399a8a8e87ab4d5720b6e14cb72a1312109071))
* **android:** refresh saved permissions and reconcile remote device receipts ([#55796](https://github.com/okou-ai/okou/issues/55796)) ([4b3eba0](https://github.com/okou-ai/okou/commit/4b3eba02f067d5ab6146f745e1959db78e4fe9ed))
* **api:** reject stale artifact visibility updates ([#55838](https://github.com/okou-ai/okou/issues/55838)) ([1297b2a](https://github.com/okou-ai/okou/commit/1297b2a519a69b9671d4dc4dae7295c96424fe83))


### Documentation

* **android:** clarify layout review criteria across window and font sizes ([#55774](https://github.com/okou-ai/okou/issues/55774)) ([e1e64cb](https://github.com/okou-ai/okou/commit/e1e64cbe8f8fe86dbeeffc2873e9f1c97449a3e0))

## [0.131.2](https://github.com/okou-ai/okou/compare/android-v0.131.1...android-v0.131.2) (2026-12-12)


### Bug Fixes

* **android:** clarify artifact sharing audiences and access roles ([#55789](https://github.com/okou-ai/okou/issues/55789)) ([853e7c4](https://github.com/okou-ai/okou/commit/853e7c46f58cc9940d1faedf799e4d88cd697701))


### Performance Improvements

* **android:** isolate root, conversation, and composer recompositions ([#55749](https://github.com/okou-ai/okou/issues/55749)) ([1cfa971](https://github.com/okou-ai/okou/commit/1cfa97124fcccadee63237709a1238940bd760ac))

## [0.131.1](https://github.com/okou-ai/okou/compare/android-v0.131.0...android-v0.131.1) (2026-12-12)


### Bug Fixes

* **android:** keep workflow suggestions stable during refresh ([#55748](https://github.com/okou-ai/okou/issues/55748)) ([67395f5](https://github.com/okou-ai/okou/commit/67395f58c8fd46c9bd702c4e542e36e66e266369)) [#55747](https://github.com/okou-ai/okou/issues/55747)
* **android:** retire the shell authorization handoff in conversation history ([#55795](https://github.com/okou-ai/okou/issues/55795)) ([deee4a9](https://github.com/okou-ai/okou/commit/deee4a92bc557060802da4fdcb416f04be15c672))

## [0.131.0](https://github.com/okou-ai/okou/compare/android-v0.130.3...android-v0.131.0) (2026-12-12)


### Features

* fork a chat from a specific assistant reply ([#55765](https://github.com/okou-ai/okou/issues/55765)) ([058922e](https://github.com/okou-ai/okou/commit/058922e6d1cea0f2dbe942f53281f77b6f3c5fac))

## [0.130.3](https://github.com/okou-ai/okou/compare/android-v0.130.2...android-v0.130.3) (2026-12-11)


### Refactoring

* remove expired deployment compatibility ([#55750](https://github.com/okou-ai/okou/issues/55750)) ([9bc5a02](https://github.com/okou-ai/okou/commit/9bc5a023a8d1300f6a3692607a26f031af4d54d9))

## [0.130.2](https://github.com/okou-ai/okou/compare/android-v0.130.1...android-v0.130.2) (2026-12-11)


### Refactoring

* **android:** harden workspace lifecycle and bound caches ([#55723](https://github.com/okou-ai/okou/issues/55723)) ([00d9f0e](https://github.com/okou-ai/okou/commit/00d9f0e69f2bb8561802c013cad8da7260aa4bfc))

## [0.130.1](https://github.com/okou-ai/okou/compare/android-v0.130.0...android-v0.130.1) (2026-12-11)


### Bug Fixes

* **android:** keep the pinned separator stable during archive swipes ([#55725](https://github.com/okou-ai/okou/issues/55725)) ([a2b98a8](https://github.com/okou-ai/okou/commit/a2b98a842ab2380588acf57cc04679903027fd4e))

## [0.130.0](https://github.com/okou-ai/okou/compare/android-v0.129.7...android-v0.130.0) (2026-12-11)


### Features

* **android:** render native latex math in conversations (closes [#55424](https://github.com/okou-ai/okou/issues/55424)) ([#55685](https://github.com/okou-ai/okou/issues/55685)) ([f57fee2](https://github.com/okou-ai/okou/commit/f57fee26ffcdf9872889280c399c4376c52b1bf4))

## [0.129.7](https://github.com/okou-ai/okou/compare/android-v0.129.6...android-v0.129.7) (2026-12-11)


### Bug Fixes

* **android:** scope banking grants and recover browser input failures (closes [#55667](https://github.com/okou-ai/okou/issues/55667)) ([#55681](https://github.com/okou-ai/okou/issues/55681)) ([1923142](https://github.com/okou-ai/okou/commit/192314240bb77c1f5209809b592a8cf30a5bdd21))

## [0.129.6](https://github.com/okou-ai/okou/compare/android-v0.129.5...android-v0.129.6) (2026-12-11)


### Bug Fixes

* **android:** reconcile conversation approval and handoff cards ([#55679](https://github.com/okou-ai/okou/issues/55679)) ([e89310a](https://github.com/okou-ai/okou/commit/e89310a610cfc17ac79a598f10938858be20b51f))
* **android:** reconcile queued mail review and improve draft rendering ([#55683](https://github.com/okou-ai/okou/issues/55683)) ([e795209](https://github.com/okou-ai/okou/commit/e7952092131a2c5b48488d9481a40e7f5ab69262))
* **android:** repair conversation url cards and follow-up retry (closes [#55668](https://github.com/okou-ai/okou/issues/55668)) ([#55676](https://github.com/okou-ai/okou/issues/55676)) ([1dc5f76](https://github.com/okou-ai/okou/commit/1dc5f7631d36f0d11ff32cca106b98d289fe3ce5))

## [0.129.5](https://github.com/okou-ai/okou/compare/android-v0.129.4...android-v0.129.5) (2026-12-11)


### Bug Fixes

* **android:** dismiss conversation sharing on notification taps ([#55675](https://github.com/okou-ai/okou/issues/55675)) ([883f8f9](https://github.com/okou-ai/okou/commit/883f8f996b897e7847fce87238109661aed1cc02))

## [0.129.4](https://github.com/okou-ai/okou/compare/android-v0.129.3...android-v0.129.4) (2026-12-11)


### Bug Fixes

* **android:** standardize conversation form sheets (closes [#55614](https://github.com/okou-ai/okou/issues/55614)) ([#55628](https://github.com/okou-ai/okou/issues/55628)) ([5b34f57](https://github.com/okou-ai/okou/commit/5b34f5783b9312a8ada35079144d9cfac119efab))

## [0.129.3](https://github.com/okou-ai/okou/compare/android-v0.129.2...android-v0.129.3) (2026-12-11)


### Bug Fixes

* **android:** align conversation action card status colors ([#55626](https://github.com/okou-ai/okou/issues/55626)) ([d4b07f9](https://github.com/okou-ai/okou/commit/d4b07f9708abc459048603db6f00f54e69bfeb74))

## [0.129.2](https://github.com/okou-ai/okou/compare/android-v0.129.1...android-v0.129.2) (2026-12-11)


### Bug Fixes

* **android:** backfill composer mention suggestions ([#55633](https://github.com/okou-ai/okou/issues/55633)) ([2c0df66](https://github.com/okou-ai/okou/commit/2c0df665f80a6ee1d03023c5251e0a19f4763cdf))
* **android:** reconcile design specs and disabled new chat styling ([#55634](https://github.com/okou-ai/okou/issues/55634)) ([c3a64ad](https://github.com/okou-ai/okou/commit/c3a64ad0c4b5bedd4941c91136b912f2a5fdce14))
* **android:** resolve conversation card and overlay edge cases (closes [#55577](https://github.com/okou-ai/okou/issues/55577)) ([#55593](https://github.com/okou-ai/okou/issues/55593)) ([9e49a82](https://github.com/okou-ai/okou/commit/9e49a824c97911e3c33b970792d37a526710d9e8))

## [0.129.1](https://github.com/okou-ai/okou/compare/android-v0.129.0...android-v0.129.1) (2026-12-11)


### Bug Fixes

* **android:** enable platform back callbacks at the application level ([#55598](https://github.com/okou-ai/okou/issues/55598)) ([cdb4a2b](https://github.com/okou-ai/okou/commit/cdb4a2b6c18b58e57b998f704e91565a63c1eae0))


### Refactoring

* **app:** retire hosted download api compatibility ([#55604](https://github.com/okou-ai/okou/issues/55604)) ([f0b7800](https://github.com/okou-ai/okou/commit/f0b78002e4cafc753d9a3068b7597c6731648c16))

## [0.129.0](https://github.com/okou-ai/okou/compare/android-v0.128.0...android-v0.129.0) (2026-12-11)


### Features

* **android:** add predictive back to settings sheet subpages ([#55567](https://github.com/okou-ai/okou/issues/55567)) ([cece97e](https://github.com/okou-ai/okou/commit/cece97e8b23b771da91f93de12857775f3b0515b))


### Bug Fixes

* **android:** repair inline markdown and streaming link boundaries (closes [#55579](https://github.com/okou-ai/okou/issues/55579)) ([#55589](https://github.com/okou-ai/okou/issues/55589)) ([f11315a](https://github.com/okou-ai/okou/commit/f11315ae7bb52a134bdc459fa2fd9d6e88bf8e69))

## [0.128.0](https://github.com/okou-ai/okou/compare/android-v0.127.0...android-v0.128.0) (2026-12-11)


### Features

* **android:** polish image and in-pane transitions ([#55565](https://github.com/okou-ai/okou/issues/55565)) ([6b958cf](https://github.com/okou-ai/okou/commit/6b958cf3b18c414558d86b4d17c645e95885415c))

## [0.127.0](https://github.com/okou-ai/okou/compare/android-v0.126.0...android-v0.127.0) (2026-12-11)


### Features

* **android:** show bounced email status ([#55586](https://github.com/okou-ai/okou/issues/55586)) ([97af1f0](https://github.com/okou-ai/okou/commit/97af1f0e08c3ac43dae73ff4afe2140e3bd1bf46))


### Bug Fixes

* **android:** align paged sheet headings without back ([#55547](https://github.com/okou-ai/okou/issues/55547)) ([1736d53](https://github.com/okou-ai/okou/commit/1736d532a55f17ba1418700f8c7f2104c718020f))
* **android:** preserve wide and connector permissions back motion ([#55566](https://github.com/okou-ai/okou/issues/55566)) ([9ea89a7](https://github.com/okou-ai/okou/commit/9ea89a74b90072ed312f8e169fc4aeec510b44d9))

## [0.126.0](https://github.com/okou-ai/okou/compare/android-v0.125.0...android-v0.126.0) (2026-12-11)


### Features

* **android:** animate phone contextual connector hub navigation (closes [#55551](https://github.com/okou-ai/okou/issues/55551)) ([#55564](https://github.com/okou-ai/okou/issues/55564)) ([30fb1a3](https://github.com/okou-ai/okou/commit/30fb1a3ee140d547b7fdb81c01ef86a96ffe59f7))


### Bug Fixes

* **android:** preserve and deduplicate predictive back previews ([#55562](https://github.com/okou-ai/okou/issues/55562)) ([c71025f](https://github.com/okou-ai/okou/commit/c71025fac8796fbd935c737dd5de97a1f23bb40e))

## [0.125.0](https://github.com/okou-ai/okou/compare/android-v0.124.0...android-v0.125.0) (2026-12-10)


### Features

* **android:** edit connector firewall permissions (closes [#55459](https://github.com/okou-ai/okou/issues/55459)) ([#55467](https://github.com/okou-ai/okou/issues/55467)) ([88adbee](https://github.com/okou-ai/okou/commit/88adbeed5c6a1dec310658a7c2a4bfc8d90ab22c))
* **android:** extend predictive back to secondary pages and tools (closes [#55449](https://github.com/okou-ai/okou/issues/55449)) ([#55541](https://github.com/okou-ai/okou/issues/55541)) ([457fc88](https://github.com/okou-ai/okou/commit/457fc88fc2f80445baa3d058dee0e168daf953b5))
* **android:** group find and artifacts by local calendar day ([#55535](https://github.com/okou-ai/okou/issues/55535)) ([c25d824](https://github.com/okou-ai/okou/commit/c25d82400e96e322d914c144e8355b516df2cbea))


### Bug Fixes

* **android:** handle conversation card startup and recovery ([#55539](https://github.com/okou-ai/okou/issues/55539)) ([4cd7d45](https://github.com/okou-ai/okou/commit/4cd7d456e2422c37ef1ffe85a98cd4bb3725e30b)) [#55528](https://github.com/okou-ai/okou/issues/55528)
* **android:** reconcile conversation action card state ([#55536](https://github.com/okou-ai/okou/issues/55536)) ([9e92cd0](https://github.com/okou-ai/okou/commit/9e92cd044e299ae4744fad66692b1eb8c7a0174a))
* **android:** stabilize native mail review and batch links ([#55537](https://github.com/okou-ai/okou/issues/55537)) ([e224e41](https://github.com/okou-ai/okou/commit/e224e4158c1596b827a03e7ce046b62e6679d4e1))


### Refactoring

* **api:** decouple billing ledger from agent_runs ([#55487](https://github.com/okou-ai/okou/issues/55487)) ([8d559c7](https://github.com/okou-ai/okou/commit/8d559c769943306c4fd46ce61b5ee11f3e097e90))

## [0.124.0](https://github.com/okou-ai/okou/compare/android-v0.123.0...android-v0.124.0) (2026-12-10)


### Features

* **android:** support @ mentions for chats and projects in composer ([#55532](https://github.com/okou-ai/okou/issues/55532)) ([12bcca9](https://github.com/okou-ai/okou/commit/12bcca910bbd74d8b91257f09d2e55d5cfadc26c))


### Bug Fixes

* **android:** report notification routing failures and protect share handoff (closes [#55440](https://github.com/okou-ai/okou/issues/55440)) ([#55475](https://github.com/okou-ai/okou/issues/55475)) ([fc00d44](https://github.com/okou-ai/okou/commit/fc00d44dac41aeddf9244619ecb7b5adf68ac638))


### Refactoring

* **android:** split update storage and recover corrupt preferences ([#55529](https://github.com/okou-ai/okou/issues/55529)) ([19cbf87](https://github.com/okou-ai/okou/commit/19cbf87c8d0b2a4f18c106d871ce441c5402df2a))

## [0.123.0](https://github.com/okou-ai/okou/compare/android-v0.122.2...android-v0.123.0) (2026-12-10)


### Features

* add nano banana 3 image generation ([#55473](https://github.com/okou-ai/okou/issues/55473)) ([22f7a6c](https://github.com/okou-ai/okou/commit/22f7a6c27b20c0930d4165128dea0b9535a61a12))
* **android:** add native mcp form elicitation cards ([#55462](https://github.com/okou-ai/okou/issues/55462)) ([d64634f](https://github.com/okou-ai/okou/commit/d64634fd1f656e6654d608ff779b91cff161f9f4))
* **android:** add predictive back to primary workspace routes (closes [#55448](https://github.com/okou-ai/okou/issues/55448)) ([#55482](https://github.com/okou-ai/okou/issues/55482)) ([63b6514](https://github.com/okou-ai/okou/commit/63b6514c49d1c0f6a5b52c12940698198f95a3bd))
* **android:** group conversation find results by date ([#55507](https://github.com/okou-ai/okou/issues/55507)) ([3423187](https://github.com/okou-ai/okou/commit/342318738f41cb53141a25a3d3f60282221ad07b))
* **android:** render rich inline markdown in conversations (closes [#55423](https://github.com/okou-ai/okou/issues/55423)) ([#55498](https://github.com/okou-ai/okou/issues/55498)) ([9f9fc81](https://github.com/okou-ai/okou/commit/9f9fc81026ab8203c9e5dccc096ddbadf7cef727))


### Bug Fixes

* **android:** scope project actions and restore composer naming ([#55471](https://github.com/okou-ai/okou/issues/55471)) ([0f9b46e](https://github.com/okou-ai/okou/commit/0f9b46e48408b308f0b3ea3f4a5c813d86da3547))
* preserve authorized hosted publication downloads ([#55496](https://github.com/okou-ai/okou/issues/55496)) ([2b76c69](https://github.com/okou-ai/okou/commit/2b76c69756161b1d6edafe9d18356eaeaefa7965))


### Performance Improvements

* **android:** decouple build metadata from compilation ([#55522](https://github.com/okou-ai/okou/issues/55522)) ([b0ebfc6](https://github.com/okou-ai/okou/commit/b0ebfc63d3c1d17b23cd02db64fdc3ab202ea042))

## [0.122.2](https://github.com/okou-ai/okou/compare/android-v0.122.1...android-v0.122.2) (2026-12-10)


### Bug Fixes

* **android:** preserve for you attachment skips and reconcile suggestion sends ([#55454](https://github.com/okou-ai/okou/issues/55454)) ([acb9ed7](https://github.com/okou-ai/okou/commit/acb9ed7b486bdde4e917b2ff77f84301e8c994af))


### Performance Improvements

* **android:** remove buildSrc and defer license dependency resolution ([#55465](https://github.com/okou-ai/okou/issues/55465)) ([e5df00a](https://github.com/okou-ai/okou/commit/e5df00ab349e5a35eaf0c72435339f3b24bf3ffc))

## [0.122.1](https://github.com/okou-ai/okou/compare/android-v0.122.0...android-v0.122.1) (2026-12-10)


### Bug Fixes

* **android:** restore browser input jvm and lint checks ([#55461](https://github.com/okou-ai/okou/issues/55461)) ([61537c7](https://github.com/okou-ai/okou/commit/61537c76f3f6c5eb55c674650ee7b9a500575ab0))

## [0.122.0](https://github.com/okou-ai/okou/compare/android-v0.121.0...android-v0.122.0) (2026-12-10)


### Features

* **android:** add _debug-gated run debug link to reply action bar ([#55443](https://github.com/okou-ai/okou/issues/55443)) ([97d6af2](https://github.com/okou-ai/okou/commit/97d6af2f546aa6a799dacfaaee8e5d6c090a3049))

## [0.121.0](https://github.com/okou-ai/okou/compare/android-v0.120.0...android-v0.121.0) (2026-12-10)


### Features

* **android:** add native browser input requests ([#55412](https://github.com/okou-ai/okou/issues/55412)) ([0db2fd2](https://github.com/okou-ai/okou/commit/0db2fd2325d21e1e517d7e1d939135771cd4f2a2))
* **android:** animate secondary conversation and tool pages ([#55316](https://github.com/okou-ai/okou/issues/55316)) ([a2aad8e](https://github.com/okou-ai/okou/commit/a2aad8e4deb8383c85092b90e12509b8195784d9))

## [0.120.0](https://github.com/okou-ai/okou/compare/android-v0.119.0...android-v0.120.0) (2026-12-10)


### Features

* **api:** check sent gmail threads for bounces ([#55378](https://github.com/okou-ai/okou/issues/55378)) ([f24ca93](https://github.com/okou-ai/okou/commit/f24ca93b5c66944aa21da26600063cb377f41e5f))


### Bug Fixes

* **android:** align read-only share message rendering with conversation transcript ([#55417](https://github.com/okou-ai/okou/issues/55417)) ([ca5a0d9](https://github.com/okou-ai/okou/commit/ca5a0d9676a812f590db1dbadbcfe20907d4df49))
* **android:** use semibold for active model account status ([#55429](https://github.com/okou-ai/okou/issues/55429)) ([8d84403](https://github.com/okou-ai/okou/commit/8d84403b8bc37487c6c01482c7159f714fd5de0c))

## [0.119.0](https://github.com/okou-ai/okou/compare/android-v0.118.2...android-v0.119.0) (2026-12-10)


### Features

* merge desktop workspace bindings into event-sourced projects ([#55408](https://github.com/okou-ai/okou/issues/55408)) ([e0feb1c](https://github.com/okou-ai/okou/commit/e0feb1ce0c35744ad444810dc0db8e9ff17f2973))

## [0.118.2](https://github.com/okou-ai/okou/compare/android-v0.118.1...android-v0.118.2) (2026-12-10)


### Bug Fixes

* **android:** standardize multi-step settings sheet motion ([#55400](https://github.com/okou-ai/okou/issues/55400)) ([957d15d](https://github.com/okou-ai/okou/commit/957d15dad18a0e70f135247b96964cf21d42aea7))

## [0.118.1](https://github.com/okou-ai/okou/compare/android-v0.118.0...android-v0.118.1) (2026-12-10)


### Bug Fixes

* **android:** report link clipboard failures ([#55385](https://github.com/okou-ai/okou/issues/55385)) ([9a6b66d](https://github.com/okou-ai/okou/commit/9a6b66d4339086cef291706081b6fb2a54cc8c42))
* **android:** resolve minor license failure punctuation and design spec mismatches ([#55404](https://github.com/okou-ai/okou/issues/55404)) ([df11add](https://github.com/okou-ai/okou/commit/df11add49b12ae1397205205728a35c4ad6b6492))
* **android:** unify conversation resource card spec, trailing tint, and browser read-failure color ([#55399](https://github.com/okou-ai/okou/issues/55399)) ([fcdbeee](https://github.com/okou-ai/okou/commit/fcdbeeedfe6716d153fa6a6752ff337f4098cf6a))


### CI

* **android:** rebalance debug jvm test shards ([#55387](https://github.com/okou-ai/okou/issues/55387)) ([01274a8](https://github.com/okou-ai/okou/commit/01274a88e521e180a03bed3f861e222697dbcc7f))


### Documentation

* **android:** update state-and-feedback data patterns and write-reconciliation rules ([#55389](https://github.com/okou-ai/okou/issues/55389)) ([1a4d61c](https://github.com/okou-ai/okou/commit/1a4d61c5e2d9abe1a9e71df82b927396e143baf0))

## [0.118.0](https://github.com/okou-ai/okou/compare/android-v0.117.0...android-v0.118.0) (2026-12-10)


### Features

* **android:** add personal banking access cards and account review ([#55352](https://github.com/okou-ai/okou/issues/55352)) ([a039b46](https://github.com/okou-ai/okou/commit/a039b46d7ba463c42cbd4d0230d0f934ddc8054b))


### Bug Fixes

* **android:** report conversation clipboard failures ([#55347](https://github.com/okou-ai/okou/issues/55347)) ([6ba972b](https://github.com/okou-ai/okou/commit/6ba972be4dd6837e038624e31d8ea93ac0cc8289))

## [0.117.0](https://github.com/okou-ai/okou/compare/android-v0.116.0...android-v0.117.0) (2026-12-09)


### Features

* **android:** add cloud browser session preview cards ([#55339](https://github.com/okou-ai/okou/issues/55339)) ([ba8d8f2](https://github.com/okou-ai/okou/commit/ba8d8f2aa88664ab26a5f298d543d73f5c515644))


### Bug Fixes

* **android:** align reply actions and spacing with material 3 extra small ([#55322](https://github.com/okou-ai/okou/issues/55322)) ([eda92ef](https://github.com/okou-ai/okou/commit/eda92ef501695bc25b1c999c4037c7eda98d0fc8))


### Refactoring

* **android:** keep run stop in the conversation activity row ([#55348](https://github.com/okou-ai/okou/issues/55348)) ([2170573](https://github.com/okou-ai/okou/commit/2170573de4e4b4e76d7c2632ee59080df4bf2f25))

## [0.116.0](https://github.com/okou-ai/okou/compare/android-v0.115.0...android-v0.116.0) (2026-12-09)


### Features

* add workspaces entity, skills indexing, and loopback file search ([#55318](https://github.com/okou-ai/okou/issues/55318)) ([533b5fb](https://github.com/okou-ai/okou/commit/533b5fb7652bf5758aeafc75f5b8acce380922d8))


### Bug Fixes

* **android:** unify trusted artifact link resolution ([#55330](https://github.com/okou-ai/okou/issues/55330)) ([bc2d101](https://github.com/okou-ai/okou/commit/bc2d10166e83ce1e0649d5ccd64d8abf89422c64))

## [0.115.0](https://github.com/okou-ai/okou/compare/android-v0.114.0...android-v0.115.0) (2026-12-09)


### Features

* **mail:** add server-side batch send and minute gmail send queue ([#55320](https://github.com/okou-ai/okou/issues/55320)) ([59692e1](https://github.com/okou-ai/okou/commit/59692e1a4a0eaea619e937766aab6cb56fdb1f50))

## [0.114.0](https://github.com/okou-ai/okou/compare/android-v0.113.0...android-v0.114.0) (2026-12-09)


### Features

* **android:** add an offline open source license reader ([#55263](https://github.com/okou-ai/okou/issues/55263)) ([c18d4df](https://github.com/okou-ai/okou/commit/c18d4dfa96c13fd0e110976abef64ebeacfdd21d))
* **android:** review mail drafts from conversation cards ([#55185](https://github.com/okou-ai/okou/issues/55185)) ([0ad1f6f](https://github.com/okou-ai/okou/commit/0ad1f6f3161c74d4bede76d81b9fec632fb1606e))

## [0.113.0](https://github.com/okou-ai/okou/compare/android-v0.112.1...android-v0.113.0) (2026-12-09)


### Features

* **android:** add reply actions and per-run credit usage ([#55262](https://github.com/okou-ai/okou/issues/55262)) ([b0faf71](https://github.com/okou-ai/okou/commit/b0faf71e893518ab28f66b3909b483372104823e))


### Bug Fixes

* **android:** align handoff and recovery card first reads ([#55290](https://github.com/okou-ai/okou/issues/55290)) ([9ce8576](https://github.com/okou-ai/okou/commit/9ce85766b1b08329535f07f98c7f2606fecd465e))
* **android:** recover chat cache failures silently ([#55298](https://github.com/okou-ai/okou/issues/55298)) ([e0bd314](https://github.com/okou-ai/okou/commit/e0bd314d117829be9ea72ba04c1a12a2bb1ed84a))

## [0.112.1](https://github.com/okou-ai/okou/compare/android-v0.112.0...android-v0.112.1) (2026-12-09)


### Bug Fixes

* **android:** reconcile media skeleton, recovery stacking threshold, and minor spec drift ([#55280](https://github.com/okou-ai/okou/issues/55280)) ([5ccbfb2](https://github.com/okou-ai/okou/commit/5ccbfb27e9fb96c71a3a9c14bdbb73d389479c24))

## [0.112.0](https://github.com/okou-ai/okou/compare/android-v0.111.1...android-v0.112.0) (2026-12-09)


### Features

* **android:** expand native mermaid diagram support ([#55257](https://github.com/okou-ai/okou/issues/55257)) ([7a1424a](https://github.com/okou-ai/okou/commit/7a1424a28afcee78d7d4c763fc5853cd556cc85b))


### Bug Fixes

* **android:** unify conversation and artifact link sharing panels ([#55249](https://github.com/okou-ai/okou/issues/55249)) ([776394c](https://github.com/okou-ai/okou/commit/776394c62f466fa31a399d93fcf7983894fa4599))

## [0.111.1](https://github.com/okou-ai/okou/compare/android-v0.111.0...android-v0.111.1) (2026-12-09)


### Refactoring

* **android:** unify short-window full-screen adaptive panels ([#55255](https://github.com/okou-ai/okou/issues/55255)) ([9000abd](https://github.com/okou-ai/okou/commit/9000abd580c0240b830fc4ade0a457c60aacdd03))

## [0.111.0](https://github.com/okou-ai/okou/compare/android-v0.110.1...android-v0.111.0) (2026-12-09)


### Features

* **android:** animate primary workspace navigation ([#55236](https://github.com/okou-ai/okou/issues/55236)) ([a4938f9](https://github.com/okou-ai/okou/commit/a4938f94f2a98cb43dfbefad6b43865c8fb43155))
* **app:** add contextual composer placeholders ([#55250](https://github.com/okou-ai/okou/issues/55250)) ([21996d8](https://github.com/okou-ai/okou/commit/21996d8bbbba6ce59f533db5dfdc081b1e77327a))


### Bug Fixes

* **android:** reconcile link wallet consent follow-ups across reauthorization ([#55254](https://github.com/okou-ai/okou/issues/55254)) ([5421414](https://github.com/okou-ai/okou/commit/5421414756985dd4be26a66f66aa7c3522db3afe))

## [0.110.1](https://github.com/okou-ai/okou/compare/android-v0.110.0...android-v0.110.1) (2026-12-09)


### Bug Fixes

* **android:** align settings choice and disabled row styling ([#55247](https://github.com/okou-ai/okou/issues/55247)) ([3ceffc0](https://github.com/okou-ai/okou/commit/3ceffc09a9da3e7ce4dd64ceade0348355e8ec81))
* **android:** align shared controls with the design spec ([#55189](https://github.com/okou-ai/okou/issues/55189)) ([ad7c8fe](https://github.com/okou-ai/okou/commit/ad7c8fe8d1c97253f7824e8f61e2be1456cd0fb5))


### Documentation

* **android:** align the built-in default model name ([#55229](https://github.com/okou-ai/okou/issues/55229)) ([978a201](https://github.com/okou-ai/okou/commit/978a2017ba52599fe8a228af5741522e7c8e516b))

## [0.110.0](https://github.com/okou-ai/okou/compare/android-v0.109.1...android-v0.110.0) (2026-12-09)


### Features

* **android:** animate the full workspace search transition ([#55218](https://github.com/okou-ai/okou/issues/55218)) ([cd7d72a](https://github.com/okou-ai/okou/commit/cd7d72af8c9e0ae0faf4c2b5a7f6c6963b26f120))


### Bug Fixes

* **android:** align retry controls and write reconciliation with the design spec ([#55213](https://github.com/okou-ai/okou/issues/55213)) ([19e8f3c](https://github.com/okou-ai/okou/commit/19e8f3cf3f4f8ba72ce45b93b0713e4fadbe3d41))
* **android:** unify external link handling and browser feedback ([#55208](https://github.com/okou-ai/okou/issues/55208)) ([67edd2e](https://github.com/okou-ai/okou/commit/67edd2e18cc81345fa6588da7bbbc18565a6c9bf))

## [0.109.1](https://github.com/okou-ai/okou/compare/android-v0.109.0...android-v0.109.1) (2026-12-09)


### Bug Fixes

* **android:** reconcile design specification and shared ui tokens ([#55206](https://github.com/okou-ai/okou/issues/55206)) ([6ae61a1](https://github.com/okou-ai/okou/commit/6ae61a161ce0801d510807d42999913ee087dbce))
* **android:** retire the cloud browser default preference ([#55196](https://github.com/okou-ai/okou/issues/55196)) ([4d6c844](https://github.com/okou-ai/okou/commit/4d6c844fa88ce87e274d3ca8ecd876e4cf0fb6ba))
* **android:** unify conversation action card presentation ([#55207](https://github.com/okou-ai/okou/issues/55207)) ([45a5f51](https://github.com/okou-ai/okou/commit/45a5f51fd7de4d0d06af484b78965a61719d19bc))


### Documentation

* **android:** specify for you paging exceptions ([#55201](https://github.com/okou-ai/okou/issues/55201)) ([b68d842](https://github.com/okou-ai/okou/commit/b68d842c77ec4269d3448f217adeb5e188bffade))


### Refactoring

* **android:** align detail widths and list item padding ([#55212](https://github.com/okou-ai/okou/issues/55212)) ([7f8947e](https://github.com/okou-ai/okou/commit/7f8947e9320169badc7526065583e3d5bd0cb0fe))

## [0.109.0](https://github.com/okou-ai/okou/compare/android-v0.108.0...android-v0.109.0) (2026-12-09)


### Features

* rename built-in auto model display name to okou ([#55180](https://github.com/okou-ai/okou/issues/55180)) ([097c6b3](https://github.com/okou-ai/okou/commit/097c6b3e21c8e5ea6f7f77778c21dcd83f0463a4))

## [0.108.0](https://github.com/okou-ai/okou/compare/android-v0.107.0...android-v0.108.0) (2026-12-09)


### Features

* **android:** surface tool matches in workspace search ([#55179](https://github.com/okou-ai/okou/issues/55179)) ([8ed59be](https://github.com/okou-ai/okou/commit/8ed59be34dd4ebad250222b2fdd52c807c2c535c))

## [0.107.0](https://github.com/okou-ai/okou/compare/android-v0.106.1...android-v0.107.0) (2026-12-09)


### Features

* **chat:** store workspace in thread meta and retire legacy remote toggles ([#55164](https://github.com/okou-ai/okou/issues/55164)) ([a0aad8b](https://github.com/okou-ai/okou/commit/a0aad8bf2ec24eee4b588f48156ccf78726e13cc))

## [0.106.1](https://github.com/okou-ai/okou/compare/android-v0.106.0...android-v0.106.1) (2026-12-09)


### Bug Fixes

* **android:** refresh conversation approval and reset cards across clients ([#55121](https://github.com/okou-ai/okou/issues/55121)) ([1b85c91](https://github.com/okou-ai/okou/commit/1b85c9114b7c25e195f13c23e8b108bc25390a1f))

## [0.106.0](https://github.com/okou-ai/okou/compare/android-v0.105.1...android-v0.106.0) (2026-12-09)


### Features

* **android:** add directory cards to blank workspace search ([#55144](https://github.com/okou-ai/okou/issues/55144)) ([0e62bb1](https://github.com/okou-ai/okou/commit/0e62bb1b64c9aa83d2168f5180a3f44cb7519cc3))

## [0.105.1](https://github.com/okou-ai/okou/compare/android-v0.105.0...android-v0.105.1) (2026-12-08)


### Bug Fixes

* **android:** isolate signed transfer failures and align session retries ([#55136](https://github.com/okou-ai/okou/issues/55136)) ([a2a27bd](https://github.com/okou-ai/okou/commit/a2a27bd8d602732dd4ff1ab29e1a294ba7974e89))

## [0.105.0](https://github.com/okou-ai/okou/compare/android-v0.104.0...android-v0.105.0) (2026-12-08)


### Features

* **android:** animate workspace search from the chat list ([#55108](https://github.com/okou-ai/okou/issues/55108)) ([536f694](https://github.com/okou-ai/okou/commit/536f694089d9407dc7a22abae031edf65bdbe00a))

## [0.104.0](https://github.com/okou-ai/okou/compare/android-v0.103.0...android-v0.104.0) (2026-12-08)


### Features

* **android:** add billing and wallet conversation handoffs ([#55087](https://github.com/okou-ai/okou/issues/55087)) ([97eb0fa](https://github.com/okou-ai/okou/commit/97eb0fa97b87ea80356e83974792093eb67b66ba))
* **android:** configure feature switches in developer options ([#55081](https://github.com/okou-ai/okou/issues/55081)) ([48fbe42](https://github.com/okou-ai/okou/commit/48fbe42a72b465d07db0f4c92773ef0ca19e559c))

## [0.103.0](https://github.com/okou-ai/okou/compare/android-v0.102.1...android-v0.103.0) (2026-12-08)


### Features

* **android:** offer new projects in chat destination pickers ([#55074](https://github.com/okou-ai/okou/issues/55074)) ([a5092a9](https://github.com/okou-ai/okou/commit/a5092a957bb4a4474eacb7b1b3a3054750cf4392))
* **android:** share conversation snapshots from chat ([#55077](https://github.com/okou-ai/okou/issues/55077)) ([5856144](https://github.com/okou-ai/okou/commit/5856144a6a7192b218bfdbdcf8838e232355deb8))


### Bug Fixes

* **android:** prevent row taps on unsupported swipes ([#55098](https://github.com/okou-ai/okou/issues/55098)) ([cb569a5](https://github.com/okou-ai/okou/commit/cb569a53e7d58fd83e00c8659a3a5b4a4f987e92))

## [0.102.1](https://github.com/okou-ai/okou/compare/android-v0.102.0...android-v0.102.1) (2026-12-08)


### Bug Fixes

* **android:** keep okou visible while claimed input syncs ([#55078](https://github.com/okou-ai/okou/issues/55078)) ([0ac017d](https://github.com/okou-ai/okou/commit/0ac017d9d117031483845a409e43cc560be1628f))

## [0.102.0](https://github.com/okou-ai/okou/compare/android-v0.101.0...android-v0.102.0) (2026-12-08)


### Features

* **android:** support cloud browser authorization and codex reset cards ([#55046](https://github.com/okou-ai/okou/issues/55046)) ([00cf49c](https://github.com/okou-ai/okou/commit/00cf49c44bffdbd827c1ac8deac342b8758dd196))
* **android:** swipe a project to start a chat ([#55067](https://github.com/okou-ai/okou/issues/55067)) ([58fbf9f](https://github.com/okou-ai/okou/commit/58fbf9f78d0a2a08944971c917be70113293cadd))

## [0.101.0](https://github.com/okou-ai/okou/compare/android-v0.100.1...android-v0.101.0) (2026-12-08)


### Features

* **android:** move new project to the end of the chat filter menu ([#55042](https://github.com/okou-ai/okou/issues/55042)) ([16d7ea6](https://github.com/okou-ai/okou/commit/16d7ea65acdef0750521a9baf82066ac24c6d603))


### Bug Fixes

* **android:** unify connector account policy rows ([#55035](https://github.com/okou-ai/okou/issues/55035)) ([47b6554](https://github.com/okou-ai/okou/commit/47b6554ecf37fcca2bc9b60a3f17cba450baa07d))


### Refactoring

* **android:** name wide saved ui state fields ([#55044](https://github.com/okou-ai/okou/issues/55044)) ([e5834fc](https://github.com/okou-ai/okou/commit/e5834fcde5fd794a412809122eab5a18c4a65d80))


### Performance Improvements

* **android:** isolate history cache revisions by chat ([#55056](https://github.com/okou-ai/okou/issues/55056)) ([6a731d6](https://github.com/okou-ai/okou/commit/6a731d68c51925e0a3f4818e7e9227f7b4bdb470))

## [0.100.1](https://github.com/okou-ai/okou/compare/android-v0.100.0...android-v0.100.1) (2026-12-08)


### Bug Fixes

* **android:** keep streaming replies steady as the transcript grows ([#55036](https://github.com/okou-ai/okou/issues/55036)) ([6ac35d0](https://github.com/okou-ai/okou/commit/6ac35d01730cef302800f3bf4958a4b5bf050817))

## [0.100.0](https://github.com/okou-ai/okou/compare/android-v0.99.3...android-v0.100.0) (2026-12-08)


### Features

* **android:** support connector actions in conversations ([#54996](https://github.com/okou-ai/okou/issues/54996)) ([224bfa8](https://github.com/okou-ai/okou/commit/224bfa8b992d21bf1bb791d1c69da92539bf7605))


### Bug Fixes

* **android:** discard stale previews after run completion ([#55021](https://github.com/okou-ai/okou/issues/55021)) ([0822401](https://github.com/okou-ai/okou/commit/0822401943694e04b148d24844792fde1a33ab84))
* **android:** use the Okou accent for chat notifications ([#55024](https://github.com/okou-ai/okou/issues/55024)) ([1251859](https://github.com/okou-ai/okou/commit/125185912b91d574b00120f886ff7c7a7bb6fa25))


### Refactoring

* **android:** extract chat list mutation owners ([#55017](https://github.com/okou-ai/okou/issues/55017)) ([bd85b75](https://github.com/okou-ai/okou/commit/bd85b75505edeab1b6a1a12d8142f36e0bd0ac45))

## [0.99.3](https://github.com/okou-ai/okou/compare/android-v0.99.2...android-v0.99.3) (2026-12-08)


### Bug Fixes

* **android:** scope project mutation gates to affected projects ([#55016](https://github.com/okou-ai/okou/issues/55016)) ([0204c7b](https://github.com/okou-ai/okou/commit/0204c7bb13f395efc3f03f3d13f04e7430974582))

## [0.99.2](https://github.com/okou-ai/okou/compare/android-v0.99.1...android-v0.99.2) (2026-12-08)


### Bug Fixes

* **android:** release mute actions before indicator refresh ([#55000](https://github.com/okou-ai/okou/issues/55000)) ([06286a7](https://github.com/okou-ai/okou/commit/06286a76828232936aad55aa6f880663cb32fe4c))


### Refactoring

* **android:** reconcile project chats across workspace panes ([#55008](https://github.com/okou-ai/okou/issues/55008)) ([c9384dc](https://github.com/okou-ai/okou/commit/c9384dceb7fa440b478ab9cbc7cdb6f820796c23))

## [0.99.1](https://github.com/okou-ai/okou/compare/android-v0.99.0...android-v0.99.1) (2026-12-08)


### Bug Fixes

* **android:** preserve drafts across pending ime updates ([#54981](https://github.com/okou-ai/okou/issues/54981)) ([3c747a5](https://github.com/okou-ai/okou/commit/3c747a53938cc78be9944f7290712b773d2f053f))

## [0.99.0](https://github.com/okou-ai/okou/compare/android-v0.98.1...android-v0.99.0) (2026-12-08)


### Features

* **android:** add conversation remote device approval cards ([#54919](https://github.com/okou-ai/okou/issues/54919)) ([e5bf8de](https://github.com/okou-ai/okou/commit/e5bf8de84bb42054544f3052bb6d1806caba388d))


### Bug Fixes

* **android:** synchronize native scrolling in screenshot recipes ([#54969](https://github.com/okou-ai/okou/issues/54969)) ([aaa5359](https://github.com/okou-ai/okou/commit/aaa535914ec2fa3bb53965bf01594f426f2534b7))
* **android:** unify settings diagnostics and detail layouts ([#54925](https://github.com/okou-ai/okou/issues/54925)) ([278da4c](https://github.com/okou-ai/okou/commit/278da4c3cc941f6a4438b7437d2c2a2d9ce6b657))

## [0.98.1](https://github.com/okou-ai/okou/compare/android-v0.98.0...android-v0.98.1) (2026-12-08)


### Bug Fixes

* **android:** restore workspace navigation and picker focus ([#54902](https://github.com/okou-ai/okou/issues/54902)) ([fe0278a](https://github.com/okou-ai/okou/commit/fe0278ae692a551a9834a9e1b27aa405eef27586))

## [0.98.0](https://github.com/okou-ai/okou/compare/android-v0.97.0...android-v0.98.0) (2026-12-07)


### Features

* **android:** add streaming-safe bare url scanning and complete previewable artifact cards ([#54625](https://github.com/okou-ai/okou/issues/54625)) ([d5f0c5e](https://github.com/okou-ai/okou/commit/d5f0c5e98d4f0d581a331b21ea4e57bca26261d6))
* **android:** animate live conversation updates ([#54911](https://github.com/okou-ai/okou/issues/54911)) ([f8026d8](https://github.com/okou-ai/okou/commit/f8026d89bf360f20e3ab96885b3241ec5e14a64b))
* **android:** animate the first-send destination chip ([#54917](https://github.com/okou-ai/okou/issues/54917)) ([bb20705](https://github.com/okou-ai/okou/commit/bb207058d2c558853ce132dea16a895e1a75030e))
* **android:** unify workspace search, workflows, connectors, and artifacts into omnibox hub ([#54731](https://github.com/okou-ai/okou/issues/54731)) ([d0cdc8e](https://github.com/okou-ai/okou/commit/d0cdc8e4784a1693808077849a0daeb8a70a5ca5))


### Performance Improvements

* **android:** coalesce post-write indicator reads ([#54904](https://github.com/okou-ai/okou/issues/54904)) ([2f72358](https://github.com/okou-ai/okou/commit/2f72358a07f67be1094ab2c9a4d6f72db0736cbb))

## [0.97.0](https://github.com/okou-ai/okou/compare/android-v0.96.2...android-v0.97.0) (2026-12-07)


### Features

* **android:** show background push diagnostics in developer options ([#54886](https://github.com/okou-ai/okou/issues/54886)) ([492fd71](https://github.com/okou-ai/okou/commit/492fd7139290b2bcb6a1797aa2a3681b310c38ac))


### Bug Fixes

* **android:** align form validation and choice interaction ([#54876](https://github.com/okou-ai/okou/issues/54876)) ([74dde56](https://github.com/okou-ai/okou/commit/74dde562e291c7aa1bd02dcdeaf9a3bc69617928))
* **android:** keep unclaimed prompts in the conversation timeline ([#54877](https://github.com/okou-ai/okou/issues/54877)) ([a365ed0](https://github.com/okou-ai/okou/commit/a365ed0ee70aa185740ad0181bedf3d97822244a))
* **android:** route feedback through the active pane ([#54893](https://github.com/okou-ai/okou/issues/54893)) ([61e8092](https://github.com/okou-ai/okou/commit/61e8092e81f7449ac1d854d477458be59544fe26))


### Refactoring

* **android:** separate composer uploads, draft sync, and send retry cadence ([#54891](https://github.com/okou-ai/okou/issues/54891)) ([dcfc368](https://github.com/okou-ai/okou/commit/dcfc368bb77d65ee4227237f4fc6bad2fdbd6cea))

## [0.96.2](https://github.com/okou-ai/okou/compare/android-v0.96.1...android-v0.96.2) (2026-12-07)


### Bug Fixes

* **android:** complete 401/403 snapshot eviction and default model retry unification ([#54723](https://github.com/okou-ai/okou/issues/54723)) ([0cc2e08](https://github.com/okou-ai/okou/commit/0cc2e0890aff4c95fd003b5ac52b0afbfe859211))
* **android:** show model account selection with a radio button ([#54865](https://github.com/okou-ai/okou/issues/54865)) ([81947fb](https://github.com/okou-ai/okou/commit/81947fb03767d85410e7c41b59c3a383fd4ce214))

## [0.96.1](https://github.com/okou-ai/okou/compare/android-v0.96.0...android-v0.96.1) (2026-12-07)


### Refactoring

* **chat:** retire the cancellation recovery pending thread state ([#54814](https://github.com/okou-ai/okou/issues/54814)) ([c33142b](https://github.com/okou-ai/okou/commit/c33142b1603a2ba04986ebb4a92b5b37a5741eba))

## [0.96.0](https://github.com/okou-ai/okou/compare/android-v0.95.0...android-v0.96.0) (2026-12-07)


### Features

* add composer thread workspace binding ([#54820](https://github.com/okou-ai/okou/issues/54820)) ([058736b](https://github.com/okou-ai/okou/commit/058736b7bcc05cd38a16957e7f2c5ee729bd12b8))

## [0.95.0](https://github.com/okou-ai/okou/compare/android-v0.94.1...android-v0.95.0) (2026-12-07)


### Features

* **android:** add debug-gated developer options with build commit link ([#54821](https://github.com/okou-ai/okou/issues/54821)) ([61f74ed](https://github.com/okou-ai/okou/commit/61f74ed3d4040e346e5b53d2e471561823c6f865))

## [0.94.1](https://github.com/okou-ai/okou/compare/android-v0.94.0...android-v0.94.1) (2026-12-07)


### Bug Fixes

* **android:** wire legacy output.error recovery and refresh stale recovery cards ([#54797](https://github.com/okou-ai/okou/issues/54797)) ([e847bce](https://github.com/okou-ai/okou/commit/e847bce45e9262d197a331bf65d9c94e1b824aaf))

## [0.94.0](https://github.com/okou-ai/okou/compare/android-v0.93.2...android-v0.94.0) (2026-12-07)


### Features

* **android:** integrate fcm messaging, session-bound token registration, and notification rendering ([#54676](https://github.com/okou-ai/okou/issues/54676)) ([aa1f195](https://github.com/okou-ai/okou/commit/aa1f1956a0afa83b2645842f021b0d0c2211757c))

## [0.93.2](https://github.com/okou-ai/okou/compare/android-v0.93.1...android-v0.93.2) (2026-12-07)


### Bug Fixes

* **android:** scope pin-order and move locks and stabilize open menus ([#54699](https://github.com/okou-ai/okou/issues/54699)) ([2ba3342](https://github.com/okou-ai/okou/commit/2ba3342cc4de9f8eef377637a3d4be82f8cc8d56))


### Refactoring

* **android:** unify detail bars, two-pane splits, search state, and skeletons ([#54671](https://github.com/okou-ai/okou/issues/54671)) ([2ad633a](https://github.com/okou-ai/okou/commit/2ad633a8435b4fc274cd7970805af9d70f8bb1b4))

## [0.93.1](https://github.com/okou-ai/okou/compare/android-v0.93.0...android-v0.93.1) (2026-12-07)


### Performance Improvements

* **android:** avoid repeated sync validation, SimpleDateFormat parsing, and full-list rebuilds ([#54700](https://github.com/okou-ai/okou/issues/54700)) ([0e3608b](https://github.com/okou-ai/okou/commit/0e3608b7bdd063a50d99e9b67e15b8dde3c4a0d1))

## [0.93.0](https://github.com/okou-ai/okou/compare/android-v0.92.0...android-v0.93.0) (2026-12-07)


### Features

* **android:** support model account usage reset in settings ([#54684](https://github.com/okou-ai/okou/issues/54684)) ([ec15dad](https://github.com/okou-ai/okou/commit/ec15dade804ef9f5673422e108f041dd231ae8a6))
* run codex subscriptions on native codex and retire the codex execution switch ([#54685](https://github.com/okou-ai/okou/issues/54685)) ([6d6f676](https://github.com/okou-ai/okou/commit/6d6f676cab42543ff83a46ae5907cf0637c5bb67))


### Refactoring

* **android:** unify memory snapshot caches, read timing marks, and retry backoff loops ([#54665](https://github.com/okou-ai/okou/issues/54665)) ([5ce09ac](https://github.com/okou-ai/okou/commit/5ce09ac385bc6de8e983d3767cb0d1e778c8039b))

## [0.92.0](https://github.com/okou-ai/okou/compare/android-v0.91.0...android-v0.92.0) (2026-12-06)


### Features

* **android:** support creating a new chat from system share ([#54610](https://github.com/okou-ai/okou/issues/54610)) ([96340c8](https://github.com/okou-ai/okou/commit/96340c86245dc2b886dc8811784b9b2bb8b4fe57))


### Bug Fixes

* **android:** restore compact 18sp conversation top app bar title exception ([#54672](https://github.com/okou-ai/okou/issues/54672)) ([80ef881](https://github.com/okou-ai/okou/commit/80ef881a4455bab297669a9a5799d3c3d4ece7da))


### CI

* **android:** add manual workflow to build signed release apk from main ([#54635](https://github.com/okou-ai/okou/issues/54635)) ([40f42f5](https://github.com/okou-ai/okou/commit/40f42f51cc1c7b15b4bbb529bfd2e2a21fd85098))
* **android:** upload signed apk and r8 mapping as separate artifacts ([#54668](https://github.com/okou-ai/okou/issues/54668)) ([c5c9e78](https://github.com/okou-ai/okou/commit/c5c9e7899ca640cce83f8008b221ccbed24f0a2b))


### Refactoring

* **android:** unify optimistic write coalescing, visit-scoped notices, and safe write retries ([#54655](https://github.com/okou-ai/okou/issues/54655)) ([24da344](https://github.com/okou-ai/okou/commit/24da3446a394033b55ea55f56c52035e86224483))
* **android:** unify user-facing english error copy under md3 ux writing rules ([#54650](https://github.com/okou-ai/okou/issues/54650)) ([768c2b7](https://github.com/okou-ai/okou/commit/768c2b7c70e04efcbdd7fe90dfb66b8b3b4fd8b9))

## [0.91.0](https://github.com/okou-ai/okou/compare/android-v0.90.1...android-v0.91.0) (2026-12-06)


### Features

* **api:** add android push registration store and notification reconciliation routes ([#54640](https://github.com/okou-ai/okou/issues/54640)) ([1f196e9](https://github.com/okou-ai/okou/commit/1f196e91e9c69639b6cac512c66c8487f87ad5db))


### Bug Fixes

* **android:** defer proactive settings fallback focus while loading ([#54618](https://github.com/okou-ai/okou/issues/54618)) ([190460f](https://github.com/okou-ai/okou/commit/190460f38156ec218f307ab4f68f23c93f04d257))
* **android:** preserve system cjk fallback weights in geist typography ([#54639](https://github.com/okou-ai/okou/issues/54639)) ([1da8b27](https://github.com/okou-ai/okou/commit/1da8b27094575c6d2fef1dc3f837855b8f8581fd))
* **android:** unify form edit baselines, action button defaults, and choice row styling ([#54617](https://github.com/okou-ai/okou/issues/54617)) ([7679987](https://github.com/okou-ai/okou/commit/76799875da43292cdc57e13d2d1dba394097383b))


### Refactoring

* **android:** adopt m3 expressive segmented list layout for search and directory screens ([#54562](https://github.com/okou-ai/okou/issues/54562)) ([6d74b12](https://github.com/okou-ai/okou/commit/6d74b120736a778feefb4152298a8b6f400ab204))
* **android:** unify adaptive panels, workspace chooser rows, and trailing icon sizes ([#54637](https://github.com/okou-ai/okou/issues/54637)) ([7576fd9](https://github.com/okou-ai/okou/commit/7576fd9994c3677a594700f30d743d0f6463f071))

## [0.90.1](https://github.com/okou-ai/okou/compare/android-v0.90.0...android-v0.90.1) (2026-12-06)


### Bug Fixes

* **android:** align safe write retries with retry-after and remove extra manual retries ([#54517](https://github.com/okou-ai/okou/issues/54517)) ([6ca1a3a](https://github.com/okou-ai/okou/commit/6ca1a3a3c8f1fb2c41e5d8a71763210bf6c9ca0f))
* **android:** prevent duplicate main activity launches from launcher ([#54569](https://github.com/okou-ai/okou/issues/54569)) ([2c42171](https://github.com/okou-ai/okou/commit/2c42171a8a5c54148b714a01ea83e9d3f726d65e))
* **android:** render structured feedback quotes, notes, suggestion context, and inline references ([#54575](https://github.com/okou-ai/okou/issues/54575)) ([ae15239](https://github.com/okou-ai/okou/commit/ae152397776d5246d35edcf626faed6550a75e9d))


### Refactoring

* **android:** converge typography on material 3 defaults and geist weights ([#54509](https://github.com/okou-ai/okou/issues/54509)) ([2745de3](https://github.com/okou-ai/okou/commit/2745de33d9940881ee03e1040d611fe0f8000c29))
* **android:** finish shared read timing, bounded reads, and pane feedback ([#54580](https://github.com/okou-ai/okou/issues/54580)) ([2274334](https://github.com/okou-ai/okou/commit/2274334b8bccc9c3a841850f89c734a7e79900ea))

## [0.90.0](https://github.com/okou-ai/okou/compare/android-v0.89.1...android-v0.90.0) (2026-12-06)


### Features

* **android:** unify video and audio playback, previews, and media3 disk caching ([#54467](https://github.com/okou-ai/okou/issues/54467)) ([01f768c](https://github.com/okou-ai/okou/commit/01f768cfdaa880f362ba89e902b8aab61cd085cf))


### Bug Fixes

* **android:** align google ai account visibility, recovery, and model picker ([#54496](https://github.com/okou-ai/okou/issues/54496)) ([b80f6e0](https://github.com/okou-ai/okou/commit/b80f6e0de4bf8d9408a4c6a4e79ca0b8284765d4))
* **android:** balance composer leading plus spacing inside focus border ([#54558](https://github.com/okou-ai/okou/issues/54558)) ([f039942](https://github.com/okou-ai/okou/commit/f039942ff90b598c4849201f970398cdc82aa338))
* **android:** extend shared return-focus reveal and undo focus restoration ([#54476](https://github.com/okou-ai/okou/issues/54476)) ([e9998fa](https://github.com/okou-ai/okou/commit/e9998fa3366565cd115f69ac49148758ba066858))
* **android:** make conversation snackbar a pure overlay ([#54470](https://github.com/okou-ai/okou/issues/54470)) ([7413676](https://github.com/okou-ai/okou/commit/74136763929117042ba002bbc4f83f23c0a3c68e))
* **android:** mark unread chats read immediately when cached latest reply is visible ([#54519](https://github.com/okou-ai/okou/issues/54519)) ([26efc6f](https://github.com/okou-ai/okou/commit/26efc6f4ca8b56e0ee533afd567c89d8b26aff02))
* **android:** order debug lint analysis after apk packaging ([#54473](https://github.com/okou-ai/okou/issues/54473)) ([198f862](https://github.com/okou-ai/okou/commit/198f86204a4a659b7476766efa37ba43c27fa211))
* **android:** separate chat options dismiss from back and unify sub-panel behavior ([#54491](https://github.com/okou-ai/okou/issues/54491)) ([156eded](https://github.com/okou-ai/okou/commit/156eded2e19adea83853a80b3e16dff8124cd033))


### Documentation

* **android:** remove unimplemented task confirmations from android/design ([#54458](https://github.com/okou-ai/okou/issues/54458)) ([f96e7e2](https://github.com/okou-ai/okou/commit/f96e7e20b01c015c0646d3e85c959f5aacaefbaa))
* **android:** specify artifact catalog search and filter chips ([#54465](https://github.com/okou-ai/okou/issues/54465)) ([12fc1de](https://github.com/okou-ai/okou/commit/12fc1de9869385c0197c2a1d2afc8ef15b78c8cf))
* **android:** unify shared coil image cache specification ([#54461](https://github.com/okou-ai/okou/issues/54461)) ([6ed30aa](https://github.com/okou-ai/okou/commit/6ed30aa1876690d4f8f2fa325c4866f30b6dd4f8))


### Refactoring

* **android:** align project deletion with optimistic chat deletion ([#54468](https://github.com/okou-ai/okou/issues/54468)) ([9ab911a](https://github.com/okou-ai/okou/commit/9ab911ada2d28cb98d2349cdb1e1198595bae146))
* **android:** unify connector member access policy with silent optimistic saves ([#54494](https://github.com/okou-ai/okou/issues/54494)) ([c212bbd](https://github.com/okou-ai/okou/commit/c212bbdcec1075747bfe7337fffe5a99dc48c200))
* **android:** unify email updates toggle with optimistic settings saves ([#54460](https://github.com/okou-ai/okou/issues/54460)) ([98d7886](https://github.com/okou-ai/okou/commit/98d78860e3636df8161bea50f07d8c31da66967d))
* retire workflow run history reads ([#54478](https://github.com/okou-ai/okou/issues/54478)) ([546d610](https://github.com/okou-ai/okou/commit/546d61023728f49398bfe42626aa4d56f09f3bb7))

## [0.89.1](https://github.com/okou-ai/okou/compare/android-v0.89.0...android-v0.89.1) (2026-12-05)


### Bug Fixes

* **android:** unify conversation trigger sources with inline text actions ([#54421](https://github.com/okou-ai/okou/issues/54421)) ([aec773b](https://github.com/okou-ai/okou/commit/aec773be65b9de04b2543db0000848f5d32c7917))


### Refactoring

* **android:** persist shared coil image caches ([#54354](https://github.com/okou-ai/okou/issues/54354)) ([5cf72bf](https://github.com/okou-ai/okou/commit/5cf72bf053acc37b3781610ecf7e4cc039db3f11))
* **android:** unify adaptive panel chrome, compact full-screen insets, and overlay snackbars ([#54282](https://github.com/okou-ai/okou/issues/54282)) ([a1d534b](https://github.com/okou-ai/okou/commit/a1d534b6e570213195134e977a216c726d4bbc42))

## [0.89.0](https://github.com/okou-ai/okou/compare/android-v0.88.4...android-v0.89.0) (2026-12-05)


### Features

* **android:** show model changes in conversation history ([#54345](https://github.com/okou-ai/okou/issues/54345)) ([1c4ff31](https://github.com/okou-ai/okou/commit/1c4ff3159707ef5b7af87c920dddba0403c34d21))


### Bug Fixes

* **android:** use default on-surface-variant tint for inline stop and completion mark ([#54401](https://github.com/okou-ai/okou/issues/54401)) ([01b9e24](https://github.com/okou-ai/okou/commit/01b9e24699c82d592c5b79307d7e0dafde754c80))

## [0.88.4](https://github.com/okou-ai/okou/compare/android-v0.88.3...android-v0.88.4) (2026-12-05)


### Bug Fixes

* **android:** align chat composer editing and attachment previews ([#54351](https://github.com/okou-ai/okou/issues/54351)) ([08c2a88](https://github.com/okou-ai/okou/commit/08c2a887e78d945d813dd40a83895b313f1a80f2))

## [0.88.3](https://github.com/okou-ai/okou/compare/android-v0.88.2...android-v0.88.3) (2026-12-04)


### Bug Fixes

* **android:** align outlined icons and the shared component spec ([#54289](https://github.com/okou-ai/okou/issues/54289)) ([882111b](https://github.com/okou-ai/okou/commit/882111b3d40b7ae9e9928ed440baae641616b1f4))
* **android:** keep composer feedback with the message ([#54300](https://github.com/okou-ai/okou/issues/54300)) ([d579731](https://github.com/okou-ai/okou/commit/d5797315f37a2529fedc5cb3a7ca12d9da888dab))
* **android:** keep optimistic settings saves silent ([#54328](https://github.com/okou-ai/okou/issues/54328)) ([33d3c81](https://github.com/okou-ai/okou/commit/33d3c812a0730beacc9cdbbe56c6315c1cf5ef92))
* **android:** keep the zoomed detail in place when the original loads ([#54312](https://github.com/okou-ai/okou/issues/54312)) ([256afa8](https://github.com/okou-ai/okou/commit/256afa84d26caa7414759925f5bbc0a5a2e34134))
* **android:** make chat row swipe resistance noticeable before release ([#54316](https://github.com/okou-ai/okou/issues/54316)) ([60f24e3](https://github.com/okou-ai/okou/commit/60f24e3eec219adfb52f68483ecb4d01f55cc296))
* **android:** remove duplicated composer action spacing ([#54333](https://github.com/okou-ai/okou/issues/54333)) ([6159bd0](https://github.com/okou-ai/okou/commit/6159bd019cad5a494665c2ec4cfaa4188629fc75))
* **android:** reuse authorized images when paging through previews ([#54290](https://github.com/okou-ai/okou/issues/54290)) ([3b21f31](https://github.com/okou-ai/okou/commit/3b21f31401d2d1ddc86c75c29a6ba6049a055452))
* **android:** reuse member connector reads across chats ([#54301](https://github.com/okou-ai/okou/issues/54301)) ([f95abfc](https://github.com/okou-ai/okou/commit/f95abfc74f11860316a3c45827b912f881fc9528))
* **android:** show google ai model accounts during the pilot ([#54325](https://github.com/okou-ai/okou/issues/54325)) ([1783a6e](https://github.com/okou-ai/okou/commit/1783a6ebfa9400b75ccb22aa6aa558760ca33eff))
* **android:** unify catalog and search layouts ([#54188](https://github.com/okou-ai/okou/issues/54188)) ([2bce2e2](https://github.com/okou-ai/okou/commit/2bce2e2c3f88df2c63eaf2d0ae0c3f2676834804))

## [0.88.2](https://github.com/okou-ai/okou/compare/android-v0.88.1...android-v0.88.2) (2026-12-04)


### Performance Improvements

* **models:** unify startup model endpoints into get /api/v2/models ([#54280](https://github.com/okou-ai/okou/issues/54280)) ([ceaa263](https://github.com/okou-ai/okou/commit/ceaa263c5acec9ce1d5f8b8c675e1db0c04bfc10))

## [0.88.1](https://github.com/okou-ai/okou/compare/android-v0.88.0...android-v0.88.1) (2026-12-04)


### Documentation

* **android:** remove unimplemented features from android/design ([#54270](https://github.com/okou-ai/okou/issues/54270)) ([a50a14f](https://github.com/okou-ai/okou/commit/a50a14f0c6b4581a2d28b7c94970966689ab1be3))


### Performance Improvements

* **api:** cache third-party subscription usage in database ([#54273](https://github.com/okou-ai/okou/issues/54273)) ([edf995c](https://github.com/okou-ai/okou/commit/edf995c4b9eee2ff631f22d25144b57be7a2ccc1))

## [0.88.0](https://github.com/okou-ai/okou/compare/android-v0.87.3...android-v0.88.0) (2026-12-04)


### Features

* filter artifact library by project ([#54249](https://github.com/okou-ai/okou/issues/54249)) ([3e88e07](https://github.com/okou-ai/okou/commit/3e88e07e75cb93a99ec79dcca5eb5b561e5f6972))


### Performance Improvements

* **feature-switches:** add lightweight enabled and lab endpoints ([#54220](https://github.com/okou-ai/okou/issues/54220)) ([3e59279](https://github.com/okou-ai/okou/commit/3e5927993ef855b3f721b1c3822b115ba6faaa5f))

## [0.87.3](https://github.com/okou-ai/okou/compare/android-v0.87.2...android-v0.87.3) (2026-12-04)


### Bug Fixes

* **android:** render cached follow-ups on first conversation layout ([#54184](https://github.com/okou-ai/okou/issues/54184)) ([86df334](https://github.com/okou-ai/okou/commit/86df334b30b17c4b0d0c0b1d15380bd5c781e863))
* **image:** retire gpt image 1 ([#54173](https://github.com/okou-ai/okou/issues/54173)) ([5374092](https://github.com/okou-ai/okou/commit/5374092d81cbbfb287aa9fb6a31ab4e2baf3fc9f))

## [0.87.2](https://github.com/okou-ai/okou/compare/android-v0.87.1...android-v0.87.2) (2026-12-04)


### Bug Fixes

* **android:** align inbox new chat with list rows ([#54154](https://github.com/okou-ai/okou/issues/54154)) ([77f4171](https://github.com/okou-ai/okou/commit/77f417101edc9a9328ca4e27891767937fd5da59))
* **android:** match the inline stop icon to the completion mark ([#54158](https://github.com/okou-ai/okou/issues/54158)) ([7667fc8](https://github.com/okou-ai/okou/commit/7667fc8c52b3f8d89c580f8bd0850e493f7c67bc))

## [0.87.1](https://github.com/okou-ai/okou/compare/android-v0.87.0...android-v0.87.1) (2026-12-04)


### Bug Fixes

* **android:** align chat and composer spacing ([#53739](https://github.com/okou-ai/okou/issues/53739)) ([3374c74](https://github.com/okou-ai/okou/commit/3374c74f952e64e9d53cc00662045648a40b7b32))
* **android:** unify conversation resources refresh feedback ([#53715](https://github.com/okou-ai/okou/issues/53715)) ([e627819](https://github.com/okou-ai/okou/commit/e627819548e4be6e50b235eafe991b5c8ad2386a))

## [0.87.0](https://github.com/okou-ai/okou/compare/android-v0.86.0...android-v0.87.0) (2026-12-04)


### Features

* **image:** add opt-in paywall and default to gpt image 2 ([#53467](https://github.com/okou-ai/okou/issues/53467)) ([1d49156](https://github.com/okou-ai/okou/commit/1d491568147e99b10cbc47b5f1849e50c4d1e8c8))


### Bug Fixes

* **android:** align the visible gap below completed replies ([#53481](https://github.com/okou-ai/okou/issues/53481)) ([da03c45](https://github.com/okou-ai/okou/commit/da03c45a4434b57cd73e10316a44b3f1b579a8b0))
* **android:** coalesce related chat refreshes in conversation resources ([#53403](https://github.com/okou-ai/okou/issues/53403)) ([80d1db6](https://github.com/okou-ai/okou/commit/80d1db64b79a937f79edc806c77c5961c2fb010c))
* **android:** match the inline stop icon to activity text ([#53465](https://github.com/okou-ai/okou/issues/53465)) ([459ce26](https://github.com/okou-ai/okou/commit/459ce26c8acbd8dfa99541b212d3e20ab4d35a9e))
* **android:** restore follow-up chips below completed replies ([#53472](https://github.com/okou-ai/okou/issues/53472)) ([7b0ca02](https://github.com/okou-ai/okou/commit/7b0ca02b3250ed2ade783d6510860a6968aad16b))
* **android:** restore in-memory follow-up caching ([#53628](https://github.com/okou-ai/okou/issues/53628)) ([cdd6c05](https://github.com/okou-ai/okou/commit/cdd6c05bfd5faadd6aee96ce0dc626701fa38ffe))
* **android:** restore the opening artifact in conversation resources ([#53470](https://github.com/okou-ai/okou/issues/53470)) ([7aa0d32](https://github.com/okou-ai/okou/commit/7aa0d329301e9d090946c231c3e3f7314eb116bb))

## [0.86.0](https://github.com/okou-ai/okou/compare/android-v0.85.1...android-v0.86.0) (2026-12-03)


### Features

* **android:** move follow-up suggestions above the composer ([#53328](https://github.com/okou-ai/okou/issues/53328)) ([7ac220f](https://github.com/okou-ai/okou/commit/7ac220f81d904ff8b155ba5c42f6a7c0dc9f43d6))

## [0.85.1](https://github.com/okou-ai/okou/compare/android-v0.85.0...android-v0.85.1) (2026-12-03)


### Bug Fixes

* **android:** restore drafts after for you direction send failures ([#53317](https://github.com/okou-ai/okou/issues/53317)) ([a5c0107](https://github.com/okou-ai/okou/commit/a5c0107230016ee10c8ea0216be3e0d780b6e84c))
* **android:** share artifact pagination at the section end ([#53314](https://github.com/okou-ai/okou/issues/53314)) ([da42269](https://github.com/okou-ai/okou/commit/da42269c3d56d70ae4b55b8a1b136af4c0af02a2))

## [0.85.0](https://github.com/okou-ai/okou/compare/android-v0.84.1...android-v0.85.0) (2026-12-03)


### Features

* add artifact library action to start a chat ([#53248](https://github.com/okou-ai/okou/issues/53248)) ([8a8b3fd](https://github.com/okou-ai/okou/commit/8a8b3fdcdb2265b8e8eedaf4e592b835f9429d9f))


### Documentation

* **android:** clarify send destination chip order ([#53253](https://github.com/okou-ai/okou/issues/53253)) ([d6a5604](https://github.com/okou-ai/okou/commit/d6a5604e8e121cb3d60693b90a8d736a1958228c))
* **android:** specify the low-space for you direction editor ([#53310](https://github.com/okou-ai/okou/issues/53310)) ([68839ec](https://github.com/okou-ai/okou/commit/68839ec82bb25f0f0b82865c3c850cc18745d24c))

## [0.84.1](https://github.com/okou-ai/okou/compare/android-v0.84.0...android-v0.84.1) (2026-12-03)


### Bug Fixes

* **android:** align the for you direction composer width ([#53174](https://github.com/okou-ai/okou/issues/53174)) ([72a451c](https://github.com/okou-ai/okou/commit/72a451c168f598c5d9d284acea87481ab5556d46))
* **android:** bind artifact refresh feedback to the visible pane ([#53243](https://github.com/okou-ai/okou/issues/53243)) ([4f19428](https://github.com/okou-ai/okou/commit/4f19428c0d7ce42aa9744fb48f81658d08c15372))
* **android:** keep delayed follow-ups visible at the end of chat ([#53242](https://github.com/okou-ai/okou/issues/53242)) ([5e090e3](https://github.com/okou-ai/okou/commit/5e090e313f81bc51fef4ccf36757de2a1a925340))

## [0.84.0](https://github.com/okou-ai/okou/compare/android-v0.83.6...android-v0.84.0) (2026-12-03)


### Features

* add editor roles to artifact sharing ([#52938](https://github.com/okou-ai/okou/issues/52938)) ([f16f570](https://github.com/okou-ai/okou/commit/f16f570c9916945425775c06107b61be6f3a3623))
* **api:** include workspace and entitlement plan key in billing status ([#53164](https://github.com/okou-ai/okou/issues/53164)) ([40c56c1](https://github.com/okou-ai/okou/commit/40c56c1ea2a1fd9245343a49c8f60f5bf8ca69a1))


### Refactoring

* **android:** share workspace search return focus ([#53171](https://github.com/okou-ai/okou/issues/53171)) ([7ec35a9](https://github.com/okou-ai/okou/commit/7ec35a95185a02210daef978530832d22e80ad7b))

## [0.83.6](https://github.com/okou-ai/okou/compare/android-v0.83.5...android-v0.83.6) (2026-12-03)


### Refactoring

* **android:** share artifact retry policy ([#53153](https://github.com/okou-ai/okou/issues/53153)) ([a398b6d](https://github.com/okou-ai/okou/commit/a398b6d6c3d364a222ffb7adcf7cabb548a4a7a0))
* scope connector account access to members ([#53107](https://github.com/okou-ai/okou/issues/53107)) ([dcbeba4](https://github.com/okou-ai/okou/commit/dcbeba49e771c5a8842b3acd927b25a7a30f13a5))

## [0.83.5](https://github.com/okou-ai/okou/compare/android-v0.83.4...android-v0.83.5) (2026-12-03)


### Refactoring

* **android:** share restored preview loading timing ([#53138](https://github.com/okou-ai/okou/issues/53138)) ([d732311](https://github.com/okou-ai/okou/commit/d732311e49fc5be1411549149cb5a3a3a3e82787))

## [0.83.4](https://github.com/okou-ai/okou/compare/android-v0.83.3...android-v0.83.4) (2026-12-03)


### Bug Fixes

* **android:** ease chat row swipes into the reveal limit ([#53129](https://github.com/okou-ai/okou/issues/53129)) ([ced2bee](https://github.com/okou-ai/okou/commit/ced2bee4506b31fe33b43209a762a77bd24a4084))

## [0.83.3](https://github.com/okou-ai/okou/compare/android-v0.83.2...android-v0.83.3) (2026-12-03)


### Bug Fixes

* **android:** align active unread and bulk read with web ([#53111](https://github.com/okou-ai/okou/issues/53111)) ([5b93f41](https://github.com/okou-ai/okou/commit/5b93f417d951dd0ecf3e8badd656938edf14902f))

## [0.83.2](https://github.com/okou-ai/okou/compare/android-v0.83.1...android-v0.83.2) (2026-12-03)


### Bug Fixes

* **android:** show first-send failures in the shared snackbar ([#53064](https://github.com/okou-ai/okou/issues/53064)) ([4c23d0f](https://github.com/okou-ai/okou/commit/4c23d0f01a87eef8895720deeff3e30dd3893ccb))
* **android:** show folder-add for pending Project destination ([#53067](https://github.com/okou-ai/okou/issues/53067)) ([3a6b18f](https://github.com/okou-ai/okou/commit/3a6b18ffee2ca4239f00d03aa04f6f1e0af48670))

## [0.83.1](https://github.com/okou-ai/okou/compare/android-v0.83.0...android-v0.83.1) (2026-12-02)


### Bug Fixes

* **android:** keep one send indicator through automatic confirmation ([#53032](https://github.com/okou-ai/okou/issues/53032)) ([68f6ad8](https://github.com/okou-ai/okou/commit/68f6ad82b4ba7889dbf4c686812fa0f51088ff11))
* **android:** retry rejected sends from the error icon ([#53054](https://github.com/okou-ai/okou/issues/53054)) ([e39b1f7](https://github.com/okou-ai/okou/commit/e39b1f7d72ffb29b27a5107dcd97e446bc2da686))

## [0.83.0](https://github.com/okou-ai/okou/compare/android-v0.82.1...android-v0.83.0) (2026-12-02)


### Features

* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))


### Bug Fixes

* **android:** keep save confirmations on their originating preview ([#52904](https://github.com/okou-ai/okou/issues/52904)) ([885ea1f](https://github.com/okou-ai/okou/commit/885ea1fd25a2619b27af469b391d2b9dad0032e3))
* **android:** restore credit expiry acknowledgement after failure ([#52908](https://github.com/okou-ai/okou/issues/52908)) ([1518bde](https://github.com/okou-ai/okou/commit/1518bde2527907e2669d1f826e5a681fe7c9198c))
* **android:** unify first-content skeleton timing ([#52907](https://github.com/okou-ai/okou/issues/52907)) ([01f9d9a](https://github.com/okou-ai/okou/commit/01f9d9a1e6f3d100691e6197851918154b1d71fb))


### Performance Improvements

* **android:** narrow inbox observation to the for you unread count ([#52930](https://github.com/okou-ai/okou/issues/52930)) ([c37e52e](https://github.com/okou-ai/okou/commit/c37e52e5f1a004a166f5a4a533797bb4f584e83b))

## [0.82.1](https://github.com/okou-ai/okou/compare/android-v0.82.0...android-v0.82.1) (2026-12-02)


### Bug Fixes

* **android:** align workspace success feedback with v523 ([#52888](https://github.com/okou-ai/okou/issues/52888)) ([a1ca481](https://github.com/okou-ai/okou/commit/a1ca481f8d6259df844e5f96337d4df5ac9afdf0))
* **android:** preserve for you action retry across refresh feedback ([#52890](https://github.com/okou-ai/okou/issues/52890)) ([a9fccfc](https://github.com/okou-ai/okou/commit/a9fccfc6d8e8e0ed0893251b04ac9542aff016c6))
* **android:** show for you success feedback only when needed ([#52878](https://github.com/okou-ai/okou/issues/52878)) ([5dad028](https://github.com/okou-ai/okou/commit/5dad0289dc5ece67be53d3e84b158eaf7da1a6fc))

## [0.82.0](https://github.com/okou-ai/okou/compare/android-v0.81.3...android-v0.82.0) (2026-12-02)


### Features

* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **android:** bound automatic reads to displayed terminal events ([#52857](https://github.com/okou-ai/okou/issues/52857)) ([ca12c3e](https://github.com/okou-ai/okou/commit/ca12c3edcefc59a83e6446b229bbcb2643967032))
* **android:** preserve unconfirmed project first sends ([#52869](https://github.com/okou-ai/okou/issues/52869)) ([55f6ff4](https://github.com/okou-ai/okou/commit/55f6ff4eb39e3bcbe62333f2bb66eaf7bfd5d71d))

## [0.81.3](https://github.com/okou-ai/okou/compare/android-v0.81.2...android-v0.81.3) (2026-12-02)


### Bug Fixes

* **android:** restore focus when the image model picker becomes unavailable ([#52825](https://github.com/okou-ai/okou/issues/52825)) ([cfb99d5](https://github.com/okou-ai/okou/commit/cfb99d54adc1b4af2edc13e535b1e765006414cd))
* **api:** add bounded automatic chat read acknowledgments ([#52828](https://github.com/okou-ai/okou/issues/52828)) ([5598f8c](https://github.com/okou-ai/okou/commit/5598f8cfeca7056e4728f4588329a12350e78527))
* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))


### Refactoring

* retire unused connector access paths ([#52812](https://github.com/okou-ai/okou/issues/52812)) ([167f10c](https://github.com/okou-ai/okou/commit/167f10c886b47db8c71c79541cf659a8fb97a301))

## [0.81.2](https://github.com/okou-ai/okou/compare/android-v0.81.1...android-v0.81.2) (2026-12-02)


### Bug Fixes

* **android:** remove for you first-read retry button ([#52753](https://github.com/okou-ai/okou/issues/52753)) ([32ff561](https://github.com/okou-ai/okou/commit/32ff56101cb7973caae77b146cc404b98df3e665))

## [0.81.1](https://github.com/okou-ai/okou/compare/android-v0.81.0...android-v0.81.1) (2026-12-02)


### Bug Fixes

* **android:** align cold-start settings read failures ([#52730](https://github.com/okou-ai/okou/issues/52730)) ([e9767d9](https://github.com/okou-ai/okou/commit/e9767d9b89cb8a1b077d02220d07858323432fd9))
* **android:** align for you first-read retry ([#52723](https://github.com/okou-ai/okou/issues/52723)) ([4f57a89](https://github.com/okou-ai/okou/commit/4f57a899fadb36daf0522701f5a6538f90cc69ce))
* **android:** align the for you inbox row and unread badge ([#52724](https://github.com/okou-ai/okou/issues/52724)) ([3bf8a19](https://github.com/okou-ai/okou/commit/3bf8a1935e7d3fff9344217f74291afe7c622ea0))
* **android:** keep connector disconnect feedback in its confirmation ([#52726](https://github.com/okou-ai/okou/issues/52726)) ([7e29ac1](https://github.com/okou-ai/okou/commit/7e29ac12646423c350029c3c6d8b83e4d6031ffc))
* **android:** preserve image loading layout across artifact startup ([#52727](https://github.com/okou-ai/okou/issues/52727)) ([596c05e](https://github.com/okou-ai/okou/commit/596c05e897179a9a096b5a9b52b36002108ecdc0))
* **android:** show saved github workflow conditions ([#52729](https://github.com/okou-ai/okou/issues/52729)) ([1075582](https://github.com/okou-ai/okou/commit/10755829063d7e9f7b160f2a2cf50eed49ac04a2))


### Refactoring

* **android:** align conversation resource rows with material 3 ([#52728](https://github.com/okou-ai/okou/issues/52728)) ([9407af0](https://github.com/okou-ai/okou/commit/9407af0d9fd6e294ac60f7748a3737dfe1055b4f))

## [0.81.0](https://github.com/okou-ai/okou/compare/android-v0.80.0...android-v0.81.0) (2026-12-02)


### Features

* **android:** choose a project when sending a new chat ([#52539](https://github.com/okou-ai/okou/issues/52539)) ([32fe191](https://github.com/okou-ai/okou/commit/32fe191060efb8c0e3e5c73e5667b8ec54f74ac1))


### Bug Fixes

* **android:** align conversation reading-edge navigation and feedback ([#52525](https://github.com/okou-ai/okou/issues/52525)) ([4d33ec4](https://github.com/okou-ai/okou/commit/4d33ec47d73a5e865f44e8868b14566c1386c513))
* **android:** distinguish paused automation actions in for you ([#52519](https://github.com/okou-ai/okou/issues/52519)) ([0d7d6a9](https://github.com/okou-ai/okou/commit/0d7d6a9441bc1cf3bdfa3871ee3451ad0b50bfcc))
* **android:** keep connector authorization feedback beside its actions ([#52597](https://github.com/okou-ai/okou/issues/52597)) ([f52d872](https://github.com/okou-ai/okou/commit/f52d872d7b369fc629c88964c3821fc5304943ed))
* **android:** keep restored artifact previews stable during startup ([#52529](https://github.com/okou-ai/okou/issues/52529)) ([6921719](https://github.com/okou-ai/okou/commit/6921719ef91c865d34a0b4fcb1c3d4edefa0e814))
* **android:** keep skeletons visible through first-content handoffs ([#52600](https://github.com/okou-ai/okou/issues/52600)) ([3d18ab6](https://github.com/okou-ai/okou/commit/3d18ab62c1fd85f07875b89275ecf8fc100ed7a0))
* **android:** limit optimistic chat list success feedback to undo ([#52604](https://github.com/okou-ai/okou/issues/52604)) ([fefb214](https://github.com/okou-ai/okou/commit/fefb21419a32dda19c00466fe10fb8e7717cd07a))
* **android:** return focus to email settings after account help ([#52516](https://github.com/okou-ai/okou/issues/52516)) ([f734f35](https://github.com/okou-ai/okou/commit/f734f35b154128d04c05a4677d7facd488ee083c))
* **android:** show all saved gmail workflow conditions ([#52532](https://github.com/okou-ai/okou/issues/52532)) ([2908501](https://github.com/okou-ai/okou/commit/2908501e130f02f85b09e241ba6604d302cc43a9))
* **android:** show when paused automation actions are processing ([#52593](https://github.com/okou-ai/okou/issues/52593)) ([b00366e](https://github.com/okou-ai/okou/commit/b00366ef664cb3a0d87554f374e98b2721462ebe))
* **android:** space wrapped for you card actions ([#52596](https://github.com/okou-ai/okou/issues/52596)) ([c15eeec](https://github.com/okou-ai/okou/commit/c15eeec80eb7a69c560e4ac63c960cdd9d2c8889))
* **android:** stop search loading after failed workspace preparation ([#52537](https://github.com/okou-ai/okou/issues/52537)) ([1aeba4e](https://github.com/okou-ai/okou/commit/1aeba4ebd65712e99576396304554a915f219504))

## [0.80.0](https://github.com/okou-ai/okou/compare/android-v0.79.0...android-v0.80.0) (2026-12-01)


### Features

* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* **android:** swipe between for you cards ([#52424](https://github.com/okou-ai/okou/issues/52424)) ([25ac03a](https://github.com/okou-ai/okou/commit/25ac03a83665cccba500a900757a986769dcef81))


### Bug Fixes

* **android:** open workspace destinations during cold startup ([#52361](https://github.com/okou-ai/okou/issues/52361)) ([26bea2f](https://github.com/okou-ai/okou/commit/26bea2fda8c17fc05b8cb2e9a943f6befcc71377))

## [0.79.0](https://github.com/okou-ai/okou/compare/android-v0.78.0...android-v0.79.0) (2026-12-01)


### Features

* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))


### Bug Fixes

* **android:** align for you feedback row surfaces ([#52364](https://github.com/okou-ai/okou/issues/52364)) ([e90001b](https://github.com/okou-ai/okou/commit/e90001bec1e4c39b0286a6747e2a9c4dc01de418))
* **android:** show covers for linked website previews ([#52357](https://github.com/okou-ai/okou/issues/52357)) ([696446a](https://github.com/okou-ai/okou/commit/696446ad5933184f3583c44fd29cad9c55aa309f))

## [0.78.0](https://github.com/okou-ai/okou/compare/android-v0.77.2...android-v0.78.0) (2026-12-01)


### Features

* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))


### Bug Fixes

* **android:** restore website focus after browser access loss ([#52282](https://github.com/okou-ai/okou/issues/52282)) ([22a0190](https://github.com/okou-ai/okou/commit/22a0190c2e3cf4792ea38f06cdc847f6f052eb29))
* **android:** show for you when the inbox first becomes usable ([#52340](https://github.com/okou-ai/okou/issues/52340)) ([0f45e0a](https://github.com/okou-ai/okou/commit/0f45e0acc8045f2cc85dc81c97720a7e099e2f13))

## [0.77.2](https://github.com/okou-ai/okou/compare/android-v0.77.1...android-v0.77.2) (2026-12-01)


### Performance Improvements

* **android:** warm the chat cache during authentication startup ([#52318](https://github.com/okou-ai/okou/issues/52318)) ([ec81054](https://github.com/okou-ai/okou/commit/ec810549932a7d446b45026c42862e47aa277309))

## [0.77.1](https://github.com/okou-ai/okou/compare/android-v0.77.0...android-v0.77.1) (2026-12-01)


### Performance Improvements

* **android:** bound conversation find text retention ([#52263](https://github.com/okou-ai/okou/issues/52263)) ([f290b0d](https://github.com/okou-ai/okou/commit/f290b0df6f45833a154522f8191a218f36a91753))

## [0.77.0](https://github.com/okou-ai/okou/compare/android-v0.76.3...android-v0.77.0) (2026-12-01)


### Features

* **android:** support all calendar workflow events ([#52281](https://github.com/okou-ai/okou/issues/52281)) ([b29b777](https://github.com/okou-ai/okou/commit/b29b777b4e36288b4fc63151e180595a67145e80))


### Bug Fixes

* **android:** align settings choice keyboard focus ([#52276](https://github.com/okou-ai/okou/issues/52276)) ([32d9828](https://github.com/okou-ai/okou/commit/32d98283710a52a721bfcd11152c9749b11b76bf))
* **android:** keep direct connector authorization in place ([#52279](https://github.com/okou-ai/okou/issues/52279)) ([3b08dd2](https://github.com/okou-ai/okou/commit/3b08dd20baa62e8ffb102d43fb6bb643dd75a839))
* **android:** stabilize app update settings and detail layouts ([#52284](https://github.com/okou-ai/okou/issues/52284)) ([a53c732](https://github.com/okou-ai/okou/commit/a53c732dac920d2045660610f5dfee61288c60a7))

## [0.76.3](https://github.com/okou-ai/okou/compare/android-v0.76.2...android-v0.76.3) (2026-12-01)


### Bug Fixes

* **android:** optimistically mark displayed conversations read ([#52226](https://github.com/okou-ai/okou/issues/52226)) ([7192ba2](https://github.com/okou-ai/okou/commit/7192ba291d274a33b2cc999cf3ee0efc4696cdf3))
* **android:** restore the opening artifact catalog on preview close ([#52224](https://github.com/okou-ai/okou/issues/52224)) ([fa7b950](https://github.com/okou-ai/okou/commit/fa7b950e92a689e8d2e43825db8bc36a451646d6))
* **android:** schedule update checks while a window is visible ([#52254](https://github.com/okou-ai/okou/issues/52254)) ([b011ff9](https://github.com/okou-ai/okou/commit/b011ff9ae58b295f99c6152c1031cf3a946dc169))

## [0.76.2](https://github.com/okou-ai/okou/compare/android-v0.76.1...android-v0.76.2) (2026-12-01)


### Bug Fixes

* **android:** align settings row keyboard focus with design ([#52218](https://github.com/okou-ai/okou/issues/52218)) ([ca74498](https://github.com/okou-ai/okou/commit/ca74498167931d3162e6436c9435540d502c6841))
* **android:** align workspace entry progress color with design ([#52221](https://github.com/okou-ai/okou/issues/52221)) ([95631f2](https://github.com/okou-ai/okou/commit/95631f2bbb04f2b7dad22e1591ab3d79100bef7b))
* **android:** anchor for you skeletons to the feed read ([#52227](https://github.com/okou-ai/okou/issues/52227)) ([41ceedb](https://github.com/okou-ai/okou/commit/41ceedbd587ed2a9abe651fe39b0c7dc0032d973))
* **android:** keep automation conditions visible during connector recovery ([#52225](https://github.com/okou-ai/okou/issues/52225)) ([ed20cce](https://github.com/okou-ai/okou/commit/ed20cce1a2adbf8aea3b394d44a01db94c956d6a))
* **android:** retain search pagination feedback timing ([#52220](https://github.com/okou-ai/okou/issues/52220)) ([fa80033](https://github.com/okou-ai/okou/commit/fa800335f297f158031ceef9ee17741b0f604bae))
* **android:** show connector verification progress on the action ([#52222](https://github.com/okou-ai/okou/issues/52222)) ([2b98938](https://github.com/okou-ai/okou/commit/2b98938026c0bdb77eccfdd2ba058dc842dc5c93))

## [0.76.1](https://github.com/okou-ai/okou/compare/android-v0.76.0...android-v0.76.1) (2026-12-01)


### Bug Fixes

* **android:** open cached chats during workspace startup ([#52163](https://github.com/okou-ai/okou/issues/52163)) ([b332cd7](https://github.com/okou-ai/okou/commit/b332cd717b1403b8af86881b2b6fcb3dbeccdab0))

## [0.76.0](https://github.com/okou-ai/okou/compare/android-v0.75.1...android-v0.76.0) (2026-12-01)


### Features

* **android:** add the native for you feed ([#52037](https://github.com/okou-ai/okou/issues/52037)) ([80cc2c1](https://github.com/okou-ai/okou/commit/80cc2c11010e4159f42c88d6d7d79c49fad260f1))
* **android:** archive, restore and reorder projects in the chat list ([#52140](https://github.com/okou-ai/okou/issues/52140)) ([212df6a](https://github.com/okou-ai/okou/commit/212df6a1cce8be6f493bc7b5b61b16cba4bb9c6a))


### Bug Fixes

* **android:** scope artifact painters to image requests ([#52158](https://github.com/okou-ai/okou/issues/52158)) ([fec5d63](https://github.com/okou-ai/okou/commit/fec5d6378b028ab3746c50b41c5129b5a00c5695))
* **android:** scope the artifact pager to its preview visit ([#52159](https://github.com/okou-ai/okou/issues/52159)) ([65f6404](https://github.com/okou-ai/okou/commit/65f640426a95e7597a6d22eb14d77919b31373a2))
* **android:** show the send destination for new project chats ([#52156](https://github.com/okou-ai/okou/issues/52156)) ([aa1cf9f](https://github.com/okou-ai/okou/commit/aa1cf9f3282ddb03a36af853cddc0bbb4c2b0875))

## [0.75.1](https://github.com/okou-ai/okou/compare/android-v0.75.0...android-v0.75.1) (2026-11-30)


### Bug Fixes

* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))

## [0.75.0](https://github.com/okou-ai/okou/compare/android-v0.74.3...android-v0.75.0) (2026-11-30)


### Features

* **android:** add a reasoning effort slider across model pickers ([#52087](https://github.com/okou-ai/okou/issues/52087)) ([be24d64](https://github.com/okou-ai/okou/commit/be24d6490411d92d359681e42624cd69f46d1019))
* **android:** show trigger origins in conversation messages ([#52064](https://github.com/okou-ai/okou/issues/52064)) ([e5b40c8](https://github.com/okou-ai/okou/commit/e5b40c8657dd2b080b96cd370df1104a2e0eba87))


### Bug Fixes

* **android:** classify settings write conflicts by endpoint evidence ([#52100](https://github.com/okou-ai/okou/issues/52100)) ([7dbdf0c](https://github.com/okou-ai/okou/commit/7dbdf0c903690a30970b9932ee69cb62172c4401))
* **android:** group connector browser authorization actions in the footer ([#52101](https://github.com/okou-ai/okou/issues/52101)) ([3074656](https://github.com/okou-ai/okou/commit/30746566b29865944206021d1e4f4b400cb4cd10))
* **android:** restart workspace search feedback for a new scope ([#52071](https://github.com/okou-ai/okou/issues/52071)) ([8ed3299](https://github.com/okou-ai/okou/commit/8ed32992305f47ccab73c0a0ce3f48acf38e5b33))
* **android:** restore artifact preview focus after external navigation ([#52069](https://github.com/okou-ai/okou/issues/52069)) ([b10cda8](https://github.com/okou-ai/okou/commit/b10cda818d97cd5b440e933463e99973ce9b79a3))

## [0.74.3](https://github.com/okou-ai/okou/compare/android-v0.74.2...android-v0.74.3) (2026-11-30)


### Bug Fixes

* **android:** align the device authorization waiting state ([#52062](https://github.com/okou-ai/okou/issues/52062)) ([79b993f](https://github.com/okou-ai/okou/commit/79b993f3ad232fb4dc889c02f7e95a103830a0ce))
* **android:** fit tool directory labels at large text sizes ([#52068](https://github.com/okou-ai/okou/issues/52068)) ([8374725](https://github.com/okou-ai/okou/commit/837472514e8c707cfd7e92abcdca9aff4f3ebe58))
* **android:** preserve model picker focus across window changes ([#52065](https://github.com/okou-ai/okou/issues/52065)) ([508689d](https://github.com/okou-ai/okou/commit/508689d07bd7089de68dd70398c5f4d26363f7f2))

## [0.74.2](https://github.com/okou-ai/okou/compare/android-v0.74.1...android-v0.74.2) (2026-11-30)


### Bug Fixes

* **android:** anchor workspace search feedback to active reads ([#52045](https://github.com/okou-ai/okou/issues/52045)) ([ddf42cf](https://github.com/okou-ai/okou/commit/ddf42cf5c11dc6783844e5ad32cdf02c3aa6963f))

## [0.74.1](https://github.com/okou-ai/okou/compare/android-v0.74.0...android-v0.74.1) (2026-11-30)


### Bug Fixes

* **android:** align artifact preview continuation with design ([#52020](https://github.com/okou-ai/okou/issues/52020)) ([be2ca90](https://github.com/okou-ai/okou/commit/be2ca9070781159e9cd97c7c4fad8ec2b524cd3b))
* **android:** align connector service account buttons ([#52019](https://github.com/okou-ai/okou/issues/52019)) ([bd29070](https://github.com/okou-ai/okou/commit/bd290702ea7d17a3ab274cf149a7e11911e622e5))
* **android:** keep workspace switch feedback and focus visible ([#52025](https://github.com/okou-ai/okou/issues/52025)) ([d2dab03](https://github.com/okou-ai/okou/commit/d2dab03e7f4c0c1855d56e95266ba7fccb6a888c))
* **android:** share tool directory skeleton text geometry ([#52021](https://github.com/okou-ai/okou/issues/52021)) ([231dc04](https://github.com/okou-ai/okou/commit/231dc046c7f5a2efc788e22a6bb8e3f218846e5f))
* **android:** time remaining settings skeletons from active reads ([#51979](https://github.com/okou-ai/okou/issues/51979)) ([3aa8988](https://github.com/okou-ai/okou/commit/3aa89885d0dea0b7f6726b88a6e5c79702354bfe))

## [0.74.0](https://github.com/okou-ai/okou/compare/android-v0.73.5...android-v0.74.0) (2026-11-30)


### Features

* **android:** add weekly and monthly workflow schedules ([#51993](https://github.com/okou-ai/okou/issues/51993)) ([9263bad](https://github.com/okou-ai/okou/commit/9263badf903caebaaba3a483e291bda3e7654338))

## [0.73.5](https://github.com/okou-ai/okou/compare/android-v0.73.4...android-v0.73.5) (2026-11-30)


### Bug Fixes

* **android:** align conversation skeletons with active reads ([#51985](https://github.com/okou-ai/okou/issues/51985)) ([7a7faf5](https://github.com/okou-ai/okou/commit/7a7faf58c35728a7fc78b8b20e3d914a2747421f))
* **android:** anchor chat-list skeletons to read rounds ([#51980](https://github.com/okou-ai/okou/issues/51980)) ([d1c0b1f](https://github.com/okou-ai/okou/commit/d1c0b1f78831b8a27b4915031ea8ba421952e94d))
* **android:** float chat connector refresh feedback over the list ([#51986](https://github.com/okou-ai/okou/issues/51986)) ([50fffa3](https://github.com/okou-ai/okou/commit/50fffa37bbfd1d082ec1c23b207c4fafbdb0ad36))

## [0.73.4](https://github.com/okou-ai/okou/compare/android-v0.73.3...android-v0.73.4) (2026-11-30)


### Bug Fixes

* **android:** adapt settings details to measured card width ([#51978](https://github.com/okou-ai/okou/issues/51978)) ([ff5e6fd](https://github.com/okou-ai/okou/commit/ff5e6fd07d4fd232d6803e749b03f32c955d6656))
* **android:** align artifact previews with design v482 ([#51896](https://github.com/okou-ai/okou/issues/51896)) ([4f833e0](https://github.com/okou-ai/okou/commit/4f833e09466a1a6d263b4064bd52cc58bb773fef))

## [0.73.3](https://github.com/okou-ai/okou/compare/android-v0.73.2...android-v0.73.3) (2026-11-30)


### Bug Fixes

* **android:** time connector skeletons from active reads ([#51943](https://github.com/okou-ai/okou/issues/51943)) ([9fa0d5d](https://github.com/okou-ai/okou/commit/9fa0d5d9e440e6cb89d02e9a0b097294aee1202c))

## [0.73.2](https://github.com/okou-ai/okou/compare/android-v0.73.1...android-v0.73.2) (2026-11-29)


### Bug Fixes

* **android:** align settings failure recovery with design ([#51865](https://github.com/okou-ai/okou/issues/51865)) ([a147408](https://github.com/okou-ai/okou/commit/a147408fc057bb455b08b0b7f4a7304349c3d1df))
* **android:** keep chat-list controls stable as results change ([#51874](https://github.com/okou-ai/okou/issues/51874)) ([24da087](https://github.com/okou-ai/okou/commit/24da08761a641801a9c9ff4e874fa847dea36822))
* **android:** keep the moving chat row capsule during swipe ([#51885](https://github.com/okou-ai/okou/issues/51885)) ([a1d937e](https://github.com/okou-ai/okou/commit/a1d937e41ecf43067f0aa737d75448e1d7e8c11f))
* **android:** keep the new-chat composer visible after receipt ([#51894](https://github.com/okou-ai/okou/issues/51894)) ([2c8fe99](https://github.com/okou-ai/okou/commit/2c8fe99ea30a2697dbc75deed1e84d84d83076f7))
* **android:** let users replace oversized draft attachments ([#51873](https://github.com/okou-ai/okou/issues/51873)) ([f50b582](https://github.com/okou-ai/okou/commit/f50b5822669af7a316fbf1d0a4630285583efd36))
* **android:** time artifact loading from the active read ([#51890](https://github.com/okou-ai/okou/issues/51890)) ([922d7f6](https://github.com/okou-ai/okou/commit/922d7f61ee5ed1046fc2ddfa2b304d8490abe8f9))
* **android:** time settings skeletons from active reads ([#51897](https://github.com/okou-ai/okou/issues/51897)) ([d69fe02](https://github.com/okou-ai/okou/commit/d69fe02753a43da75261776da21a9b35bb38ca7d))

## [0.73.1](https://github.com/okou-ai/okou/compare/android-v0.73.0...android-v0.73.1) (2026-11-29)


### Bug Fixes

* **android:** align artifact image previews with the existing catalog ([#51858](https://github.com/okou-ai/okou/issues/51858)) ([48dff24](https://github.com/okou-ai/okou/commit/48dff24f1f41531b2bbe57186854cb681f43671c))

## [0.73.0](https://github.com/okou-ai/okou/compare/android-v0.72.0...android-v0.73.0) (2026-11-29)


### Features

* **android:** illustrate confirmed content empty states ([#51851](https://github.com/okou-ai/okou/issues/51851)) ([9099b9e](https://github.com/okou-ai/okou/commit/9099b9e14704a4be8c311e27bdd6317b31a9a586))


### Bug Fixes

* **android:** align chat list empty states and row feedback ([#51850](https://github.com/okou-ai/okou/issues/51850)) ([b424951](https://github.com/okou-ai/okou/commit/b4249518a0f940a479d273b6cdf291b61ba3c004))
* **android:** settle ambiguous member preference saves ([#51849](https://github.com/okou-ai/okou/issues/51849)) ([3f050f0](https://github.com/okou-ai/okou/commit/3f050f029b650a4265466924329edda05b255676))

## [0.72.0](https://github.com/okou-ai/okou/compare/android-v0.71.3...android-v0.72.0) (2026-11-29)


### Features

* **android:** align artifact previews with design v468 ([#51766](https://github.com/okou-ai/okou/issues/51766)) ([b6fdd8e](https://github.com/okou-ai/okou/commit/b6fdd8e607dd84e23824959e8f03e87234f48744))
* **android:** render mermaid diagrams in chat ([#51777](https://github.com/okou-ai/okou/issues/51777)) ([42b4de9](https://github.com/okou-ai/okou/commit/42b4de93cdfc4c201c4bf956384c3b233faacb75))


### Bug Fixes

* **android:** align chat connector overview with the connected tab ([#51822](https://github.com/okou-ai/okou/issues/51822)) ([2ed6b5f](https://github.com/okou-ai/okou/commit/2ed6b5f0b68212497c02e4f35322d102c4466248))
* **android:** align chat list feedback with the row capsule ([#51832](https://github.com/okou-ai/okou/issues/51832)) ([6ce95c5](https://github.com/okou-ai/okou/commit/6ce95c5b8acfa28ccb1fc6fe59e4a7e4d7294df3))
* **android:** align project move focus and feedback ([#51782](https://github.com/okou-ai/okou/issues/51782)) ([2a286ab](https://github.com/okou-ai/okou/commit/2a286ab02c044d2c8822be469fe6885269a99b06))
* **android:** show terminal reply avatar expressions ([#51839](https://github.com/okou-ai/okou/issues/51839)) ([6c29d6e](https://github.com/okou-ai/okou/commit/6c29d6e81ba43e7700eb043d8d2a0be13176f89c))

## [0.71.3](https://github.com/okou-ai/okou/compare/android-v0.71.2...android-v0.71.3) (2026-11-28)


### Bug Fixes

* **android:** align chat list empty states and project actions ([#51772](https://github.com/okou-ai/okou/issues/51772)) ([4ffb00a](https://github.com/okou-ai/okou/commit/4ffb00a3807a09e7870de7ab25f6e1476809406c))
* **android:** align draft attachment cards and recovery ([#51756](https://github.com/okou-ai/okou/issues/51756)) ([812c217](https://github.com/okou-ai/okou/commit/812c217082886e95c6989010f73d5829d0e08829))
* **android:** align reply summaries with design v462 ([#51770](https://github.com/okou-ai/okou/issues/51770)) ([553a613](https://github.com/okou-ai/okou/commit/553a6132ba0f44a94ce71dbfb4c3ee9349369838))
* **android:** keep back to inbox in the chat filter heading ([#51749](https://github.com/okou-ai/okou/issues/51749)) ([8ee57ca](https://github.com/okou-ai/okou/commit/8ee57ca200bcc218457199fe4adb72b84137520c))
* **android:** keep workflow panes accessible in short windows ([#51655](https://github.com/okou-ai/okou/issues/51655)) ([ee029e5](https://github.com/okou-ai/okou/commit/ee029e553aa1a641bc986f0c9e2450b5589bbea3))

## [0.71.2](https://github.com/okou-ai/okou/compare/android-v0.71.1...android-v0.71.2) (2026-11-28)


### Bug Fixes

* **android:** add leading icons to chat filters ([#51735](https://github.com/okou-ai/okou/issues/51735)) ([e4b81d7](https://github.com/okou-ai/okou/commit/e4b81d72848ad4952e9e68aa970ddf5dab265a70))
* **android:** align chat list feedback and filters with design ([#51726](https://github.com/okou-ai/okou/issues/51726)) ([1edd3dc](https://github.com/okou-ai/okou/commit/1edd3dc787e672c8db7eef9bed704c37ceaaf7ee))
* **android:** animate reply avatars before the first response ([#51713](https://github.com/okou-ai/okou/issues/51713)) ([2ee12fa](https://github.com/okou-ai/okou/commit/2ee12fab66a60f376ac183083f3aeb3bad29dbe0))
* **android:** confirm sending drafts with failed attachments ([#51727](https://github.com/okou-ai/okou/issues/51727)) ([9bf0099](https://github.com/okou-ai/okou/commit/9bf00997bb38673307595c15629a5a3b6ec72806))
* **android:** remove the background from inline chat links ([#51708](https://github.com/okou-ai/okou/issues/51708)) ([13cc13c](https://github.com/okou-ai/okou/commit/13cc13cab04c4d12cdee9f16a29cd034e5efcf4c))
* **android:** restore project creation after verification ([#51709](https://github.com/okou-ai/okou/issues/51709)) ([f7bfece](https://github.com/okou-ai/okou/commit/f7bfece58b645e00e5fa3374b2d74af544eee290))
* **android:** time workflow skeletons from read dispatch ([#51707](https://github.com/okou-ai/okou/issues/51707)) ([e7f8977](https://github.com/okou-ai/okou/commit/e7f897712819acadd7abc5ae509e4a5b81bb1509))
* **android:** unify snackbar presentation by feedback type ([#51736](https://github.com/okou-ai/okou/issues/51736)) ([4cd8caf](https://github.com/okou-ai/okou/commit/4cd8cafae030b64f67410e52ff74484e87833a26))


### Refactoring

* **android:** share pre-dispatch network failure evidence ([#51730](https://github.com/okou-ai/okou/issues/51730)) ([af897bc](https://github.com/okou-ai/okou/commit/af897bcd9d010c747fc32f1ab28e350ed594d7aa))
* **android:** share settings detail stacking ([#51741](https://github.com/okou-ai/okou/issues/51741)) ([79c060f](https://github.com/okou-ai/okou/commit/79c060f5f846a9a0bec313eb0fe47d8ce31106cf))
* **android:** use native list items in the message queue ([#51717](https://github.com/okou-ai/okou/issues/51717)) ([bc1e0b8](https://github.com/okou-ai/okou/commit/bc1e0b8b94ee67451a22f22dace21f05a68ce2f3))
* **android:** vectorize the new-chat welcome avatar ([#51698](https://github.com/okou-ai/okou/issues/51698)) ([33d8a9c](https://github.com/okou-ai/okou/commit/33d8a9cc22134e6c158f35a0fb98f978df061a57))

## [0.71.1](https://github.com/okou-ai/okou/compare/android-v0.71.0...android-v0.71.1) (2026-11-28)


### Bug Fixes

* **android:** fit images on the first viewer frame ([#51692](https://github.com/okou-ai/okou/issues/51692)) ([9a904dc](https://github.com/okou-ai/okou/commit/9a904dc88202e2324430a338b4eddca63f57f029))
* **android:** preserve interrupted content read fades ([#51693](https://github.com/okou-ai/okou/issues/51693)) ([26e211c](https://github.com/okou-ai/okou/commit/26e211c2f4fb852041aa4a19c1ace5380f81de1d))
* **android:** show uploaded and named workspace avatars ([#51672](https://github.com/okou-ai/okou/issues/51672)) ([8fb98a2](https://github.com/okou-ai/okou/commit/8fb98a21022efe6afb4fc399d8ec5044468577e5))
* **android:** unify the read failure illustration ([#51691](https://github.com/okou-ai/okou/issues/51691)) ([f4bbb36](https://github.com/okou-ai/okou/commit/f4bbb36a12f2a35e8c6f566c3dbddc628bcae824))


### Performance Improvements

* **android:** narrow workspace shell observation ([#51687](https://github.com/okou-ai/okou/issues/51687)) ([59d6aee](https://github.com/okou-ai/okou/commit/59d6aeef1d6b8fd9788949a0cf401286b047f41f))

## [0.71.0](https://github.com/okou-ai/okou/compare/android-v0.70.0...android-v0.71.0) (2026-11-28)


### Features

* **android:** complete workflow commands in the chat composer ([#51650](https://github.com/okou-ai/okou/issues/51650)) ([7bd7e62](https://github.com/okou-ai/okou/commit/7bd7e6285ad4e16db7c4d6206d74d8631008c5a4))


### Bug Fixes

* **android:** align artifact preview action feedback with the pane snackbar ([#51648](https://github.com/okou-ai/okou/issues/51648)) ([070b4ad](https://github.com/okou-ai/okou/commit/070b4adcac5c84e0f4032fd372a6c94c8385ab5a))
* **android:** publish connector authorization after exact account confirmation ([#51654](https://github.com/okou-ai/okou/issues/51654)) ([69ff8ac](https://github.com/okou-ai/okou/commit/69ff8accedd1a46057fe67a151743ccbccd188fc))
* **android:** settle ambiguous settings saves without readback ([#51652](https://github.com/okou-ai/okou/issues/51652)) ([5270891](https://github.com/okou-ai/okou/commit/527089135ec5ee7842379789ece85c2575261451))

## [0.70.0](https://github.com/okou-ai/okou/compare/android-v0.69.2...android-v0.70.0) (2026-11-28)


### Features

* **artifacts:** cut over to files and unified artifact access and retire legacy routes ([#51627](https://github.com/okou-ai/okou/issues/51627)) ([d5b57bd](https://github.com/okou-ai/okou/commit/d5b57bd1003bbe1aabd0d56b27efa8dbcfa96087))


### Bug Fixes

* **android:** align chat and project rename failure feedback ([#51640](https://github.com/okou-ai/okou/issues/51640)) ([4d7d58a](https://github.com/okou-ai/okou/commit/4d7d58a93d0ef2270c0cfac8fbee7d0d6a868aac))
* **android:** align chat error and stopped feedback with design ([#51573](https://github.com/okou-ai/okou/issues/51573)) ([15c0e96](https://github.com/okou-ai/okou/commit/15c0e9668a0701ffa0c71491f3d6b6b378c99803))
* **android:** align project deletion with chat list feedback ([#51599](https://github.com/okou-ai/okou/issues/51599)) ([188ca6a](https://github.com/okou-ai/okou/commit/188ca6a7cb4736710bbc34b2cda426f37116d0e4))
* **android:** align retry handling for throttled settings writes ([#51632](https://github.com/okou-ai/okou/issues/51632)) ([800bb4e](https://github.com/okou-ai/okou/commit/800bb4e4da893c8476331761e3692dade897ceff))
* **android:** keep wrapped chat link decoration within text ([#51638](https://github.com/okou-ai/okou/issues/51638)) ([4b672aa](https://github.com/okou-ai/okou/commit/4b672aaad6a1ba06dc423affdb994af06619d8f2))
* **android:** preserve workflow and connector feedback order ([#51601](https://github.com/okou-ai/okou/issues/51601)) ([a2ad16b](https://github.com/okou-ai/okou/commit/a2ad16be5c63b4d4735dbe0981ccaf5440139ffa))

## [0.69.2](https://github.com/okou-ai/okou/compare/android-v0.69.1...android-v0.69.2) (2026-11-28)


### Bug Fixes

* **android:** preserve workspace search focus after find back ([#51612](https://github.com/okou-ai/okou/issues/51612)) ([73bb45d](https://github.com/okou-ai/okou/commit/73bb45dc23f222b9f9a8eb6ad3d106cb36af86e8))

## [0.69.1](https://github.com/okou-ai/okou/compare/android-v0.69.0...android-v0.69.1) (2026-11-27)


### Refactoring

* **platform:** remove shared worker and move chat database to main thread ([#51617](https://github.com/okou-ai/okou/issues/51617)) ([28b4617](https://github.com/okou-ai/okou/commit/28b46179ab594879c6500dce635118be837fd576))

## [0.69.0](https://github.com/okou-ai/okou/compare/android-v0.68.1...android-v0.69.0) (2026-11-27)


### Features

* **artifacts:** add unified artifact access api, files dual-write, and client migration ([#51416](https://github.com/okou-ai/okou/issues/51416)) ([2980f4b](https://github.com/okou-ai/okou/commit/2980f4b5f176b0fa5cd871b71a1c5a9a90717eb5))

## [0.68.1](https://github.com/okou-ai/okou/compare/android-v0.68.0...android-v0.68.1) (2026-11-27)


### Bug Fixes

* **android:** align connector member policies with design ([#51563](https://github.com/okou-ai/okou/issues/51563)) ([1bbec76](https://github.com/okou-ai/okou/commit/1bbec76f953068aa17f88a2fed81144d4d5168bc))
* **android:** align model account and credit settings feedback ([#51587](https://github.com/okou-ai/okou/issues/51587)) ([4f45923](https://github.com/okou-ai/okou/commit/4f45923a49a6bca012ed459cd476a20f508c7c61))
* **android:** align model settings with the current design ([#51544](https://github.com/okou-ai/okou/issues/51544)) ([134888d](https://github.com/okou-ai/okou/commit/134888d8407562405fa645b19dd9f7d13a5715f7))
* **android:** match update toolbar height to workspace search ([#51581](https://github.com/okou-ai/okou/issues/51581)) ([f1711d9](https://github.com/okou-ai/okou/commit/f1711d9041efe52b478ca6802f5e8a099a1feb8f))
* **android:** roll back unconfirmed chat list writes ([#51561](https://github.com/okou-ai/okou/issues/51561)) ([ae9dedb](https://github.com/okou-ai/okou/commit/ae9dedb5f860c67c988d10d259d9dd57c0a843dd))
* **android:** show terminal search failures after an empty result ([#51598](https://github.com/okou-ai/okou/issues/51598)) ([22de7b8](https://github.com/okou-ai/okou/commit/22de7b835766f79344a079f70c55d79fdd8d7d21))
* **android:** stabilize tall bottom sheet swipe dismissal ([#51564](https://github.com/okou-ai/okou/issues/51564)) ([d6e060c](https://github.com/okou-ai/okou/commit/d6e060c1a7673e07ea03ad7bd2c0d7f06bfec012))
* **android:** use native sizing in artifact toolbars ([#51590](https://github.com/okou-ai/okou/issues/51590)) ([17aa68e](https://github.com/okou-ai/okou/commit/17aa68e2d1274bcd7f2a4bd3970488cd93b2a3bc))

## [0.68.0](https://github.com/okou-ai/okou/compare/android-v0.67.0...android-v0.68.0) (2026-11-27)


### Features

* **android:** browse inline images within an assistant reply ([#51529](https://github.com/okou-ai/okou/issues/51529)) ([a60ec17](https://github.com/okou-ai/okou/commit/a60ec17e3fb343ffc63d63d5c256104309994b1e))


### Bug Fixes

* **android:** align app update states and controls with current design ([#51526](https://github.com/okou-ai/okou/issues/51526)) ([b48c60e](https://github.com/okou-ai/okou/commit/b48c60ec6f9ed27a0cc7e92b002d0faed5bdab23))
* **android:** align artifact catalog headings and empty actions ([#51523](https://github.com/okou-ai/okou/issues/51523)) ([3941398](https://github.com/okou-ai/okou/commit/394139890ce2de8dfb888ac0cf0d623a39b5c0c1))
* **android:** align connector directory and chat picker ([#51519](https://github.com/okou-ai/okou/issues/51519)) ([d917871](https://github.com/okou-ai/okou/commit/d917871391338812685659d46d80e09b1ec81e20))
* **android:** align personal instructions saving and form geometry ([#51506](https://github.com/okou-ai/okou/issues/51506)) ([0ee1fe4](https://github.com/okou-ai/okou/commit/0ee1fe43634b775317c0a1ed38ad0eaaf9654c90))
* **android:** align workflow tool buttons with material defaults ([#51528](https://github.com/okou-ai/okou/issues/51528)) ([65beed4](https://github.com/okou-ai/okou/commit/65beed4c4883e61d41b5e8f89b9349c297a2b0ee))
* **android:** animate shared content read progress ([#51530](https://github.com/okou-ai/okou/issues/51530)) ([9590392](https://github.com/okou-ai/okou/commit/9590392813c3571bd03ac285b978f34b614aa148))
* **android:** keep workspace search capsules at the same height ([#51525](https://github.com/okou-ai/okou/issues/51525)) ([b6ea517](https://github.com/okou-ai/okou/commit/b6ea517ebbbcf8c331404dda618e66ea169ed8fa))
* **android:** order snackbar feedback within each pane ([#51493](https://github.com/okou-ai/okou/issues/51493)) ([2d23f54](https://github.com/okou-ai/okou/commit/2d23f54922a04a8ce6be8ad76544b0c2c3e6c8c5))
* **android:** prevent workspace entry crashes and preserve retries ([#51531](https://github.com/okou-ai/okou/issues/51531)) ([70ca6ed](https://github.com/okou-ai/okou/commit/70ca6ed694686f4900032c092609e312b3271841))
* **android:** share the elapsed clock for memory snapshots ([#51540](https://github.com/okou-ai/okou/issues/51540)) ([3fe97fa](https://github.com/okou-ai/okou/commit/3fe97faa94130a376a1485e36edcd78b5e2590f4))


### Refactoring

* **android:** use material 3 chat and project rows ([#51504](https://github.com/okou-ai/okou/issues/51504)) ([e012aa6](https://github.com/okou-ai/okou/commit/e012aa692e9b2fc4a7efbeb5f1e97a92e7da9e30))

## [0.67.0](https://github.com/okou-ai/okou/compare/android-v0.66.4...android-v0.67.0) (2026-11-27)


### Features

* **android:** browse draft and sent chat images in the shared viewer ([#51484](https://github.com/okou-ai/okou/issues/51484)) ([e382375](https://github.com/okou-ai/okou/commit/e382375726d5a5d0491469de504d13c695b8a885))


### Bug Fixes

* **android:** align artifact catalog rows, preview actions, and return focus ([#51456](https://github.com/okou-ai/okou/issues/51456)) ([9734b0f](https://github.com/okou-ai/okou/commit/9734b0f3f1c9511734b97f38dc3c9c24fc51857c))
* **android:** align workflow history with material list items ([#51507](https://github.com/okou-ai/okou/issues/51507)) ([26ae576](https://github.com/okou-ai/okou/commit/26ae5762277826d4c169050427415b382493aa4f))
* **android:** align workspace search rows and feedback with design ([#51509](https://github.com/okou-ai/okou/issues/51509)) ([b32b72c](https://github.com/okou-ai/okou/commit/b32b72c169bb1bdc60016ede6d35e09e85275285))
* **android:** use leading-icon padding in artifact previews ([#51502](https://github.com/okou-ai/okou/issues/51502)) ([e790f73](https://github.com/okou-ai/okou/commit/e790f73296fe7dd9b981a4ed0e9a19b23ff8610c))

## [0.66.4](https://github.com/okou-ai/okou/compare/android-v0.66.3...android-v0.66.4) (2026-11-27)


### Bug Fixes

* **android:** scope loading feedback to the active read round ([#51483](https://github.com/okou-ai/okou/issues/51483)) ([6a7331e](https://github.com/okou-ai/okou/commit/6a7331ee6a4c57bc67dd102fa55e5983b2c3df1a))

## [0.66.3](https://github.com/okou-ai/okou/compare/android-v0.66.2...android-v0.66.3) (2026-11-27)


### Bug Fixes

* **android:** keep workflow names visible when display names are blank ([#51417](https://github.com/okou-ai/okou/issues/51417)) ([63a47f6](https://github.com/okou-ai/okou/commit/63a47f68d5de6b20e1ec4b897f0552e22eb20e61))

## [0.66.2](https://github.com/okou-ai/okou/compare/android-v0.66.1...android-v0.66.2) (2026-11-27)


### Bug Fixes

* **android:** align connector account forms with shared design ([#51434](https://github.com/okou-ai/okou/issues/51434)) ([7bf19b0](https://github.com/okou-ai/okou/commit/7bf19b0a95514a626b9c83a9800900e5403855a3))
* **android:** keep email subscription controls in place ([#51430](https://github.com/okou-ai/okou/issues/51430)) ([9b19266](https://github.com/okou-ai/okou/commit/9b192667bb1b83edf8a5eb2a62b15f67f6bd94d7))
* **android:** keep the workspace palette behind system bars ([#51436](https://github.com/okou-ai/okou/issues/51436)) ([378b740](https://github.com/okou-ai/okou/commit/378b740a51d18cf4df388aad9dbe14c8951330fd))
* **android:** preserve hosted artifact scroll during preview loading ([#51425](https://github.com/okou-ai/okou/issues/51425)) ([cc9d43f](https://github.com/okou-ai/okou/commit/cc9d43fd57593daba3a1cd0a9a61b88d92b07662))
* **android:** share originals from chat file previews ([#51450](https://github.com/okou-ai/okou/issues/51450)) ([1cbc36a](https://github.com/okou-ai/okou/commit/1cbc36ac10712d010a3168558e09970799fe0bc6))

## [0.66.1](https://github.com/okou-ai/okou/compare/android-v0.66.0...android-v0.66.1) (2026-11-27)


### Bug Fixes

* **android:** align chat connector read feedback ([#51373](https://github.com/okou-ai/okou/issues/51373)) ([a03b3fd](https://github.com/okou-ai/okou/commit/a03b3fd79976c909577422ed14741b0ff5dadbfd))
* **android:** align update presentation with design v411 ([#51408](https://github.com/okou-ai/okou/issues/51408)) ([a4f9229](https://github.com/okou-ai/okou/commit/a4f922994bc60c54d1b638c4354a6072a55269c8))
* **android:** preserve newer settings choices during readback ([#51404](https://github.com/okou-ai/okou/issues/51404)) ([9ef436a](https://github.com/okou-ai/okou/commit/9ef436afa3a2ac2fe5587dd32ef31e13b1391ce0))
* **android:** restore chat list changes immediately on undo ([#51390](https://github.com/okou-ai/okou/issues/51390)) ([97d52f9](https://github.com/okou-ai/okou/commit/97d52f9cd50dce2db946c9aadde28b1c58b13c4a))
* **android:** restore workflow introductions with their search query ([#51375](https://github.com/okou-ai/okou/issues/51375)) ([d54cc31](https://github.com/okou-ai/okou/commit/d54cc313ad18b0518cd03019f1edd7f94d17dcf5))

## [0.66.0](https://github.com/okou-ai/okou/compare/android-v0.65.5...android-v0.66.0) (2026-11-27)


### Features

* **android:** adopt the v409 adaptive launcher icon ([#51403](https://github.com/okou-ai/okou/issues/51403)) ([f60a532](https://github.com/okou-ai/okou/commit/f60a5325036fd559976ecb031c0d10e2a6ba9137))


### Bug Fixes

* **android:** show workflow purpose matches in workspace search ([#51392](https://github.com/okou-ai/okou/issues/51392)) ([3d719a2](https://github.com/okou-ai/okou/commit/3d719a226e394a3627929ad8036d7cc07e5e9a4e))

## [0.65.5](https://github.com/okou-ai/okou/compare/android-v0.65.4...android-v0.65.5) (2026-11-27)


### Bug Fixes

* **android:** align artifact catalog and hosted preview loading ([#51363](https://github.com/okou-ai/okou/issues/51363)) ([cd92668](https://github.com/okou-ai/okou/commit/cd92668bd984b35536ea8c2464f1afecebf30503))
* **android:** align settings sync and fast mode ([#51323](https://github.com/okou-ai/okou/issues/51323)) ([c544757](https://github.com/okou-ai/okou/commit/c5447578549200f84162117bdfeac281447274ea))
* **android:** keep update actions reachable in short windows ([#51361](https://github.com/okou-ai/okou/issues/51361)) ([332ed02](https://github.com/okou-ai/okou/commit/332ed027ec517f427aa4cb0edfd06c7fe684b105))

## [0.65.4](https://github.com/okou-ai/okou/compare/android-v0.65.3...android-v0.65.4) (2026-11-27)


### Bug Fixes

* **android:** retain selected workflow through search refreshes ([#51357](https://github.com/okou-ai/okou/issues/51357)) ([956b75e](https://github.com/okou-ai/okou/commit/956b75e133cb232d1534bf223998deec90b25542))
* **android:** stabilize chat image, model, and connector states ([#51350](https://github.com/okou-ai/okou/issues/51350)) ([3698deb](https://github.com/okou-ai/okou/commit/3698deb182c634aece5e3d1df41181f139170a43))

## [0.65.3](https://github.com/okou-ai/okou/compare/android-v0.65.2...android-v0.65.3) (2026-11-27)


### Bug Fixes

* **android:** align workflow loading states with the design ([#51338](https://github.com/okou-ai/okou/issues/51338)) ([3d3af39](https://github.com/okou-ai/okou/commit/3d3af392dae5856fccd3bdf7704d0b84b7199695))

## [0.65.2](https://github.com/okou-ai/okou/compare/android-v0.65.1...android-v0.65.2) (2026-11-27)


### Bug Fixes

* **android:** align artifact image viewer with design ([#51236](https://github.com/okou-ai/okou/issues/51236)) ([ff1dd7d](https://github.com/okou-ai/okou/commit/ff1dd7d7415bb9e1f8a39e8572e711475a7f5428))
* **android:** align update failure and install status feedback ([#51317](https://github.com/okou-ai/okou/issues/51317)) ([c0439eb](https://github.com/okou-ai/okou/commit/c0439eba58e3559a754cb53875124dd82fd0da7e))
* **android:** show readable workspace message search excerpts ([#51280](https://github.com/okou-ai/okou/issues/51280)) ([fcc8c39](https://github.com/okou-ai/okou/commit/fcc8c3916b3dd2008bab48e22ba5ec8c9931e2c7))

## [0.65.1](https://github.com/okou-ai/okou/compare/android-v0.65.0...android-v0.65.1) (2026-11-27)


### Bug Fixes

* **android:** keep chat list position during dependency failures ([#51294](https://github.com/okou-ai/okou/issues/51294)) ([3ed7148](https://github.com/okou-ai/okou/commit/3ed71485c3a11907d2ec41de69655bb16e64bbfb))

## [0.65.0](https://github.com/okou-ai/okou/compare/android-v0.64.1...android-v0.65.0) (2026-11-27)


### Features

* **android:** browse chat connectors before loading accounts ([#51274](https://github.com/okou-ai/okou/issues/51274)) ([0b24058](https://github.com/okou-ai/okou/commit/0b24058401d53466f9b2d05b53feffbc5c8526fe))


### Bug Fixes

* **android:** show settings defaults before workspace preferences arrive ([#51273](https://github.com/okou-ai/okou/issues/51273)) ([51ee95a](https://github.com/okou-ai/okou/commit/51ee95ab69678b86b6c6f550c1b2c7488c7efa6f))


### Refactoring

* **android:** share bounded retry timing in settings ([#51233](https://github.com/okou-ai/okou/issues/51233)) ([c704636](https://github.com/okou-ai/okou/commit/c704636ff92a460d595ed2cf567da96cf3e24843))

## [0.64.1](https://github.com/okou-ai/okou/compare/android-v0.64.0...android-v0.64.1) (2026-11-27)


### Bug Fixes

* **android:** align chat list terminal read feedback ([#51272](https://github.com/okou-ai/okou/issues/51272)) ([adace51](https://github.com/okou-ai/okou/commit/adace5196aed90e2d263a0ac14bbc3f5ab8a05f6))

## [0.64.0](https://github.com/okou-ai/okou/compare/android-v0.63.0...android-v0.64.0) (2026-11-27)


### Features

* **artifacts:** add visual browsing to library ([#51115](https://github.com/okou-ai/okou/issues/51115)) ([d11e612](https://github.com/okou-ai/okou/commit/d11e6120de54a6d91addd74541361e0497d5ae0a))

## [0.63.0](https://github.com/okou-ai/okou/compare/android-v0.62.1...android-v0.63.0) (2026-11-26)


### Features

* **android:** align reply headers and stop controls with design ([#51224](https://github.com/okou-ai/okou/issues/51224)) ([d9de7cf](https://github.com/okou-ai/okou/commit/d9de7cf480729ca06431e688f51680d227714e82))
* **android:** share artifact links and manage access ([#51204](https://github.com/okou-ai/okou/issues/51204)) ([6724356](https://github.com/okou-ai/okou/commit/6724356a5c14f25068ca31247b344fc3e6a62e4c))


### Bug Fixes

* **android:** retain loaded chat images on foreground ([#51196](https://github.com/okou-ai/okou/issues/51196)) ([fb355ee](https://github.com/okou-ai/okou/commit/fb355eefb97764032a5a651a2eff032c42d5afed))
* **android:** reveal chat swipe labels continuously ([#51215](https://github.com/okou-ai/okou/issues/51215)) ([91dcfc7](https://github.com/okou-ai/okou/commit/91dcfc72b9a6730c7272f2838045db67597b7d09))
* **android:** reveal the matched block from workspace search ([#51205](https://github.com/okou-ai/okou/issues/51205)) ([6bd96d6](https://github.com/okou-ai/okou/commit/6bd96d6aac095e5b23083656f117465a8a30ba37))
* **android:** show accurate model account quota windows ([#51213](https://github.com/okou-ai/okou/issues/51213)) ([71c79f2](https://github.com/okou-ai/okou/commit/71c79f261c29dd787f2d14f7e552ab69302bd257))


### Refactoring

* **android:** share directory return focus ([#51165](https://github.com/okou-ai/okou/issues/51165)) ([190bc42](https://github.com/okou-ai/okou/commit/190bc42a9f817002dd5a8abfe0342edc1be06df1))

## [0.62.1](https://github.com/okou-ai/okou/compare/android-v0.62.0...android-v0.62.1) (2026-11-26)


### Bug Fixes

* **android:** align search read feedback and group actions ([#51194](https://github.com/okou-ai/okou/issues/51194)) ([1eb2d12](https://github.com/okou-ai/okou/commit/1eb2d1250f9cd405532be0e17bc821787c9a1d68))
* **android:** align update installation handoff with design ([#51182](https://github.com/okou-ai/okou/issues/51182)) ([797b075](https://github.com/okou-ai/okou/commit/797b075d9f3fdedea06b701181a7f280ea57a725))
* **android:** end chat list reads with their foreground scope ([#51175](https://github.com/okou-ai/okou/issues/51175)) ([7729309](https://github.com/okou-ai/okou/commit/7729309653cc736d26fc1765f962b6d4a54362c3))
* **android:** keep the model picker stable on refresh failure ([#51192](https://github.com/okou-ai/okou/issues/51192)) ([c173f4a](https://github.com/okou-ai/okou/commit/c173f4a26361f15b07666b297eb9463f4810f741))
* **android:** stabilize workflow loading and pending controls ([#51174](https://github.com/okou-ai/okou/issues/51174)) ([d11e96c](https://github.com/okou-ai/okou/commit/d11e96c084cd6fb13e8ca9cf82f7896c31f37e60))

## [0.62.0](https://github.com/okou-ai/okou/compare/android-v0.61.1...android-v0.62.0) (2026-11-26)


### Features

* **android:** share authorized artifact originals ([#51167](https://github.com/okou-ai/okou/issues/51167)) ([e032b8b](https://github.com/okou-ai/okou/commit/e032b8bdc923214ef42c2cf1f15d82248e987656))


### Bug Fixes

* **android:** align search focus and retain artifact pages ([#51138](https://github.com/okou-ai/okou/issues/51138)) ([0960de9](https://github.com/okou-ai/okou/commit/0960de99534726404ee8e4d4ff7eb586bf0683c3))
* **android:** keep connector account refresh feedback in the active surface ([#51161](https://github.com/okou-ai/okou/issues/51161)) ([05cc659](https://github.com/okou-ai/okou/commit/05cc659fad7fa17db7cb4cbb9c78fe9abaae29fb))
* **android:** let unavailable default models reset to auto ([#51183](https://github.com/okou-ai/okou/issues/51183)) ([3197413](https://github.com/okou-ai/okou/commit/31974138f441e2ba817f4ba7757f684b4bc03d5b))
* **android:** retain chat queue position across layout changes ([#51155](https://github.com/okou-ai/okou/issues/51155)) ([c7ddc41](https://github.com/okou-ai/okou/commit/c7ddc418167181360f2eb29701c540286db9eb41))

## [0.61.1](https://github.com/okou-ai/okou/compare/android-v0.61.0...android-v0.61.1) (2026-11-26)


### Bug Fixes

* **android:** keep update failures attached to their package ([#51152](https://github.com/okou-ai/okou/issues/51152)) ([e8382c8](https://github.com/okou-ai/okou/commit/e8382c8a7e30eb653e8c4de47f8d32167e6cd556))

## [0.61.0](https://github.com/okou-ai/okou/compare/android-v0.60.1...android-v0.61.0) (2026-11-26)


### Features

* **android:** open image artifacts in the shared viewer ([#51124](https://github.com/okou-ai/okou/issues/51124)) ([2092614](https://github.com/okou-ai/okou/commit/209261422df27b190d0ee4239c119b5508cde42a))


### Bug Fixes

* **android:** align artifact pagination feedback with design ([#51096](https://github.com/okou-ai/okou/issues/51096)) ([f15099b](https://github.com/okou-ai/okou/commit/f15099b5aac8a4d2c667f0bf1a6f2c310aa21754))
* **android:** align workflow actions and menus with material defaults ([#51122](https://github.com/okou-ai/okou/issues/51122)) ([9dc8e99](https://github.com/okou-ai/okou/commit/9dc8e999f49ed57d985b4dffc45d395dbd6ccd6e))
* **android:** continue chat indicator retries across filters ([#51134](https://github.com/okou-ai/okou/issues/51134)) ([3b5ce58](https://github.com/okou-ai/okou/commit/3b5ce58793e8f34bb22525b79f0a7221448aed97))
* **android:** include sent attachments in conversation find ([#51130](https://github.com/okou-ai/okou/issues/51130)) ([5575234](https://github.com/okou-ai/okou/commit/5575234b7e58f1368611ca67d9e331736fcc5e82))
* **android:** restore focus and clarify update toolbar actions ([#51129](https://github.com/okou-ai/okou/issues/51129)) ([1420819](https://github.com/okou-ai/okou/commit/14208194c0d88f162079f0172875183531914334))
* **android:** scope cached credit balance refresh feedback ([#51120](https://github.com/okou-ai/okou/issues/51120)) ([6bb106f](https://github.com/okou-ai/okou/commit/6bb106f06d39c471697108c99d41d1abc1774dba))
* **android:** settle search metadata after skipped list snapshots ([#51118](https://github.com/okou-ai/okou/issues/51118)) ([051ac99](https://github.com/okou-ai/okou/commit/051ac9984f4cfbdcf5abceeafd7766abffc2ec4b))
* **android:** show cold connector account errors in their section ([#51125](https://github.com/okou-ai/okou/issues/51125)) ([dbce6b5](https://github.com/okou-ai/okou/commit/dbce6b53c9ee75a42db26c70212c7dd7948f52c7))


### Refactoring

* **android:** share confirmed form adoption rules ([#51119](https://github.com/okou-ai/okou/issues/51119)) ([067eac8](https://github.com/okou-ai/okou/commit/067eac81dc0319d3041cc18cca96735c2eb01b99))

## [0.60.1](https://github.com/okou-ai/okou/compare/android-v0.60.0...android-v0.60.1) (2026-11-26)


### Bug Fixes

* **android:** align connector directory and read feedback ([#51029](https://github.com/okou-ai/okou/issues/51029)) ([d7eba2b](https://github.com/okou-ai/okou/commit/d7eba2bbfac929fcd60ad80d8e02d5bb2161077b))


### Refactoring

* **android:** share terminal read feedback lifecycle ([#51097](https://github.com/okou-ai/okou/issues/51097)) ([f3efe59](https://github.com/okou-ai/okou/commit/f3efe5923a192a4979206c0746ba0a9d705d45d8))

## [0.60.0](https://github.com/okou-ai/okou/compare/android-v0.59.0...android-v0.60.0) (2026-11-26)


### Features

* **android:** send attachments from the chat composer ([#51035](https://github.com/okou-ai/okou/issues/51035)) ([f57b998](https://github.com/okou-ai/okou/commit/f57b9987c2b7dfb21f36a0d4e07455f2ad07cda3))


### Bug Fixes

* **android:** align workflow read failure feedback ([#51021](https://github.com/okou-ai/okou/issues/51021)) ([5078727](https://github.com/okou-ai/okou/commit/507872777a1d9a3dc2fb87a7f0c1a94e7d863b13))

## [0.59.0](https://github.com/okou-ai/okou/compare/android-v0.58.2...android-v0.59.0) (2026-11-26)


### Features

* **ios:** authorize supported connectors through installed apps ([#50975](https://github.com/okou-ai/okou/issues/50975)) ([a105bd9](https://github.com/okou-ai/okou/commit/a105bd92a24247370daf3b932a7d20fc7ab61d87))


### Bug Fixes

* **android:** align settings first-read failure feedback ([#51062](https://github.com/okou-ai/okou/issues/51062)) ([3f87e23](https://github.com/okou-ai/okou/commit/3f87e23b88d3165835b3b5c7ecca62c85f3d212a))
* **android:** recheck on reopening update details without a compatible release ([#51046](https://github.com/okou-ai/okou/issues/51046)) ([a901f5e](https://github.com/okou-ai/okou/commit/a901f5e839ad57514709e9db4dd04a1c73cc852d))

## [0.58.2](https://github.com/okou-ai/okou/compare/android-v0.58.1...android-v0.58.2) (2026-11-26)


### Bug Fixes

* **android:** open settings selectors at the current option ([#51016](https://github.com/okou-ai/okou/issues/51016)) ([6bfbe17](https://github.com/okou-ai/okou/commit/6bfbe1798210522f745176f81c824dac6581b492))

## [0.58.1](https://github.com/okou-ai/okou/compare/android-v0.58.0...android-v0.58.1) (2026-11-26)


### Bug Fixes

* **android:** align chat list row hover and keyboard focus ([#51018](https://github.com/okou-ai/okou/issues/51018)) ([1a253c4](https://github.com/okou-ai/okou/commit/1a253c4798571c05b131d1ab095e23651013d755))
* **android:** show shared feedback for cold artifact read failures ([#51014](https://github.com/okou-ai/okou/issues/51014)) ([8b46e8b](https://github.com/okou-ai/okou/commit/8b46e8b58b50bc4afdf694896213188d3c12ab70))

## [0.58.0](https://github.com/okou-ai/okou/compare/android-v0.57.4...android-v0.58.0) (2026-11-26)


### Features

* **android:** choose the model in existing conversations ([#50963](https://github.com/okou-ai/okou/issues/50963)) ([f9ba765](https://github.com/okou-ai/okou/commit/f9ba7657cf3535b3bd6030e347caabbc7ba7458d))


### Bug Fixes

* **android:** align connector tabs and external code verification ([#50972](https://github.com/okou-ai/okou/issues/50972)) ([f714cb3](https://github.com/okou-ai/okou/commit/f714cb3144332263492376fcf17b0bc8731c6764))
* **android:** align the workspace entry list surface ([#50999](https://github.com/okou-ai/okou/issues/50999)) ([4016b07](https://github.com/okou-ai/okou/commit/4016b0780e0abb9eb228be70d634d8a5752f6972))
* **android:** align update toolbar and progress styles ([#51006](https://github.com/okou-ai/okou/issues/51006)) ([66ef929](https://github.com/okou-ai/okou/commit/66ef929e506148b455e26940214ab685b29e49d8))
* **android:** revalidate workspace credit visibility ([#51000](https://github.com/okou-ai/okou/issues/51000)) ([b663e2a](https://github.com/okou-ai/okou/commit/b663e2a325503408f35b05309a767fc16ffbe39d))

## [0.57.4](https://github.com/okou-ai/okou/compare/android-v0.57.3...android-v0.57.4) (2026-11-26)


### Bug Fixes

* **android:** align chat list action controls with design ([#50953](https://github.com/okou-ai/okou/issues/50953)) ([5d8eb5c](https://github.com/okou-ai/okou/commit/5d8eb5c70fae4e998e1f6d59376af3e02a2afe23))
* **android:** align settings feedback and native controls ([#50958](https://github.com/okou-ai/okou/issues/50958)) ([986b9fe](https://github.com/okou-ai/okou/commit/986b9fe0c60aa7f1af40b26d4948f62afe0bd839))
* **android:** align workflow tabs and outlined form controls ([#50965](https://github.com/okou-ai/okou/issues/50965)) ([ce66edb](https://github.com/okou-ai/okou/commit/ce66edbc01afe82fcdf41e3953d96f061872fe39))
* **android:** align workspace search read feedback with design ([#50966](https://github.com/okou-ai/okou/issues/50966)) ([3b1592a](https://github.com/okou-ai/okou/commit/3b1592a3aa4123a520abd87a5674fef48cfe1710))

## [0.57.3](https://github.com/okou-ai/okou/compare/android-v0.57.2...android-v0.57.3) (2026-11-26)


### Bug Fixes

* **android:** align settings, editors, and theme colors ([#50772](https://github.com/okou-ai/okou/issues/50772)) ([54379d9](https://github.com/okou-ai/okou/commit/54379d93c4016e4025b8a2f0bdada2b7fabe5c0e))
* **android:** use Material disabled colors for workspace entry checks ([#50942](https://github.com/okou-ai/okou/issues/50942)) ([6b87ade](https://github.com/okou-ai/okou/commit/6b87ade618e0720cb1905e5fb0c123c881f90299))
* **android:** use native colors for artifact preview actions ([#50954](https://github.com/okou-ai/okou/issues/50954)) ([e2123a5](https://github.com/okou-ai/okou/commit/e2123a5f80c20d6dca2b3c150c53f9ded41fe8f7))

## [0.57.2](https://github.com/okou-ai/okou/compare/android-v0.57.1...android-v0.57.2) (2026-11-26)


### Refactoring

* **api:** retire official workflow catalog and automation identities ([#50902](https://github.com/okou-ai/okou/issues/50902)) ([1edc731](https://github.com/okou-ai/okou/commit/1edc731cfb612688e2c648ce00f4fd7f1da98e45))

## [0.57.1](https://github.com/okou-ai/okou/compare/android-v0.57.0...android-v0.57.1) (2026-11-25)


### Bug Fixes

* **android:** align workflow text fields with the shared form ([#50815](https://github.com/okou-ai/okou/issues/50815)) ([64421aa](https://github.com/okou-ai/okou/commit/64421aa7089aa8492362d980d555ebcfb287d742))
* **android:** render markdown before the first content layout ([#50875](https://github.com/okou-ai/okou/issues/50875)) ([0797b30](https://github.com/okou-ai/okou/commit/0797b30b16f1c2dbe0c07fd4fa17a4cd8dabd989))
* **android:** show update progress at download start ([#50869](https://github.com/okou-ai/okou/issues/50869)) ([725ad76](https://github.com/okou-ai/okou/commit/725ad7697459c4dbd43e378f1a9d0960942b0a1f))

## [0.57.0](https://github.com/okou-ai/okou/compare/android-v0.56.5...android-v0.57.0) (2026-11-25)


### Features

* **android:** choose model settings for new chat drafts ([#50818](https://github.com/okou-ai/okou/issues/50818)) ([209fadc](https://github.com/okou-ai/okou/commit/209fadcc132361e5f1b1e78a0ac5e52f620b4a13))


### Refactoring

* **android:** share native search field interactions ([#50823](https://github.com/okou-ai/okou/issues/50823)) ([a819f8f](https://github.com/okou-ai/okou/commit/a819f8feaa4e6cb1ef1b517af681f9ce2142dc2c))

## [0.56.5](https://github.com/okou-ai/okou/compare/android-v0.56.4...android-v0.56.5) (2026-11-25)


### Bug Fixes

* **ios:** return all connector oauth attempts to the app ([#50773](https://github.com/okou-ai/okou/issues/50773)) ([e683a88](https://github.com/okou-ai/okou/commit/e683a886bb389afe4671e7eca49a100d485137eb))

## [0.56.4](https://github.com/okou-ai/okou/compare/android-v0.56.3...android-v0.56.4) (2026-11-25)


### Bug Fixes

* **android:** refresh device-local artifact dates ([#50805](https://github.com/okou-ai/okou/issues/50805)) ([359605f](https://github.com/okou-ai/okou/commit/359605f55f80ca2ab0bf6cde70480c7146a6489c))

## [0.56.3](https://github.com/okou-ai/okou/compare/android-v0.56.2...android-v0.56.3) (2026-11-25)


### Bug Fixes

* **android:** align connector authorization choices with the shared form ([#50765](https://github.com/okou-ai/okou/issues/50765)) ([1aae76c](https://github.com/okou-ai/okou/commit/1aae76cd35ff59093e6d73234631b01fd345516b))
* **android:** align localized copy spacing ([#50768](https://github.com/okou-ai/okou/issues/50768)) ([6c7e7c7](https://github.com/okou-ai/okou/commit/6c7e7c774d29c63759fa85f6d4e7fa51f256ab86))
* **android:** preserve workspace search position after result removal ([#50804](https://github.com/okou-ai/okou/issues/50804)) ([3b39830](https://github.com/okou-ai/okou/commit/3b39830ce0f8288a619ea5a28ec4da502fedcc8f))
* **android:** publish chat and project renames on confirmation ([#50703](https://github.com/okou-ai/okou/issues/50703)) ([3865e7c](https://github.com/okou-ai/okou/commit/3865e7c4de336da4283ce38b69c27ade907df4ec))


### Refactoring

* **android:** share workspace tool directory rows ([#50769](https://github.com/okou-ai/okou/issues/50769)) ([c48b9ce](https://github.com/okou-ai/okou/commit/c48b9ce0cd578ddada967461a421bb0b45bae5a4))

## [0.56.2](https://github.com/okou-ai/okou/compare/android-v0.56.1...android-v0.56.2) (2026-11-25)


### Bug Fixes

* **android:** copy inline images safely from replies ([#50766](https://github.com/okou-ai/okou/issues/50766)) ([630309e](https://github.com/okou-ai/okou/commit/630309e8c9aaa2bc73be7ae9e58a34171e960e14))

## [0.56.1](https://github.com/okou-ai/okou/compare/android-v0.56.0...android-v0.56.1) (2026-11-25)


### Bug Fixes

* **android:** align artifact preview states and retry timing ([#50720](https://github.com/okou-ai/okou/issues/50720)) ([3c357d0](https://github.com/okou-ai/okou/commit/3c357d0408b73820553d34f8e1cbaae830558185))
* **android:** align workflow editor menus and discard confirmation ([#50719](https://github.com/okou-ai/okou/issues/50719)) ([7f899b2](https://github.com/okou-ai/okou/commit/7f899b23276053d1082da888b0fcf9e15b2a2f38))
* **android:** honor server retry delays in workspace search ([#50764](https://github.com/okou-ai/okou/issues/50764)) ([29a9f87](https://github.com/okou-ai/okou/commit/29a9f87d62aa235b3e828e791ec6690d27d9966f))


### Refactoring

* **android:** remove system connectivity gating ([#50724](https://github.com/okou-ai/okou/issues/50724)) ([ffe1a09](https://github.com/okou-ai/okou/commit/ffe1a09a86a4fe141e40b5ad7c1f0569fe797815))
* **android:** share bounded read retries ([#50716](https://github.com/okou-ai/okou/issues/50716)) ([664aaae](https://github.com/okou-ai/okou/commit/664aaae57687fd215f44f0ec600f3f4a9d63aa15))
* graduate suggestions into the shared morning brief ([#50746](https://github.com/okou-ai/okou/issues/50746)) ([3a296b9](https://github.com/okou-ai/okou/commit/3a296b93fe3b031bfcf1cb30ce189841198b825f))

## [0.56.0](https://github.com/okou-ai/okou/compare/android-v0.55.6...android-v0.56.0) (2026-11-25)


### Features

* **android:** render inline markdown images in conversations ([#50662](https://github.com/okou-ai/okou/issues/50662)) ([b67f49d](https://github.com/okou-ai/okou/commit/b67f49d764028747d763e795a72d9904328bcd8a))

## [0.55.6](https://github.com/okou-ai/okou/compare/android-v0.55.5...android-v0.55.6) (2026-11-25)


### Bug Fixes

* **android:** align connector read feedback and detail spacing ([#50707](https://github.com/okou-ai/okou/issues/50707)) ([f43d1fb](https://github.com/okou-ai/okou/commit/f43d1fb924dabb66bf0cde9244e666fd84c3703e))
* **android:** align personal instructions editor with settings design ([#50602](https://github.com/okou-ai/okou/issues/50602)) ([3a121ab](https://github.com/okou-ai/okou/commit/3a121ab6b4996e1ba4d2c42c6b57ff8b09daedd0))

## [0.55.5](https://github.com/okou-ai/okou/compare/android-v0.55.4...android-v0.55.5) (2026-11-25)


### Refactoring

* **android:** share content read feedback timing ([#50649](https://github.com/okou-ai/okou/issues/50649)) ([042ae13](https://github.com/okou-ai/okou/commit/042ae135dbe3c6d917f9e8ec828de4bf834f9c3b))

## [0.55.4](https://github.com/okou-ai/okou/compare/android-v0.55.3...android-v0.55.4) (2026-11-24)


### Bug Fixes

* **android:** align chat composer and conversation interactions ([#50624](https://github.com/okou-ai/okou/issues/50624)) ([5094420](https://github.com/okou-ai/okou/commit/509442037de291e3732c4ac6614d3a798504d090))

## [0.55.3](https://github.com/okou-ai/okou/compare/android-v0.55.2...android-v0.55.3) (2026-11-24)


### Bug Fixes

* **android:** align artifact catalog filters and keyboard navigation ([#50608](https://github.com/okou-ai/okou/issues/50608)) ([a969f0d](https://github.com/okou-ai/okou/commit/a969f0d2ec7227136192da380298f17b535d3058))
* **android:** align conversation artifact cards with the design ([#50633](https://github.com/okou-ai/okou/issues/50633)) ([723a7f0](https://github.com/okou-ai/okou/commit/723a7f06c48781bb2136eca5f3a75c586ec7b9da))
* **android:** align incompatible update recovery with design ([#50630](https://github.com/okou-ai/okou/issues/50630)) ([5aa1d8b](https://github.com/okou-ai/okou/commit/5aa1d8ba12cdb0646c38a8428a136c36fed0f191))
* **android:** align workflow automation editing with the design ([#50610](https://github.com/okou-ai/okou/issues/50610)) ([cefee69](https://github.com/okou-ai/okou/commit/cefee69cfcca1158eda91c74eb0fef7ce315a64c))
* **android:** keep connector detail and return focus stable ([#50609](https://github.com/okou-ai/okou/issues/50609)) ([47c825a](https://github.com/okou-ai/okou/commit/47c825ac8ab9f3191c0697b579ee1f0f695c0512))


### CI

* **android:** combine release and change detection ([#50639](https://github.com/okou-ai/okou/issues/50639)) ([9ee5820](https://github.com/okou-ai/okou/commit/9ee5820917c21c1dad79a3a3900a3675e48e9a75))


### Performance Improvements

* **android:** bound Room history read and write batches ([#50616](https://github.com/okou-ai/okou/issues/50616)) ([76b3262](https://github.com/okou-ai/okou/commit/76b32628b43ca1af37287805d3a34c202a4c9019))
* **android:** show cached chats before online verification ([#50589](https://github.com/okou-ai/okou/issues/50589)) ([126d0af](https://github.com/okou-ai/okou/commit/126d0af973036e3d17e09d03ad7b84e7cba00749))

## [0.55.2](https://github.com/okou-ai/okou/compare/android-v0.55.1...android-v0.55.2) (2026-11-24)


### Refactoring

* **android:** share rename form behavior ([#50603](https://github.com/okou-ai/okou/issues/50603)) ([40612fc](https://github.com/okou-ai/okou/commit/40612fc8e5b64953367f02b51a71531f352f7560))

## [0.55.1](https://github.com/okou-ai/okou/compare/android-v0.55.0...android-v0.55.1) (2026-11-24)


### Performance Improvements

* **android:** bound concurrent history snapshot warming ([#50548](https://github.com/okou-ai/okou/issues/50548)) ([07da7e2](https://github.com/okou-ai/okou/commit/07da7e260519967a920c94ac508559d3b165ea4c))

## [0.55.0](https://github.com/okou-ai/okou/compare/android-v0.54.1...android-v0.55.0) (2026-11-24)


### Features

* **android:** align conversation turn feedback with design ([#50540](https://github.com/okou-ai/okou/issues/50540)) ([f26d10e](https://github.com/okou-ai/okou/commit/f26d10e72b824696e9cf80000e7069a63afad08b))


### Bug Fixes

* **android:** align update progress and required entry spacing ([#50547](https://github.com/okou-ai/okou/issues/50547)) ([2534248](https://github.com/okou-ai/okou/commit/2534248c6d06e3b120d9ae91b9e1c71370800e6a))
* **android:** align workflow browsing and automation feedback ([#50539](https://github.com/okou-ai/okou/issues/50539)) ([440a72d](https://github.com/okou-ai/okou/commit/440a72da019c525427aa1220d96d5d137dc239d4))
* **android:** align workspace search fallback feedback ([#50567](https://github.com/okou-ai/okou/issues/50567)) ([48394a2](https://github.com/okou-ai/okou/commit/48394a2ca0df27d4b7d4f8c37dbc02ef7da87d01))
* **android:** restore settings after a failed sign-out ([#50565](https://github.com/okou-ai/okou/issues/50565)) ([3d00e6f](https://github.com/okou-ai/okou/commit/3d00e6ff63bbc8040aa35249739bcdb0bf700473))

## [0.54.1](https://github.com/okou-ai/okou/compare/android-v0.54.0...android-v0.54.1) (2026-11-24)


### Bug Fixes

* **android:** align artifact browsing and previews with design ([#50533](https://github.com/okou-ai/okou/issues/50533)) ([6648ee0](https://github.com/okou-ai/okou/commit/6648ee0ebee90280c3afefe05989a4605efef71a))
* **android:** prioritize chat list errors and preserve undo ([#50414](https://github.com/okou-ai/okou/issues/50414)) ([2a51cbd](https://github.com/okou-ai/okou/commit/2a51cbde0790a3be5a9681ea9a00d5407c0d4b65))
* **android:** retain the workspace chooser through activation ([#50536](https://github.com/okou-ai/okou/issues/50536)) ([cb42b2b](https://github.com/okou-ai/okou/commit/cb42b2b65b1dff0242f27d83fadc5c404069443a))
* **android:** show keyboard focus across workspace search ([#50526](https://github.com/okou-ai/okou/issues/50526)) ([eb70b20](https://github.com/okou-ai/okou/commit/eb70b20e003db58625e905daf0b9c859f5a60ee1))
* **android:** verify uncertain connector device authorization after expiry ([#50528](https://github.com/okou-ai/okou/issues/50528)) ([03cdd2c](https://github.com/okou-ai/okou/commit/03cdd2cb87ce32f0da678ff4b9d752c073a80c22))

## [0.54.0](https://github.com/okou-ai/okou/compare/android-v0.53.0...android-v0.54.0) (2026-11-24)


### Features

* **android:** add built-in tool settings ([#50488](https://github.com/okou-ai/okou/issues/50488)) ([728e8ce](https://github.com/okou-ai/okou/commit/728e8ce2a260f26018932353d8c973a552fd6cf7))


### Bug Fixes

* **android:** use neutral focus color in confirmation dialogs ([#50515](https://github.com/okou-ai/okou/issues/50515)) ([115553a](https://github.com/okou-ai/okou/commit/115553a8f2105d71357e178a585992814a1b574e))

## [0.53.0](https://github.com/okou-ai/okou/compare/android-v0.52.2...android-v0.53.0) (2026-11-24)


### Features

* **native:** manage member-wide connector account access ([#50496](https://github.com/okou-ai/okou/issues/50496)) ([eda9b10](https://github.com/okou-ai/okou/commit/eda9b103a4531c6c23058180f5150e11a3a986e9))

## [0.52.2](https://github.com/okou-ai/okou/compare/android-v0.52.1...android-v0.52.2) (2026-11-24)


### Bug Fixes

* **android:** align shared settings saves with native feedback ([#50454](https://github.com/okou-ai/okou/issues/50454)) ([90d2208](https://github.com/okou-ai/okou/commit/90d2208b245fefaea7da9abb9d7ae9272e6a9ff2))
* **android:** align sign-in and entry screens with design ([#50425](https://github.com/okou-ai/okou/issues/50425)) ([0ae68ee](https://github.com/okou-ai/okou/commit/0ae68eebe6c97b8f269536fcdd5bd4b046c449b6))
* **android:** align stop and queue operation states ([#50482](https://github.com/okou-ai/okou/issues/50482)) ([d200d87](https://github.com/okou-ai/okou/commit/d200d87a95324561feadd6ff91846a374625b2ce))
* **android:** align workspace search presentation with design ([#50419](https://github.com/okou-ai/okou/issues/50419)) ([dc8a902](https://github.com/okou-ai/okou/commit/dc8a902b0c14fe21497527ffc84dcf8ec6c13a0d))

## [0.52.1](https://github.com/okou-ai/okou/compare/android-v0.52.0...android-v0.52.1) (2026-11-24)


### Refactoring

* remove artifact name sorting ([#50428](https://github.com/okou-ai/okou/issues/50428)) ([b693ca5](https://github.com/okou-ai/okou/commit/b693ca5a66bab74587596b3971fdc5163f47f352))

## [0.52.0](https://github.com/okou-ai/okou/compare/android-v0.51.1...android-v0.52.0) (2026-11-24)


### Features

* **android:** show chat origins and automation workflows in chat resources ([#50381](https://github.com/okou-ai/okou/issues/50381)) ([1785657](https://github.com/okou-ai/okou/commit/17856573d60e67c60d6c870dcdc5f556c8ae5556))


### Bug Fixes

* **android:** show workflow editor save progress in place ([#50360](https://github.com/okou-ai/okou/issues/50360)) ([23fe8cc](https://github.com/okou-ai/okou/commit/23fe8ccfb1c372236bfd3237c4b55f06099be4b0))

## [0.51.1](https://github.com/okou-ai/okou/compare/android-v0.51.0...android-v0.51.1) (2026-11-24)


### Bug Fixes

* **android:** align failed-reply recovery feedback with design ([#50278](https://github.com/okou-ai/okou/issues/50278)) ([aba089d](https://github.com/okou-ai/okou/commit/aba089dae5167ce904fbc13ccb9dc858f5ee827b))
* **android:** align update recovery and compact details ([#50309](https://github.com/okou-ai/okou/issues/50309)) ([34bcce9](https://github.com/okou-ai/okou/commit/34bcce92b6d0023509e6c4908704935834776590))
* **android:** explain terminal connector device authorization results ([#50364](https://github.com/okou-ai/okou/issues/50364)) ([d1b812f](https://github.com/okou-ai/okou/commit/d1b812f636d36d67a8a29e7fc7b6a8b811a95c2b))
* **android:** sort and expand settings time zones ([#50270](https://github.com/okou-ai/okou/issues/50270)) ([cca10d5](https://github.com/okou-ai/okou/commit/cca10d52d8117b084b2f4903cac9185c95758619))

## [0.51.0](https://github.com/okou-ai/okou/compare/android-v0.50.1...android-v0.51.0) (2026-11-24)


### Features

* **artifacts:** add a gated searchable artifact library list ([#50231](https://github.com/okou-ai/okou/issues/50231)) ([2bb0a85](https://github.com/okou-ai/okou/commit/2bb0a8587efb1fc8abc513dba5c50109406226ed))


### Bug Fixes

* **android:** keep search progress below the filters ([#50362](https://github.com/okou-ai/okou/issues/50362)) ([d2a61ad](https://github.com/okou-ai/okou/commit/d2a61ad3b2f7d8a241ee089124639ce608e0ecd6))
* **android:** retain chat list rename forms through save failures ([#50302](https://github.com/okou-ai/okou/issues/50302)) ([6958795](https://github.com/okou-ai/okou/commit/695879543d6a6b057a784ef392c32dc03a1af516))

## [0.50.1](https://github.com/okou-ai/okou/compare/android-v0.50.0...android-v0.50.1) (2026-11-24)


### Bug Fixes

* **android:** align chat stop and queue action feedback ([#50289](https://github.com/okou-ai/okou/issues/50289)) ([adc0cde](https://github.com/okou-ai/okou/commit/adc0cded8702f8988b1187645d85a90c8ef11d22))
* **android:** preserve workflow action focus on return ([#50296](https://github.com/okou-ai/okou/issues/50296)) ([3a97bb5](https://github.com/okou-ai/okou/commit/3a97bb50e4b4249086ad36880c334de50f410f52))

## [0.50.0](https://github.com/okou-ai/okou/compare/android-v0.49.0...android-v0.50.0) (2026-11-23)


### Features

* archive projects in the chat sidebar ([#50306](https://github.com/okou-ai/okou/issues/50306)) ([8c9f004](https://github.com/okou-ai/okou/commit/8c9f004ac760d95f3f47e8e3fa83d470f2de28c6))

## [0.49.0](https://github.com/okou-ai/okou/compare/android-v0.48.0...android-v0.49.0) (2026-11-23)


### Features

* **android:** align chat list drafts and wide bottom controls ([#50256](https://github.com/okou-ai/okou/issues/50256)) ([18ad5d8](https://github.com/okou-ai/okou/commit/18ad5d8f9ba476b1a0400caef510d680929169f0))
* **android:** show related chats in chat resources ([#50295](https://github.com/okou-ai/okou/issues/50295)) ([e9c83d6](https://github.com/okou-ai/okou/commit/e9c83d638bb2e6a56f2c915ba0128017971f0f1f))


### Bug Fixes

* **android:** align workspace entry focus and checking feedback ([#50284](https://github.com/okou-ai/okou/issues/50284)) ([d3ced66](https://github.com/okou-ai/okou/commit/d3ced66b762fc4fad17b1cf8acec6fa75c1d722d))
* **android:** keep connector authorization visible while reading methods ([#50294](https://github.com/okou-ai/okou/issues/50294)) ([9012db7](https://github.com/okou-ai/okou/commit/9012db748061a8b1b78ad761d162f4da18fd3ee7))
* **android:** keep workspace search feedback and position stable ([#50275](https://github.com/okou-ai/okou/issues/50275)) ([34f4b5a](https://github.com/okou-ai/okou/commit/34f4b5a25731e43c17fcccfde5acde63d87561ac))
* **android:** recover workflow results in workspace search ([#50297](https://github.com/okou-ai/okou/issues/50297)) ([705de92](https://github.com/okou-ai/okou/commit/705de92bea2ba697f3fe396bd4fa757d8b6e56f0))

## [0.48.0](https://github.com/okou-ai/okou/compare/android-v0.47.0...android-v0.48.0) (2026-11-23)


### Features

* **android:** add email updates and settings action feedback ([#50223](https://github.com/okou-ai/okou/issues/50223)) ([6faf333](https://github.com/okou-ai/okou/commit/6faf333aee0332d6d744ecfcf6f91c4ba79879c1))
* **android:** add native proactive service settings ([#50250](https://github.com/okou-ai/okou/issues/50250)) ([3c962bf](https://github.com/okou-ai/okou/commit/3c962bf9bfb8ed665f9904436eb1cebd6c49449d))
* **android:** choose connector accounts in chat options ([#50186](https://github.com/okou-ai/okou/issues/50186)) ([d70f73e](https://github.com/okou-ai/okou/commit/d70f73ea643c4fcf04e8d37936398d52a1c4bbd4))
* persist presentation output format preference ([#50220](https://github.com/okou-ai/okou/issues/50220)) ([c68256f](https://github.com/okou-ai/okou/commit/c68256fc724a9baf19e9c099443be1a2d86b513e))


### Bug Fixes

* **android:** align artifact catalog reads with design ([#50240](https://github.com/okou-ai/okou/issues/50240)) ([680e490](https://github.com/okou-ai/okou/commit/680e490d2ad89b003a60f2037e43670bbdb2ddd7))
* **android:** align chat list read recovery with design ([#50197](https://github.com/okou-ai/okou/issues/50197)) ([ef44d56](https://github.com/okou-ai/okou/commit/ef44d562f065b85ae8c920d7193fd4547734fa90))
* **android:** align connector first-read feedback ([#50261](https://github.com/okou-ai/okou/issues/50261)) ([73a9249](https://github.com/okou-ai/okou/commit/73a924951b736fed27ed53d7c00ede1968e5eea8))
* **android:** align sign-in and workspace entry recovery ([#50205](https://github.com/okou-ai/okou/issues/50205)) ([9905594](https://github.com/okou-ai/okou/commit/9905594ef6b46ce92e4aa8ebb8d3085369cd08db))
* **android:** allow member automations on shared workflows ([#50217](https://github.com/okou-ai/okou/issues/50217)) ([19966e8](https://github.com/okou-ai/okou/commit/19966e8a567f0895ddb1b680db11ffd39e926bd3))
* **android:** recover conversation history reads automatically ([#50209](https://github.com/okou-ai/okou/issues/50209)) ([cf2caac](https://github.com/okou-ai/okou/commit/cf2caacaf435779acf001f9ed0585d42b50e049a))
* **android:** recover workspace reads after transient authentication failures ([#50230](https://github.com/okou-ai/okou/issues/50230)) ([f4763bd](https://github.com/okou-ai/okou/commit/f4763bd47f5e667833b5b8b9b28d1e674fee3ad6))
* **android:** restore focus when workflow editors close ([#50257](https://github.com/okou-ai/okou/issues/50257)) ([5ee5ef5](https://github.com/okou-ai/okou/commit/5ee5ef569f298a632dad54cb1b0ea4d664d3726e))

## [0.47.0](https://github.com/okou-ai/okou/compare/android-v0.46.1...android-v0.47.0) (2026-11-23)


### Features

* **ios:** authorize strava through the installed app ([#50179](https://github.com/okou-ai/okou/issues/50179)) ([f98f068](https://github.com/okou-ai/okou/commit/f98f068841b3ff663dcf250beec2267eb5122f66))


### CI

* **android:** shard debug jvm and instrumentation tests ([#50162](https://github.com/okou-ai/okou/issues/50162)) ([95dc02a](https://github.com/okou-ai/okou/commit/95dc02a356934d3be75ec6003e68e36962bbaf2a))

## [0.46.1](https://github.com/okou-ai/okou/compare/android-v0.46.0...android-v0.46.1) (2026-11-23)


### Bug Fixes

* **android:** align app update surfaces with design ([#50122](https://github.com/okou-ai/okou/issues/50122)) ([99f3aa6](https://github.com/okou-ai/okou/commit/99f3aa67b5ba71a324b309efeb18d4313d5dd481))
* **android:** restore cached model accounts and credit balances ([#50120](https://github.com/okou-ai/okou/issues/50120)) ([b17e345](https://github.com/okou-ai/okou/commit/b17e34584e42a8908be4b202287f7fe3a28953be))

## [0.46.0](https://github.com/okou-ai/okou/compare/android-v0.45.2...android-v0.46.0) (2026-11-23)


### Features

* **app:** track suggestion card impressions and outcomes ([#50158](https://github.com/okou-ai/okou/issues/50158)) ([d1cb596](https://github.com/okou-ai/okou/commit/d1cb596036a9079ecd0eb85072610dce8d44f5fb))


### Bug Fixes

* **android:** recover chat list actions and reorder filtered pins ([#50016](https://github.com/okou-ai/okou/issues/50016)) ([0a63489](https://github.com/okou-ai/okou/commit/0a634898d4de6ff3c8f27de5506c1ccd447bd6d1))

## [0.45.2](https://github.com/okou-ai/okou/compare/android-v0.45.1...android-v0.45.2) (2026-11-23)


### CI

* **android:** parallelize debug jvm tests in build-test ([#50134](https://github.com/okou-ai/okou/issues/50134)) ([bacc350](https://github.com/okou-ai/okou/commit/bacc350f7f4bbc1f51ef8dc27073af0035973020))

## [0.45.1](https://github.com/okou-ai/okou/compare/android-v0.45.0...android-v0.45.1) (2026-11-23)


### Bug Fixes

* **android:** align conversation delivery and transcript with design ([#50053](https://github.com/okou-ai/okou/issues/50053)) ([a0ab8aa](https://github.com/okou-ai/okou/commit/a0ab8aaca80561aeeeb43f9a94b2eebe4856beeb))
* **android:** render catalog brand icons in connectors ([#50095](https://github.com/okou-ai/okou/issues/50095)) ([5541a99](https://github.com/okou-ai/okou/commit/5541a99fad08b32eabb253a6d2c65e921a2462c1))

## [0.45.0](https://github.com/okou-ai/okou/compare/android-v0.44.1...android-v0.45.0) (2026-11-23)


### Features

* **android:** show confirmed workflow run history ([#50055](https://github.com/okou-ai/okou/issues/50055)) ([a3c5ba1](https://github.com/okou-ai/okou/commit/a3c5ba1c7418d75fa58233da2de637380ed1814b))

## [0.44.1](https://github.com/okou-ai/okou/compare/android-v0.44.0...android-v0.44.1) (2026-11-23)


### Bug Fixes

* persist for you cover preferences in the database ([#50069](https://github.com/okou-ai/okou/issues/50069)) ([c912fc4](https://github.com/okou-ai/okou/commit/c912fc4a238d3558ab6053520a1a63caf02f0ed5))

## [0.44.0](https://github.com/okou-ai/okou/compare/android-v0.43.0...android-v0.44.0) (2026-11-23)


### Features

* **android:** add the default model settings panel ([#49942](https://github.com/okou-ai/okou/issues/49942)) ([70f788d](https://github.com/okou-ai/okou/commit/70f788db14707e4db546a03614c557d4d0d82d9b))
* **android:** add the native workflows destination ([#49862](https://github.com/okou-ai/okou/issues/49862)) ([5573408](https://github.com/okou-ai/okou/commit/55734083ff40c46c586f5330dd9fbfda7820a1ce))
* **android:** align the session entry ui with design ([#50015](https://github.com/okou-ai/okou/issues/50015)) ([6b5c890](https://github.com/okou-ai/okou/commit/6b5c890ad05834301cfb77f929f55675aff0d1ac))
* **android:** keep connector directory reads fresh across visits ([#50013](https://github.com/okou-ai/okou/issues/50013)) ([1dd26be](https://github.com/okou-ai/okou/commit/1dd26be83ebf1ea6a30d88dbae3ced6512f4b555))


### Bug Fixes

* **android:** align artifact preview recovery and catalog return with design ([#50014](https://github.com/okou-ai/okou/issues/50014)) ([b545afb](https://github.com/okou-ai/okou/commit/b545afbbd3966fe6814389dc04255a4ee3c838a1))

## [0.43.0](https://github.com/okou-ai/okou/compare/android-v0.42.0...android-v0.43.0) (2026-11-22)


### Features

* **android:** find messages within a conversation ([#49937](https://github.com/okou-ai/okou/issues/49937)) ([00d7c77](https://github.com/okou-ai/okou/commit/00d7c77e2d035c2b339a13df536c75477cce7ddf))
* **android:** move chats and delete projects ([#49950](https://github.com/okou-ai/okou/issues/49950)) ([066d2a8](https://github.com/okou-ai/okou/commit/066d2a8581d58f57425abb367194c34861b183cc))
* **android:** open inline conversation message links ([#50001](https://github.com/okou-ai/okou/issues/50001)) ([93203dc](https://github.com/okou-ai/okou/commit/93203dc4eb74c0dba9b577dfcbebac7efc80f936))


### Bug Fixes

* **android:** align connector account actions and panels with design ([#50004](https://github.com/okou-ai/okou/issues/50004)) ([eb09e80](https://github.com/okou-ai/okou/commit/eb09e80a6a6748199fc28b6c46ef839146d5fa20))
* **android:** evict idle tls sockets off the main thread ([#49974](https://github.com/okou-ai/okou/issues/49974)) ([de8458d](https://github.com/okou-ai/okou/commit/de8458d8da114dff694c5d9a973530d05ead9515))
* **android:** keep chat list actions available through connection changes ([#50002](https://github.com/okou-ai/okou/issues/50002)) ([222b1fa](https://github.com/okou-ai/okou/commit/222b1fa3010f6e911e36861324416580b958ce9c))
* **android:** preserve artifact website previews across reconnect ([#50000](https://github.com/okou-ai/okou/issues/50000)) ([f7ef903](https://github.com/okou-ai/okou/commit/f7ef903399fa0cf0d45a65ff6f841ab3240eb6f5))
* **android:** retain connector filter and service results ([#49969](https://github.com/okou-ai/okou/issues/49969)) ([02b0605](https://github.com/okou-ai/okou/commit/02b0605d15256b92f093dfae69703af089b84d57))


### Refactoring

* **android:** narrow workspace chat state observation ([#49999](https://github.com/okou-ai/okou/issues/49999)) ([0012f32](https://github.com/okou-ai/okou/commit/0012f32ec508cd52ac3869f05204a36d0c573478))
* **android:** separate chat list grouping from indicators ([#49987](https://github.com/okou-ai/okou/issues/49987)) ([541a590](https://github.com/okou-ai/okou/commit/541a590e84bae28ae6348a2ef641dbd52460106e))

## [0.42.0](https://github.com/okou-ai/okou/compare/android-v0.41.0...android-v0.42.0) (2026-11-22)


### Features

* **android:** add native connector discovery and account management ([#49863](https://github.com/okou-ai/okou/issues/49863)) ([bbfdbac](https://github.com/okou-ai/okou/commit/bbfdbacd8edeec26260da989aa2d7cdc8e377d62))
* **android:** open inline chat artifacts in the shared preview ([#49954](https://github.com/okou-ai/okou/issues/49954)) ([5fd1984](https://github.com/okou-ai/okou/commit/5fd1984c7314f246f7b4812ba8f2dfdd85a16f3a))

## [0.41.0](https://github.com/okou-ai/okou/compare/android-v0.40.0...android-v0.41.0) (2026-11-22)


### Features

* **android:** browse artifacts from chat resources ([#49935](https://github.com/okou-ai/okou/issues/49935)) ([244c925](https://github.com/okou-ai/okou/commit/244c9252789612154376d21ddc924fad62830583))


### Bug Fixes

* **android:** align chat list motion and swipe feedback ([#49945](https://github.com/okou-ai/okou/issues/49945)) ([415b071](https://github.com/okou-ai/okou/commit/415b071c0d59356639a0e09f43b0fa55095d2946))


### Refactoring

* retire product agent apis and use member identity across clients ([#49933](https://github.com/okou-ai/okou/issues/49933)) ([1d34e53](https://github.com/okou-ai/okou/commit/1d34e531ac4c777d6df6236fa871ce6c834f5380))


### Performance Improvements

* **android:** show cached chats and workspace controls on startup ([#49919](https://github.com/okou-ai/okou/issues/49919)) ([8eb9218](https://github.com/okou-ai/okou/commit/8eb921883ef475dbafa346a862a9be220d7de83d))

## [0.40.0](https://github.com/okou-ai/okou/compare/android-v0.39.1...android-v0.40.0) (2026-11-22)


### Features

* **android:** refine the native conversation page ([#49852](https://github.com/okou-ai/okou/issues/49852)) ([60ea18b](https://github.com/okou-ai/okou/commit/60ea18b1a30ea38fe2e36bd12414170e62c775ff))
* **android:** show model accounts and credit balances in settings ([#49923](https://github.com/okou-ai/okou/issues/49923)) ([2c95e9e](https://github.com/okou-ai/okou/commit/2c95e9e4b8d7a6cc6f0355c5406779465e7de022))


### Bug Fixes

* **android:** align the chat list and retire the update banner ([#49912](https://github.com/okou-ai/okou/issues/49912)) ([a319487](https://github.com/okou-ai/okou/commit/a319487fed13bc07af0c364d0a9522467ccf00da))

## [0.39.1](https://github.com/okou-ai/okou/compare/android-v0.39.0...android-v0.39.1) (2026-11-22)


### Refactoring

* **app:** retire agent prerequisites from member flows ([#49854](https://github.com/okou-ai/okou/issues/49854)) ([6eea61b](https://github.com/okou-ai/okou/commit/6eea61b4a4f5c7a3e218bb027b148f10c3d4dab7))

## [0.39.0](https://github.com/okou-ai/okou/compare/android-v0.38.0...android-v0.39.0) (2026-11-22)


### Features

* **android:** add the workspace artifacts page ([#49864](https://github.com/okou-ai/okou/issues/49864)) ([f0babd9](https://github.com/okou-ai/okou/commit/f0babd9a5b1d68fef595bc35d6944d3859e593f2))
* **android:** show workspace tool entries on the chat list ([#49853](https://github.com/okou-ai/okou/issues/49853)) ([61df008](https://github.com/okou-ai/okou/commit/61df0086f9d6672a46ceaf8ec4eaaf70009a7fdf))

## [0.38.0](https://github.com/okou-ai/okou/compare/android-v0.37.2...android-v0.38.0) (2026-11-22)


### Features

* transcribe ordered voice messages with model credits ([#49901](https://github.com/okou-ai/okou/issues/49901)) ([10fb53e](https://github.com/okou-ai/okou/commit/10fb53e67b9ae25cd3bcb984e8dca394e5682a94))

## [0.37.2](https://github.com/okou-ai/okou/compare/android-v0.37.1...android-v0.37.2) (2026-11-22)


### Bug Fixes

* **mobile:** prepare native clients for workspace apis without agent ids ([#49889](https://github.com/okou-ai/okou/issues/49889)) ([acc1180](https://github.com/okou-ai/okou/commit/acc1180b74cc5401511eb40984f43c64db058604))

## [0.37.1](https://github.com/okou-ai/okou/compare/android-v0.37.0...android-v0.37.1) (2026-11-21)


### Refactoring

* contract legacy chat and run agent storage ([#49868](https://github.com/okou-ai/okou/issues/49868)) ([abbf9f8](https://github.com/okou-ai/okou/commit/abbf9f8e672ac56f0f98583cfb0b536e9225e905))

## [0.37.0](https://github.com/okou-ai/okou/compare/android-v0.36.0...android-v0.37.0) (2026-11-21)


### Features

* **android:** align settings and timezone with the current design ([#49845](https://github.com/okou-ai/okou/issues/49845)) ([a472a5f](https://github.com/okou-ai/okou/commit/a472a5f0d17863f992676460b8df1a762f2d008d))


### Bug Fixes

* **android:** align chat-list undo with adaptive snackbar design ([#49819](https://github.com/okou-ai/okou/issues/49819)) ([3332b52](https://github.com/okou-ai/okou/commit/3332b52f8303e4ba0705300ac6bed8cccfbc1d67))
* **android:** roll back rejected chat row edits immediately ([#49835](https://github.com/okou-ai/okou/issues/49835)) ([546fbd2](https://github.com/okou-ai/okou/commit/546fbd26756051d2df68141c76dff2b476e3415b))
* **android:** stabilize project grouping during cached chat startup ([#49836](https://github.com/okou-ai/okou/issues/49836)) ([f5c1347](https://github.com/okou-ai/okou/commit/f5c13476bc33d151d12bdc86756dadfc1927fced))


### Refactoring

* stage retirement of chat and run agent identity ([#49839](https://github.com/okou-ai/okou/issues/49839)) ([01b34f9](https://github.com/okou-ai/okou/commit/01b34f9b9f1a7f7b117739ad834931fa646a1b8b))


### Performance Improvements

* **android:** reuse confirmed project rows on unchanged sync ([#49833](https://github.com/okou-ai/okou/issues/49833)) ([61d27f3](https://github.com/okou-ai/okou/commit/61d27f33c1d7f29cc9996a3c485d8bffc52890c0))

## [0.36.0](https://github.com/okou-ai/okou/compare/android-v0.35.0...android-v0.36.0) (2026-11-21)


### Features

* **android:** render markdown while editing personal instructions ([#49812](https://github.com/okou-ai/okou/issues/49812)) ([cb9be3d](https://github.com/okou-ai/okou/commit/cb9be3d9d81b7abeeed5bcbc79aed452babad37c))


### Bug Fixes

* **android:** reconcile late project rename receipts ([#49834](https://github.com/okou-ai/okou/issues/49834)) ([9dc177f](https://github.com/okou-ai/okou/commit/9dc177f8d225420baf21aa15c75871a0febd74b9))


### Performance Improvements

* **android:** reuse confirmed conversation transcripts on refresh ([#49840](https://github.com/okou-ai/okou/issues/49840)) ([bb23642](https://github.com/okou-ai/okou/commit/bb236428139a326d4587635fc4bcf789833dc008))

## [0.35.0](https://github.com/okou-ai/okou/compare/android-v0.34.2...android-v0.35.0) (2026-11-21)


### Features

* **android:** align settings and its destinations with the native design ([#49795](https://github.com/okou-ai/okou/issues/49795)) ([ff5de73](https://github.com/okou-ai/okou/commit/ff5de730df469cabb23a8fc8dbe45820001b3ef8))


### Bug Fixes

* **android:** align workspace search and stabilize chat loading ([#49787](https://github.com/okou-ai/okou/issues/49787)) ([2b7974e](https://github.com/okou-ai/okou/commit/2b7974e8f7cc4d1ef51aac89751c0b40db6d7a69))
* **android:** prevent running wave rendering from crashing ([#49786](https://github.com/okou-ai/okou/issues/49786)) ([c50f99e](https://github.com/okou-ai/okou/commit/c50f99eba8af31b92d2a9fb4f9c6f6878ef12074))
* **android:** separate project rename rejection from uncertain delivery ([#49800](https://github.com/okou-ai/okou/issues/49800)) ([4d85fd7](https://github.com/okou-ai/okou/commit/4d85fd731287dd7af3c66a414ea09ce86bda7d73))


### Performance Improvements

* **android:** enable project rename from authorized cached rows ([#49814](https://github.com/okou-ai/okou/issues/49814)) ([bec9852](https://github.com/okou-ai/okou/commit/bec9852c506227cccf7a80a1aed45f067b90f9c9))
* **android:** prepare chat cache during workspace authorization ([#49791](https://github.com/okou-ai/okou/issues/49791)) ([acd9ba1](https://github.com/okou-ai/okou/commit/acd9ba151c5d44dc9105697a8298ab9ede6a884a))

## [0.34.2](https://github.com/okou-ai/okou/compare/android-v0.34.1...android-v0.34.2) (2026-11-21)


### Bug Fixes

* **android:** align chat list context menus with v118 ([#49771](https://github.com/okou-ai/okou/issues/49771)) ([ea37fd8](https://github.com/okou-ai/okou/commit/ea37fd80936220810b3926476893545f5c497493))

## [0.34.1](https://github.com/okou-ai/okou/compare/android-v0.34.0...android-v0.34.1) (2026-11-21)


### Performance Improvements

* **android:** reuse decoded history after a verified cache write ([#49763](https://github.com/okou-ai/okou/issues/49763)) ([5263acf](https://github.com/okou-ai/okou/commit/5263acfe5142e7b0e584d1eaa7587b73a2540f79))

## [0.34.0](https://github.com/okou-ai/okou/compare/android-v0.33.0...android-v0.34.0) (2026-11-21)


### Features

* **android:** align project row menu and rename ([#49761](https://github.com/okou-ai/okou/issues/49761)) ([5d48523](https://github.com/okou-ai/okou/commit/5d48523b748c6d0ab74b796305fbf00e3469d8ba))


### Bug Fixes

* **android:** align chat header and update screens with v114 ([#49750](https://github.com/okou-ai/okou/issues/49750)) ([a3a6703](https://github.com/okou-ai/okou/commit/a3a67031782a38ee6ffe39162ffcfc92a55907ef))
* **android:** keep running chats eligible for unread actions ([#49730](https://github.com/okou-ai/okou/issues/49730)) ([7a9953d](https://github.com/okou-ai/okou/commit/7a9953ddcdf16cbea66610f40345d504d6f5c058))
* **android:** retain send-order reconciliation through retries ([#49737](https://github.com/okou-ai/okou/issues/49737)) ([fe8cd30](https://github.com/okou-ai/okou/commit/fe8cd30ff5d23394a1597fb8cd3e34f53ebf8876))
* **android:** verify accepted chat previews after snapshot replacement ([#49744](https://github.com/okou-ai/okou/issues/49744)) ([a7bef1e](https://github.com/okou-ai/okou/commit/a7bef1e4c8bdf68795900760a12e854c08f1cd25))


### Refactoring

* **android:** centralize optimistic chat list reconciliation ([#49752](https://github.com/okou-ai/okou/issues/49752)) ([dfc9248](https://github.com/okou-ai/okou/commit/dfc924814c2e30a1f8f75194d59a99c0edbb20d6))


### Performance Improvements

* **android:** restore pending chat rows before preferences ([#49758](https://github.com/okou-ai/okou/issues/49758)) ([157d8fa](https://github.com/okou-ai/okou/commit/157d8fafdaf00ac9d1b6dca23653267e4846cd87))
* **android:** show outgoing messages in the chat list immediately ([#49696](https://github.com/okou-ai/okou/issues/49696)) ([f2d593c](https://github.com/okou-ai/okou/commit/f2d593cfa2853ff2dcafe6cc9199f5cd30314123))

## [0.33.0](https://github.com/okou-ai/okou/compare/android-v0.32.6...android-v0.33.0) (2026-11-21)


### Features

* **android:** add chat row swipe actions and undo ([#49625](https://github.com/okou-ai/okou/issues/49625)) ([19e7a95](https://github.com/okou-ai/okou/commit/19e7a955d1aeb05c5e815e83968d20b2bc74bcdb))
* **android:** add optimistic chat deletion ([#49706](https://github.com/okou-ai/okou/issues/49706)) ([4375917](https://github.com/okou-ai/okou/commit/437591750cd6953237fd3e7e185ce92aefeda8ac))


### Bug Fixes

* **android:** persist project expansion locally ([#49667](https://github.com/okou-ai/okou/issues/49667)) ([0895f10](https://github.com/okou-ai/okou/commit/0895f10a66429d203d74cb13b340e78f93a05d98))
* **ci:** bound android release stack retracing ([#49688](https://github.com/okou-ai/okou/issues/49688)) ([aabe345](https://github.com/okou-ai/okou/commit/aabe345c74d1344a89265367d4e96e1c4de7f296))


### Performance Improvements

* **android:** scope shallow dependency verification ([#49710](https://github.com/okou-ai/okou/issues/49710)) ([98e7b30](https://github.com/okou-ai/okou/commit/98e7b306c78fcc7f25b8b87e0cb79c4db29750e8))

## [0.32.6](https://github.com/okou-ai/okou/compare/android-v0.32.5...android-v0.32.6) (2026-11-21)


### Bug Fixes

* **android:** remove retired chat strings ([#49678](https://github.com/okou-ai/okou/issues/49678)) ([fdc44df](https://github.com/okou-ai/okou/commit/fdc44dfbf5b6d2edc02dcb7c226d88a3b89d9129))


### Refactoring

* **api:** require member-scoped chat clients for run creation ([#49676](https://github.com/okou-ai/okou/issues/49676)) ([8ed0c41](https://github.com/okou-ai/okou/commit/8ed0c41efd72d4ddd1f6b9cc6c90d103cde20eb3))


### Performance Improvements

* **android:** restore recent unread status at startup ([#49627](https://github.com/okou-ai/okou/issues/49627)) ([84d9dec](https://github.com/okou-ai/okou/commit/84d9decad596d74879c85e6c4c29fef23bdc12a0))

## [0.32.5](https://github.com/okou-ai/okou/compare/android-v0.32.4...android-v0.32.5) (2026-11-21)


### Bug Fixes

* **android:** fail ci on android lint warnings ([#49614](https://github.com/okou-ai/okou/issues/49614)) ([87e6e01](https://github.com/okou-ai/okou/commit/87e6e012a2ffabc0c5d80b152d5aed8ee7512a84))
* **android:** make dependency version lint advisory ([#49674](https://github.com/okou-ai/okou/issues/49674)) ([2341cc7](https://github.com/okou-ai/okou/commit/2341cc7a27769dede049aec6719e9acd8a8cb92a))


### Refactoring

* scope chat run admission to workspace members ([#49637](https://github.com/okou-ai/okou/issues/49637)) ([30c1941](https://github.com/okou-ai/okou/commit/30c1941239202722c767b1190718538a5c0b00d3))

## [0.32.4](https://github.com/okou-ai/okou/compare/android-v0.32.3...android-v0.32.4) (2026-11-20)


### Refactoring

* **android:** remove retired my okou bindings and cache flag ([#49604](https://github.com/okou-ai/okou/issues/49604)) ([0b2fbcd](https://github.com/okou-ai/okou/commit/0b2fbcde7569cad9b28111cb16bc55644fa59166))

## [0.32.3](https://github.com/okou-ai/okou/compare/android-v0.32.2...android-v0.32.3) (2026-11-20)


### Bug Fixes

* **android:** align the chat composer with the current design ([#49523](https://github.com/okou-ai/okou/issues/49523)) ([4d5c851](https://github.com/okou-ai/okou/commit/4d5c851335ef8a3a9bc4569160519c8863f8d783))


### Refactoring

* **android:** retire my okou feature gates ([#49579](https://github.com/okou-ai/okou/issues/49579)) ([579c32b](https://github.com/okou-ai/okou/commit/579c32b870d1ec776fe619b04210b07825f9c051))


### Performance Improvements

* **android:** reduce chat list replay and readback ([#49554](https://github.com/okou-ai/okou/issues/49554)) ([f30bc38](https://github.com/okou-ai/okou/commit/f30bc38d0801794f4e34a96e0cc0f96c0547fa0e))
* **android:** show pending chat messages immediately ([#49585](https://github.com/okou-ai/okou/issues/49585)) ([af686ab](https://github.com/okou-ai/okou/commit/af686ab2ac5ba89b84a5b82c47cce1c8fab3eee3))
* **android:** update chat read state optimistically ([#49565](https://github.com/okou-ai/okou/issues/49565)) ([a69066c](https://github.com/okou-ai/okou/commit/a69066cefdc34f71bb935619b1a7816dea5b7905))

## [0.32.2](https://github.com/okou-ai/okou/compare/android-v0.32.1...android-v0.32.2) (2026-11-20)


### Bug Fixes

* **android:** match theme swatches to the design ([#49532](https://github.com/okou-ai/okou/issues/49532)) ([663342e](https://github.com/okou-ai/okou/commit/663342e61b05f2969cf4712c54cc55dd86ce1537))


### Performance Improvements

* **android:** coalesce chat list catch-up requests ([#49538](https://github.com/okou-ai/okou/issues/49538)) ([fa8e56c](https://github.com/okou-ai/okou/commit/fa8e56c291927a0576a024eaab69e811c96f2fd2))

## [0.32.1](https://github.com/okou-ai/okou/compare/android-v0.32.0...android-v0.32.1) (2026-11-20)


### Performance Improvements

* **android:** enable authorized chat interactions during startup ([#49514](https://github.com/okou-ai/okou/issues/49514)) ([f94cfdb](https://github.com/okou-ai/okou/commit/f94cfdb0f906c69b6132c0dcb0de43b4e48da7f0))

## [0.32.0](https://github.com/okou-ai/okou/compare/android-v0.31.1...android-v0.32.0) (2026-11-20)


### Features

* **android:** refine the app update flow ([#49373](https://github.com/okou-ai/okou/issues/49373)) ([7e5f217](https://github.com/okou-ai/okou/commit/7e5f217014ed860f896cc0c52c2057d0f133a6ec))


### Bug Fixes

* **android:** derive adaptive layouts from current window bounds ([#49506](https://github.com/okou-ai/okou/issues/49506)) ([96ffeee](https://github.com/okou-ai/okou/commit/96ffeee19e932079c7f2247f02ff68512a9dc787))


### Performance Improvements

* **android:** shorten authorized chat cache startup ([#49495](https://github.com/okou-ai/okou/issues/49495)) ([5a94fd7](https://github.com/okou-ai/okou/commit/5a94fd7cbb2d465eafc2765e6cd04b9c72ef69f9))

## [0.31.1](https://github.com/okou-ai/okou/compare/android-v0.31.0...android-v0.31.1) (2026-11-20)


### Performance Improvements

* **android:** show chat row changes optimistically ([#49480](https://github.com/okou-ai/okou/issues/49480)) ([a11f1cf](https://github.com/okou-ai/okou/commit/a11f1cf6a41655d478ddbbf833c9032d136976c9))

## [0.31.0](https://github.com/okou-ai/okou/compare/android-v0.30.1...android-v0.31.0) (2026-11-20)


### Features

* **android:** align inbox filters and mark all chats as read ([#49116](https://github.com/okou-ai/okou/issues/49116)) ([c608545](https://github.com/okou-ai/okou/commit/c60854550138bb109e01586abcebc5a08f64c4c6))


### Refactoring

* **api:** retire agent connector execution grants ([#49268](https://github.com/okou-ai/okou/issues/49268)) ([596e8ca](https://github.com/okou-ai/okou/commit/596e8ca5d65c2ba7d7b447816042a9bc48fa8b44))

## [0.30.1](https://github.com/okou-ai/okou/compare/android-v0.30.0...android-v0.30.1) (2026-11-20)


### Bug Fixes

* **mobile:** use chat bubble icons for mark read and unread ([#49277](https://github.com/okou-ai/okou/issues/49277)) ([745cfcf](https://github.com/okou-ai/okou/commit/745cfcfc47b9c05ba40031ab4af73765385a3c5d))

## [0.30.0](https://github.com/okou-ai/okou/compare/android-v0.29.0...android-v0.30.0) (2026-11-19)


### Features

* **android:** add workspace chat title search ([#49021](https://github.com/okou-ai/okou/issues/49021)) ([d363f5b](https://github.com/okou-ai/okou/commit/d363f5b7f09179ad469429497eeb01dd52290f45))


### Bug Fixes

* **android:** open the chat list before workspace startup completes ([#49036](https://github.com/okou-ai/okou/issues/49036)) ([c49b85a](https://github.com/okou-ai/okou/commit/c49b85a980a8545742cfddf4373bad51fa4515e5))

## [0.29.0](https://github.com/okou-ai/okou/compare/android-v0.28.0...android-v0.29.0) (2026-11-19)


### Features

* **android:** adopt material symbols for interface actions ([#48977](https://github.com/okou-ai/okou/issues/48977)) ([8c7c7a2](https://github.com/okou-ai/okou/commit/8c7c7a2b65753e3e005b02cda24126578ae26ade))

## [0.28.0](https://github.com/okou-ai/okou/compare/android-v0.27.1...android-v0.28.0) (2026-11-19)


### Features

* **android:** refine settings and sync display mode with web ([#48892](https://github.com/okou-ai/okou/issues/48892)) ([d8bf4f3](https://github.com/okou-ai/okou/commit/d8bf4f304697b69a4a283226315cc72c02d84275))

## [0.27.1](https://github.com/okou-ai/okou/compare/android-v0.27.0...android-v0.27.1) (2026-11-19)


### CI

* **android:** speed up manual screenshot captures ([#48904](https://github.com/okou-ai/okou/issues/48904)) ([b74b455](https://github.com/okou-ai/okou/commit/b74b455460204b56d5f6ca33498e3e0245cdf85c))

## [0.27.0](https://github.com/okou-ai/okou/compare/android-v0.26.0...android-v0.27.0) (2026-11-19)


### Features

* **android:** add chat rename, pin and scoped ordering ([#48851](https://github.com/okou-ai/okou/issues/48851)) ([b2d3b9a](https://github.com/okou-ai/okou/commit/b2d3b9a592ed76451a3c5114eba21f61d55985e4))


### Performance Improvements

* **android:** shorten ci validation ([#48835](https://github.com/okou-ai/okou/issues/48835)) ([f319d49](https://github.com/okou-ai/okou/commit/f319d494feb0fe0ab29f762f5f22085a3300f6f9))

## [0.26.0](https://github.com/okou-ai/okou/compare/android-v0.25.0...android-v0.26.0) (2026-11-19)


### Features

* **android:** add chat row mute and archive actions ([#48768](https://github.com/okou-ai/okou/issues/48768)) ([f74ed61](https://github.com/okou-ai/okou/commit/f74ed61ce0b1c050375aa96e01b47a8ff7bb732d))

## [0.25.0](https://github.com/okou-ai/okou/compare/android-v0.24.0...android-v0.25.0) (2026-11-18)


### Features

* add ultrafast for codex subscriptions ([#48736](https://github.com/okou-ai/okou/issues/48736)) ([c352dad](https://github.com/okou-ai/okou/commit/c352dadadbbec10cea8cf77adccfac8462ecdb94))
* **android:** add chat row read actions ([#48753](https://github.com/okou-ai/okou/issues/48753)) ([feff7f3](https://github.com/okou-ai/okou/commit/feff7f3e6cca99b946b91f974c654e2104703050))
* **android:** animate the chat list running indicators ([#48728](https://github.com/okou-ai/okou/issues/48728)) ([c8e2f5b](https://github.com/okou-ai/okou/commit/c8e2f5ba16ae4da481e6eb5bae576c68abf2c28b))
* **android:** refine workspace list toolbar and filters ([#48740](https://github.com/okou-ai/okou/issues/48740)) ([36a450c](https://github.com/okou-ai/okou/commit/36a450c21413c751116d92d0ecf60e654d991aa6))

## [0.24.0](https://github.com/okou-ai/okou/compare/android-v0.23.0...android-v0.24.0) (2026-11-18)


### Features

* **android:** refine chat and project list rows ([#48706](https://github.com/okou-ai/okou/issues/48706)) ([0aab5ca](https://github.com/okou-ai/okou/commit/0aab5ca9058da249e600bf628badadda90cf7c65))

## [0.23.0](https://github.com/okou-ai/okou/compare/android-v0.22.0...android-v0.23.0) (2026-11-18)


### Features

* **android:** adapt workspace to wide windows ([#48685](https://github.com/okou-ai/okou/issues/48685)) ([95b66b3](https://github.com/okou-ai/okou/commit/95b66b38c36968c65dcdd0e9156d0487bf4bf4f4))

## [0.22.0](https://github.com/okou-ai/okou/compare/android-v0.21.1...android-v0.22.0) (2026-11-18)


### Features

* **android:** unify compact workspace navigation ([#48676](https://github.com/okou-ai/okou/issues/48676)) ([e9d5d0c](https://github.com/okou-ai/okou/commit/e9d5d0c4bae85b380fb7ae37a8ef03b6ef4d466b))

## [0.21.1](https://github.com/okou-ai/okou/compare/android-v0.21.0...android-v0.21.1) (2026-11-18)


### Bug Fixes

* **native:** cover every public run failure reason ([#48612](https://github.com/okou-ai/okou/issues/48612)) ([c1416bf](https://github.com/okou-ai/okou/commit/c1416bf15801f329cb95d836b1b66a722fb6a543))

## [0.21.0](https://github.com/okou-ai/okou/compare/android-v0.20.0...android-v0.21.0) (2026-11-18)


### Features

* **android:** sync composer drafts with web ([#48409](https://github.com/okou-ai/okou/issues/48409)) ([9c4533e](https://github.com/okou-ai/okou/commit/9c4533e1759c94add85742779eb169793038a1a9))

## [0.20.0](https://github.com/okou-ai/okou/compare/android-v0.19.1...android-v0.20.0) (2026-11-17)


### Features

* add independent project sorting ([#48352](https://github.com/okou-ai/okou/issues/48352)) ([5ace277](https://github.com/okou-ai/okou/commit/5ace277384c9a3e0da65abdbf87a89fea3311d85))

## [0.19.1](https://github.com/okou-ai/okou/compare/android-v0.19.0...android-v0.19.1) (2026-11-17)


### Refactoring

* define client run and activity read models ([#48165](https://github.com/okou-ai/okou/issues/48165)) ([9be7072](https://github.com/okou-ai/okou/commit/9be7072fcdb23c781cc0d68a93dc88fc7b86f8da))

## [0.19.0](https://github.com/okou-ai/okou/compare/android-v0.18.1...android-v0.19.0) (2026-11-17)


### Features

* **android:** recover current assistant failures ([#48167](https://github.com/okou-ai/okou/issues/48167)) ([d94db12](https://github.com/okou-ai/okou/commit/d94db123ec646331a1171085c281b2fa8d8b650b))

## [0.18.1](https://github.com/okou-ai/okou/compare/android-v0.18.0...android-v0.18.1) (2026-11-17)


### Refactoring

* prepare structured run failure clients ([#48006](https://github.com/okou-ai/okou/issues/48006)) ([4839506](https://github.com/okou-ai/okou/commit/483950651b69db523f06a72f7cf2490c913ff8ab))

## [0.18.0](https://github.com/okou-ai/okou/compare/android-v0.17.0...android-v0.18.0) (2026-11-17)


### Features

* **android:** add target-bound run and queue controls ([#47921](https://github.com/okou-ai/okou/issues/47921)) ([c33e87f](https://github.com/okou-ai/okou/commit/c33e87f4e15b7e4adb5936c9ba2df7b97b87646a))


### Performance Improvements

* **ci:** skip android validation for release-please ([#48080](https://github.com/okou-ai/okou/issues/48080)) ([7b303ed](https://github.com/okou-ai/okou/commit/7b303edbf70e271950f1c3140241a6024bb6538c))

## [0.17.0](https://github.com/okou-ai/okou/compare/android-v0.16.0...android-v0.17.0) (2026-11-17)


### Features

* **android:** align conversation reads and history warming with web ([#47910](https://github.com/okou-ai/okou/issues/47910)) ([8e92fed](https://github.com/okou-ai/okou/commit/8e92fedbb8a32f2360f6093247c469398758b026))


### Bug Fixes

* **android:** reject unversioned composer journals ([#47962](https://github.com/okou-ai/okou/issues/47962)) ([48323f3](https://github.com/okou-ai/okou/commit/48323f361f67379838d2f58df219980cd57a83f5))

## [0.16.0](https://github.com/okou-ai/okou/compare/android-v0.15.0...android-v0.16.0) (2026-11-16)


### Features

* route presentation templates by output format ([#47842](https://github.com/okou-ai/okou/issues/47842)) ([b342805](https://github.com/okou-ai/okou/commit/b342805293be679b34781d7ff4811669feccbb77))

## [0.15.0](https://github.com/okou-ai/okou/compare/android-v0.14.2...android-v0.15.0) (2026-11-16)


### Features

* **android:** stream active-run output with web data semantics ([#47766](https://github.com/okou-ai/okou/issues/47766)) ([7ab9764](https://github.com/okou-ai/okou/commit/7ab9764c662ec7ea5d8d261cdc714334aa4973d4))


### Bug Fixes

* **android:** route realtime refreshes to affected chat resources ([#47838](https://github.com/okou-ai/okou/issues/47838)) ([1ebe4df](https://github.com/okou-ai/okou/commit/1ebe4df021265aaf617a84e3d6f73da553839288))

## [0.14.2](https://github.com/okou-ai/okou/compare/android-v0.14.1...android-v0.14.2) (2026-11-16)


### Bug Fixes

* **android:** defer git version code until metadata is needed ([#47763](https://github.com/okou-ai/okou/issues/47763)) ([e27dfaa](https://github.com/okou-ai/okou/commit/e27dfaabb5f3ecfd4e3a54f5c207522433b19b2e))

## [0.14.1](https://github.com/okou-ai/okou/compare/android-v0.14.0...android-v0.14.1) (2026-11-16)


### Performance Improvements

* **android:** shrink release apk code and resources ([#47534](https://github.com/okou-ai/okou/issues/47534)) ([9ef8d65](https://github.com/okou-ai/okou/commit/9ef8d652eeadc6e481a86e9f3ae8159c957ed026))

## [0.14.0](https://github.com/okou-ai/okou/compare/android-v0.13.0...android-v0.14.0) (2026-11-16)


### Features

* **android:** refresh chats from foreground realtime ([#47513](https://github.com/okou-ai/okou/issues/47513)) ([fbfbd14](https://github.com/okou-ai/okou/commit/fbfbd14d336aaa49fc887093b4c90886ce83eff7))

## [0.13.0](https://github.com/okou-ai/okou/compare/android-v0.12.0...android-v0.13.0) (2026-11-15)


### Features

* **android:** add native apk update and recovery flows ([#47331](https://github.com/okou-ai/okou/issues/47331)) ([c9d9bdb](https://github.com/okou-ai/okou/commit/c9d9bdb0c7a3affbfc4f0a3910a1eb22cbeddf21))

## [0.12.0](https://github.com/okou-ai/okou/compare/android-v0.11.0...android-v0.12.0) (2026-11-14)


### Features

* **android:** add durable text drafts and sending ([#47239](https://github.com/okou-ai/okou/issues/47239)) ([23db870](https://github.com/okou-ai/okou/commit/23db8702960c836e9119fbeca27fad1cfe9283c3))


### Refactoring

* **api:** stop accepting the retired chat resources preference write ([#47299](https://github.com/okou-ai/okou/issues/47299)) ([c2fbb97](https://github.com/okou-ai/okou/commit/c2fbb97cd4c674b73720b375573bd592e7ee7f77))

## [0.11.0](https://github.com/okou-ai/okou/compare/android-v0.10.0...android-v0.11.0) (2026-11-14)


### Features

* **android:** add personal instructions editing and recovery ([#47183](https://github.com/okou-ai/okou/issues/47183)) ([e0e425a](https://github.com/okou-ai/okou/commit/e0e425a3aaa6ba7ea21ccddcdba51f88ba922e83))

## [0.10.0](https://github.com/okou-ai/okou/compare/android-v0.9.0...android-v0.10.0) (2026-11-14)


### Features

* **android:** prove canonical text-send bindings ([#47161](https://github.com/okou-ai/okou/issues/47161)) ([3c87809](https://github.com/okou-ai/okou/commit/3c87809234c9baf4d28117cca368e726b0945371))

## [0.9.0](https://github.com/okou-ai/okou/compare/android-v0.8.0...android-v0.9.0) (2026-11-14)


### Features

* **android:** add commit-addressed screenshot acceptance ([#47136](https://github.com/okou-ai/okou/issues/47136)) ([336d2a4](https://github.com/okou-ai/okou/commit/336d2a4ea9bf158919a5d7f932f50d29770a59d8))

## [0.8.0](https://github.com/okou-ai/okou/compare/android-v0.7.0...android-v0.8.0) (2026-11-14)


### Features

* **android:** add native conversation history ([#47084](https://github.com/okou-ai/okou/issues/47084)) ([ceff05b](https://github.com/okou-ai/okou/commit/ceff05bf314bda810b8fd0203f50bba4ead15048))

## [0.7.0](https://github.com/okou-ai/okou/compare/android-v0.6.0...android-v0.7.0) (2026-11-13)


### Features

* **android:** prove canonical conversation history bindings ([#47058](https://github.com/okou-ai/okou/issues/47058)) ([d62e358](https://github.com/okou-ai/okou/commit/d62e3581fa036a5b330c76bdd053e773bc0ac5bd))

## [0.6.0](https://github.com/okou-ai/okou/compare/android-v0.5.0...android-v0.6.0) (2026-11-13)


### Features

* **android:** add the confirmed native chat list ([#46918](https://github.com/okou-ai/okou/issues/46918)) ([e0745ae](https://github.com/okou-ai/okou/commit/e0745ae12d3248abc3eefb7484eaa48b94ea3e6b))

## [0.5.0](https://github.com/okou-ai/okou/compare/android-v0.4.0...android-v0.5.0) (2026-11-13)


### Features

* **android:** support canonical chat list read bindings ([#46899](https://github.com/okou-ai/okou/issues/46899)) ([86010cf](https://github.com/okou-ai/okou/commit/86010cfa9689050362ac487304f027bbe4b4c2e0))

## [0.4.0](https://github.com/okou-ai/okou/compare/android-v0.3.0...android-v0.4.0) (2026-11-12)


### Features

* **android:** sync workspace color and language preferences ([#46863](https://github.com/okou-ai/okou/issues/46863)) ([bfb5317](https://github.com/okou-ai/okou/commit/bfb531737a1fc8df43516ebb4077c5222989c410))

## [0.3.0](https://github.com/okou-ai/okou/compare/android-v0.2.1...android-v0.3.0) (2026-11-12)


### Features

* **android:** add native clerk authentication and workspace sessions ([#46827](https://github.com/okou-ai/okou/issues/46827)) ([fe65105](https://github.com/okou-ai/okou/commit/fe65105104384bd537a3305312b29b8f46495844))

## [0.2.1](https://github.com/okou-ai/okou/compare/android-v0.2.0...android-v0.2.1) (2026-11-12)


### Bug Fixes

* **android:** preserve signing identity across releases ([#46768](https://github.com/okou-ai/okou/issues/46768)) ([4f7e733](https://github.com/okou-ai/okou/commit/4f7e733e7e672614ca18a6065f580a38c4d47c11))

## [0.2.0](https://github.com/okou-ai/okou/compare/android-v0.1.0...android-v0.2.0) (2026-11-12)


### Features

* **android:** add generated api transport and release compatibility ([#46666](https://github.com/okou-ai/okou/issues/46666)) ([2898887](https://github.com/okou-ai/okou/commit/2898887d268ba4efdec8b7bbffdf6a93a9de7490))
* **android:** add native client and state foundation ([#46526](https://github.com/okou-ai/okou/issues/46526)) ([89de7d9](https://github.com/okou-ai/okou/commit/89de7d9a1d22e4515515eb4f8049f78f5f91937e))
* **android:** add native home and appearance settings ([#46630](https://github.com/okou-ai/okou/issues/46630)) ([b019ca0](https://github.com/okou-ai/okou/commit/b019ca06e8b0099541448a2139c2e3e7e013194b))
