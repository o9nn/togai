# Purism Core (vendored)

[Sakura2D Purism Core](https://sakura2d.org/) is an MIT-licensed, API/ABI-compatible
reimplementation of the Live2D Cubism Core (`Live2DCubismCore.h`): it loads `.moc3` model files
and computes the model's deformed meshes from parameter values. **No Live2D Inc. code (Cubism Core
or Cubism Framework) is part of this repository**; everything Togai builds on top of this library
(`../../cubism_jni.cpp`, `org.ninelym.animation.*`) is Togai's own code.

- Version: **1.1.0** (`PSM_TRUE_VERSION 0x01010000`), Cubism compatibility level 6.0.1 (v6 ABI,
  the default `PSM_COMPAT_VERSION`).
- Origin: the `master` branch source archive (`PurismCore-master.zip`) supplied by the project
  owner. The archive carries no git metadata, so the exact upstream commit is unknown;
  `purism_core_githash.h` records the revision string `togai-vendored-1.1.0`, which
  `csmGetExtendedVersionString()` reports.
- License: MIT, see `LICENSE` (Copyright (c) 2026 Sakura Motion Project). The test model
  `app/src/test/resources/live2d/3d8e869a678a1dac.moc3` and the reference dumps next to it come
  from the same archive's `testdata/` and are CC0 (`LICENSE_TESTDATA`).

## What is vendored

Unmodified copies of the library sources: `src/*.c` (`core debug arena math2 moc3 verify model
update param part deformer artmesh glue offscreen blendshape interpolate render`), the private
headers `src/*.h`, and the public headers `include/PurismCore.h` and `include/Live2DCubismCore.h`.
Not vendored: upstream's build scripts, tests, samples, viewer, docs and the JavaScript/WASM glue.

## How it is built

`../../CMakeLists.txt` compiles the sources above as a static, position-independent library
(`purism-core`, C11, `-include purism_core_githash.h` on `src/core.c` in place of upstream's
generated header) and links it into `libcubism-jni.so` for every Android ABI and for the host
(`build-host.sh`). To update: replace `src/`, `include/`, `LICENSE*` with a newer release, adjust
the version above and in `purism_core_githash.h`, and rerun the host test
`org.ninelym.nativehost.CubismCoreHostTest` (it compares deformed vertices with the reference dumps).
