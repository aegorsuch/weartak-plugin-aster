# WearTAK transport-capable plugin SDK

The app's debug/release AARs and the integration-test host's debug AAR are
identical copies of the **release** SDK artifact from canonical host CI:

- Host source: `00290203f9a6bb09870c53f2cdac0e110ed88125`.
- [Canonical pipeline](https://git.tak.gov/core/weartak-core/wearos-tak-civ/-/pipelines/1851065),
  [artifact job 7881242](https://git.tak.gov/core/weartak-core/wearos-tak-civ/-/jobs/7881242).
- SDK source: `86bdc8b04797c2cf6caa30e78e796abac1c2a330`;
  [source repository](https://github.com/aegorsuch/weartak-plugin-sdk/tree/86bdc8b04797c2cf6caa30e78e796abac1c2a330).
- Transport overlay archive SHA256:
  `a51f54fbfc1c95a9583ac97daeec2f957fb42de87d27a9bbd823597184033ffd`.
- Overlay source inventory SHA256:
  `a818af15b3328b817b972e2fe81d9585cb54e9a952a0ec8e13936ee5987ee6a6`.
- Combined Linux-built AAR SHA256:
  `8f911b81ac85e691ad182097fe0ef0f00ffa0d2da3442d3d2f03c5ec2529184f`.

The host's [immutable source pin and overlay](https://github.com/aegorsuch/weartak-wearos/tree/00290203f9a6bb09870c53f2cdac0e110ed88125/ci)
provide the complete additive transport source and its reproduction script.
SDK main alone does not include that overlay. Existing AAR filenames are
retained; the debug-named copies are not separately built debug artifacts.

The SDK retains GPL-3.0-or-later licensing; see the repository's root LICENSE.
Its additional section 7 permission is preserved alongside this file. No
permission or license is extended to unrelated third-party components.
