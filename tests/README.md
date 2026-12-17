# 自动化测试

使用专用 Android 17 模拟器。关闭快照能减少旧账户和系统设置的干扰。测试可能改写模拟器中的 TeleSIP 账户、授予和撤销权限、短暂断网、息屏、重启或生成系统通话记录。请勿使用保存个人信息的设备。脚本同时校验 `emulator-*` 序列号与 `ro.kernel.qemu`。

## 单元及原生测试

```powershell
./gradlew.bat :core:test :app:lintDebug
./native/build.ps1 -Sdk $env:ANDROID_HOME
./tests/pcm/run.ps1 -Sdk $env:ANDROID_HOME
```

PCM 测试额外需要 Visual Studio 的 C++ x64 工具和 Windows SDK，见 [PCM 测试](pcm/README.md)。单元测试使用虚拟时钟验证 P/W、无超时等待与通话结束清理、手动按键中断、两路通话间的独立性、保持与焦点变化、信箱摘要、来电记录过滤、质量数据，以及视频账户默认关闭与旧记录兼容、视频状态和相机权限门控、纯语音锁定和本地/远端视频降级。界面测试同时覆盖账户“视频通话”开关、视频按钮隐藏和视频呼出时的相机权限请求。

## 系统通话与协议测试

先用 Android Studio 创建并启动专用的 Google APIs 或 Google Play 镜像。使用 Android 17 时，AVD 的目标平台应为 `android-37.0`。运行 `adb devices` 后，把下方示例序列号替换成该模拟器的实际值。

```powershell
$serial = 'emulator-5554'
./tests/local.ps1 -Serial $serial -Sdk $env:ANDROID_HOME -Extended
```

脚本会编译调试包、设备测试和 JAIN SIP 测试端点，启动仅绑定宿主机回环地址的测试服务。请预留 15088 UDP/TCP、15089 和 15090 TCP。同一时间只运行一套本地服务。模拟器通过 `10.0.2.2` 访问宿主机，全程无需外部 SIP 账户。日志输出到 Git 忽略的 `build/fixture-<序列号>/`。服务端不转发呼叫，不记录音频。

常规测试覆盖界面、系统线路、消息摘要、180/183、自动按键、双路保持与同时结束、忙线和取消、系统来电接听、拒接与响铃改向（302）、待机与按需注册。扩展测试另行验证临时拒绝与重试间隔、断线恢复后接听、续期及重订、订阅续期的 Digest 挑战、重复响应、异常的保持应答、自签证书严格校验与例外、RTCP 质量通知及 Opus 双时钟按键。需要重新构建时请勿使用 `-SkipBuild`。

### 线路显示、免打扰与媒体偏好

可独立运行 `./tests/local.ps1 -Serial $serial -Sdk $env:ANDROID_HOME -MetadataOnly`。`-Extended` 同样包含这些测试。它们只使用回环测试分机，所有分机号和姓名均为测试数据。

- 验证系统电话账户的 UUID 和启用状态在修改名称、简述后保持不变，并检查线路图标和高亮色。
- Android 15 以上还会在读取配置前注册三条合成线路，检查启动后仅清除失效的 TeleSIP 线路，保留当前已启用线路和使用不同 ID 格式或地址类型的测试项。单独的测试记录见 `line-recovery.log`。
- 向待机通知的开关发送两次相同动作，再尝试在停止服务后发送旧动作。开启本线路免打扰后，第一通来电应自动收到 486，第二通在关闭后可以接听。另验证中文显示名、引号转义和 `Privacy: id` 来电。
- 测试分机 9020–9023 校验 INVITE 的实际 SDP 顺序、未勾选的编码和显示名称，再按首选格式收发 RTP。9024 只接受 PCMU，9025–9026 只启用 Opus 或 G.722，9027–9028 反向列出应答格式。服务器断言首个语音包的载荷类型，Android 核对每路通话 Extras、原生 HD 属性和独立通知详情（标题行含状态、编码与采样率，不含 HD 或 kbit/s；码率位于抖动明细行）；拨号、回铃、早期媒体和接通状态不设置 StatusHints（由系统回退到线路标识），保持时 StatusHints 只含短状态且无图标。调试包的 `audioDebug` 诊断输出用于核对收发 audio buffer 的欠载、溢出和当前水位。
- 9029 将 Opus 最大播放采样率限制在 8000 Hz，9030 使用 48000 Hz 并要求保持和恢复。测试端按 RTP 载荷中的 Opus 配置判断实际编码频带，核对多帧连续性。设备端核对原生 HD 属性、带宽、码率、通知内容和保持时的清理行为。本地端点可用 Java 参数 `-Dburst=<毫秒>` 将回送 RTP 成批发送以模拟网络抖动，并输出 `PEER` 统计核对上行 RTP 的到达间隔、序号与时间戳连续性。
- 早期媒体场景 9002 在 183 应答后发送六秒早期媒体窗口。Android 核对早期媒体编码 Extras、通知标题中的编码且不出现质量明细，并核对早期媒体期间收到的 RTP 与解码出的非静音帧；本地端点只有在收到本机早期静音 RTP 后才会回送测试音，可覆盖 NAT/对称 RTP 保活路径。
- 语音质量场景 9007 的 RTCP 报告者 SSRC 与媒体 SSRC 相同，9014 使用独立的 RTCP 报告者 SSRC 模拟媒体中继；两者都要求上行丢包、RTT 和上行抖动写入 Extras 与通知，且通知标题行不含 kbit/s、抖动明细行包含 kbit/s。
- 完整界面测试还覆盖多国号码分组、光标定位、退格、插入、粘贴、复制、SIP 地址与后拨序列保护、按来源确认规则（外部 `ACTION_DIAL` 确认，P/W、粘贴、联系人与最近通话直接呼出）及语音信箱后拨；浏览器 `ACTION_VIEW` + `BROWSABLE` 的 `tel:`/`sip:` 链接同样需确认。剪贴板替身只使用内存。

