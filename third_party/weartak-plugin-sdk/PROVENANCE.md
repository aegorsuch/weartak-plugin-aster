# WearTAK transport-capable plugin SDK

The app's debug/release AARs and the integration-test host's debug AAR are
identical copies of the **release** SDK artifact from canonical host CI:

- Host source: `72f6fd7103d19a10353bef8b58da5cf7b5523700`.
- [Canonical pipeline](https://git.tak.gov/core/weartak-core/wearos-tak-civ/-/pipelines/1859175),
  [artifact job 7915363](https://git.tak.gov/core/weartak-core/wearos-tak-civ/-/jobs/7915363).
- SDK source: `cfbab369254a3b211d3dbf056b406578acb59932`;
  [source repository](https://github.com/aegorsuch/weartak-plugin-sdk/tree/cfbab369254a3b211d3dbf056b406578acb59932).
- Transport overlay archive SHA256:
  `a51f54fbfc1c95a9583ac97daeec2f957fb42de87d27a9bbd823597184033ffd`.
- Overlay source inventory SHA256:
  `a818af15b3328b817b972e2fe81d9585cb54e9a952a0ec8e13936ee5987ee6a6`.
- Combined Linux-built AAR SHA256:
  `929c115fb5ce6aef5dbb924bfce6ed7ee98c82c5c74f0c2fca9d000b37143f8d`.

The host's [immutable source pin and overlay](https://github.com/aegorsuch/weartak-wearos/tree/72f6fd7103d19a10353bef8b58da5cf7b5523700/ci)
provide the complete additive transport source and its reproduction script.
SDK main alone does not include that overlay. Existing AAR filenames are
retained; the debug-named copies are not separately built debug artifacts.

The SDK retains GPL-3.0-or-later licensing; see the repository's root LICENSE.
Its additional section 7 permission is preserved alongside this file. No
permission or license is extended to unrelated third-party components.
