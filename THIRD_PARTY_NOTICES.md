# Third-party notices

The DSH Pod development sources are public. No official APK has been released. This file records third-party components identified in the source tree and build configuration. It is not yet a verified inventory of any APK or Ubuntu toolchain archive. Before attaching a binary, generate and review its dependency inventory and include the applicable licenses and notices in that artifact or in a version-matched source archive.

## DSH Go host

The PhoneHW DSH Go plugin, patches, and integration scripts in `dsh-go/` are licensed under the repository's AGPL-3.0 license. DSH Go is a separate upstream program, not included as Flutter source in this repository. Its source checkout and third-party notices need to match the exact host included in any repackaged APK. The audited upstream 1.8.2+1 snapshot at commit `c38c48e12ca8f44ff39259394892c1704d144048` is preserved in [`licenses/dsh-go/THIRD_PARTY_NOTICES.md`](licenses/dsh-go/THIRD_PARTY_NOTICES.md). The current packaging documentation pins another source revision, so verify the actual artifact before release.

## Build tools and optional dependencies

| Component | Version or source | License / handling |
| --- | --- | --- |
| Gradle Wrapper and wrapper JAR | Gradle 8.11.1 | Apache-2.0. The wrapper is part of the source checkout, not the Android runtime package. |
| Android Gradle Plugin | 8.10.1 | Apache-2.0. Build-time dependency. |
| Android SDK and NDK | SDK platform 36, NDK 27.2.12479018 | Build-time tools. They are not included in the APK by this repository. Check their package-specific notices when redistributing a toolchain. |
| ONNX Runtime Android | 1.30.0, enabled only with `phonehwQnn=true` | MIT. Optional APK dependency. Include its applicable notice when this build option is shipped. |
| ONNX Runtime QNN execution provider | `com.qualcomm.qti:onnxruntime-android-qnn:2.9.0`, enabled only with `phonehwQnn=true` | The project build documentation identifies the plugin as MIT. Verify the exact artifact's license and include its notice for the shipped version. |
| Qualcomm AI Runtime | `com.qualcomm.qti:qnn-runtime:2.53.0`, enabled only with `phonehwQnn=true` | Distribution is governed by the license supplied with the Maven artifact. That license has not yet been archived here. Do not ship the optional QNN build until the exact terms and required notices are reviewed. |
| ONNX Python package | Used only to regenerate `compute/qnn-assets/phonehw_htp_add.onnx` | Build-time only. Version is not pinned in this repository. Verify the installed package version and its license when reproducing the model. |
| Pillow and NumPy | Used by `dsh-go/branding/build_orca_assets.py` to regenerate assets | Build-time only. Versions are not pinned in this repository. Verify dependency versions and licenses in the asset build environment. |

## Ubuntu native toolchain archive

`plugins/toolchain/build.sh` downloads and verifies the Ubuntu arm64 packages listed in `plugins/toolchain/packages.txt`, then copies their files into a generated archive. The list pins package versions, archive paths, and SHA-256 values. It includes Clang/LLVM 18, LLD 18, libedit2, ICU 74, and libxml2. Their individual copyright and license files must be retained in any distributed `build/arm.tar.gz`. The archive is generated locally and is not included in this repository, so its final contents and notices have not been verified here.

## Android system APIs

The Android framework, NDK headers, and system libraries are referenced by the source and used by the platform. This repository does not copy Android framework implementation code into the source tree. Review the licenses of any additional system libraries or downloaded Android artifacts if they are bundled in a release binary.
