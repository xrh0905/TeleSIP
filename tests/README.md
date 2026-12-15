# 自动化测试

使用专用 Android 17 模拟器。关闭快照能减少旧账户和系统设置的干扰。测试可能改写模拟器中的 TeleSIP 账户、授予和撤销权限、短暂断网、息屏、重启或生成系统通话记录。请勿使用保存个人信息的设备。脚本同时校验 `emulator-*` 序列号与 `ro.kernel.qemu`。

## 单元及原生测试

```powershell
./gradlew.bat :core:test :app:lintDebug
./native/build.ps1 -Sdk $env:ANDROID_HOME
./tests/pcm/run.ps1 -Sdk $env:ANDROID_HOME
```

PCM 测试额外需要 Visual Studio 的 C++ x64 工具和 Windows SDK，见 [PCM 测试](pcm/README.md)。单元测试使用虚拟时钟验证 P/W、等待超时、手动按键中断、两路通话间的独立性、保持与焦点变化、信箱摘要、来电记录过滤及质量数据。

## 系统通话与协议测试

先用 Android Studio 创建并启动专用的 Google APIs 或 Google Play 镜像。使用 Android 17 时，AVD 的目标平台应为 `android-37.0`。运行 `adb devices` 后，把下方示例序列号替换成该模拟器的实际值。

```powershell
$serial = 'emulator-5554'
./tests/local.ps1 -Serial $serial -Sdk $env:ANDROID_HOME -Extended
```

脚本会编译调试包、设备测试和 JAIN SIP 测试端点，启动仅绑定宿主机回环地址的测试服务。请预留 15088 UDP/TCP 和 15089 TCP。同一时间只运行一套本地服务。模拟器通过 `10.0.2.2` 访问宿主机，全程无需外部 SIP 账户。日志输出到 Git 忽略的 `build/fixture-<序列号>/`。服务端不转发呼叫，不记录音频。

常规测试覆盖界面、系统线路、消息摘要、180/183、自动按键、双路保持与同时结束、忙线和取消、系统来电接听与拒接、待机与按需注册。扩展测试另行验证临时拒绝与重试间隔、断线恢复后接听、续期及重订、重复响应、异常的保持应答和自签证书拒绝。需要重新构建时请勿使用 `-SkipBuild`。

## 压缩包和生命周期

使用默认英文界面的专用模拟器。此场景会安装调试包来写入回环测试账户，随后用相同开发密钥签名的压缩包覆盖。脚本使用系统界面并重启两次，验证通知权限撤销、前台待机、麦克风授权恢复、停止状态持久性、外部号码确认及挂断。该测试应在上述本地测试结束后单独执行。

```powershell
./package.ps1 -Sdk $env:ANDROID_HOME -TestApk
./gradlew.bat :tests:pbx:installDist
./tests/lifecycle.ps1 -Serial $serial -Sdk $env:ANDROID_HOME
```

## 真实服务

`tests/device.ps1` 的 `-Provision` 接受调用方在内存构造的测试账户哈希表。请使用独立、可撤销的测试凭据，确认目标号码和可能费用，避免将秘密写入命令行、仓库或日志。脚本将配置通过标准输入传给调试应用的私有目录，测试读取后删除输入。真实测试会触发注册或真实呼叫。可单独选择 `register`、`audio`、`echo`、`bye` 或 `standby` 场景。待机场景会等待服务端授予的完整注册期，额外检查是否发生断线重注册。模拟器集成测试不能替代真机声学、外设、SIM 仲裁或长期待机验收。
