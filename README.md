# TeleSIP

*为什么要让运营商独享乐趣？是时候把 InCallUI 交给 SIP，让 VoIP 由系统管理了。*

TeleSIP 是一款使用 Android 系统 Android Telecom 服务管理，基于电话界面的原生 SIP 提供应用与拨号盘。每台设备保存一个账户，可在同一账户上独立控制最多两路语音或视频通话。系统电话应用负责来电展示、通话控制、视频界面、音频路由和通话记录。

面向 Android 17，最低安装版本为 Android 14。

支持 TLS、SRTP、后台接听、联系人、P/W 后拨、响铃改向和语音信箱提醒。通话通知展示编解码器和可用的 RTCP 指标。最近通话及 SIM 通话状态可由用户选择是否授权。
支持 H.264 与 VP8 视频通话、系统视频界面、本地和远端降级为纯语音以及缺失相机权限时的仅接收视频；不支持从音频通话升级到视频或暂停视频。账户设置默认关闭视频通话，开启后线路声明视频能力并显示拨号视频按钮。

支持 Opus、G.722、PCMA、PCMU 偏好排序，向系统上报编码及 HD 状态。拨号盘按国家或地区分组显示号码。账户可分别设置 SIP 显示名称、本机线路名称和简述。后台与通话通知的显示可独立控制，在主页或待机通知中可开启本线路免打扰。

- [安装、配置与操作](docs/使用指南.md)
- [下载正式签名版](https://github.com/xrh0905/TeleSIP/releases/latest) · [自动构建与签名](docs/自动构建.md)
- [开发与自动化测试](tests/README.md)
- [架构及状态边界](docs/实现说明.md)
- [原生依赖与离线编译](native/README.md) · [原生组件许可](native/assets/licenses/NOTICE.txt)
- [Android 与测试依赖许可](docs/依赖许可.md)

通话时切换 Wi-Fi 和移动数据，应用会在原通话中重新协商媒体，恢复期间暂停自动按键。切换速度和成功率受运营商、NAT、加密方式和 PBX 的影响。

**请为 SIP 服务器配置有效证书。忽略证书错误会失去可靠的服务器身份验证。**

## 构建应用

使用 Windows x64、JDK 21、PowerShell 7.3 或以上版本、Git for Windows、curl 和支持 zstd 的 tar。为避免 Win32 路径问题，建议使用较短的无空格工作目录。Android SDK 需要 Platform 37.0 和 37.2、Build Tools 36.0.0、NDK 30.0.16248370、CMake 3.31.6 和 Platform Tools。

```powershell
$env:ANDROID_HOME = 'D:\AndroidSDK'
& "$env:ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager.bat" 'platform-tools' 'platforms;android-37.0' 'platforms;android-37.2' 'build-tools;36.0.0' 'ndk;30.0.16248370' 'cmake;3.31.6'
./package.ps1 -Sdk $env:ANDROID_HOME -TestApk
```

首次构建需要网络。上游仓库访问不稳定时可添加 `-Mirror`。缓存完整后使用相同参数并添加 `-Offline`。同时运行模拟器时可用 `-LowMemory` 限制 Gradle 并发和堆大小。原生构建的源码和工具哈希记录在 `native/sources.json`，Gradle 发行包哈希记录在 Wrapper 配置中。

打包脚本执行 JVM 测试、Android Lint、双 ABI 编译和 APK 校验。输出位于 `dist/`，包含供自动化调试的 `TeleSIP-debug.apk`、供维护者另行签名的 `TeleSIP-release-unsigned.apk` 和 `SHA256SUMS`。添加 `-TestApk` 后，还会用本机 Android 开发密钥签名压缩后的 Release 包，生成适合试用的 `TeleSIP-test.apk`。调试包和试用包都使用开发签名。正式发行请使用独立保管的签名密钥。不同签名的 APK 无法直接互相覆盖。

单独运行构建或测试可使用 `./gradlew.bat :app:assembleDebug`、`./gradlew.bat :core:test`、`./gradlew.bat :app:lintDebug`。集成测试会生成系统通话记录，请使用专用模拟器。

## 构建独立的 TelecomProbe 原型

Windows PowerShell、JDK 21、Android SDK Platform 37.0 和 Build Tools 36.0.0。支持 Android 14 及以上设备。

```powershell
./build.ps1 -Sdk D:\AndroidSDK
adb -s <设备序列号> install -r TelecomProbe.apk
```

安装后注册并手动启用两条模拟线路。测试可能响铃、占用系统通话和生成通话记录。不要把测试账户设为默认出局线路，结束后移除线路。

原型代码位于 `src/`，清单和构建脚本位于根目录。1.1 版增加线路 A 语音+视频、线路 B 仅语音、EGL 合成画面与 H.264 本地回环，以及升级/降级和模拟远端请求测试；验证结果见 [TelecomProbe 视频通话验证](docs/TelecomProbe视频验证.md)。

## 许可证

TeleSIP 自有代码采用 [BSD-3-Clause](LICENSE)。上游组件及其补丁保留相应的版权声明与许可条款。二进制发行包附带 [第三方声明](native/assets/licenses/)。
