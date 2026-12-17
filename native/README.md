# TeleSIP 原生依赖

`build.ps1` 在本机交叉编译 Android 静态库，包括 OpenSSL、Opus、libg722、re、baresip，以及视频所需的 libx264、libvpx 与 FFmpeg。源码与工具归档的 URL 和 SHA-256 见 [sources.json](sources.json)，原生运行库许可见 [assets/licenses](assets/licenses/NOTICE.txt)。仓库中的 TelecomProbe 和本地参考项目都不参与构建。

## Windows 构建

准备 PowerShell 7.3+、Git for Windows（需要 Git Bash 和 Perl）、系统 `curl.exe` 与支持 zstd、xz 的 `tar.exe`。开发环境使用 Git 2.56.1、bsdtar 3.8.9。建议使用较短的无空格项目路径，避免 Win32 路径长度限制。先用 Android SDK Manager 安装 NDK 30.0.16248370 和 CMake 3.31.6。在仓库根目录执行下列命令。

```powershell
pwsh -NoProfile -File native/build.ps1 -Sdk D:/AndroidSDK
```

- 省略 `-Sdk` 时使用 `ANDROID_HOME`，其次为 `ANDROID_SDK_ROOT`。
- 默认生成 `x86_64` 与 `arm64-v8a`。仅调试模拟器时可指定 `-Abi x86_64`。打包双架构 APK 仍须构建两者。
- `-Jobs 4` 可减少并发编译，默认最多 8 个任务。
- 首次构建通过 HTTPS 下载归档，逐个校验后才解压。网络受限时可按清单文件名将相同归档复制至 `build/native/cache/` 并加 `-Offline`。无论哪种模式，已缓存但摘要不符的包都将导致失败。
- MSYS2 的 GNU Make 供 Git Bash 环境下的 OpenSSL、libx264、libvpx 与 FFmpeg 构建使用，Perl 纯脚本模块仅用于 OpenSSL。工具仅解压在工作区内，不修改系统 PATH，不随 APK 分发。
- 静态库和头文件输出到 `build/native/prefix/<ABI>/{lib,include}`。脚本在这个目录之外使用 `build/native/src/` 和 `build/native/obj/` 保存中间产物。若需从干净目录重建，可在新工作区执行同一命令。
- 视频依赖由 `build-video.sh` 调用各项目自带的 configure 脚本交叉编译：libx264 仅静态库（8 位 4:2:0），libvpx 仅 VP8 编解码，FFmpeg 仅保留 H.264 解码、libx264 编码与 H.264/HEVC 解析器并启用 `--enable-gpl --enable-libx264`（GPL 许可）。x86_64 不使用 nasm，故关闭 x264、libvpx 与 FFmpeg 的 x86 汇编；arm64 保留 clang 汇编优化。

## 修改与验证

`engine-baresip/src/main/cpp/patches/<项目名>/*.patch` 按文件名排序，应用于带版本摘要的独立源码目录。修改补丁或锁定版本后重新执行构建，任一补丁应用失败会中止。修改上游版本时请同步第三方许可，并核查 JNI 与补丁使用的结构和符号。

`libbaresip.a` 静态包含 AAudio、auconv、auresamp、DTLS-SRTP、G.711、libg722、Opus、ICE、STUN、TURN、SRTP、MWI 以及 avcodec、VP8 视频编解码模块。脚本核查生成的模块表，再将完整的 `libbaresip.a` 和 `libre.a` 连同其依赖（含 libavcodec、libx264、libvpx、libavutil）链接到测试共享库，禁止未解析符号，并检查所有 ELF LOAD 段按 16 KiB 对齐。该测试库只在构建目录中使用。最终 APK 仍需单独验证 JNI 库、ZIP 对齐及设备上的通话行为。

## 检查最终 APK

检查脚本还需 Android Build Tools 36.0.0 和 JDK。示例检查默认构建的已签名调试包。

```powershell
pwsh -NoProfile -File native/verify-apk.ps1 -Sdk D:/AndroidSDK -Apk app/build/outputs/apk/debug/app-debug.apk
```

脚本依次检查包名、SDK 版本、ZIP 对齐、签名、原生许可文件、全部共享库的架构与 16 KiB ELF 布局、两个架构的 `libtelesip.so` 及其 JNI 导出，并输出 APK 的 SHA-256。签名前若需检查未签名 release 构建，可加 `-Unsigned` 跳过签名校验。发布前请对已签名文件重新运行默认检查。
