# Vulkan compute plugin

This C plugin uses Android's Vulkan loader to select the first non-CPU device
with Vulkan 1.2 or newer and a compute queue. The embedded SPIR-V 1.5 shader
requires Vulkan 1.2. Selection is independent of GPU vendor. It dispatches 64
invocations and checks the values written to a host-visible storage buffer.
The compiled SPIR-V is embedded in `shader_spv.h`, so the app does not need
`glslc` or a separate shader file at runtime. `write.comp` is the source for
that embedded module.

The plugin expects the project `phonehw_plugin.h` at build time. Vulkan headers
and the `libvulkan` linker stub come from the Android NDK; the APK uses Android's
system Vulkan loader and the device's installed driver at runtime.

Example Windows NDK cross-compile command (PowerShell, from the repository
root):

```powershell
$ndk = 'D:\Android\Sdk\ndk\27.2.12479018'
$clang = "$ndk\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe"

& $clang --target=aarch64-linux-android31 -I ubuntu/native `
  -std=c11 -O2 -fPIC -Wall -Wextra -Werror -shared `
  plugins/examples/gpu/plugin.c -lvulkan `
  '-Wl,--no-undefined' '-Wl,-z,max-page-size=16384' `
  -o plugins/examples/gpu/gpu.so
```

The expected output is `gpu: <device name> 64/64`. Failures return nonzero and
include a short `gpu:` error message in the output buffer and host log.
