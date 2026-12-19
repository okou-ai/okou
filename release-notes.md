:robot: I have created a release *beep* *boop*
---


<details><summary>android: 0.171.0</summary>

## [0.171.0](https://github.com/okou-ai/okou/compare/android-v0.170.1...android-v0.171.0) (2026-12-19)


### Features

* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))
* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))
* **android,app-worker:** enable credential asset links and clerk passkey reverification ([#57484](https://github.com/okou-ai/okou/issues/57484)) ([a866021](https://github.com/okou-ai/okou/commit/a866021f23800c1307513bcf9a6f0dd9f95b02f0))
* **android:** add chat dictation and voice messages ([#56920](https://github.com/okou-ai/okou/issues/56920)) ([e299d23](https://github.com/okou-ai/okou/commit/e299d233336fd266dfb84e5acaea3141a1ccf151))
* **android:** add code and config file preview with syntax highlighting ([#57402](https://github.com/okou-ai/okou/issues/57402)) ([7952966](https://github.com/okou-ai/okou/commit/7952966e406f0cca686fd591166da77c5c63e45a))
* **android:** add csv/tsv table and formatted json document previews ([#57200](https://github.com/okou-ai/okou/issues/57200)) ([53d4b95](https://github.com/okou-ai/okou/commit/53d4b95dac273ef0f4629153ec07f6651d0c9143))
* **android:** add home screen widgets, app shortcuts, and quick settings tiles ([#57408](https://github.com/okou-ai/okou/issues/57408)) ([5448b9b](https://github.com/okou-ai/okou/commit/5448b9b7cc5a968137caf0383af59da0516059d4))
* **android:** add open-with external-app handoff for remote and viewer files ([#57421](https://github.com/okou-ai/okou/issues/57421)) ([fbe8190](https://github.com/okou-ai/okou/commit/fbe8190f73b8137b4e39064c8aecb27bef9ebdcb))
* **android:** add playback speed and mute controls for video and audio previews ([#57616](https://github.com/okou-ai/okou/issues/57616)) ([67daf21](https://github.com/okou-ai/okou/commit/67daf21cda0b70160e23bcd1fe15caa57b5f2ea2))
* **android:** add recursive tar, tar.gz, and tgz archive preview ([#57615](https://github.com/okou-ai/okou/issues/57615)) ([0501d12](https://github.com/okou-ai/okou/commit/0501d12bbbe290a6ee691de616d13019a315bcf8))
* **android:** add recursive zip archive preview ([#57370](https://github.com/okou-ai/okou/issues/57370)) ([d7d39cf](https://github.com/okou-ai/okou/commit/d7d39cf4ffa9ba09ef90edcf6d20db1a34c6c0a0))
* **android:** align mail review with gmail timeout retry and streaming batch headers ([#57670](https://github.com/okou-ai/okou/issues/57670)) ([d86fb81](https://github.com/okou-ai/okou/commit/d86fb8156985e98ce9badc5c7da04c0782d743a8))
* **android:** allow opening apk packages with install confirmation ([#57652](https://github.com/okou-ai/okou/issues/57652)) ([858ad8b](https://github.com/okou-ai/okou/commit/858ad8b4c8180ccbd318ee3dc9c6ab0914ff3ecb))
* **android:** animate anchored workspace menus and composer suggestion popups ([#57175](https://github.com/okou-ai/okou/issues/57175)) ([eab5365](https://github.com/okou-ai/okou/commit/eab536528be3aee7914f6130cb51b1f9d5216b0d))
* **android:** display custom connectors in catalog, detail, reconnect, and accounts ([#57617](https://github.com/okou-ai/okou/issues/57617)) ([f73b508](https://github.com/okou-ai/okou/commit/f73b508851e8f659f6cb78a9a413f2fb0a488920))
* **android:** enable voice input in forks, for you and pending chat drafts ([#57267](https://github.com/okou-ai/okou/issues/57267)) ([695236e](https://github.com/okou-ai/okou/commit/695236e5fa7bd782cd5fc5313f76bb12aad6d32b))
* **android:** play animated gif and webp in image viewer with badges ([#57608](https://github.com/okou-ai/okou/issues/57608)) ([76bb507](https://github.com/okou-ai/okou/commit/76bb507921cdc56547db0feb0fbe1b9853e6b515))
* **android:** remove connectors from chat options ([#57390](https://github.com/okou-ai/okou/issues/57390)) ([9dd8201](https://github.com/okou-ai/okou/commit/9dd82013188b1e61726f9d7e2065ef871411d978))
* **android:** render html-preview blocks in markdown report previews ([#57044](https://github.com/okou-ai/okou/issues/57044)) ([d6a47c2](https://github.com/okou-ai/okou/commit/d6a47c212d87041129bf805d67766d50db0c910b))
* **android:** reveal voice recording from the microphone button ([#57228](https://github.com/okou-ai/okou/issues/57228)) ([ac91caf](https://github.com/okou-ai/okou/commit/ac91caf382f09563422565d7ac2d011dcef79175))
* **android:** support os-native media formats and unify animated badge to gif ([#57643](https://github.com/okou-ai/okou/issues/57643)) ([e9caa52](https://github.com/okou-ai/okou/commit/e9caa52d6e8192670cafb8b00e44aecd1dfdfe74))
* **android:** support quote, multi-quote drafts, and selection quote/fork ([#57361](https://github.com/okou-ai/okou/issues/57361)) ([428627f](https://github.com/okou-ai/okou/commit/428627f268d26d423205fae28643988bde8a2cfc))
* **android:** support sharing and deleting custom connectors ([#57660](https://github.com/okou-ai/okou/issues/57660)) ([edec02c](https://github.com/okou-ai/okou/commit/edec02c36d809f3339abd02555de00ddf7cb2f34))
* **android:** support standalone gzip, zip-container packages, and tar edge cases ([#57649](https://github.com/okou-ai/okou/issues/57649)) ([0cb89df](https://github.com/okou-ai/okou/commit/0cb89dfcf462de0b787ca1a975242bdd0c406985))
* **android:** support truncated preview for oversized text documents ([#57624](https://github.com/okou-ai/okou/issues/57624)) ([d34d668](https://github.com/okou-ai/okou/commit/d34d66873b56cf827b527fb4a599480e5b3fe1e3))
* **android:** unify status and chats widget into compact scrollable list ([#57612](https://github.com/okou-ai/okou/issues/57612)) ([eabf270](https://github.com/okou-ai/okou/commit/eabf270d6c2a1e9e6adb85389aa92245f598ce18))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))
* limit debug run logging to a member-selected time window ([#57580](https://github.com/okou-ai/okou/issues/57580)) ([84ea110](https://github.com/okou-ai/okou/commit/84ea1103759040c1cca442a609f2c69cd9dbdcc4))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))
* **presentation:** add 7 cmf material presentation templates ([#57344](https://github.com/okou-ai/okou/issues/57344)) ([a8d5665](https://github.com/okou-ai/okou/commit/a8d56650ed4c2cad41fec5e606757b0f875f8170))
* **presentation:** add chalkboard html presentation template ([#57105](https://github.com/okou-ai/okou/issues/57105)) ([1f28df9](https://github.com/okou-ai/okou/commit/1f28df991715e3781d2ecc105243268f502b6f2d))
* **presentation:** add eight Ambient scenes and three paired styles ([#56968](https://github.com/okou-ai/okou/issues/56968)) ([7750314](https://github.com/okou-ai/okou/commit/7750314de2bd6401fc32e74acab18e62c5a09953))
* **presentation:** refresh precision-minimal, bold-signal, and editorial-luxury preview assets ([#56999](https://github.com/okou-ai/okou/issues/56999)) ([fba4652](https://github.com/okou-ai/okou/commit/fba465251be24d2ae65a63cdbb0b279b245e2e55))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))
* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))
* version pro cloud computer limits by stripe price ([#57246](https://github.com/okou-ai/okou/issues/57246)) ([79e6e07](https://github.com/okou-ai/okou/commit/79e6e07dca566fe0741ced8cb3cf82aae319b760))


### Bug Fixes

* **android:** align chat action cards and review sheets with design specs ([#57679](https://github.com/okou-ai/okou/issues/57679)) ([5cd3fc6](https://github.com/okou-ai/okou/commit/5cd3fc67fca62775f03572d6bcad023ca3a13e52))
* **android:** align chat card actions, focus, and copy with design rules ([#57353](https://github.com/okou-ai/okou/issues/57353)) ([ba5fbc9](https://github.com/okou-ai/okou/commit/ba5fbc99015d0760a98792ff4da80fbeae7519dc))
* **android:** align chat card lifecycle, overlay state, and form feedback with design spec ([#57096](https://github.com/okou-ai/okou/issues/57096)) ([4f51176](https://github.com/okou-ai/okou/commit/4f51176a0eb06edf9e41dbcd1941975eebc399fc))
* **android:** align chat card progress, copy, focus, and motion with design spec ([#57185](https://github.com/okou-ai/okou/issues/57185)) ([481ff7f](https://github.com/okou-ai/okou/commit/481ff7f922541ee4f34d960b1205ffc0b133bda8))
* **android:** align chat card sheets and resource cards with design rules ([#57407](https://github.com/okou-ai/okou/issues/57407)) ([1710cee](https://github.com/okou-ai/okou/commit/1710ceea4e1ce73fc89ea4ac11bb2d336b792691))
* **android:** align chat card states, overlays, and action feedback with design spec ([#57146](https://github.com/okou-ai/okou/issues/57146)) ([10c5947](https://github.com/okou-ai/okou/commit/10c59479a667fc1caae2668be3e17b93bfa49653))
* **android:** align chat list filter heading sizing with project rows ([#57588](https://github.com/okou-ai/okou/issues/57588)) ([b8844d9](https://github.com/okou-ai/okou/commit/b8844d9fbd7f404561c8eca55cac98328e209543))
* **android:** align page transition direction, z-order, and back stacks ([#57683](https://github.com/okou-ai/okou/issues/57683)) ([8bd03f7](https://github.com/okou-ai/okou/commit/8bd03f7884cf705e70f2fc88abaf5ad2b90e7c4f))
* **android:** align preview feedback, states, accessibility, and draft routing ([#57138](https://github.com/okou-ai/okou/issues/57138)) ([5e38616](https://github.com/okou-ai/okou/commit/5e386163732710206b52c4e8343b3d58de69a800))
* **android:** align remaining chat card motion, skeleton, focus, layout, and live regions ([#57256](https://github.com/okou-ai/okou/issues/57256)) ([11cbdc0](https://github.com/okou-ai/okou/commit/11cbdc01370d64bf9f9498f55555d0ab77d3aeae))
* **android:** align snackbar, progress, focus, voice, and swipe conformance with static guardrails ([#57366](https://github.com/okou-ai/okou/issues/57366)) ([d5c3004](https://github.com/okou-ai/okou/commit/d5c30042ba8fe968cb39054a3bd2b9886c35cd82))
* **android:** anchor animated sheet and snackbar content at top and refine subpage clipping ([#57065](https://github.com/okou-ai/okou/issues/57065)) ([da7980e](https://github.com/okou-ai/okou/commit/da7980edf72d9724e0ee1401255b62fd60a7a19f))
* **android:** avoid duplicate read after denied connector policies ([#57369](https://github.com/okou-ai/okou/issues/57369)) ([8a3376f](https://github.com/okou-ai/okou/commit/8a3376fc9a1064627b1a5df17bab429a1db74478))
* **android:** clear platform dialog window animations on settings modal ([#57296](https://github.com/okou-ai/okou/issues/57296)) ([a8e13d5](https://github.com/okou-ai/okou/commit/a8e13d5af317fa7d56ae1553148280819bd445c9))
* **android:** clear stale rectmanager offset on predictive-back layout detach ([#57287](https://github.com/okou-ai/okou/issues/57287)) ([fdb05f7](https://github.com/okou-ai/okou/commit/fdb05f742d320389d5c3b286b7a484ea4d566c6c))
* **android:** hand off horizontal scroll boundaries to preview pager ([#57260](https://github.com/okou-ai/okou/issues/57260)) ([aa3c484](https://github.com/okou-ai/okou/commit/aa3c484c3ed28ca66768e574c35bbca88024b050))
* **android:** hide the keyboard on voice hold and animate the mic and send icons ([#57158](https://github.com/okou-ai/okou/issues/57158)) ([0323e6a](https://github.com/okou-ai/okou/commit/0323e6a6d438b5110609a9f0c42b8e6b43959f70))
* **android:** include table links and appended cards in reply previews ([#57259](https://github.com/okou-ai/okou/issues/57259)) ([7db47d8](https://github.com/okou-ai/okou/commit/7db47d8398d86a5b4a727c0b6546f028a4c2d5ad))
* **android:** offload widget/shortcut sync and align entry/widget behavior ([#57534](https://github.com/okou-ai/okou/issues/57534)) ([137de5f](https://github.com/okou-ai/okou/commit/137de5fa5f7b11a7578ab8d31dfb76015d49ab62))
* **android:** order debug lint analysis after debug unit tests ([#57285](https://github.com/okou-ai/okou/issues/57285)) ([d8bb6fc](https://github.com/okou-ai/okou/commit/d8bb6fc2c26a3ea1a66ae08870c772bc8aa31e3a))
* **android:** propagate voice session failures and reject upgrade required in chat row edits ([#57188](https://github.com/okou-ai/okou/issues/57188)) ([d1c9a11](https://github.com/okou-ai/okou/commit/d1c9a1126aaf05a5a09a823ee75e695a2d6be262))
* **android:** reorganize android/design and align credit balance and chat settings copy ([#57548](https://github.com/okou-ai/okou/issues/57548)) ([ecbb501](https://github.com/okou-ai/okou/commit/ecbb50115b69c35abc5286a76004366f1b8492bf))
* **android:** stabilize inline html cards on chat entry and fast scrolling ([#56924](https://github.com/okou-ai/okou/issues/56924)) ([8875b77](https://github.com/okou-ai/okou/commit/8875b77e7ba5dd097f836bfcb7c289ca0ad6ac25))
* **android:** stop rendering input.rejected error marker in user bubble ([#57531](https://github.com/okou-ai/okou/issues/57531)) ([17f0838](https://github.com/okou-ai/okou/commit/17f08389daecc5c7598027b60368de97de060722))
* **android:** unify cache freshness and write predicates ([#57396](https://github.com/okou-ai/okou/issues/57396)) ([62db312](https://github.com/okou-ai/okou/commit/62db3122edf11e41d10a8706e848ae4891e708c2))
* apply org overdrafts directly to the grant that pays them off ([#57156](https://github.com/okou-ai/okou/issues/57156)) ([3f9ed3c](https://github.com/okou-ai/okou/commit/3f9ed3c5f07a32a0edf2490e14385b2561cce039))
* **connectors:** preserve manual secret spaces and expand web manual auth config ([#57488](https://github.com/okou-ai/okou/issues/57488)) ([2df8118](https://github.com/okou-ai/okou/commit/2df8118062f763ae48dfd3526f04768fc550243b))


### CI

* **android:** rebalance jvm and device test shards ([#57308](https://github.com/okou-ai/okou/issues/57308)) ([1aadd16](https://github.com/okou-ai/okou/commit/1aadd163f9be0224436a9f894a6b72a340c4136a))
* **android:** split debug lint from build checks ([#57325](https://github.com/okou-ai/okou/issues/57325)) ([ed27a68](https://github.com/okou-ai/okou/commit/ed27a68c99b65b2b5f21747791db12752d17b50c))


### Refactoring

* **android:** align conversation cards with design principles and ccstate rules ([#56914](https://github.com/okou-ai/okou/issues/56914)) ([ae9e734](https://github.com/okou-ai/okou/commit/ae9e73409dfb3e70d4dddffb2205084a53612f3b))
* **android:** align preview components with design principles and deduplicate shared helpers ([#56994](https://github.com/okou-ai/okou/issues/56994)) ([3d8f7a7](https://github.com/okou-ai/okou/commit/3d8f7a70b4c0caf9d85a9eeca3322c6e1162c0d0))
* **android:** align remaining preview surfaces with design principles ([#57074](https://github.com/okou-ai/okou/issues/57074)) ([306597f](https://github.com/okou-ai/okou/commit/306597f8b5f6512fcbdd65e1cd92172194a8221c))
* **android:** consolidate auth predicates, segmented rows, feedback, skeletons, and clock ([#57247](https://github.com/okou-ai/okou/issues/57247)) ([df0b3c9](https://github.com/okou-ai/okou/commit/df0b3c9564580fee23dbc5a1a0c4efd0e1d60798))
* **android:** decompose root okou app navigation actions and pane hosts ([#57266](https://github.com/okou-ai/okou/issues/57266)) ([bbfbe5b](https://github.com/okou-ai/okou/commit/bbfbe5bb5b4e098aa9a2cf3059bd89fe4cefca36))
* **android:** enforce reduced-motion content-size helper and unify alert dialogs ([#57227](https://github.com/okou-ai/okou/issues/57227)) ([c0d7a5e](https://github.com/okou-ai/okou/commit/c0d7a5e71a76bfa47045015891d5ac85b4bfcee5))
* **android:** expand :core:ui with shared shell chrome and multi-module saved-state boundary ([#57116](https://github.com/okou-ai/okou/issues/57116)) ([7cbc758](https://github.com/okou-ai/okou/commit/7cbc758f4906d5abe41a58041d4eaae36df1e487))
* **android:** extract :core:api-artifacts and isolate :feature:artifacts ([#57572](https://github.com/okou-ai/okou/issues/57572)) ([dda32cf](https://github.com/okou-ai/okou/commit/dda32cf5d5a638efb1813cf1b60298915478ad60))
* **android:** extract :core:api-connectors and isolate :feature:connectors ([#57524](https://github.com/okou-ai/okou/issues/57524)) ([aaf9e04](https://github.com/okou-ai/okou/commit/aaf9e04fd23b3f687389a808e7b455c0d6e3530d))
* **android:** extract :core:api-workflows and isolate :feature:workflows ([#57651](https://github.com/okou-ai/okou/issues/57651)) ([544022d](https://github.com/okou-ai/okou/commit/544022dd634e3cf2415630b5c0b1d11ed0cdca7c))
* **android:** extract :core:markdown module for markdown, math, mermaid, and html engines ([#57085](https://github.com/okou-ai/okou/issues/57085)) ([8ba2aa2](https://github.com/okou-ai/okou/commit/8ba2aa2f6c12dbc7f45658ac37a710629d75ad35))
* **android:** extract :core:media module for image, video, audio, and export viewers ([#57272](https://github.com/okou-ai/okou/issues/57272)) ([d10ad59](https://github.com/okou-ai/okou/commit/d10ad59bc851ff8b0bf12418b00a79b10da65ecf))
* **android:** extract :core:network and decouple core modules from :core:api ([#57409](https://github.com/okou-ai/okou/issues/57409)) ([6cad0b2](https://github.com/okou-ai/okou/commit/6cad0b2cbdc2109eb8bee2e5e41eab1d0b509102))
* **android:** extract :core:push module ([#57168](https://github.com/okou-ai/okou/issues/57168)) ([fce0e54](https://github.com/okou-ai/okou/commit/fce0e542b7fc9cfabc0abaa8efd227da9114a422))
* **android:** extract :core:ui module for shared design system and ui foundations ([#57018](https://github.com/okou-ai/okou/issues/57018)) ([ae8dcc4](https://github.com/okou-ai/okou/commit/ae8dcc4e5f92e422f5a762a7a7406551b690bcce))
* **android:** extract :feature:artifacts module from :app ([#57379](https://github.com/okou-ai/okou/issues/57379)) ([4ea8588](https://github.com/okou-ai/okou/commit/4ea858812f7141fb1947b600346659475aa4c45b))
* **android:** extract :feature:connectors module ([#57191](https://github.com/okou-ai/okou/issues/57191)) ([e880e4d](https://github.com/okou-ai/okou/commit/e880e4d67d5aff601cd41b91a22c511584b039d7))
* **android:** extract :feature:settings module ([#57231](https://github.com/okou-ai/okou/issues/57231)) ([91c045b](https://github.com/okou-ai/okou/commit/91c045b7e8355de16333bcb5d481824e3e59c279))
* **android:** extract :feature:workflows module from :app ([#57316](https://github.com/okou-ai/okou/issues/57316)) ([8777651](https://github.com/okou-ai/okou/commit/877765153958f9bee159e3c9563e0519d6474565))
* **android:** extract shared filter chip, contract copy, and deduplicate strings ([#57461](https://github.com/okou-ai/okou/issues/57461)) ([8a2415f](https://github.com/okou-ai/okou/commit/8a2415f0ad90c41a2698b7c9b6964b0ed0bdd26e))
* **android:** finish connectors boundaries and group app parameters ([#57418](https://github.com/okou-ai/okou/issues/57418)) ([a2bd144](https://github.com/okou-ai/okou/commit/a2bd144259f977ffe7d668dfbc3e8be369d9644f))
* **android:** fix remaining conversation card design and ccstate violations ([#57000](https://github.com/okou-ai/okou/issues/57000)) ([80215dc](https://github.com/okou-ai/okou/commit/80215dc6a80ed3785fe2606f492eeee444194114))
* **android:** keep underlay stationary during pop page transitions ([#57275](https://github.com/okou-ai/okou/issues/57275)) ([b2e43c4](https://github.com/okou-ai/okou/commit/b2e43c49e75e8347dfde7713a8adb519a2a7ba06))
* **android:** replace shared-axis page motion with opaque slide-over ([#57197](https://github.com/okou-ai/okou/issues/57197)) ([b084f59](https://github.com/okou-ai/okou/commit/b084f594aee6636390235a6ce0fb28aebd3f7079))
* **android:** replace shrink-card back motion with horizontal slide and retain exiting chrome ([#56984](https://github.com/okou-ai/okou/issues/56984)) ([be2f556](https://github.com/okou-ai/okou/commit/be2f55651b638472712362d067a7ea883c0932c3))
* **android:** restore 25% underlay parallax during pop page transitions ([#57364](https://github.com/okou-ai/okou/issues/57364)) ([bbe59a6](https://github.com/okou-ai/okou/commit/bbe59a6b5c3ac74ea28eaae9c396af583392ae8a))
* **android:** restore 30dp shared-axis transitions and edge-only drag ([#57110](https://github.com/okou-ai/okou/issues/57110)) ([705788f](https://github.com/okou-ai/okou/commit/705788fab94d18226c97104c8cb885a6d6ec49ad))
* **android:** simplify artifact preview store state and recovery paths ([#56843](https://github.com/okou-ai/okou/issues/56843)) ([159f64f](https://github.com/okou-ai/okou/commit/159f64fd04fa5feba17643fc1e721294bf9bf90e))
* **android:** simplify page and sheet motion transitions ([#56932](https://github.com/okou-ai/okou/issues/56932)) ([e15f169](https://github.com/okou-ai/okou/commit/e15f16970276090d717c5ef698fe0714538e1769))
* **android:** split kotlin-bindings domains and isolate push and remote-devices ([#57452](https://github.com/okou-ai/okou/issues/57452)) ([35e5d7e](https://github.com/okou-ai/okou/commit/35e5d7e6c41be6afde7e10555865ba95b4890031))
* **android:** unify outlined text fields and guardrails ([#57386](https://github.com/okou-ai/okou/issues/57386)) ([18c88c9](https://github.com/okou-ai/okou/commit/18c88c9f55958eac9a1922853f7ce9f492076c5e))
* **android:** use 10% underlay parallax during pop page transitions ([#57300](https://github.com/okou-ai/okou/issues/57300)) ([4014459](https://github.com/okou-ai/okou/commit/4014459afd83f90f367af00b237edc30978363bb))
* **android:** use standard slide-over motion for conversation find ([#57394](https://github.com/okou-ai/okou/issues/57394)) ([110179c](https://github.com/okou-ai/okou/commit/110179cde8981f1791a3a8b7ddb9f71f4e9b33b8))
* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))
* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))
* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))


### Performance Improvements

* **android:** load inline html cards during sustained chat scrolling ([#57141](https://github.com/okou-ai/okou/issues/57141)) ([fd5990e](https://github.com/okou-ai/okou/commit/fd5990ea4d071fb985d3393a7b25e5bdfb22df01))
* **android:** publish separate gradle caches from test shards ([#56901](https://github.com/okou-ai/okou/issues/56901)) ([54e6f22](https://github.com/okou-ai/okou/commit/54e6f22a09930e604ec0aa14068d6952df0e8323))
* **android:** run build and lint checks in parallel ([#57174](https://github.com/okou-ai/okou/issues/57174)) ([e7fa0cb](https://github.com/okou-ai/okou/commit/e7fa0cb8ca5654b31732dc4a63119b928c6d02ee))
* **android:** shorten inline html waits on entry and after scrolling ([#57050](https://github.com/okou-ai/okou/issues/57050)) ([cefde50](https://github.com/okou-ai/okou/commit/cefde5024362c43ecea78f332492c988b483bbc9))
* **android:** warm gradle compilation caches independently on main ([#57107](https://github.com/okou-ai/okou/issues/57107)) ([0a288fe](https://github.com/okou-ai/okou/commit/0a288fe0227326410d80a92d84a7992ad671aaf1))
</details>

<details><summary>ios: 0.112.0</summary>

## [0.112.0](https://github.com/okou-ai/okou/compare/ios-v0.111.1...ios-v0.112.0) (2026-12-19)


### Features

* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))
* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* **ios:** align bulk email sending and batch review with web ([#57451](https://github.com/okou-ai/okou/issues/57451)) ([e544504](https://github.com/okou-ai/okou/commit/e54450449bd654773c766bd84e24c714bf30284d))
* **ios:** ask before any action shares content with ai services ([#56796](https://github.com/okou-ai/okou/issues/56796)) ([7797d8f](https://github.com/okou-ai/okou/commit/7797d8fad8213472bebca1bf541776c3678faf05))
* **ios:** receive attachments from the system share sheet ([#57262](https://github.com/okou-ai/okou/issues/57262)) ([dcee25c](https://github.com/okou-ai/okou/commit/dcee25c64b8415ea7afe2dfec1e4980ce38caaa1))
* **presentation:** add 7 cmf material presentation templates ([#57344](https://github.com/okou-ai/okou/issues/57344)) ([a8d5665](https://github.com/okou-ai/okou/commit/a8d56650ed4c2cad41fec5e606757b0f875f8170))
* **presentation:** add chalkboard html presentation template ([#57105](https://github.com/okou-ai/okou/issues/57105)) ([1f28df9](https://github.com/okou-ai/okou/commit/1f28df991715e3781d2ecc105243268f502b6f2d))
* **presentation:** add eight Ambient scenes and three paired styles ([#56968](https://github.com/okou-ai/okou/issues/56968)) ([7750314](https://github.com/okou-ai/okou/commit/7750314de2bd6401fc32e74acab18e62c5a09953))
* **presentation:** refresh precision-minimal, bold-signal, and editorial-luxury preview assets ([#56999](https://github.com/okou-ai/okou/issues/56999)) ([fba4652](https://github.com/okou-ai/okou/commit/fba465251be24d2ae65a63cdbb0b279b245e2e55))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))


### Bug Fixes

* **connectors:** preserve manual secret spaces and expand web manual auth config ([#57488](https://github.com/okou-ai/okou/issues/57488)) ([2df8118](https://github.com/okou-ai/okou/commit/2df8118062f763ae48dfd3526f04768fc550243b))
* **ios,desktop:** accept web passkeys in session reverification ([#57277](https://github.com/okou-ai/okou/issues/57277)) ([9ac11da](https://github.com/okou-ai/okou/commit/9ac11da7aa2eb7d77688f4cfdcee38958600444d))
* **ios:** upgrade clerk-ios to 1.8.2 for session reverification ([#57688](https://github.com/okou-ai/okou/issues/57688)) ([cbe273b](https://github.com/okou-ai/okou/commit/cbe273b489e7274de8fd4393cb87a71eeb3be654))
* **mail:** let users retry gmail draft reads after connection timeouts ([#57507](https://github.com/okou-ai/okou/issues/57507)) ([93de91b](https://github.com/okou-ai/okou/commit/93de91b73a6a11ffb32923dc7c62d2d74969d357))


### CI

* **ios:** bound mini pickup to 20s and retry infrastructure failures ([#57631](https://github.com/okou-ai/okou/issues/57631)) ([e6dfc98](https://github.com/okou-ai/okou/commit/e6dfc9871cf18268d6a8b54961c6660ab5fff30f))
* **ios:** bound simulator shutdown before hosted fallback ([#57638](https://github.com/okou-ai/okou/issues/57638)) ([448b2e0](https://github.com/okou-ai/okou/commit/448b2e0e8a6190920155eeab99beb5eb5d74998b))
* **ios:** import simulator results when release resolution is skipped ([#57653](https://github.com/okou-ai/okou/issues/57653)) ([419b04e](https://github.com/okou-ai/okou/commit/419b04e1e72980cba1c076ad2c93b153637ff512))
* **ios:** route eligible queue simulator tests to sea-mini-1 with hosted fallback ([#57586](https://github.com/okou-ai/okou/issues/57586)) ([db0f865](https://github.com/okou-ai/okou/commit/db0f865cf2d4e35016358f73f51ce63313568aeb))
* **ios:** run trusted merge queue builds together on sea-mini-1 ([#57690](https://github.com/okou-ai/okou/issues/57690)) ([f39a681](https://github.com/okou-ai/okou/commit/f39a6812ffa232e4c3e4223fb6fedf93b1b94efc))
* move ios swiftpm and xcode build caches to r2 ([#56888](https://github.com/okou-ai/okou/issues/56888)) ([92067c5](https://github.com/okou-ai/okou/commit/92067c56c4970cf02594fa1cd546b4f55247d30a))


### Documentation

* **ios:** clarify simulator job limits and where to verify routing ([#57648](https://github.com/okou-ai/okou/issues/57648)) ([21eed7b](https://github.com/okou-ai/okou/commit/21eed7bd05194a2d560d3301a2f76c97bad64b19))


### Refactoring

* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))
</details>

<details><summary>desktop: 1.37.0</summary>

## [1.37.0](https://github.com/okou-ai/okou/compare/desktop-v1.36.3...desktop-v1.37.0) (2026-12-19)


### Features

* **computer:** simplify agent access menus on web and macos ([#56927](https://github.com/okou-ai/okou/issues/56927)) ([6a245cd](https://github.com/okou-ai/okou/commit/6a245cd2d019440445591c6932bec8c6d8ce39de))
* **desktop:** add antigravity subscription sync in settings ([#57351](https://github.com/okou-ai/okou/issues/57351)) ([ae881b8](https://github.com/okou-ai/okou/commit/ae881b8468a292a949da9f8e36a8fcb24b418ec6))
* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))
* **node,desktop:** enable tunnel v3 by default on hosts ([#57432](https://github.com/okou-ai/okou/issues/57432)) ([54cad6f](https://github.com/okou-ai/okou/commit/54cad6f0b06f606bd99a831c01a0adc34e4eeb0f))
* **node:** use ably presence and api pairing for tunnel v3 ([#57625](https://github.com/okou-ai/okou/issues/57625)) ([04ead47](https://github.com/okou-ai/okou/commit/04ead47fb8c277a4093b50eceef914dd53b7dfcf))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))


### Bug Fixes

* **desktop:** allow remote commands to request automation permission ([#57495](https://github.com/okou-ai/okou/issues/57495)) ([500ee87](https://github.com/okou-ai/okou/commit/500ee87f0396196f8eee0838ead1b4b573c39aaf))
* **desktop:** move disk image launches to applications and resolve a second copy ([#57056](https://github.com/okou-ai/okou/issues/57056)) ([7c6b5fe](https://github.com/okou-ai/okou/commit/7c6b5fec164ea684abb569f06b417e5f74c573ed))
* **desktop:** retry dmg verification only on transient resource errors ([#57689](https://github.com/okou-ai/okou/issues/57689)) ([84de5d9](https://github.com/okou-ai/okou/commit/84de5d92855ec1071b8012b7fda539a2198c2be8))
* **desktop:** reverify the clerk session before granting mac agent access ([#57045](https://github.com/okou-ai/okou/issues/57045)) ([5f7487a](https://github.com/okou-ai/okou/commit/5f7487a8510a42fcd1fecd494a7878ce75f61131))
* **desktop:** size the window by tab and use native settings controls ([#57593](https://github.com/okou-ai/okou/issues/57593)) ([4821f9c](https://github.com/okou-ai/okou/commit/4821f9c42c3f8a043d54df30694555a4fb9dc1f5))
* **desktop:** upgrade clerk-ios to 1.8.2 to reduce main-thread keychain writes ([#57685](https://github.com/okou-ai/okou/issues/57685)) ([c29894b](https://github.com/okou-ai/okou/commit/c29894b103807d9de4be2f0557fbb8c5f6bbe195)) [#57446](https://github.com/okou-ai/okou/issues/57446)
* **ios,desktop:** accept web passkeys in session reverification ([#57277](https://github.com/okou-ai/okou/issues/57277)) ([9ac11da](https://github.com/okou-ai/okou/commit/9ac11da7aa2eb7d77688f4cfdcee38958600444d))


### Refactoring

* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))
* **okou-node,desktop:** remove redundant switches and legacy compatibility ([#57458](https://github.com/okou-ai/okou/issues/57458)) ([648dd2b](https://github.com/okou-ai/okou/commit/648dd2b8e4822810db3f2a76b5f58e0b9a9a7140))
* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))
* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))
</details>

<details><summary>api-contracts: 3.77.0</summary>

## [3.77.0](https://github.com/okou-ai/okou/compare/api-contracts-v3.76.1...api-contracts-v3.77.0) (2026-12-19)


### Features

* add a themed sidebar guide and an owner-only workflow picker api ([#56989](https://github.com/okou-ai/okou/issues/56989)) ([7fd9f3d](https://github.com/okou-ai/okou/commit/7fd9f3d2806fadf0b7591dac42a11644f943d9a5))
* add inline chat options preview and selection card ([#57568](https://github.com/okou-ai/okou/issues/57568)) ([2a15166](https://github.com/okou-ai/okou/commit/2a15166c0436f3e05a41d98d9b9ccb8c4a3cc3a9))
* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))
* **android:** add chat dictation and voice messages ([#56920](https://github.com/okou-ai/okou/issues/56920)) ([e299d23](https://github.com/okou-ai/okou/commit/e299d233336fd266dfb84e5acaea3141a1ccf151))
* **android:** align mail review with gmail timeout retry and streaming batch headers ([#57670](https://github.com/okou-ai/okou/issues/57670)) ([d86fb81](https://github.com/okou-ai/okou/commit/d86fb8156985e98ce9badc5c7da04c0782d743a8))
* **android:** display custom connectors in catalog, detail, reconnect, and accounts ([#57617](https://github.com/okou-ai/okou/issues/57617)) ([f73b508](https://github.com/okou-ai/okou/commit/f73b508851e8f659f6cb78a9a413f2fb0a488920))
* **android:** support sharing and deleting custom connectors ([#57660](https://github.com/okou-ai/okou/issues/57660)) ([edec02c](https://github.com/okou-ai/okou/commit/edec02c36d809f3339abd02555de00ddf7cb2f34))
* **api,db:** add cn2 relay entitlement, okr1 scopes, and regional routing ([#57537](https://github.com/okou-ai/okou/issues/57537)) ([e19567c](https://github.com/okou-ai/okou/commit/e19567cd19796e21c181c02f082e6071c3dd7bf5))
* **api:** append model, effort, and speed footer to feishu replies ([#57521](https://github.com/okou-ai/okou/issues/57521)) ([7e46a50](https://github.com/okou-ai/okou/commit/7e46a506a5cdbc7c9df128a8784295ec3e139ba8))
* **api:** keep one private r2 home backup per thread ([#57331](https://github.com/okou-ai/okou/issues/57331)) ([2cb6190](https://github.com/okou-ai/okou/commit/2cb6190fe420ffb42b822c7a90d674f16fc41f35))
* **api:** prune retired connector catalog versions within a day ([#57005](https://github.com/okou-ai/okou/issues/57005)) ([4eac36e](https://github.com/okou-ai/okou/commit/4eac36e7bc2267cb8ef4f932d66be9a7684fc104))
* **app:** add five styles to the 3d & technical image category ([#57087](https://github.com/okou-ai/okou/issues/57087)) ([60c9d1c](https://github.com/okou-ai/okou/commit/60c9d1ca830647cec017a1d520b5134608e8a072))
* **app:** add five styles to the product & material image category ([#57380](https://github.com/okou-ai/okou/issues/57380)) ([e36a617](https://github.com/okou-ai/okou/commit/e36a617b09aa9876e89830d2d7fd5d73043fa759))
* **app:** add image category tabs and six poster templates ([#56993](https://github.com/okou-ai/okou/issues/56993)) ([ad21076](https://github.com/okou-ai/okou/commit/ad2107656974fe055343aeeebfc9549e476a4193))
* **app:** autoplay visible website template previews ([#56890](https://github.com/okou-ai/okou/issues/56890)) ([59ebc37](https://github.com/okou-ai/okou/commit/59ebc375b6391aefa7b2a708394b94326f5fdc8e))
* **campaign:** add campaign api endpoints and okou campaign cli ([#57310](https://github.com/okou-ai/okou/issues/57310)) ([2603e5e](https://github.com/okou-ai/okou/commit/2603e5e073534d1da823179e844ef916a3cdab08))
* **chat:** retain the latest run activity per thread ([#57577](https://github.com/okou-ai/okou/issues/57577)) ([35745e9](https://github.com/okou-ai/okou/commit/35745e976b6170cf4837aabd0cccff9f22392109))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* **desktop:** add antigravity subscription sync in settings ([#57351](https://github.com/okou-ai/okou/issues/57351)) ([ae881b8](https://github.com/okou-ai/okou/commit/ae881b8468a292a949da9f8e36a8fcb24b418ec6))
* **ios:** align bulk email sending and batch review with web ([#57451](https://github.com/okou-ai/okou/issues/57451)) ([e544504](https://github.com/okou-ai/okou/commit/e54450449bd654773c766bd84e24c714bf30284d))
* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))
* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))
* limit debug run logging to a member-selected time window ([#57580](https://github.com/okou-ai/okou/issues/57580)) ([84ea110](https://github.com/okou-ai/okou/commit/84ea1103759040c1cca442a609f2c69cd9dbdcc4))
* load connector skills on demand for beta runs ([#57622](https://github.com/okou-ai/okou/issues/57622)) ([c99e05f](https://github.com/okou-ai/okou/commit/c99e05fcfe7c761e8ae2d14f868a46a8621cbe28))
* **mail:** route reviewed gmail sends through mcp and pause batches for approval ([#57313](https://github.com/okou-ai/okou/issues/57313)) ([761ec66](https://github.com/okou-ai/okou/commit/761ec66ab198bf47ceffd601edb3c4da3c0f5802))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))
* **node:** use ably presence and api pairing for tunnel v3 ([#57625](https://github.com/okou-ai/okou/issues/57625)) ([04ead47](https://github.com/okou-ai/okou/commit/04ead47fb8c277a4093b50eceef914dd53b7dfcf))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))
* show a private memory reflection after finishing for you ([#57163](https://github.com/okou-ai/okou/issues/57163)) ([6fd36da](https://github.com/okou-ai/okou/commit/6fd36dac204a37809f3ccb34f0e53b1912b2da2a))
* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))
* show identity checks in audit logs ([#57029](https://github.com/okou-ai/okou/issues/57029)) ([7d88c99](https://github.com/okou-ai/okou/commit/7d88c9976142917c4b11a5bb467baa8710f681fe))
* show live run activity in wide chats behind a beta switch ([#56934](https://github.com/okou-ai/okou/issues/56934)) ([bf48209](https://github.com/okou-ai/okou/commit/bf4820951f07ddc0dd9d228b4fb07dc59e00a1d5))
* support inline chat forms and Codex async questions ([#57375](https://github.com/okou-ai/okou/issues/57375)) ([446062e](https://github.com/okou-ai/okou/commit/446062e5fd806d69d3f023373cf49eb481b25ef2))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))
* version pro cloud computer limits by stripe price ([#57246](https://github.com/okou-ai/okou/issues/57246)) ([79e6e07](https://github.com/okou-ai/okou/commit/79e6e07dca566fe0741ced8cb3cf82aae319b760))


### Bug Fixes

* **api:** accept storage-only Guest completions and emit shared Memory paths ([#57102](https://github.com/okou-ai/okou/issues/57102)) ([cf3fc97](https://github.com/okou-ai/okou/commit/cf3fc97f32c91dd11e4705324a43d8b933c6b88d))
* **api:** generate and save live and final chat plans in one request ([#57629](https://github.com/okou-ai/okou/issues/57629)) ([05a8dcf](https://github.com/okou-ai/okou/commit/05a8dcf356c0776422fcdb8d71411450bb2eff77))
* **api:** read computer presence per host instead of in the host list ([#57240](https://github.com/okou-ai/okou/issues/57240)) ([c99f7d9](https://github.com/okou-ai/okou/commit/c99f7d9819843ca5fb8a729f7a05958ededfcf68))
* apply org overdrafts directly to the grant that pays them off ([#57156](https://github.com/okou-ai/okou/issues/57156)) ([3f9ed3c](https://github.com/okou-ai/okou/commit/3f9ed3c5f07a32a0edf2490e14385b2561cce039))
* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))
* **connectors:** fix custom http mcp static oauth, public pkce clients, and runtime refresh ([#57489](https://github.com/okou-ai/okou/issues/57489)) ([a2e2a54](https://github.com/okou-ai/okou/commit/a2e2a544fe285ed57d984db3434249548a198178))
* **connectors:** resume catalog sync with a single v5 reader ([#57389](https://github.com/okou-ai/okou/issues/57389)) ([1d10f8a](https://github.com/okou-ai/okou/commit/1d10f8a9ddf07deb69c465e5bcc23f53bd98f713))
* **desktop:** reverify the clerk session before granting mac agent access ([#57045](https://github.com/okou-ai/okou/issues/57045)) ([5f7487a](https://github.com/okou-ai/okou/commit/5f7487a8510a42fcd1fecd494a7878ce75f61131))
* **guest-agent:** recover thread history when native continuation starts fresh ([#57106](https://github.com/okou-ai/okou/issues/57106)) ([2731e6c](https://github.com/okou-ai/okou/commit/2731e6c3e6a6db81aa5697c0aec4430f08619f28))
* **mail:** bind gmail mcp draft reviews to the original connection ([#57583](https://github.com/okou-ai/okou/issues/57583)) ([5fd885b](https://github.com/okou-ai/okou/commit/5fd885bda1f5554063280aff45c7421d90503a7d))
* **mail:** let users retry gmail draft reads after connection timeouts ([#57507](https://github.com/okou-ai/okou/issues/57507)) ([93de91b](https://github.com/okou-ai/okou/commit/93de91b73a6a11ffb32923dc7c62d2d74969d357))
* **node:** close revoked v3 sessions by member and service ([#57662](https://github.com/okou-ai/okou/issues/57662)) ([316f6da](https://github.com/okou-ai/okou/commit/316f6da1b14313bd44a784540792c43fa250e65d))
* **pi:** classify openrouter safety policy stream refusals ([#57478](https://github.com/okou-ai/okou/issues/57478)) ([36a088a](https://github.com/okou-ai/okou/commit/36a088a24d85397743aa2bd9007ecf36ca7cb1f5))
* share connector account signals per thread and refresh cards from ably ([#57002](https://github.com/okou-ai/okou/issues/57002)) ([e42e180](https://github.com/okou-ai/okou/commit/e42e180879aa772252009d48ecaa603a823d8190))
* use authorized download links for unsupported chat files ([#57015](https://github.com/okou-ai/okou/issues/57015)) ([f8eff6e](https://github.com/okou-ai/okou/commit/f8eff6e1f561cf4af27335f03b7048428cce5515))


### Refactoring

* **android:** extract :core:api-artifacts and isolate :feature:artifacts ([#57572](https://github.com/okou-ai/okou/issues/57572)) ([dda32cf](https://github.com/okou-ai/okou/commit/dda32cf5d5a638efb1813cf1b60298915478ad60))
* **android:** extract :core:api-connectors and isolate :feature:connectors ([#57524](https://github.com/okou-ai/okou/issues/57524)) ([aaf9e04](https://github.com/okou-ai/okou/commit/aaf9e04fd23b3f687389a808e7b455c0d6e3530d))
* **android:** extract :core:api-workflows and isolate :feature:workflows ([#57651](https://github.com/okou-ai/okou/issues/57651)) ([544022d](https://github.com/okou-ai/okou/commit/544022dd634e3cf2415630b5c0b1d11ed0cdca7c))
* **android:** extract :feature:connectors module ([#57191](https://github.com/okou-ai/okou/issues/57191)) ([e880e4d](https://github.com/okou-ai/okou/commit/e880e4d67d5aff601cd41b91a22c511584b039d7))
* **android:** split kotlin-bindings domains and isolate push and remote-devices ([#57452](https://github.com/okou-ai/okou/issues/57452)) ([35e5d7e](https://github.com/okou-ai/okou/commit/35e5d7e6c41be6afde7e10555865ba95b4890031))
* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))
* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))
* remove expired deployment compatibility ([#57684](https://github.com/okou-ai/okou/issues/57684)) ([0951954](https://github.com/okou-ai/okou/commit/09519549657e64c4b7313621e9f2a96aa6dba7fb))
* remove expired image catalog compatibility ([#57203](https://github.com/okou-ai/okou/issues/57203)) ([20f06ba](https://github.com/okou-ai/okou/commit/20f06ba2cfa991f59aacb833f00cf635bbd5bea4))
* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))
* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))
* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))
* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))
* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))


### Reverts

* **campaign:** remove campaign api endpoints and okou campaign cli ([#57367](https://github.com/okou-ai/okou/issues/57367)) ([fa53d5a](https://github.com/okou-ai/okou/commit/fa53d5a6ad15c20865b15497161af5b2d3efd36e))
</details>

<details><summary>app: 0.1330.0</summary>

## [0.1330.0](https://github.com/okou-ai/okou/compare/app-v0.1329.0...app-v0.1330.0) (2026-12-19)


### Features

* add a themed sidebar guide and an owner-only workflow picker api ([#56989](https://github.com/okou-ai/okou/issues/56989)) ([7fd9f3d](https://github.com/okou-ai/okou/commit/7fd9f3d2806fadf0b7591dac42a11644f943d9a5))
* add inline chat options preview and selection card ([#57568](https://github.com/okou-ai/okou/issues/57568)) ([2a15166](https://github.com/okou-ai/okou/commit/2a15166c0436f3e05a41d98d9b9ccb8c4a3cc3a9))
* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))
* allow multiple projects to use the same local folder ([#57656](https://github.com/okou-ai/okou/issues/57656)) ([a3943b1](https://github.com/okou-ai/okou/commit/a3943b12d5158f24b6450be83156fb3c91753fdd))
* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))
* **api:** extend the team reverification window to 60 minutes ([#57374](https://github.com/okou-ai/okou/issues/57374)) ([eebcc4b](https://github.com/okou-ai/okou/commit/eebcc4b7b5b9f09252176f234941d305987675ea))
* **app:** add eight material & finish cube covers and move screen print to poster ([#57474](https://github.com/okou-ai/okou/issues/57474)) ([131796f](https://github.com/okou-ai/okou/commit/131796fa6bcafc4b9a497157390374a4411df7cc))
* **app:** add enterprise sales card to the plan chooser ([#57071](https://github.com/okou-ai/okou/issues/57071)) ([25c17c1](https://github.com/okou-ai/okou/commit/25c17c1071f73e56b9f1e703e0fdd4d109e7c359))
* **app:** add five poster styles to the image picker ([#57323](https://github.com/okou-ai/okou/issues/57323)) ([ab31283](https://github.com/okou-ai/okou/commit/ab31283019fbd5e135d4eeca3228b6d8b5912c84))
* **app:** add five styles to the 3d & technical image category ([#57087](https://github.com/okou-ai/okou/issues/57087)) ([60c9d1c](https://github.com/okou-ai/okou/commit/60c9d1ca830647cec017a1d520b5134608e8a072))
* **app:** add five styles to the product & material image category ([#57380](https://github.com/okou-ai/okou/issues/57380)) ([e36a617](https://github.com/okou-ai/okou/commit/e36a617b09aa9876e89830d2d7fd5d73043fa759))
* **app:** add image category tabs and six poster templates ([#56993](https://github.com/okou-ai/okou/issues/56993)) ([ad21076](https://github.com/okou-ai/okou/commit/ad2107656974fe055343aeeebfc9549e476a4193))
* **app:** add social image templates and a size picker to the composer ([#57567](https://github.com/okou-ai/okou/issues/57567)) ([192f9cf](https://github.com/okou-ai/okou/commit/192f9cf5da19bc845cdec6f18805a24ec3abde5a))
* **app:** add three poster styles to the image picker ([#57034](https://github.com/okou-ai/okou/issues/57034)) ([9055b45](https://github.com/okou-ai/okou/commit/9055b45d82d6f2b86152012a20e8dab860c896cc))
* **app:** align team paywall upsells, plan highlights, and audit button ([#57505](https://github.com/okou-ai/okou/issues/57505)) ([e9f00e5](https://github.com/okou-ai/okou/commit/e9f00e5b05ae2f0335030a6ec6a1b7912b57ff10))
* **app:** autoplay visible website template previews ([#56890](https://github.com/okou-ai/okou/issues/56890)) ([59ebc37](https://github.com/okou-ai/okou/commit/59ebc375b6391aefa7b2a708394b94326f5fdc8e))
* **app:** categorize presentation templates and preview ambient decks in one player ([#57017](https://github.com/okou-ai/okou/issues/57017)) ([4b35fa7](https://github.com/okou-ai/okou/commit/4b35fa72c9c72adc49528830c3388e8189d4ed56))
* **app:** distinguish connected devices from cloud computers and show sharing scope ([#57619](https://github.com/okou-ai/okou/issues/57619)) ([6017c7e](https://github.com/okou-ai/okou/commit/6017c7e7bba21d725a59e710f062299ba49720b6))
* **app:** extend the preview-first template page to all create entry points ([#57636](https://github.com/okou-ai/okou/issues/57636)) ([9cb8417](https://github.com/okou-ai/okou/commit/9cb841775dc6e576d20ba9b25f69141f34f0c65f))
* **app:** move project picker into composer footer and fix search input ([#57235](https://github.com/okou-ai/okou/issues/57235)) ([942b67b](https://github.com/okou-ai/okou/commit/942b67b65d980ae21aea2fa639eb386dab30783f))
* **app:** open presentation templates as a page behind a switch ([#57373](https://github.com/okou-ai/okou/issues/57373)) ([831dfd9](https://github.com/okou-ai/okou/commit/831dfd93a816ed96f970d3eec6db537131db9fd7))
* **app:** open the challenge guide in a responsive dialog ([#57201](https://github.com/okou-ai/okou/issues/57201)) ([de6b0a0](https://github.com/okou-ai/okou/commit/de6b0a072ae0266e4b77f1b51ee4ec8c5c527159))
* **app:** remember last visited chat page on rail tab ([#57454](https://github.com/okou-ai/okou/issues/57454)) ([1dff5f3](https://github.com/okou-ai/okou/commit/1dff5f3ed196e19210fc84f2c3d26856ebdddd59))
* **app:** show current permissions in access history ([#57053](https://github.com/okou-ai/okou/issues/57053)) ([6304619](https://github.com/okou-ai/okou/commit/6304619a9f9f0178806d56d05ea65f94539c6a3a))
* **app:** show inline chat forms one question at a time ([#57509](https://github.com/okou-ai/okou/issues/57509)) ([b2aaa91](https://github.com/okou-ai/okou/commit/b2aaa916efb3d44da92530c6736e3794b5c474c1))
* **app:** show personal cloud usage and device access on the computers page ([#56990](https://github.com/okou-ai/okou/issues/56990)) ([b5aa5bf](https://github.com/okou-ai/okou/commit/b5aa5bf6328db5075db89697372c20be2d509ecf))
* **app:** toggle image generation from the composer model picker ([#56929](https://github.com/okou-ai/okou/issues/56929)) ([e4b5e42](https://github.com/okou-ai/okou/commit/e4b5e4297b02d81111b9bd78875f443e7b6c6a96))
* **chat:** retain the latest run activity per thread ([#57577](https://github.com/okou-ai/okou/issues/57577)) ([35745e9](https://github.com/okou-ai/okou/commit/35745e976b6170cf4837aabd0cccff9f22392109))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* **computer:** simplify agent access menus on web and macos ([#56927](https://github.com/okou-ai/okou/issues/56927)) ([6a245cd](https://github.com/okou-ai/okou/commit/6a245cd2d019440445591c6932bec8c6d8ce39de))
* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* enable mail batch send and bounce status by default for all workspaces ([#57381](https://github.com/okou-ai/okou/issues/57381)) ([5b9da70](https://github.com/okou-ai/okou/commit/5b9da7045b01caf60b1ce80e98c03c10b5dc756c))
* enable workflow recap by default for all workspaces ([#57315](https://github.com/okou-ai/okou/issues/57315)) ([fd59c34](https://github.com/okou-ai/okou/commit/fd59c349f346d6185bdcf46516f8bbe8f4412e0d))
* gate workspace security controls on team entitlements and highlight team on upgrade ([#57160](https://github.com/okou-ai/okou/issues/57160)) ([6a7506a](https://github.com/okou-ai/okou/commit/6a7506a2496792fcd2515de230cc80e2fec1b489))
* graduate composer image controls and align chat activity and pi delegation betas ([#57123](https://github.com/okou-ai/okou/issues/57123)) ([c7cdcf4](https://github.com/okou-ai/okou/commit/c7cdcf46d85acfac3608c264f67c1154b873185d))
* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))
* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))
* limit debug run logging to a member-selected time window ([#57580](https://github.com/okou-ai/okou/issues/57580)) ([84ea110](https://github.com/okou-ai/okou/commit/84ea1103759040c1cca442a609f2c69cd9dbdcc4))
* **lint:** disallow multiple ccstate command calls in a single view handler ([#57637](https://github.com/okou-ai/okou/issues/57637)) ([f34f360](https://github.com/okou-ai/okou/commit/f34f3603f12ba8f199618071283a2101b3aef283))
* **mail:** route reviewed gmail sends through mcp and pause batches for approval ([#57313](https://github.com/okou-ai/okou/issues/57313)) ([761ec66](https://github.com/okou-ai/okou/commit/761ec66ab198bf47ceffd601edb3c4da3c0f5802))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))
* **platform:** add fixed small top-up entry to sidebar upgrade card ([#56991](https://github.com/okou-ai/okou/issues/56991)) ([367c322](https://github.com/okou-ai/okou/commit/367c32257e99a36ecb78be9e60d42a2b246bd764))
* **platform:** hand off unavailable gmail attachments to the chat file picker ([#57329](https://github.com/okou-ai/okou/issues/57329)) ([17d9111](https://github.com/okou-ai/okou/commit/17d9111038393d9d0043fcbb83e5e55369fe9de3))
* **platform:** restore unfinished gmail batch selections after reload ([#57343](https://github.com/okou-ai/okou/issues/57343)) ([0cf54e6](https://github.com/okou-ai/okou/commit/0cf54e68f8800473f1d69bf8cfb01220920ea6b6))
* **platform:** support click-to-reveal beats in presentation template preview ([#57341](https://github.com/okou-ai/okou/issues/57341)) ([e1c961f](https://github.com/okou-ai/okou/commit/e1c961f99c61ffcae5c5d15b56fd4635a3ca2923))
* **presentation:** add 7 cmf material presentation templates ([#57344](https://github.com/okou-ai/okou/issues/57344)) ([a8d5665](https://github.com/okou-ai/okou/commit/a8d56650ed4c2cad41fec5e606757b0f875f8170))
* **presentation:** add chalkboard html presentation template ([#57105](https://github.com/okou-ai/okou/issues/57105)) ([1f28df9](https://github.com/okou-ai/okou/commit/1f28df991715e3781d2ecc105243268f502b6f2d))
* **presentation:** add eight Ambient scenes and three paired styles ([#56968](https://github.com/okou-ai/okou/issues/56968)) ([7750314](https://github.com/okou-ai/okou/commit/7750314de2bd6401fc32e74acab18e62c5a09953))
* **presentation:** refresh precision-minimal, bold-signal, and editorial-luxury preview assets ([#56999](https://github.com/okou-ai/okou/issues/56999)) ([fba4652](https://github.com/okou-ai/okou/commit/fba465251be24d2ae65a63cdbb0b279b245e2e55))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))
* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))
* show a private memory reflection after finishing for you ([#57163](https://github.com/okou-ai/okou/issues/57163)) ([6fd36da](https://github.com/okou-ai/okou/commit/6fd36dac204a37809f3ccb34f0e53b1912b2da2a))
* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))
* show identity checks in audit logs ([#57029](https://github.com/okou-ai/okou/issues/57029)) ([7d88c99](https://github.com/okou-ai/okou/commit/7d88c9976142917c4b11a5bb467baa8710f681fe))
* show live run activity in wide chats behind a beta switch ([#56934](https://github.com/okou-ai/okou/issues/56934)) ([bf48209](https://github.com/okou-ai/okou/commit/bf4820951f07ddc0dd9d228b4fb07dc59e00a1d5))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))
* version pro cloud computer limits by stripe price ([#57246](https://github.com/okou-ai/okou/issues/57246)) ([79e6e07](https://github.com/okou-ai/okou/commit/79e6e07dca566fe0741ced8cb3cf82aae319b760))


### Bug Fixes

* **api:** generate and save live and final chat plans in one request ([#57629](https://github.com/okou-ai/okou/issues/57629)) ([05a8dcf](https://github.com/okou-ai/okou/commit/05a8dcf356c0776422fcdb8d71411450bb2eff77))
* **api:** read computer presence per host instead of in the host list ([#57240](https://github.com/okou-ai/okou/issues/57240)) ([c99f7d9](https://github.com/okou-ai/okou/commit/c99f7d9819843ca5fb8a729f7a05958ededfcf68))
* **app:** accept remote approval links missing the thread id query parameter ([#57128](https://github.com/okou-ai/okou/issues/57128)) ([d0070ef](https://github.com/okou-ai/okou/commit/d0070efb422df0ceb91bd1f60ed16e67e77cf371))
* **app:** avoid double dimming when verifying over an open dialog ([#57304](https://github.com/okou-ai/okou/issues/57304)) ([a04f470](https://github.com/okou-ai/okou/commit/a04f470b8073f93c9fb4227f2029baa9ddd29704))
* **app:** defer terminal verification until the terminal opens ([#57693](https://github.com/okou-ai/okou/issues/57693)) ([9f064ca](https://github.com/okou-ai/okou/commit/9f064ca82ecdea4966a72a8ce794e103fdb0d37a))
* **app:** hide slash suggestion menu when no items match ([#57427](https://github.com/okou-ai/okou/issues/57427)) ([59fc34f](https://github.com/okou-ai/okou/commit/59fc34f25119c8e11a84d63a507231c253c88988))
* **app:** hide the run activity panel with a container query ([#57176](https://github.com/okou-ai/okou/issues/57176)) ([72a31d7](https://github.com/okou-ai/okou/commit/72a31d70d692282cfc99dc79945ae8d1f92421ae))
* **app:** improve ambient hover contrast and keep the first slide visible ([#57100](https://github.com/okou-ai/okou/issues/57100)) ([ae7c10f](https://github.com/okou-ai/okou/commit/ae7c10f34fd647385f67747def676b4e8a057998))
* **app:** keep for you cards visible during feed refreshes ([#57010](https://github.com/okou-ai/okou/issues/57010)) ([904aa80](https://github.com/okou-ai/okou/commit/904aa80d2c5109c56eb563ec9e893dd58c92951c))
* **app:** keep one pending question in the chat status tail and show answers in user replies ([#57620](https://github.com/okou-ai/okou/issues/57620)) ([b95d82f](https://github.com/okou-ai/okou/commit/b95d82fecae732f16acf84a29e5956a6ec3c8979))
* **app:** keep remote approval details on single lines and show full text on hover ([#57026](https://github.com/okou-ai/okou/issues/57026)) ([f3ed99c](https://github.com/okou-ai/okou/commit/f3ed99cc8e92a03f070a864f49d212be70dd4523))
* **app:** keep Teams status on return and unify Works channel skeletons ([#57091](https://github.com/okou-ai/okou/issues/57091)) ([855f88f](https://github.com/okou-ai/okou/commit/855f88f4a72eb030eacf1420b1ebcf4b274ba849))
* **app:** keep thinking summaries independent of the activity panel ([#57115](https://github.com/okou-ai/okou/issues/57115)) ([14820f0](https://github.com/okou-ai/okou/commit/14820f0ee424b3305e763e085fd05d29a570cf2c))
* apply org overdrafts directly to the grant that pays them off ([#57156](https://github.com/okou-ai/okou/issues/57156)) ([3f9ed3c](https://github.com/okou-ai/okou/commit/3f9ed3c5f07a32a0edf2490e14385b2561cce039))
* **app:** make remote approval cards status-only ([#57254](https://github.com/okou-ai/okou/issues/57254)) ([f734ba1](https://github.com/okou-ai/okou/commit/f734ba15689847fdc2db247b90dd95d15314de68))
* **app:** match cmd+shift+o to the okou rail ([#57618](https://github.com/okou-ai/okou/issues/57618)) ([b03c876](https://github.com/okou-ai/okou/commit/b03c87695c218e0ead89a229f080c50d65bc08af))
* **app:** name the okou account in the password reverification step ([#57245](https://github.com/okou-ai/okou/issues/57245)) ([958eed3](https://github.com/okou-ai/okou/commit/958eed3df466c475e5ab03a362d9380d7d3237b1)) [#57232](https://github.com/okou-ai/okou/issues/57232)
* **app:** open the cloud computer add-on form directly in a dialog ([#57060](https://github.com/okou-ai/okou/issues/57060)) ([237ea83](https://github.com/okou-ai/okou/commit/237ea8369382f4a4f03daa1105a73cfe49b9da5f))
* **app:** reconnect thread agent activity on visible chat updates ([#57663](https://github.com/okou-ai/okou/issues/57663)) ([4cd291b](https://github.com/okou-ai/okou/commit/4cd291b5320f9d7805df80b58c1b68e4239da38c))
* **app:** recover browser selection when a new tab becomes unavailable ([#56992](https://github.com/okou-ai/okou/issues/56992)) ([0829589](https://github.com/okou-ai/okou/commit/0829589abc60c68ec571502a87f2aa2ed129bddf))
* **app:** remove artifacts from the run activity panel ([#57632](https://github.com/okou-ai/okou/issues/57632)) ([9c081b2](https://github.com/okou-ai/okou/commit/9c081b2f49579f39d6681341eaa3e645550f0cd4))
* **app:** remove chat connector menus when computers is enabled ([#57574](https://github.com/okou-ai/okou/issues/57574)) ([af91ae1](https://github.com/okou-ai/okou/commit/af91ae17a6a9aa6e225ed2fdc83608df24d3108e))
* **app:** remove counts from presentation template tabs ([#57127](https://github.com/okou-ai/okou/issues/57127)) ([6351f59](https://github.com/okou-ai/okou/commit/6351f594721b3bf6e224fd27c8c2043533fa321e))
* **app:** remove the workspace usage row from cloud computers ([#57111](https://github.com/okou-ai/okou/issues/57111)) ([a306087](https://github.com/okou-ai/okou/commit/a306087d5e1d31fed62f2acdc0a4208b974e1d81))
* **app:** rename newTemplate switch and fix HTML preview themes and inline images ([#56917](https://github.com/okou-ai/okou/issues/56917)) ([a164229](https://github.com/okou-ai/okou/commit/a1642296467f9a139fd0b824d727a38cc6c3fa1a))
* **app:** render chat markdown image and video previews as blocks ([#57502](https://github.com/okou-ai/okou/issues/57502)) ([f1580a3](https://github.com/okou-ai/okou/commit/f1580a3be872e30948478725f4dab19c42602d47))
* **app:** retain wallet updates during pending authorization reads ([#57007](https://github.com/okou-ai/okou/issues/57007)) ([8a12568](https://github.com/okou-ai/okou/commit/8a12568ec6ce76eb479ecdfa66044516d22d7fd3))
* **app:** reveal custom connector icon removal on hover ([#56862](https://github.com/okou-ai/okou/issues/56862)) ([796db13](https://github.com/okou-ai/okou/commit/796db13977dbe89144cca5850618df49633479de))
* **app:** reveal template preview button only on focus-visible ([#57322](https://github.com/okou-ai/okou/issues/57322)) ([73afded](https://github.com/okou-ai/okou/commit/73afded15255a1e2c5a19c29dea19aa6b23747a3))
* **app:** shorten the computer navigation label across locales ([#57654](https://github.com/okou-ai/okou/issues/57654)) ([3061f04](https://github.com/okou-ai/okou/commit/3061f04b9ea41979c8e3768ecfd78f6b11a65060))
* **app:** show project names beside chat mention suggestions ([#57626](https://github.com/okou-ai/okou/issues/57626)) ([0cbd103](https://github.com/okou-ai/okou/commit/0cbd103440d8fff26f13a9bbf9c34ccda0e6d6d0))
* **app:** show the access history skeleton when filters change ([#56986](https://github.com/okou-ai/okou/issues/56986)) ([9dfa317](https://github.com/okou-ai/okou/commit/9dfa317f271b5ca1200f9058ccda0e2adabe6448))
* **app:** show the temporary model beside the project picker ([#56912](https://github.com/okou-ai/okou/issues/56912)) ([1ac18ef](https://github.com/okou-ai/okou/commit/1ac18efac02f926a159908d947764cd77970891e))
* **app:** simplify remote device approval cards ([#57150](https://github.com/okou-ai/okou/issues/57150)) ([dc7d1c3](https://github.com/okou-ai/okou/commit/dc7d1c34fdc5b7605a107823c85002af73f920ad))
* **app:** simplify run activity section headings ([#57657](https://github.com/okou-ai/okou/issues/57657)) ([dc7e20a](https://github.com/okou-ai/okou/commit/dc7e20abc36f00ebd508c2522518fe523bd271d4))
* **app:** skip unchanged batch review status renders and drop large batch tests ([#57497](https://github.com/okou-ai/okou/issues/57497)) ([61d023a](https://github.com/okou-ai/okou/commit/61d023a5722037efa9569e2bdff9a5406d53578c))
* **app:** stop full-page flash when opening presentation templates ([#57503](https://github.com/okou-ai/okou/issues/57503)) ([04ef963](https://github.com/okou-ai/okou/commit/04ef96334462f583fadf182efaf4ee4493bb2514))
* **app:** use the same activity panel for current and previous runs ([#57655](https://github.com/okou-ai/okou/issues/57655)) ([42ebf81](https://github.com/okou-ai/okou/commit/42ebf8182e890822a68da6595a9d5cb0a442d6fe))
* **app:** wait for loaded presentation preview frames before repainting themes ([#57519](https://github.com/okou-ai/okou/issues/57519)) ([b03d550](https://github.com/okou-ai/okou/commit/b03d5508a287127a8de758b3df9d9ee016a72c10))
* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))
* classify browser attachment upload failures in sentry ([#57239](https://github.com/okou-ai/okou/issues/57239)) ([b24d35b](https://github.com/okou-ai/okou/commit/b24d35b7e0c84ab783a94c40a6ae6ece9eff682b))
* **connectors:** fix custom connector manual oauth follow-up issues ([#57573](https://github.com/okou-ai/okou/issues/57573)) ([4b782c3](https://github.com/okou-ai/okou/commit/4b782c311e8b1d6f822c06b84e47706c48a2c95b))
* **connectors:** fix custom http mcp static oauth, public pkce clients, and runtime refresh ([#57489](https://github.com/okou-ai/okou/issues/57489)) ([a2e2a54](https://github.com/okou-ai/okou/commit/a2e2a544fe285ed57d984db3434249548a198178))
* **connectors:** preserve manual secret spaces and expand web manual auth config ([#57488](https://github.com/okou-ai/okou/issues/57488)) ([2df8118](https://github.com/okou-ai/okou/commit/2df8118062f763ae48dfd3526f04768fc550243b))
* **connectors:** resume catalog sync with a single v5 reader ([#57389](https://github.com/okou-ai/okou/issues/57389)) ([1d10f8a](https://github.com/okou-ai/okou/commit/1d10f8a9ddf07deb69c465e5bcc23f53bd98f713))
* help users continue an interrupted chat ([#57490](https://github.com/okou-ai/okou/issues/57490)) ([5b8d9e8](https://github.com/okou-ai/okou/commit/5b8d9e8258c109e14ea6906d7902521af6d44bf0))
* honor posthog choice shuffling per user in billing surveys ([#56981](https://github.com/okou-ai/okou/issues/56981)) ([70f3ea6](https://github.com/okou-ai/okou/commit/70f3ea663da34b8dd41d239b17a02dfcbdbeec72))
* **mail:** bind gmail mcp draft reviews to the original connection ([#57583](https://github.com/okou-ai/okou/issues/57583)) ([5fd885b](https://github.com/okou-ai/okou/commit/5fd885bda1f5554063280aff45c7421d90503a7d))
* **mail:** let users retry gmail draft reads after connection timeouts ([#57507](https://github.com/okou-ai/okou/issues/57507)) ([93de91b](https://github.com/okou-ai/okou/commit/93de91b73a6a11ffb32923dc7c62d2d74969d357))
* **node:** replace custom tunnel, ticket and file handling with standard libraries ([#57666](https://github.com/okou-ai/okou/issues/57666)) ([da650bf](https://github.com/okou-ai/okou/commit/da650bf2c0e4063b28573fcdf0794544a29ece7c))
* **platform:** enforce themed primary buttons ([#57508](https://github.com/okou-ai/okou/issues/57508)) ([ba01052](https://github.com/okou-ai/okou/commit/ba01052adc17def735998d2183c73856dd504b74))
* **platform:** enforce unified html allowlist in markdown pipeline ([#57372](https://github.com/okou-ai/okou/issues/57372)) ([6a33a41](https://github.com/okou-ai/okou/commit/6a33a4136cff16add66ef24a94d4adfc79991225))
* **platform:** keep one live session output preview per thread ([#57536](https://github.com/okou-ai/okou/issues/57536)) ([f46273c](https://github.com/okou-ai/okou/commit/f46273c51c93dedac79a98790c3a165bed4f7a63))
* **platform:** remove hardcoded pricing fallbacks in plan chooser ([#57504](https://github.com/okou-ai/okou/issues/57504)) ([1014a32](https://github.com/okou-ai/okou/commit/1014a32c7d820e9fefb189e40e8cf746720a1b89))
* **platform:** restrict embedded content, controls and urls in markdown ([#57345](https://github.com/okou-ai/okou/issues/57345)) ([b8615d1](https://github.com/okou-ai/okou/commit/b8615d132b234d4fb2c366763abeed0de842d59d))
* **platform:** treat dismissed clerk reverification as a cancelled outcome ([#57261](https://github.com/okou-ai/okou/issues/57261)) ([a7f6f53](https://github.com/okou-ai/okou/commit/a7f6f53786d2ebe53e04fe05ae560bb902bda274)) [#57218](https://github.com/okou-ai/okou/issues/57218)
* **platform:** use a white outlined new chat button on computers ([#57234](https://github.com/okou-ai/okou/issues/57234)) ([3693e9f](https://github.com/okou-ai/okou/commit/3693e9f05a0136e76e4d5ccdba0e273698a497e7))
* **platform:** use antigravity logo for antigravity provider icon ([#57328](https://github.com/okou-ai/okou/issues/57328)) ([a3bcbfc](https://github.com/okou-ai/okou/commit/a3bcbfca75d87792b5a27395996c6ea4fb28c788))
* **platform:** verify identity before opening connector authorization window ([#57257](https://github.com/okou-ai/okou/issues/57257)) ([d38ffba](https://github.com/okou-ai/okou/commit/d38ffba9c728be5f56b3dd572b751eb2cda9701b))
* **remote-desktop:** show live iroh rtt and relay details for tunnel v3 ([#57590](https://github.com/okou-ai/okou/issues/57590)) ([5687e6e](https://github.com/okou-ai/okou/commit/5687e6e09aee691a59209c6d8702a5403a5d5ac4))
* share connector account signals per thread and refresh cards from ably ([#57002](https://github.com/okou-ai/okou/issues/57002)) ([e42e180](https://github.com/okou-ai/okou/commit/e42e180879aa772252009d48ecaa603a823d8190))
* show connectors and computers visited during the active run ([#57067](https://github.com/okou-ai/okou/issues/57067)) ([7eac140](https://github.com/okou-ai/okou/commit/7eac140a41668d062f38a16e1d02e2a90fb81971))
* show invalid custom connector prefixes inline ([#57496](https://github.com/okou-ai/okou/issues/57496)) ([2e1e691](https://github.com/okou-ai/okou/commit/2e1e6915f4de669fb1f7f525e1135a624c1609c5))
* skip archived projects when moving sidebar projects ([#56904](https://github.com/okou-ai/okou/issues/56904)) ([2ca0bf0](https://github.com/okou-ai/okou/commit/2ca0bf0fe1410edb8ebca91315bf51debf9627aa))
* unify dark-mode handling for connector and static brand icons ([#57237](https://github.com/okou-ai/okou/issues/57237)) ([f241773](https://github.com/okou-ai/okou/commit/f241773dca36486ac4d28bc23d72a9cba2f860c0))
* use ably only to notify clients of draft changes ([#57686](https://github.com/okou-ai/okou/issues/57686)) ([fffa65d](https://github.com/okou-ai/okou/commit/fffa65df4afd026322d0d0e99be9526d79b2bdb5))
* use authorized download links for unsupported chat files ([#57015](https://github.com/okou-ai/okou/issues/57015)) ([f8eff6e](https://github.com/okou-ai/okou/commit/f8eff6e1f561cf4af27335f03b7048428cce5515))


### Refactoring

* **app:** cancel superseded presentation preview timers ([#57294](https://github.com/okou-ai/okou/issues/57294)) ([77b3c21](https://github.com/okou-ai/okou/commit/77b3c2129b04551857d217205e1dede946112f13))
* **app:** let base ui restore focus after popups close ([#57630](https://github.com/okou-ai/okou/issues/57630)) ([377b857](https://github.com/okou-ai/okou/commit/377b857a87b8231f1fe24dfeccc078f431fd8622))
* **app:** migrate mail frontend to async computed and loadable state ([#57457](https://github.com/okou-ai/okou/issues/57457)) ([243547a](https://github.com/okou-ai/okou/commit/243547aea42d1a75c7804a03bad6a4b4c9a43434))
* **app:** own elicitation choices and advancement in commands ([#57599](https://github.com/okou-ai/okou/issues/57599)) ([cfad9b5](https://github.com/okou-ai/okou/commit/cfad9b570eb436c898601773ba2a588d6703a7e9))
* **app:** own public oauth client invariants in the form command ([#57602](https://github.com/okou-ai/okou/issues/57602)) ([8294988](https://github.com/okou-ai/okou/commit/8294988912a6ecc9019ec7bf89f6364d9e804563))
* **app:** own template selection and draft saving in commands ([#57607](https://github.com/okou-ai/okou/issues/57607)) ([663e363](https://github.com/okou-ai/okou/commit/663e3633c8f460bdb1dafcb92a3cf481b44dd1ac))
* **app:** own workflow private confirmation in one command ([#57606](https://github.com/okou-ai/okou/issues/57606)) ([e3e549d](https://github.com/okou-ai/okou/commit/e3e549da40aa1682801406429f7ef0dd659ee420))
* **app:** reconcile run activity during thread row sync ([#57013](https://github.com/okou-ai/okou/issues/57013)) ([d662ff9](https://github.com/okou-ai/okou/commit/d662ff9557453b9a8defa6cccf62a555934c7cf5))
* **app:** retire the composer tray categories feature switch ([#56643](https://github.com/okou-ai/okou/issues/56643)) ([b6d5015](https://github.com/okou-ai/okou/commit/b6d501579e57387f2db98c50869e503fdf2a2270))
* **app:** use events for gmail approvals and stream batch reviews ([#57585](https://github.com/okou-ai/okou/issues/57585)) ([0420cc2](https://github.com/okou-ai/okou/commit/0420cc24a2ba152b1996dea7a2b1fe49f52f0b57))
* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))
* **platform:** share one computer identity row across computer lists ([#57177](https://github.com/okou-ai/okou/issues/57177)) ([2890a0b](https://github.com/okou-ai/okou/commit/2890a0ba27c9aa6fc2a0710b76968827933c0cb4))
* remove auditEvents feature switch ([#56987](https://github.com/okou-ai/okou/issues/56987)) ([d522ad0](https://github.com/okou-ai/okou/commit/d522ad0d9969084d99a23eddd1c66788b94cd789))
* remove chat response feedback feature switch ([#57028](https://github.com/okou-ai/okou/issues/57028)) ([7619b7b](https://github.com/okou-ai/okou/commit/7619b7b7e5e3b318cd1f36c6c57642c84f82a775))
* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))
* remove expired image catalog compatibility ([#57203](https://github.com/okou-ai/okou/issues/57203)) ([20f06ba](https://github.com/okou-ai/okou/commit/20f06ba2cfa991f59aacb833f00cf635bbd5bea4))
* remove legacy local development entry points ([#57126](https://github.com/okou-ai/okou/issues/57126)) ([555e71d](https://github.com/okou-ai/okou/commit/555e71dee598801802e72f57b74953a84e41f9cd))
* remove newTemplate feature switch ([#57515](https://github.com/okou-ai/okou/issues/57515)) ([e5c4bd9](https://github.com/okou-ai/okou/commit/e5c4bd98e0b161f7a26dfd04faa94ec9105056c8))
* remove presentationDeliveryActions feature switch ([#57027](https://github.com/okou-ai/okou/issues/57027)) ([92b5b91](https://github.com/okou-ai/okou/commit/92b5b91bf055d1c6044ec39d68134bb1aa92a1e3))
* remove whatsapp integration feature switch ([#56903](https://github.com/okou-ai/okou/issues/56903)) ([c4abd57](https://github.com/okou-ai/okou/commit/c4abd5704e48d605308a57971388ade18314bab4))
* remove workflow recap feature switch ([#57514](https://github.com/okou-ai/okou/issues/57514)) ([0640887](https://github.com/okou-ai/okou/commit/06408875b8da467d19a51ed3fcf4d8eb66469a0f))
* retire computer access limit and remote computer update feature switches ([#57579](https://github.com/okou-ai/okou/issues/57579)) ([35443ed](https://github.com/okou-ai/okou/commit/35443edb4a1b57e874ba653f22c1962652939646))
* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))
* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))


### Performance Improvements

* **app:** coalesce streaming chat presentation updates ([#56980](https://github.com/okou-ai/okou/issues/56980)) ([39a8b2d](https://github.com/okou-ai/okou/commit/39a8b2d42ddd4b2ae4bc80380914a26fd2f968b9))
* **app:** defer syntax highlighting for open code fences in chat ([#56971](https://github.com/okou-ai/okou/issues/56971)) ([86ec59c](https://github.com/okou-ai/okou/commit/86ec59c8725be3d1040597912fb4f5457bf739a3))
* **app:** skip unchanged chat list renders during streaming ([#56969](https://github.com/okou-ai/okou/issues/56969)) ([53bec4c](https://github.com/okou-ai/okou/commit/53bec4caefd9eb9538d5104c239099f7a59453ff))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
    * @okouai/ui bumped to 1.33.0
</details>

<details><summary>app-worker: 1.18.0</summary>

## [1.18.0](https://github.com/okou-ai/okou/compare/app-worker-v1.17.2...app-worker-v1.18.0) (2026-12-19)


### Features

* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))
* **android,app-worker:** enable credential asset links and clerk passkey reverification ([#57484](https://github.com/okou-ai/okou/issues/57484)) ([a866021](https://github.com/okou-ai/okou/commit/a866021f23800c1307513bcf9a6f0dd9f95b02f0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
</details>

<details><summary>cli: 11.46.0</summary>

## [11.46.0](https://github.com/okou-ai/okou/compare/cli-v11.45.1...cli-v11.46.0) (2026-12-19)


### Features

* add inline chat options preview and selection card ([#57568](https://github.com/okou-ai/okou/issues/57568)) ([2a15166](https://github.com/okou-ai/okou/commit/2a15166c0436f3e05a41d98d9b9ccb8c4a3cc3a9))
* **api:** restrict workspace agent credentials and background reads ([#57326](https://github.com/okou-ai/okou/issues/57326)) ([c84df7b](https://github.com/okou-ai/okou/commit/c84df7b2e888d48e1c677a717a22d321fbd07157))
* **app:** add eight material & finish cube covers and move screen print to poster ([#57474](https://github.com/okou-ai/okou/issues/57474)) ([131796f](https://github.com/okou-ai/okou/commit/131796fa6bcafc4b9a497157390374a4411df7cc))
* **app:** add five poster styles to the image picker ([#57323](https://github.com/okou-ai/okou/issues/57323)) ([ab31283](https://github.com/okou-ai/okou/commit/ab31283019fbd5e135d4eeca3228b6d8b5912c84))
* **app:** add five styles to the 3d & technical image category ([#57087](https://github.com/okou-ai/okou/issues/57087)) ([60c9d1c](https://github.com/okou-ai/okou/commit/60c9d1ca830647cec017a1d520b5134608e8a072))
* **app:** add five styles to the product & material image category ([#57380](https://github.com/okou-ai/okou/issues/57380)) ([e36a617](https://github.com/okou-ai/okou/commit/e36a617b09aa9876e89830d2d7fd5d73043fa759))
* **app:** add image category tabs and six poster templates ([#56993](https://github.com/okou-ai/okou/issues/56993)) ([ad21076](https://github.com/okou-ai/okou/commit/ad2107656974fe055343aeeebfc9549e476a4193))
* **app:** add three poster styles to the image picker ([#57034](https://github.com/okou-ai/okou/issues/57034)) ([9055b45](https://github.com/okou-ai/okou/commit/9055b45d82d6f2b86152012a20e8dab860c896cc))
* **campaign:** add campaign api endpoints and okou campaign cli ([#57310](https://github.com/okou-ai/okou/issues/57310)) ([2603e5e](https://github.com/okou-ai/okou/commit/2603e5e073534d1da823179e844ef916a3cdab08))
* **chat:** retain the latest run activity per thread ([#57577](https://github.com/okou-ai/okou/issues/57577)) ([35745e9](https://github.com/okou-ai/okou/commit/35745e976b6170cf4837aabd0cccff9f22392109))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))
* load connector skills on demand for beta runs ([#57622](https://github.com/okou-ai/okou/issues/57622)) ([c99e05f](https://github.com/okou-ai/okou/commit/c99e05fcfe7c761e8ae2d14f868a46a8621cbe28))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))
* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))
* show live run activity in wide chats behind a beta switch ([#56934](https://github.com/okou-ai/okou/issues/56934)) ([bf48209](https://github.com/okou-ai/okou/commit/bf4820951f07ddc0dd9d228b4fb07dc59e00a1d5))
* support inline chat forms and Codex async questions ([#57375](https://github.com/okou-ai/okou/issues/57375)) ([446062e](https://github.com/okou-ai/okou/commit/446062e5fd806d69d3f023373cf49eb481b25ef2))


### Bug Fixes

* **api:** enforce the r2 single-request size limit on direct uploads ([#57413](https://github.com/okou-ai/okou/issues/57413)) ([dbaac48](https://github.com/okou-ai/okou/commit/dbaac48f5cf1b84f15711de3791daed78f68715e))
* **api:** generate and save live and final chat plans in one request ([#57629](https://github.com/okou-ai/okou/issues/57629)) ([05a8dcf](https://github.com/okou-ai/okou/commit/05a8dcf356c0776422fcdb8d71411450bb2eff77))
* **api:** prevent generic gmail draft edits from dropping attachments ([#57338](https://github.com/okou-ai/okou/issues/57338)) ([1eb0f44](https://github.com/okou-ai/okou/commit/1eb0f44d8ec133045c071169c6a4e662e2c55546))
* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))
* clarify connector permission approval guidance in prompt and cli ([#57337](https://github.com/okou-ai/okou/issues/57337)) ([7075909](https://github.com/okou-ai/okou/commit/7075909598b36d56be9755ad5c005712f3f11f9c))
* **cli:** guide agents to native input before browser takeover ([#57591](https://github.com/okou-ai/okou/issues/57591)) ([9557feb](https://github.com/okou-ai/okou/commit/9557feb6796ab5c499235fd3b11d26e2312d553b))
* **cli:** unify verbatim link instructions across commands ([#57487](https://github.com/okou-ai/okou/issues/57487)) ([e898cf1](https://github.com/okou-ai/okou/commit/e898cf1f49fc83b736619cdd8e168e9d93cd47f2))
* **connectors:** fix custom connector manual oauth follow-up issues ([#57573](https://github.com/okou-ai/okou/issues/57573)) ([4b782c3](https://github.com/okou-ai/okou/commit/4b782c311e8b1d6f822c06b84e47706c48a2c95b))
* **connectors:** fix custom http mcp static oauth, public pkce clients, and runtime refresh ([#57489](https://github.com/okou-ai/okou/issues/57489)) ([a2e2a54](https://github.com/okou-ai/okou/commit/a2e2a544fe285ed57d984db3434249548a198178))
* **connectors:** handle mcp confirmation size limits and option-like tool names ([#57307](https://github.com/okou-ai/okou/issues/57307)) ([dbddadf](https://github.com/okou-ai/okou/commit/dbddadf8559022991792aeac87e40024d8c7ec2f))
* **connectors:** resume catalog sync with a single v5 reader ([#57389](https://github.com/okou-ai/okou/issues/57389)) ([1d10f8a](https://github.com/okou-ai/okou/commit/1d10f8a9ddf07deb69c465e5bcc23f53bd98f713))
* **mail:** bind gmail mcp draft reviews to the original connection ([#57583](https://github.com/okou-ai/okou/issues/57583)) ([5fd885b](https://github.com/okou-ai/okou/commit/5fd885bda1f5554063280aff45c7421d90503a7d))
* **node:** replace custom tunnel, ticket and file handling with standard libraries ([#57666](https://github.com/okou-ai/okou/issues/57666)) ([da650bf](https://github.com/okou-ai/okou/commit/da650bf2c0e4063b28573fcdf0794544a29ece7c))
* **runner:** validate mcp endpoints against the trusted request authority ([#57571](https://github.com/okou-ai/okou/issues/57571)) ([a2b92f0](https://github.com/okou-ai/okou/commit/a2b92f0a8de36b096cc0b983f27cf61f22d43866))
* show connectors and computers visited during the active run ([#57067](https://github.com/okou-ai/okou/issues/57067)) ([7eac140](https://github.com/okou-ai/okou/commit/7eac140a41668d062f38a16e1d02e2a90fb81971))


### Refactoring

* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))
* remove abandoned pi delegation feature switch and control stream ([#57576](https://github.com/okou-ai/okou/issues/57576)) ([2613fc1](https://github.com/okou-ai/okou/commit/2613fc1275a5ade276bcc127565ae8a96e801589))
* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))
* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))
* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))
* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))
* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))


### Reverts

* **campaign:** remove campaign api endpoints and okou campaign cli ([#57367](https://github.com/okou-ai/okou/issues/57367)) ([fa53d5a](https://github.com/okou-ai/okou/commit/fa53d5a6ad15c20865b15497161af5b2d3efd36e))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
    * @okouai/pi-agent-runtime bumped to 1.60.0
</details>

<details><summary>core: 8.1003.0</summary>

## [8.1003.0](https://github.com/okou-ai/okou/compare/core-v8.1002.0...core-v8.1003.0) (2026-12-19)


### Features

* **app:** add eight material & finish cube covers and move screen print to poster ([#57474](https://github.com/okou-ai/okou/issues/57474)) ([131796f](https://github.com/okou-ai/okou/commit/131796fa6bcafc4b9a497157390374a4411df7cc))
* **app:** add enterprise sales card to the plan chooser ([#57071](https://github.com/okou-ai/okou/issues/57071)) ([25c17c1](https://github.com/okou-ai/okou/commit/25c17c1071f73e56b9f1e703e0fdd4d109e7c359))
* **app:** add five poster styles to the image picker ([#57323](https://github.com/okou-ai/okou/issues/57323)) ([ab31283](https://github.com/okou-ai/okou/commit/ab31283019fbd5e135d4eeca3228b6d8b5912c84))
* **app:** add five styles to the 3d & technical image category ([#57087](https://github.com/okou-ai/okou/issues/57087)) ([60c9d1c](https://github.com/okou-ai/okou/commit/60c9d1ca830647cec017a1d520b5134608e8a072))
* **app:** add five styles to the product & material image category ([#57380](https://github.com/okou-ai/okou/issues/57380)) ([e36a617](https://github.com/okou-ai/okou/commit/e36a617b09aa9876e89830d2d7fd5d73043fa759))
* **app:** add image category tabs and six poster templates ([#56993](https://github.com/okou-ai/okou/issues/56993)) ([ad21076](https://github.com/okou-ai/okou/commit/ad2107656974fe055343aeeebfc9549e476a4193))
* **app:** add social image templates and a size picker to the composer ([#57567](https://github.com/okou-ai/okou/issues/57567)) ([192f9cf](https://github.com/okou-ai/okou/commit/192f9cf5da19bc845cdec6f18805a24ec3abde5a))
* **app:** add three poster styles to the image picker ([#57034](https://github.com/okou-ai/okou/issues/57034)) ([9055b45](https://github.com/okou-ai/okou/commit/9055b45d82d6f2b86152012a20e8dab860c896cc))
* **app:** autoplay visible website template previews ([#56890](https://github.com/okou-ai/okou/issues/56890)) ([59ebc37](https://github.com/okou-ai/okou/commit/59ebc375b6391aefa7b2a708394b94326f5fdc8e))
* **app:** categorize presentation templates and preview ambient decks in one player ([#57017](https://github.com/okou-ai/okou/issues/57017)) ([4b35fa7](https://github.com/okou-ai/okou/commit/4b35fa72c9c72adc49528830c3388e8189d4ed56))
* **app:** extend the preview-first template page to all create entry points ([#57636](https://github.com/okou-ai/okou/issues/57636)) ([9cb8417](https://github.com/okou-ai/okou/commit/9cb841775dc6e576d20ba9b25f69141f34f0c65f))
* **app:** open presentation templates as a page behind a switch ([#57373](https://github.com/okou-ai/okou/issues/57373)) ([831dfd9](https://github.com/okou-ai/okou/commit/831dfd93a816ed96f970d3eec6db537131db9fd7))
* **app:** show current permissions in access history ([#57053](https://github.com/okou-ai/okou/issues/57053)) ([6304619](https://github.com/okou-ai/okou/commit/6304619a9f9f0178806d56d05ea65f94539c6a3a))
* **app:** show inline chat forms one question at a time ([#57509](https://github.com/okou-ai/okou/issues/57509)) ([b2aaa91](https://github.com/okou-ai/okou/commit/b2aaa916efb3d44da92530c6736e3794b5c474c1))
* **app:** toggle image generation from the composer model picker ([#56929](https://github.com/okou-ai/okou/issues/56929)) ([e4b5e42](https://github.com/okou-ai/okou/commit/e4b5e4297b02d81111b9bd78875f443e7b6c6a96))
* **campaign:** add campaign api endpoints and okou campaign cli ([#57310](https://github.com/okou-ai/okou/issues/57310)) ([2603e5e](https://github.com/okou-ai/okou/commit/2603e5e073534d1da823179e844ef916a3cdab08))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* **connectors:** gate managed gmail mcp oauth for staff ([#57500](https://github.com/okou-ai/okou/issues/57500)) ([18883cf](https://github.com/okou-ai/okou/commit/18883cfec48b61630955344b74873ff7eee90823))
* **core:** enable composer image categories for staff ([#57093](https://github.com/okou-ai/okou/issues/57093)) ([839da76](https://github.com/okou-ai/okou/commit/839da76d441735ac0d04ed8eafdd44160cda370c))
* **core:** enable composer website categories for staff workspaces ([#57022](https://github.com/okou-ai/okou/issues/57022)) ([05ffc17](https://github.com/okou-ai/okou/commit/05ffc172fe65c7d33fd60a465663b01a50f424fb))
* **core:** register internal google oauth remediation switch ([#57284](https://github.com/okou-ai/okou/issues/57284)) ([290a196](https://github.com/okou-ai/okou/commit/290a196c325a8b8424208028e549984047cc05d5))
* enable mail batch send and bounce status by default for all workspaces ([#57381](https://github.com/okou-ai/okou/issues/57381)) ([5b9da70](https://github.com/okou-ai/okou/commit/5b9da7045b01caf60b1ce80e98c03c10b5dc756c))
* enable workflow recap by default for all workspaces ([#57315](https://github.com/okou-ai/okou/issues/57315)) ([fd59c34](https://github.com/okou-ai/okou/commit/fd59c349f346d6185bdcf46516f8bbe8f4412e0d))
* graduate composer image controls and align chat activity and pi delegation betas ([#57123](https://github.com/okou-ai/okou/issues/57123)) ([c7cdcf4](https://github.com/okou-ai/okou/commit/c7cdcf46d85acfac3608c264f67c1154b873185d))
* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))
* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))
* limit debug run logging to a member-selected time window ([#57580](https://github.com/okou-ai/okou/issues/57580)) ([84ea110](https://github.com/okou-ai/okou/commit/84ea1103759040c1cca442a609f2c69cd9dbdcc4))
* load connector skills on demand for beta runs ([#57622](https://github.com/okou-ai/okou/issues/57622)) ([c99e05f](https://github.com/okou-ai/okou/commit/c99e05fcfe7c761e8ae2d14f868a46a8621cbe28))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))
* **node-tunnel:** roll out tunnel v3 beta with bounded quic receive windows ([#57535](https://github.com/okou-ai/okou/issues/57535)) ([cd35707](https://github.com/okou-ai/okou/commit/cd357076dacd029443e1ee174c483858b7813463))
* **presentation:** add 7 cmf material presentation templates ([#57344](https://github.com/okou-ai/okou/issues/57344)) ([a8d5665](https://github.com/okou-ai/okou/commit/a8d56650ed4c2cad41fec5e606757b0f875f8170))
* **presentation:** add chalkboard html presentation template ([#57105](https://github.com/okou-ai/okou/issues/57105)) ([1f28df9](https://github.com/okou-ai/okou/commit/1f28df991715e3781d2ecc105243268f502b6f2d))
* **presentation:** add eight Ambient scenes and three paired styles ([#56968](https://github.com/okou-ai/okou/issues/56968)) ([7750314](https://github.com/okou-ai/okou/commit/7750314de2bd6401fc32e74acab18e62c5a09953))
* **presentation:** refresh precision-minimal, bold-signal, and editorial-luxury preview assets ([#56999](https://github.com/okou-ai/okou/issues/56999)) ([fba4652](https://github.com/okou-ai/okou/commit/fba465251be24d2ae65a63cdbb0b279b245e2e55))
* promote realtime drafts to beta ([#57692](https://github.com/okou-ai/okou/issues/57692)) ([fa963c5](https://github.com/okou-ai/okou/commit/fa963c5fa5f8404ed4cb48943e3207703741bf90))
* release computer access limits and move pi delegation to alpha ([#57159](https://github.com/okou-ai/okou/issues/57159)) ([889e11a](https://github.com/okou-ai/okou/commit/889e11a4e39d7875c05cb65af5643e6290c4dd7f))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))
* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))
* show a private memory reflection after finishing for you ([#57163](https://github.com/okou-ai/okou/issues/57163)) ([6fd36da](https://github.com/okou-ai/okou/commit/6fd36dac204a37809f3ccb34f0e53b1912b2da2a))
* show live run activity in wide chats behind a beta switch ([#56934](https://github.com/okou-ai/okou/issues/56934)) ([bf48209](https://github.com/okou-ai/okou/commit/bf4820951f07ddc0dd9d228b4fb07dc59e00a1d5))
* support inline chat forms and Codex async questions ([#57375](https://github.com/okou-ai/okou/issues/57375)) ([446062e](https://github.com/okou-ai/okou/commit/446062e5fd806d69d3f023373cf49eb481b25ef2))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))


### Bug Fixes

* **api:** enforce the r2 single-request size limit on direct uploads ([#57413](https://github.com/okou-ai/okou/issues/57413)) ([dbaac48](https://github.com/okou-ai/okou/commit/dbaac48f5cf1b84f15711de3791daed78f68715e))
* **api:** preserve nested error causes and claude dual-failure context in logs ([#57477](https://github.com/okou-ai/okou/issues/57477)) ([384518c](https://github.com/okou-ai/okou/commit/384518c10f2c7492cbb199e837bfe9b81947e6c8))
* **app:** rename newTemplate switch and fix HTML preview themes and inline images ([#56917](https://github.com/okou-ai/okou/issues/56917)) ([a164229](https://github.com/okou-ai/okou/commit/a1642296467f9a139fd0b824d727a38cc6c3fa1a))
* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))
* **node:** replace custom tunnel, ticket and file handling with standard libraries ([#57666](https://github.com/okou-ai/okou/issues/57666)) ([da650bf](https://github.com/okou-ai/okou/commit/da650bf2c0e4063b28573fcdf0794544a29ece7c))
* **remote-desktop:** show live iroh rtt and relay details for tunnel v3 ([#57590](https://github.com/okou-ai/okou/issues/57590)) ([5687e6e](https://github.com/okou-ai/okou/commit/5687e6e09aee691a59209c6d8702a5403a5d5ac4))


### Refactoring

* **app:** retire the composer tray categories feature switch ([#56643](https://github.com/okou-ai/okou/issues/56643)) ([b6d5015](https://github.com/okou-ai/okou/commit/b6d501579e57387f2db98c50869e503fdf2a2270))
* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))
* **okou-node,desktop:** remove redundant switches and legacy compatibility ([#57458](https://github.com/okou-ai/okou/issues/57458)) ([648dd2b](https://github.com/okou-ai/okou/commit/648dd2b8e4822810db3f2a76b5f58e0b9a9a7140))
* remove abandoned pi delegation feature switch and control stream ([#57576](https://github.com/okou-ai/okou/issues/57576)) ([2613fc1](https://github.com/okou-ai/okou/commit/2613fc1275a5ade276bcc127565ae8a96e801589))
* remove auditEvents feature switch ([#56987](https://github.com/okou-ai/okou/issues/56987)) ([d522ad0](https://github.com/okou-ai/okou/commit/d522ad0d9969084d99a23eddd1c66788b94cd789))
* remove chat response feedback feature switch ([#57028](https://github.com/okou-ai/okou/issues/57028)) ([7619b7b](https://github.com/okou-ai/okou/commit/7619b7b7e5e3b318cd1f36c6c57642c84f82a775))
* remove newTemplate feature switch ([#57515](https://github.com/okou-ai/okou/issues/57515)) ([e5c4bd9](https://github.com/okou-ai/okou/commit/e5c4bd98e0b161f7a26dfd04faa94ec9105056c8))
* remove presentationDeliveryActions feature switch ([#57027](https://github.com/okou-ai/okou/issues/57027)) ([92b5b91](https://github.com/okou-ai/okou/commit/92b5b91bf055d1c6044ec39d68134bb1aa92a1e3))
* remove whatsapp integration feature switch ([#56903](https://github.com/okou-ai/okou/issues/56903)) ([c4abd57](https://github.com/okou-ai/okou/commit/c4abd5704e48d605308a57971388ade18314bab4))
* remove workflow recap feature switch ([#57514](https://github.com/okou-ai/okou/issues/57514)) ([0640887](https://github.com/okou-ai/okou/commit/06408875b8da467d19a51ed3fcf4d8eb66469a0f))
* retire computer access limit and remote computer update feature switches ([#57579](https://github.com/okou-ai/okou/issues/57579)) ([35443ed](https://github.com/okou-ai/okou/commit/35443edb4a1b57e874ba653f22c1962652939646))
* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))
* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))
* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))
* **subscription-usage:** remove sandbox subscription usage feature switch ([#57140](https://github.com/okou-ai/okou/issues/57140)) ([99b1f69](https://github.com/okou-ai/okou/commit/99b1f694b8f9870ead3bdf99942c4b9290fdaf62))


### Reverts

* **campaign:** remove campaign api endpoints and okou campaign cli ([#57367](https://github.com/okou-ai/okou/issues/57367)) ([fa53d5a](https://github.com/okou-ai/okou/commit/fa53d5a6ad15c20865b15497161af5b2d3efd36e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
</details>

<details><summary>db: 3.42.0</summary>

## [3.42.0](https://github.com/okou-ai/okou/compare/db-v3.41.1...db-v3.42.0) (2026-12-19)


### Features

* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))
* allow multiple projects to use the same local folder ([#57656](https://github.com/okou-ai/okou/issues/57656)) ([a3943b1](https://github.com/okou-ai/okou/commit/a3943b12d5158f24b6450be83156fb3c91753fdd))
* **api,db,guest-agent:** gate session reuse by framework-connection hash and reset session dirs ([#57423](https://github.com/okou-ai/okou/issues/57423)) ([104e020](https://github.com/okou-ai/okou/commit/104e020d9c71b24013bd201398b14912cb2a9e95))
* **api,db:** add cn2 relay entitlement, okr1 scopes, and regional routing ([#57537](https://github.com/okou-ai/okou/issues/57537)) ([e19567c](https://github.com/okou-ai/okou/commit/e19567cd19796e21c181c02f082e6071c3dd7bf5))
* **api:** collect Auto estimates independently of display rollout ([#57119](https://github.com/okou-ai/okou/issues/57119)) ([c9c7f1b](https://github.com/okou-ai/okou/commit/c9c7f1bcad01e8dea132a4635cc5c4052072b36a))
* **api:** prune retired connector catalog versions within a day ([#57005](https://github.com/okou-ai/okou/issues/57005)) ([4eac36e](https://github.com/okou-ai/okou/commit/4eac36e7bc2267cb8ef4f932d66be9a7684fc104))
* **api:** steer runs on all plans to wrap up as credits run low ([#56905](https://github.com/okou-ai/okou/issues/56905)) ([86e93b7](https://github.com/okou-ai/okou/commit/86e93b75784d7a7b70fc19642e0895515baaea35))
* **chat:** retain the latest run activity per thread ([#57577](https://github.com/okou-ai/okou/issues/57577)) ([35745e9](https://github.com/okou-ai/okou/commit/35745e976b6170cf4837aabd0cccff9f22392109))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* **db:** add people search and outreach campaign tables ([#57298](https://github.com/okou-ai/okou/issues/57298)) ([d368dc8](https://github.com/okou-ai/okou/commit/d368dc81a5f772016c87b172d86bb4adbbab00db))
* gate workspace security controls on team entitlements and highlight team on upgrade ([#57160](https://github.com/okou-ai/okou/issues/57160)) ([6a7506a](https://github.com/okou-ai/okou/commit/6a7506a2496792fcd2515de230cc80e2fec1b489))
* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))
* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))
* limit debug run logging to a member-selected time window ([#57580](https://github.com/okou-ai/okou/issues/57580)) ([84ea110](https://github.com/okou-ai/okou/commit/84ea1103759040c1cca442a609f2c69cd9dbdcc4))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))
* **node:** use ably presence and api pairing for tunnel v3 ([#57625](https://github.com/okou-ai/okou/issues/57625)) ([04ead47](https://github.com/okou-ai/okou/commit/04ead47fb8c277a4093b50eceef914dd53b7dfcf))
* **presentation:** add chalkboard html presentation template ([#57105](https://github.com/okou-ai/okou/issues/57105)) ([1f28df9](https://github.com/okou-ai/okou/commit/1f28df991715e3781d2ecc105243268f502b6f2d))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* show a private memory reflection after finishing for you ([#57163](https://github.com/okou-ai/okou/issues/57163)) ([6fd36da](https://github.com/okou-ai/okou/commit/6fd36dac204a37809f3ccb34f0e53b1912b2da2a))
* show identity checks in audit logs ([#57029](https://github.com/okou-ai/okou/issues/57029)) ([7d88c99](https://github.com/okou-ai/okou/commit/7d88c9976142917c4b11a5bb467baa8710f681fe))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))


### Bug Fixes

* **api:** generate and save live and final chat plans in one request ([#57629](https://github.com/okou-ai/okou/issues/57629)) ([05a8dcf](https://github.com/okou-ai/okou/commit/05a8dcf356c0776422fcdb8d71411450bb2eff77))
* apply org overdrafts directly to the grant that pays them off ([#57156](https://github.com/okou-ai/okou/issues/57156)) ([3f9ed3c](https://github.com/okou-ai/okou/commit/3f9ed3c5f07a32a0edf2490e14385b2561cce039))
* commit thread events atomically and compact sidebar snapshots incrementally ([#57025](https://github.com/okou-ai/okou/issues/57025)) ([4e8ccd3](https://github.com/okou-ai/okou/commit/4e8ccd37fc06f88a6426b8e94fca391c9e411132))
* **connectors:** fix custom http mcp static oauth, public pkce clients, and runtime refresh ([#57489](https://github.com/okou-ai/okou/issues/57489)) ([a2e2a54](https://github.com/okou-ai/okou/commit/a2e2a544fe285ed57d984db3434249548a198178))
* **connectors:** resume catalog sync with a single v5 reader ([#57389](https://github.com/okou-ai/okou/issues/57389)) ([1d10f8a](https://github.com/okou-ai/okou/commit/1d10f8a9ddf07deb69c465e5bcc23f53bd98f713))
* **db:** vacuum chat events sooner after retention deletes ([#57011](https://github.com/okou-ai/okou/issues/57011)) ([3fe5531](https://github.com/okou-ai/okou/commit/3fe55319e0fd3ba4e1f6500b18dcd168102ddfb0))
* **mail:** bind gmail mcp draft reviews to the original connection ([#57583](https://github.com/okou-ai/okou/issues/57583)) ([5fd885b](https://github.com/okou-ai/okou/commit/5fd885bda1f5554063280aff45c7421d90503a7d))
* **node:** close revoked v3 sessions by member and service ([#57662](https://github.com/okou-ai/okou/issues/57662)) ([316f6da](https://github.com/okou-ai/okou/commit/316f6da1b14313bd44a784540792c43fa250e65d))
* preserve hosted site favorites after shared edits ([#57589](https://github.com/okou-ai/okou/issues/57589)) ([0318d84](https://github.com/okou-ai/okou/commit/0318d843299b36efebe9877d7b4baf83217e1c5b))


### Refactoring

* **api:** route auxiliary generation and voice through openrouter ([#57084](https://github.com/okou-ai/okou/issues/57084)) ([9df1cc5](https://github.com/okou-ai/okou/commit/9df1cc54f35e12d999e1bb24d897d04067563a81))
* **db:** retire phone use storage and switch overrides ([#57406](https://github.com/okou-ai/okou/issues/57406)) ([06e6910](https://github.com/okou-ai/okou/commit/06e69103870dcf6b77837bfa545221a78e1c9478))
* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))
* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))
* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))


### Performance Improvements

* **api:** index invitation observer lookups by claim and invitation ([#57012](https://github.com/okou-ai/okou/issues/57012)) ([0f994d1](https://github.com/okou-ai/okou/commit/0f994d1783d2c950ad7931565aeab650cfaf8ef7))
* **db:** add partial index for openai image response reconciliation ([#57493](https://github.com/okou-ai/okou/issues/57493)) ([911ec80](https://github.com/okou-ai/okou/commit/911ec80be0cce02b17edaf3885e7d1f064f73a7c))


### Reverts

* **db:** drop people search and outreach campaign tables ([#57382](https://github.com/okou-ai/okou/issues/57382)) ([3543589](https://github.com/okou-ai/okou/commit/3543589424a5e98216085bb5251908798ea75bc9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
</details>

<details><summary>host-worker: 1.12.109</summary>

## [1.12.109](https://github.com/okou-ai/okou/compare/host-worker-v1.12.108...host-worker-v1.12.109) (2026-12-19)


### Bug Fixes

* unify dark-mode handling for connector and static brand icons ([#57237](https://github.com/okou-ai/okou/issues/57237)) ([f241773](https://github.com/okou-ai/okou/commit/f241773dca36486ac4d28bc23d72a9cba2f860c0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
    * @okouai/ui bumped to 1.33.0
</details>

<details><summary>pi-agent-runtime: 1.60.0</summary>

## [1.60.0](https://github.com/okou-ai/okou/compare/pi-agent-runtime-v1.59.1...pi-agent-runtime-v1.60.0) (2026-12-19)


### Features

* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))


### Bug Fixes

* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))
* **guest-agent:** recover thread history when native continuation starts fresh ([#57106](https://github.com/okou-ai/okou/issues/57106)) ([2731e6c](https://github.com/okou-ai/okou/commit/2731e6c3e6a6db81aa5697c0aec4430f08619f28))
* **pi-agent-runtime:** validate local continuation session graph before traversal ([#57368](https://github.com/okou-ai/okou/issues/57368)) ([1edd7b9](https://github.com/okou-ai/okou/commit/1edd7b9d7d428d157fbc86e54a298eb1da4f16bb))
* **pi:** classify openrouter safety policy stream refusals ([#57478](https://github.com/okou-ai/okou/issues/57478)) ([36a088a](https://github.com/okou-ai/okou/commit/36a088a24d85397743aa2bd9007ecf36ca7cb1f5))


### Refactoring

* remove abandoned pi delegation feature switch and control stream ([#57576](https://github.com/okou-ai/okou/issues/57576)) ([2613fc1](https://github.com/okou-ai/okou/commit/2613fc1275a5ade276bcc127565ae8a96e801589))
* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
  * devDependencies
    * @okouai/core bumped to 8.1003.0
</details>

<details><summary>ui: 1.33.0</summary>

## [1.33.0](https://github.com/okou-ai/okou/compare/ui-v1.32.17...ui-v1.33.0) (2026-12-19)


### Features

* add a themed sidebar guide and an owner-only workflow picker api ([#56989](https://github.com/okou-ai/okou/issues/56989)) ([7fd9f3d](https://github.com/okou-ai/okou/commit/7fd9f3d2806fadf0b7591dac42a11644f943d9a5))
* **app:** open the challenge guide in a responsive dialog ([#57201](https://github.com/okou-ai/okou/issues/57201)) ([de6b0a0](https://github.com/okou-ai/okou/commit/de6b0a072ae0266e4b77f1b51ee4ec8c5c527159))


### Bug Fixes

* **platform:** enforce themed primary buttons ([#57508](https://github.com/okou-ai/okou/issues/57508)) ([ba01052](https://github.com/okou-ai/okou/commit/ba01052adc17def735998d2183c73856dd504b74))
* unify dark-mode handling for connector and static brand icons ([#57237](https://github.com/okou-ai/okou/issues/57237)) ([f241773](https://github.com/okou-ai/okou/commit/f241773dca36486ac4d28bc23d72a9cba2f860c0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1003.0
</details>

<details><summary>api: 3.83.0</summary>

## [3.83.0](https://github.com/okou-ai/okou/compare/api-v3.82.1...api-v3.83.0) (2026-12-19)


### Features

* add a themed sidebar guide and an owner-only workflow picker api ([#56989](https://github.com/okou-ai/okou/issues/56989)) ([7fd9f3d](https://github.com/okou-ai/okou/commit/7fd9f3d2806fadf0b7591dac42a11644f943d9a5))
* add inline chat options preview and selection card ([#57568](https://github.com/okou-ai/okou/issues/57568)) ([2a15166](https://github.com/okou-ai/okou/commit/2a15166c0436f3e05a41d98d9b9ccb8c4a3cc3a9))
* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))
* allow multiple projects to use the same local folder ([#57656](https://github.com/okou-ai/okou/issues/57656)) ([a3943b1](https://github.com/okou-ai/okou/commit/a3943b12d5158f24b6450be83156fb3c91753fdd))
* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))
* **api,db,guest-agent:** gate session reuse by framework-connection hash and reset session dirs ([#57423](https://github.com/okou-ai/okou/issues/57423)) ([104e020](https://github.com/okou-ai/okou/commit/104e020d9c71b24013bd201398b14912cb2a9e95))
* **api,db:** add cn2 relay entitlement, okr1 scopes, and regional routing ([#57537](https://github.com/okou-ai/okou/issues/57537)) ([e19567c](https://github.com/okou-ai/okou/commit/e19567cd19796e21c181c02f082e6071c3dd7bf5))
* **api:** append model, effort, and speed footer to feishu replies ([#57521](https://github.com/okou-ai/okou/issues/57521)) ([7e46a50](https://github.com/okou-ai/okou/commit/7e46a506a5cdbc7c9df128a8784295ec3e139ba8))
* **api:** collect Auto estimates independently of display rollout ([#57119](https://github.com/okou-ai/okou/issues/57119)) ([c9c7f1b](https://github.com/okou-ai/okou/commit/c9c7f1bcad01e8dea132a4635cc5c4052072b36a))
* **api:** diversify For You reflection lenses, locale, and dedupe ([#57557](https://github.com/okou-ai/okou/issues/57557)) ([d249f3f](https://github.com/okou-ai/okou/commit/d249f3f9a4db0974e3c49614a24683dec09d03a8))
* **api:** extend the team reverification window to 60 minutes ([#57374](https://github.com/okou-ai/okou/issues/57374)) ([eebcc4b](https://github.com/okou-ai/okou/commit/eebcc4b7b5b9f09252176f234941d305987675ea))
* **api:** keep one private r2 home backup per thread ([#57331](https://github.com/okou-ai/okou/issues/57331)) ([2cb6190](https://github.com/okou-ai/okou/commit/2cb6190fe420ffb42b822c7a90d674f16fc41f35))
* **api:** prune retired connector catalog versions within a day ([#57005](https://github.com/okou-ai/okou/issues/57005)) ([4eac36e](https://github.com/okou-ai/okou/commit/4eac36e7bc2267cb8ef4f932d66be9a7684fc104))
* **api:** restrict workspace agent credentials and background reads ([#57326](https://github.com/okou-ai/okou/issues/57326)) ([c84df7b](https://github.com/okou-ai/okou/commit/c84df7b2e888d48e1c677a717a22d321fbd07157))
* **api:** resume gmail verification and send approvals independently ([#57336](https://github.com/okou-ai/okou/issues/57336)) ([9362cc9](https://github.com/okou-ai/okou/commit/9362cc9b721b5a2e2904185aff1a0471b5a74798))
* **api:** steer runs on all plans to wrap up as credits run low ([#56905](https://github.com/okou-ai/okou/issues/56905)) ([86e93b7](https://github.com/okou-ai/okou/commit/86e93b75784d7a7b70fc19642e0895515baaea35))
* **api:** verify gmail draft links through mcp under remediation ([#57327](https://github.com/okou-ai/okou/issues/57327)) ([6b881a1](https://github.com/okou-ai/okou/commit/6b881a1f0f265e60075367581a680293af5a47d2))
* **app:** add social image templates and a size picker to the composer ([#57567](https://github.com/okou-ai/okou/issues/57567)) ([192f9cf](https://github.com/okou-ai/okou/commit/192f9cf5da19bc845cdec6f18805a24ec3abde5a))
* **campaign:** add campaign api endpoints and okou campaign cli ([#57310](https://github.com/okou-ai/okou/issues/57310)) ([2603e5e](https://github.com/okou-ai/okou/commit/2603e5e073534d1da823179e844ef916a3cdab08))
* **chat:** retain the latest run activity per thread ([#57577](https://github.com/okou-ai/okou/issues/57577)) ([35745e9](https://github.com/okou-ai/okou/commit/35745e976b6170cf4837aabd0cccff9f22392109))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* **connectors:** gate managed gmail mcp oauth for staff ([#57500](https://github.com/okou-ai/okou/issues/57500)) ([18883cf](https://github.com/okou-ai/okou/commit/18883cfec48b61630955344b74873ff7eee90823))
* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* **desktop:** add antigravity subscription sync in settings ([#57351](https://github.com/okou-ai/okou/issues/57351)) ([ae881b8](https://github.com/okou-ai/okou/commit/ae881b8468a292a949da9f8e36a8fcb24b418ec6))
* enable mail batch send and bounce status by default for all workspaces ([#57381](https://github.com/okou-ai/okou/issues/57381)) ([5b9da70](https://github.com/okou-ai/okou/commit/5b9da7045b01caf60b1ce80e98c03c10b5dc756c))
* gate workspace security controls on team entitlements and highlight team on upgrade ([#57160](https://github.com/okou-ai/okou/issues/57160)) ([6a7506a](https://github.com/okou-ai/okou/commit/6a7506a2496792fcd2515de230cc80e2fec1b489))
* graduate composer image controls and align chat activity and pi delegation betas ([#57123](https://github.com/okou-ai/okou/issues/57123)) ([c7cdcf4](https://github.com/okou-ai/okou/commit/c7cdcf46d85acfac3608c264f67c1154b873185d))
* **ios:** align bulk email sending and batch review with web ([#57451](https://github.com/okou-ai/okou/issues/57451)) ([e544504](https://github.com/okou-ai/okou/commit/e54450449bd654773c766bd84e24c714bf30284d))
* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))
* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))
* limit debug run logging to a member-selected time window ([#57580](https://github.com/okou-ai/okou/issues/57580)) ([84ea110](https://github.com/okou-ai/okou/commit/84ea1103759040c1cca442a609f2c69cd9dbdcc4))
* load connector skills on demand for beta runs ([#57622](https://github.com/okou-ai/okou/issues/57622)) ([c99e05f](https://github.com/okou-ai/okou/commit/c99e05fcfe7c761e8ae2d14f868a46a8621cbe28))
* **mail:** route reviewed gmail sends through mcp and pause batches for approval ([#57313](https://github.com/okou-ai/okou/issues/57313)) ([761ec66](https://github.com/okou-ai/okou/commit/761ec66ab198bf47ceffd601edb3c4da3c0f5802))
* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))
* **node-tunnel:** roll out tunnel v3 beta with bounded quic receive windows ([#57535](https://github.com/okou-ai/okou/issues/57535)) ([cd35707](https://github.com/okou-ai/okou/commit/cd357076dacd029443e1ee174c483858b7813463))
* **node:** use ably presence and api pairing for tunnel v3 ([#57625](https://github.com/okou-ai/okou/issues/57625)) ([04ead47](https://github.com/okou-ai/okou/commit/04ead47fb8c277a4093b50eceef914dd53b7dfcf))
* **okou-node:** switch downloads and manifests to static.okou.io ([#57459](https://github.com/okou-ai/okou/issues/57459)) ([49fdbd5](https://github.com/okou-ai/okou/commit/49fdbd587dc750e65bcf77b4bd1e813aedd47b96))
* **platform:** hand off unavailable gmail attachments to the chat file picker ([#57329](https://github.com/okou-ai/okou/issues/57329)) ([17d9111](https://github.com/okou-ai/okou/commit/17d9111038393d9d0043fcbb83e5e55369fe9de3))
* release computer access limits and move pi delegation to alpha ([#57159](https://github.com/okou-ai/okou/issues/57159)) ([889e11a](https://github.com/okou-ai/okou/commit/889e11a4e39d7875c05cb65af5643e6290c4dd7f))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))
* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))
* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))
* run core services in the development container ([#57089](https://github.com/okou-ai/okou/issues/57089)) ([e446e33](https://github.com/okou-ai/okou/commit/e446e33f489ad6b394acc96da0fc61219e118449))
* **runner:** measure latency to the first llm request ([#57540](https://github.com/okou-ai/okou/issues/57540)) ([317ff6f](https://github.com/okou-ai/okou/commit/317ff6f6e9c012ad0d92a55e1fc50b9008d65d57))
* show a private memory reflection after finishing for you ([#57163](https://github.com/okou-ai/okou/issues/57163)) ([6fd36da](https://github.com/okou-ai/okou/commit/6fd36dac204a37809f3ccb34f0e53b1912b2da2a))
* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))
* show identity checks in audit logs ([#57029](https://github.com/okou-ai/okou/issues/57029)) ([7d88c99](https://github.com/okou-ai/okou/commit/7d88c9976142917c4b11a5bb467baa8710f681fe))
* show live run activity in wide chats behind a beta switch ([#56934](https://github.com/okou-ai/okou/issues/56934)) ([bf48209](https://github.com/okou-ai/okou/commit/bf4820951f07ddc0dd9d228b4fb07dc59e00a1d5))
* support inline chat forms and Codex async questions ([#57375](https://github.com/okou-ai/okou/issues/57375)) ([446062e](https://github.com/okou-ai/okou/commit/446062e5fd806d69d3f023373cf49eb481b25ef2))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))
* version pro cloud computer limits by stripe price ([#57246](https://github.com/okou-ai/okou/issues/57246)) ([79e6e07](https://github.com/okou-ai/okou/commit/79e6e07dca566fe0741ced8cb3cf82aae319b760))


### Bug Fixes

* **antigravity:** gate native image generation and allow experiment polling ([#57314](https://github.com/okou-ai/okou/issues/57314)) ([c769440](https://github.com/okou-ai/okou/commit/c769440ec479381aac3580e78e5a1a8cd62f5879))
* **api:** accept storage-only Guest completions and emit shared Memory paths ([#57102](https://github.com/okou-ai/okou/issues/57102)) ([cf3fc97](https://github.com/okou-ai/okou/commit/cf3fc97f32c91dd11e4705324a43d8b933c6b88d))
* **api:** advance the draft epoch on send despite racing autosaves ([#57696](https://github.com/okou-ai/okou/issues/57696)) ([dd6ce26](https://github.com/okou-ai/okou/commit/dd6ce26ba05cb84240e73957ab2b10da5b77c3e3))
* **api:** align subscription usage requests with shipped clis and add bounded 429 backoff ([#57199](https://github.com/okou-ai/okou/issues/57199)) ([c920835](https://github.com/okou-ai/okou/commit/c92083529ee094456e6f7d93ca4db454bc6690a3))
* **api:** allow codex native image generation through chatgpt firewall ([#57293](https://github.com/okou-ai/okou/issues/57293)) ([5fe4bce](https://github.com/okou-ai/okou/commit/5fe4bce3bf8f1675e150603ad6c15975975b2c42))
* **api:** attribute google drive 403 upload reasons and scope recovery ([#57554](https://github.com/okou-ai/okou/issues/57554)) ([69dc5f9](https://github.com/okou-ai/okou/commit/69dc5f92e461c1104d0e17e27165d6a3e3e23699)) [#57444](https://github.com/okou-ai/okou/issues/57444) [#57443](https://github.com/okou-ai/okou/issues/57443)
* **api:** attribute workflow recap request timeouts as upstream_timeout ([#57550](https://github.com/okou-ai/okou/issues/57550)) ([08fa471](https://github.com/okou-ai/okou/commit/08fa4715b160f2465fcce483d1df311b8e365bb6))
* **api:** batch artifact access and preview queries by request ([#56976](https://github.com/okou-ai/okou/issues/56976)) ([32b6774](https://github.com/okou-ai/okou/commit/32b6774e356ccb26edc83f834e06a0f9b29c3c8d))
* **api:** commit cancelled chat history before releasing queued work ([#57046](https://github.com/okou-ai/okou/issues/57046)) ([2fc81c9](https://github.com/okou-ai/okou/commit/2fc81c973a228ce59b57423f5ae4fe7e9d79351b))
* **api:** disable managed paid tools for runs without spendable credits ([#56909](https://github.com/okou-ai/okou/issues/56909)) ([7f2bdeb](https://github.com/okou-ai/okou/commit/7f2bdebfe2bbd9b70782b032abb0533167755877))
* **api:** drop per-run version discovery from connector catalog prune ([#57250](https://github.com/okou-ai/okou/issues/57250)) ([345b91d](https://github.com/okou-ai/okou/commit/345b91d449c3e184429499c4718e573bbaa79f53))
* **api:** enforce the r2 single-request size limit on direct uploads ([#57413](https://github.com/okou-ai/okou/issues/57413)) ([dbaac48](https://github.com/okou-ai/okou/commit/dbaac48f5cf1b84f15711de3791daed78f68715e))
* **api:** fix automatic mcp oauth discovery, dcr, refresh, and safe-fetch ([#57486](https://github.com/okou-ai/okou/issues/57486)) ([f1bb86b](https://github.com/okou-ai/okou/commit/f1bb86b5f93a2d1a3cc8eaad7ca5f2c52b4f6e0b))
* **api:** gate cn2 relay candidates and scopes by org entitlement alone ([#57675](https://github.com/okou-ai/okou/issues/57675)) ([7940bdd](https://github.com/okou-ai/okou/commit/7940bdda87adf1a01d35788dc9b6405be3071957))
* **api:** generate and save live and final chat plans in one request ([#57629](https://github.com/okou-ai/okou/issues/57629)) ([05a8dcf](https://github.com/okou-ai/okou/commit/05a8dcf356c0776422fcdb8d71411450bb2eff77))
* **api:** generate chat titles from the current visible message and its media ([#56918](https://github.com/okou-ai/okou/issues/56918)) ([0f91335](https://github.com/okou-ai/okou/commit/0f913352e78b122779cc356153b7309d7c68de90))
* **api:** keep admins onboarded with unlimited computer access ([#57130](https://github.com/okou-ai/okou/issues/57130)) ([463c461](https://github.com/okou-ai/okou/commit/463c4612b924796f052a6f903d94ef5d67756e2d))
* **api:** link to the Okou task when Telegram rejects a completed reply ([#57501](https://github.com/okou-ai/okou/issues/57501)) ([0b3ab8a](https://github.com/okou-ai/okou/commit/0b3ab8ac6471011ebabcd5b21382ae0926b3a134))
* **api:** load custom oauth adapter when listing run mcp connectors ([#57297](https://github.com/okou-ai/okou/issues/57297)) ([c6dd6d1](https://github.com/okou-ai/okou/commit/c6dd6d17c49c49db8e35dc49659e3e764ed418de))
* **api:** preserve nested error causes and claude dual-failure context in logs ([#57477](https://github.com/okou-ai/okou/issues/57477)) ([384518c](https://github.com/okou-ai/okou/commit/384518c10f2c7492cbb199e837bfe9b81947e6c8))
* **api:** prevent generic gmail draft edits from dropping attachments ([#57338](https://github.com/okou-ai/okou/issues/57338)) ([1eb0f44](https://github.com/okou-ai/okou/commit/1eb0f44d8ec133045c071169c6a4e662e2c55546))
* **api:** read computer presence per host instead of in the host list ([#57240](https://github.com/okou-ai/okou/issues/57240)) ([c99f7d9](https://github.com/okou-ai/okou/commit/c99f7d9819843ca5fb8a729f7a05958ededfcf68))
* **api:** scope inline html preview guidance to web and agent runs ([#56985](https://github.com/okou-ai/okou/issues/56985)) ([2bd8deb](https://github.com/okou-ai/okou/commit/2bd8deb491cb88531d195f8db68a50d3008c5ca1))
* **api:** skip Antigravity quota summary and back off when loadCodeAssist reports ineligible account ([#57312](https://github.com/okou-ai/okou/issues/57312)) ([e32fa3a](https://github.com/okou-ai/okou/commit/e32fa3aac278b773f8a4f69df49828dd0b1dbee8))
* apply org overdrafts directly to the grant that pays them off ([#57156](https://github.com/okou-ai/okou/issues/57156)) ([3f9ed3c](https://github.com/okou-ai/okou/commit/3f9ed3c5f07a32a0edf2490e14385b2561cce039))
* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))
* clarify connector permission approval guidance in prompt and cli ([#57337](https://github.com/okou-ai/okou/issues/57337)) ([7075909](https://github.com/okou-ai/okou/commit/7075909598b36d56be9755ad5c005712f3f11f9c))
* commit thread events atomically and compact sidebar snapshots incrementally ([#57025](https://github.com/okou-ai/okou/issues/57025)) ([4e8ccd3](https://github.com/okou-ai/okou/commit/4e8ccd37fc06f88a6426b8e94fca391c9e411132))
* **connectors:** fix custom connector manual oauth follow-up issues ([#57573](https://github.com/okou-ai/okou/issues/57573)) ([4b782c3](https://github.com/okou-ai/okou/commit/4b782c311e8b1d6f822c06b84e47706c48a2c95b))
* **connectors:** fix custom http mcp static oauth, public pkce clients, and runtime refresh ([#57489](https://github.com/okou-ai/okou/issues/57489)) ([a2e2a54](https://github.com/okou-ai/okou/commit/a2e2a544fe285ed57d984db3434249548a198178))
* **connectors:** handle mcp confirmation size limits and option-like tool names ([#57307](https://github.com/okou-ai/okou/issues/57307)) ([dbddadf](https://github.com/okou-ai/okou/commit/dbddadf8559022991792aeac87e40024d8c7ec2f))
* **connectors:** preserve manual secret spaces and expand web manual auth config ([#57488](https://github.com/okou-ai/okou/issues/57488)) ([2df8118](https://github.com/okou-ai/okou/commit/2df8118062f763ae48dfd3526f04768fc550243b))
* **connectors:** resume catalog sync with a single v5 reader ([#57389](https://github.com/okou-ai/okou/issues/57389)) ([1d10f8a](https://github.com/okou-ai/okou/commit/1d10f8a9ddf07deb69c465e5bcc23f53bd98f713))
* **guest-agent:** recover thread history when native continuation starts fresh ([#57106](https://github.com/okou-ai/okou/issues/57106)) ([2731e6c](https://github.com/okou-ai/okou/commit/2731e6c3e6a6db81aa5697c0aec4430f08619f28))
* **mail:** bind gmail mcp draft reviews to the original connection ([#57583](https://github.com/okou-ai/okou/issues/57583)) ([5fd885b](https://github.com/okou-ai/okou/commit/5fd885bda1f5554063280aff45c7421d90503a7d))
* **mail:** let users retry gmail draft reads after connection timeouts ([#57507](https://github.com/okou-ai/okou/issues/57507)) ([93de91b](https://github.com/okou-ai/okou/commit/93de91b73a6a11ffb32923dc7c62d2d74969d357))
* **node:** close revoked v3 sessions by member and service ([#57662](https://github.com/okou-ai/okou/issues/57662)) ([316f6da](https://github.com/okou-ai/okou/commit/316f6da1b14313bd44a784540792c43fa250e65d))
* preserve hosted site favorites after shared edits ([#57589](https://github.com/okou-ai/okou/issues/57589)) ([0318d84](https://github.com/okou-ai/okou/commit/0318d843299b36efebe9877d7b4baf83217e1c5b))
* recover unbound stripe workspace customers before provisioning ([#56916](https://github.com/okou-ai/okou/issues/56916)) ([45c8f3b](https://github.com/okou-ai/okou/commit/45c8f3bece023e4d87939b28c1620a3e82e58aff))
* share connector account signals per thread and refresh cards from ably ([#57002](https://github.com/okou-ai/okou/issues/57002)) ([e42e180](https://github.com/okou-ai/okou/commit/e42e180879aa772252009d48ecaa603a823d8190))
* show connectors and computers visited during the active run ([#57067](https://github.com/okou-ai/okou/issues/57067)) ([7eac140](https://github.com/okou-ai/okou/commit/7eac140a41668d062f38a16e1d02e2a90fb81971))
* use ably only to notify clients of draft changes ([#57686](https://github.com/okou-ai/okou/issues/57686)) ([fffa65d](https://github.com/okou-ai/okou/commit/fffa65df4afd026322d0d0e99be9526d79b2bdb5))
* use authorized download links for unsupported chat files ([#57015](https://github.com/okou-ai/okou/issues/57015)) ([f8eff6e](https://github.com/okou-ai/okou/commit/f8eff6e1f561cf4af27335f03b7048428cce5515))


### Refactoring

* **api:** generate for you reflections during nightly learning ([#57596](https://github.com/okou-ai/okou/issues/57596)) ([4ccdc9e](https://github.com/okou-ai/okou/commit/4ccdc9e77efa496a83688f0d3269c570ef334882))
* **api:** keep plan grant wallet locking inside the billing transaction ([#57465](https://github.com/okou-ai/okou/issues/57465)) ([8fb5b0e](https://github.com/okou-ai/okou/commit/8fb5b0ef05c2c17b12e529bdb1318d06615540cc))
* **api:** route auxiliary generation and voice through openrouter ([#57084](https://github.com/okou-ai/okou/issues/57084)) ([9df1cc5](https://github.com/okou-ai/okou/commit/9df1cc54f35e12d999e1bb24d897d04067563a81))
* **dev:** always start the full development stack ([#57268](https://github.com/okou-ai/okou/issues/57268)) ([22966b8](https://github.com/okou-ai/okou/commit/22966b83ad1a4a3cbdd23aeaf25ceb50da76ecb8))
* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))
* remove abandoned pi delegation feature switch and control stream ([#57576](https://github.com/okou-ai/okou/issues/57576)) ([2613fc1](https://github.com/okou-ai/okou/commit/2613fc1275a5ade276bcc127565ae8a96e801589))
* remove auditEvents feature switch ([#56987](https://github.com/okou-ai/okou/issues/56987)) ([d522ad0](https://github.com/okou-ai/okou/commit/d522ad0d9969084d99a23eddd1c66788b94cd789))
* remove chat response feedback feature switch ([#57028](https://github.com/okou-ai/okou/issues/57028)) ([7619b7b](https://github.com/okou-ai/okou/commit/7619b7b7e5e3b318cd1f36c6c57642c84f82a775))
* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))
* remove expired deployment compatibility ([#57684](https://github.com/okou-ai/okou/issues/57684)) ([0951954](https://github.com/okou-ai/okou/commit/09519549657e64c4b7313621e9f2a96aa6dba7fb))
* remove legacy local development entry points ([#57126](https://github.com/okou-ai/okou/issues/57126)) ([555e71d](https://github.com/okou-ai/okou/commit/555e71dee598801802e72f57b74953a84e41f9cd))
* remove presentationDeliveryActions feature switch ([#57027](https://github.com/okou-ai/okou/issues/57027)) ([92b5b91](https://github.com/okou-ai/okou/commit/92b5b91bf055d1c6044ec39d68134bb1aa92a1e3))
* remove whatsapp integration feature switch ([#56903](https://github.com/okou-ai/okou/issues/56903)) ([c4abd57](https://github.com/okou-ai/okou/commit/c4abd5704e48d605308a57971388ade18314bab4))
* remove workflow recap feature switch ([#57514](https://github.com/okou-ai/okou/issues/57514)) ([0640887](https://github.com/okou-ai/okou/commit/06408875b8da467d19a51ed3fcf4d8eb66469a0f))
* retire computer access limit and remote computer update feature switches ([#57579](https://github.com/okou-ai/okou/issues/57579)) ([35443ed](https://github.com/okou-ai/okou/commit/35443edb4a1b57e874ba653f22c1962652939646))
* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))
* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))
* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))
* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))
* simplify running-sandbox subscription usage collection and shared guest probes ([#56900](https://github.com/okou-ai/okou/issues/56900)) ([e11e666](https://github.com/okou-ai/okou/commit/e11e6667c3abab3e3edb925e361557f9cbbd4d26))
* **subscription-usage:** clean up retired ephemeral-task and feature-switch leftovers ([#57179](https://github.com/okou-ai/okou/issues/57179)) ([ccb11ee](https://github.com/okou-ai/okou/commit/ccb11eeaf235356525f8e2b851a26e48690098fc))
* **subscription-usage:** remove sandbox subscription usage feature switch ([#57140](https://github.com/okou-ai/okou/issues/57140)) ([99b1f69](https://github.com/okou-ai/okou/commit/99b1f694b8f9870ead3bdf99942c4b9290fdaf62))


### Performance Improvements

* **api:** index invitation observer lookups by claim and invitation ([#57012](https://github.com/okou-ai/okou/issues/57012)) ([0f994d1](https://github.com/okou-ai/okou/commit/0f994d1783d2c950ad7931565aeab650cfaf8ef7))
* **api:** project chat event search solely via the scheduled cron ([#57494](https://github.com/okou-ai/okou/issues/57494)) ([dec9ba5](https://github.com/okou-ai/okou/commit/dec9ba5a9c8a784f9a4bd0bb4bfc01f6ca94b1c5))
* **api:** speed up connector catalog sync and split cron-connector-catalog-013 ([#57491](https://github.com/okou-ai/okou/issues/57491)) ([7bb691d](https://github.com/okou-ai/okou/commit/7bb691dff8472d94a9720ccd0e25057f1e5aec51))


### Reverts

* **campaign:** remove campaign api endpoints and okou campaign cli ([#57367](https://github.com/okou-ai/okou/issues/57367)) ([fa53d5a](https://github.com/okou-ai/okou/commit/fa53d5a6ad15c20865b15497161af5b2d3efd36e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
    * @okouai/db bumped to 3.42.0
    * @okouai/pi-agent-runtime bumped to 1.60.0
</details>

<details><summary>runner-rs: 0.277.0</summary>

## [0.277.0](https://github.com/okou-ai/okou/compare/runner-rs-v0.276.9...runner-rs-v0.277.0) (2026-12-19)


### Features

* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))
* **runner:** measure latency to the first llm request ([#57540](https://github.com/okou-ai/okou/issues/57540)) ([317ff6f](https://github.com/okou-ai/okou/commit/317ff6f6e9c012ad0d92a55e1fc50b9008d65d57))
* **runner:** preinstall yq, sqlite3, and xmllint in sandbox rootfs ([#57198](https://github.com/okou-ai/okou/issues/57198)) ([fc78404](https://github.com/okou-ai/okou/commit/fc784043aeffdba04c4cffebdae884a0cac3a030))
* **runner:** recover the current session when the guest home stays full ([#57196](https://github.com/okou-ai/okou/issues/57196)) ([cd07a2b](https://github.com/okou-ai/okou/commit/cd07a2b5c59af83b9b55d7d82aaf208937cf1d3f))


### Bug Fixes

* **antigravity:** gate native image generation and allow experiment polling ([#57314](https://github.com/okou-ai/okou/issues/57314)) ([c769440](https://github.com/okou-ai/okou/commit/c769440ec479381aac3580e78e5a1a8cd62f5879))
* **connectors:** fix custom connector manual oauth follow-up issues ([#57573](https://github.com/okou-ai/okou/issues/57573)) ([4b782c3](https://github.com/okou-ai/okou/commit/4b782c311e8b1d6f822c06b84e47706c48a2c95b))
* **mitm-addon:** preserve upstream tls sni and target host on transparent reconnect ([#57516](https://github.com/okou-ai/okou/issues/57516)) ([42258c7](https://github.com/okou-ai/okou/commit/42258c7df2b5a1627ba5c22c4bff89c52983f996))
* **runner:** harden http/1.1 and http/2 across guest builds, guest-agent, and mitm-addon ([#57541](https://github.com/okou-ai/okou/issues/57541)) ([0c02cfd](https://github.com/okou-ai/okou/commit/0c02cfde9d46f72c2b986f6db33ef67a895c91c4))
* **runner:** keep x billing independent of diagnostic response capture ([#57066](https://github.com/okou-ai/okou/issues/57066)) ([05489b3](https://github.com/okou-ai/okou/commit/05489b30f9cc4c26779f55a0de8e0827489e44da))
* **runner:** validate mcp endpoints against the trusted request authority ([#57571](https://github.com/okou-ai/okou/issues/57571)) ([a2b92f0](https://github.com/okou-ai/okou/commit/a2b92f0a8de36b096cc0b983f27cf61f22d43866))
* show connectors and computers visited during the active run ([#57067](https://github.com/okou-ai/okou/issues/57067)) ([7eac140](https://github.com/okou-ai/okou/commit/7eac140a41668d062f38a16e1d02e2a90fb81971))


### Refactoring

* **python:** keep terminal model usage admission keys local ([#57063](https://github.com/okou-ai/okou/issues/57063)) ([0b1003c](https://github.com/okou-ai/okou/commit/0b1003c1f46f654b1c9f6aeb72fb4e906941962d))
* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))
* **runner:** read slim home cache metadata and tolerant storage hints ([#57162](https://github.com/okou-ai/okou/issues/57162)) ([c69d942](https://github.com/okou-ai/okou/commit/c69d9423b1d33b1b9c52759b8e08aa599351a94e))
* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))
* **runner:** require cooperative connector response parsers ([#57064](https://github.com/okou-ai/okou/issues/57064)) ([f92fda4](https://github.com/okou-ai/okou/commit/f92fda41e81fc1f0a06fafb7bb8fe34a93e8bb6d))
* **runner:** retire synchronous responses websocket inspection wrappers ([#57062](https://github.com/okou-ai/okou/issues/57062)) ([7ebf7aa](https://github.com/okou-ai/okou/commit/7ebf7aacc5fbfa57f730f20a555c9f390c495480))
* **runner:** write slim home cache metadata and remove legacy fields ([#57187](https://github.com/okou-ai/okou/issues/57187)) ([53f404f](https://github.com/okou-ai/okou/commit/53f404fc454206459bf229baf82df50e751d35d9))
* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))
* simplify running-sandbox subscription usage collection and shared guest probes ([#56900](https://github.com/okou-ai/okou/issues/56900)) ([e11e666](https://github.com/okou-ai/okou/commit/e11e6667c3abab3e3edb925e361557f9cbbd4d26))
* **subscription-usage:** clean up retired ephemeral-task and feature-switch leftovers ([#57179](https://github.com/okou-ai/okou/issues/57179)) ([ccb11ee](https://github.com/okou-ai/okou/commit/ccb11eeaf235356525f8e2b851a26e48690098fc))
* **subscription-usage:** remove sandbox subscription usage feature switch ([#57140](https://github.com/okou-ai/okou/issues/57140)) ([99b1f69](https://github.com/okou-ai/okou/commit/99b1f694b8f9870ead3bdf99942c4b9290fdaf62))

### Release Dependencies

* Release of `turbo/apps/cli`
</details>

---
This PR was generated with [Release Please](https://github.com/googleapis/release-please). See [documentation](https://github.com/googleapis/release-please#release-please).