### 视频通话

仓库当前自动化线路测试仍以语音媒体为主。进行视频通话真机或模拟器检查时，请使用支持 H.264 或 VP8 的 SIP 对端/服务；原型 Telecom 能力验证见 [TelecomProbe 视频通话验证](../docs/TelecomProbe视频验证.md)。至少核对以下行为：

- 账户“视频通话”开启时，`PhoneLine` 能力包含 `CAPABILITY_VIDEO_CALLING | CAPABILITY_SUPPORTS_VIDEO_CALLING`；关闭后原地更新线路能力，拨号盘隐藏视频按钮并拒绝视频呼出。
- 视频呼出 INVITE 携带 H.264/VP8 的 `m=video`；对端应答后系统进入视频界面，本地预览按传感器方向正向显示，音频和视频 RTP 均到达对端。只接受 PCMU 的语音服务仍可正常语音通话。
- 视频来电的 `EXTRA_INCOMING_VIDEO_STATE` 为双向；系统界面显示 `Video` 接听项。双向接听后应答 SDP 为 `sendrecv`，音频与视频 RTP 双向流动。
- 撤销相机权限后以视频接听，应答 SDP 视频行为 `recvonly`，不打开相机、不发送视频 RTP，远端画面仍可显示；恢复权限并重新呼叫后可双向视频。
- 本地在系统界面选择 Audio-only 时发送视频 `a=inactive` re-INVITE，成功后系统视频状态变为纯语音；对端拒绝或超时应恢复原视频方向并报告失败。
- 远端将视频降为不活动后，系统界面切回纯语音且不再启动相机；远端之后再次邀约视频时，本机应答 SDP 保持 `a=inactive`。本机发起的音频升级或暂停视频请求同样被拒绝。
- 保持、失焦和切网恢复期间相机停止；恢复后重新采集并发送 PLI/FIR 请求关键帧。Android 17 从后台接听时，若系统拒绝麦克风/相机前台服务，通话应回退到 `phoneCall` 类型而不被结束；相机类型被拒时本地不出图、音频和远端视频继续。

### 切网和单向断流

扩展场景需要带虚拟 SIM 和 `AndroidWifi` 的手机镜像。脚本检查默认网络的实际传输类型，切换网络后会重新开启 Wi-Fi 和移动数据。设备端读取同一通话在恢复后的两次独立统计快照，校验发包、收包和解码测试音的增长。

| 场景 | 服务端行为与判据 |
|---|---|
| `handover` / 9010 | Wi-Fi 转蜂窝、转回 Wi-Fi、断网再恢复，要求同一对话内多次更新 SDP 和 RTP 端口，最后确认 BYE |
| `heldHandover` / 9010 | 第一路保持，第二路切网后挂断，恢复第一路并验证双向媒体 |
| `dropout` / 9011 | 同一网络上停发 RTP，仅在收到新一轮有效 re-INVITE 后恢复 |
| `noMedia` / 9012 | 持续中断 RTP，仍应答 SIP，检查限时结束和 BYE |
| `rapidHandover` / 9013 | 上轮协商仍在途中就再次切网，验证新旧响应均获 ACK，当前媒体继续收发 |
| `secure.ps1` / 9010 | 强制 SRTP，临时自签 TLS 服务，核对不同 TLS 流上原对话的事务、认证过的 SRTP 和最终挂断 |

调试包及测试包安装完成后，可以单独执行以下检查。`system.ps1` 要求已有一条 TeleSIP 系统记录，使用模拟器控制台注入虚拟 SIM 来电。脚本验证拒绝权限、响铃、接通、空闲、两种记录来源和分页，最后撤销两个可选权限。

```powershell
./tests/system.ps1 -Serial $serial -Sdk $env:ANDROID_HOME
./tests/secure.ps1 -SelfTest
./tests/secure.ps1 -Serial $serial -Sdk $env:ANDROID_HOME
```

## 压缩包和生命周期

使用默认英文界面的专用模拟器。此场景会安装调试包来写入回环测试账户，随后用相同开发密钥签名的压缩包覆盖。脚本使用系统界面并重启两次，验证通知权限撤销、前台待机、强行停止后重新打开仍保留后台接听开关并恢复监听、麦克风授权恢复、停止状态持久性、外部号码确认及挂断。该测试应在上述本地测试结束后单独执行。

```powershell
./package.ps1 -Sdk $env:ANDROID_HOME -TestApk
./gradlew.bat :tests:pbx:installDist
./tests/lifecycle.ps1 -Serial $serial -Sdk $env:ANDROID_HOME
```

## 真实服务

`tests/device.ps1` 的 `-Provision` 接受调用方在内存构造的测试账户哈希表。请使用独立、可撤销的测试凭据，确认目标号码和可能费用，避免将秘密写入命令行、仓库或日志。脚本将配置通过标准输入传给调试应用的私有目录，测试读取后删除输入。真实测试会触发注册或真实呼叫。可单独选择 `register`、`audio`、`echo`、`bye` 或 `standby` 场景。待机场景会等待服务端授予的完整注册期，额外检查是否发生断线重注册。模拟器集成测试不能替代真机声学、外设、SIM 仲裁或长期待机验收。
