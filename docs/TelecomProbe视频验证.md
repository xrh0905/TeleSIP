# TelecomProbe 视频通话验证

`TelecomProbe 1.1` 在 Android 16（API 36）Google APIs 模拟器、Google Phone `166.0.738953385` 上完成验证。仅使用模拟视频，不采集摄像头、麦克风，不建立网络媒体。

## 线路能力

| 线路 | PhoneAccount 能力 | Connection 能力（呼入/呼出） | VideoProvider |
| --- | --- | --- | --- |
| A | `CALL_PROVIDER(0x2) + VIDEO_CALLING(0x8) + SUPPORTS_VIDEO_CALLING(0x400)` → `0x40a` | `SUPPORT_HOLD, HOLD, MUTE, VT_LOCAL_BIDIRECTIONAL, VT_REMOTE_BIDIRECTIONAL` | 挂载 |
| B | `CALL_PROVIDER(0x2)` | `SUPPORT_HOLD, HOLD, MUTE` | 不挂载 |

实测系统报告的能力值与注册值一致。B 线路不声明任何视频能力；`CAPABILITY_CAN_PAUSE_VIDEO` 暂未声明。

## 实测结果

| 场景 | 结果 | 关键证据 |
| --- | --- | --- |
| A 语音呼出 | 通过 | `OUT create video=AUDIO_ONLY(0)`，InCallUI 显示语音通话界面 |
| A 视频呼出 | 通过 | `OUT create video=BIDIRECTIONAL(3)`；接通后显示视频界面，挂着视频彩条 |
| A 视频呼入 | 通过 | `IN create video=BIDIRECTIONAL(3)`；InCallUI 显示 “Incoming carrier video call”，绿色按钮为 `Video`；点击后 `onAnswer video=BIDIRECTIONAL(3)`，进入视频界面并渲染彩条 |
| A 本地升级 | 通过 | 语音通话中通过 `More → Video call` 触发 `onSendSessionModifyRequest(AUDIO_ONLY → BIDIRECTIONAL)`；探针模拟对端接受后收到 `receiveSessionModifyResponse(SUCCESS)`，`setVideoState(3)`，InCallUI 附加 Surface 并启动回环 |
| A 本地降级 | 通过 | 视频通话中点击 `Audio-only` 触发 `onSendSessionModifyRequest(BIDIRECTIONAL → AUDIO_ONLY)`；确认后 `setVideoState(0)`，管线停止并释放，InCallUI 回到语音界面 |
| A 远端的升级 | 通过 | 探针调用 `receiveSessionModifyRequest(BIDIRECTIONAL)`，InCallUI 显示升级提示：`Answer as voice call`、`Answer with my video off`、绿色视频 `Answer`；点击绿色按钮后返回 `onSendSessionModifyResponse(BIDIRECTIONAL)`，探针更新状态并显示视频 |
| A 远端降级 | 通过 | `receiveSessionModifyRequest(AUDIO_ONLY)` 后 InCallUI 直接返回 `AUDIO_ONLY`，无额外提示；探针停止视频管线 |
| A 直接状态切换 | 通过 | `direct_upgrade` / `direct_downgrade` 仅调用 `Connection.setVideoState()`，InCallUI 随之切换；此路径不含会话协商，仅用于诊断 |
| B 视频呼出请求 | 系统自动降级 | 探针请求 `BIDIRECTIONAL(3)`，Telecom 在进入 `ConnectionService` 前改为 `AUDIO_ONLY(0)`；通话按语音建立，InCallUI 只有键盘、静音、扬声器、更多 |
| B 视频来电请求 | 系统自动降级 | 探针以 `EXTRA_INCOMING_VIDEO_STATE=BIDIRECTIONAL(3)` 添加来电，`onCreateIncomingConnection` 实际收到 `AUDIO_ONLY(0)`；通知为 “Incoming call via Probe B 仅语音”，接听/拒接均为语音样式 |
| 视频通话保持 | 部分验证 | 点击 `Hold` 后触发 `onHold()`，管线停止并释放；恢复按钮的自动化坐标未确认，`onUnhold()` 逻辑已实现但本轮未完成 UI 确认 |
| 视频通话结束 | 通过 | 铃声/活动阶段结束后释放管线、Surface 引用和 VideoProvider，活动通话数为 0 |

所有 Connection / VideoProvider 回调都写入事件日志，包含：`setCamera`、`setPreviewSurface`、`setDisplaySurface`、`setDeviceOrientation`、`setZoom`、`requestCameraCapabilities`、`requestConnectionDataUsage`、`setPauseImage`、`onSendSessionModifyRequest`、`onSendSessionModifyResponse`。

## Surface 与本地视频流

- 显示 Surface：Google Dialer 提供有效 Surface。MediaCodec 使用 H.264 进行编码再解码，输出到该 Surface（`640×360 @ 15 fps`、`600 kbit/s`）；`OnFrameRenderedListener` 报告首帧，截屏可见八色彩条和移动色块。
- 回环统计：单次通话累计约 2250 帧编码、2248 帧解码/渲染，`dropped=0`；日志每两秒输出一次 `enc/dec/rendered/dropped/bytes`。
- 预览 Surface：Google Dialer 传入的预览 Surface 在 `eglQuerySurface` 中为 `1×1`，EGL 能创建窗口并交换缓冲，但画面只呈现为灰色小块。`Surface.setDefaultBufferSize()` 不是公开 SDK 方法，无法由探针调整。显示 Surface 正常是因为 MediaCodec 解码器自行配置输出尺寸。若正式视频引擎要让预览正常显示，应使用摄像头/编码器向预览 Surface 提交 `640×360` 缓冲区，或进一步验证由编解码器向预览 Surface 输出的方案。
- 摄像头：Google Dialer 在视频通话中调用 `setCamera(null)`，探针不打开摄像头；`Flip camera`、`Zoom` 等真实相机路径未验证。预览为 EGL 合成画面，不依赖相机权限。

## 复现命令

```powershell
./build.ps1 -Sdk D:\AndroidSDK
adb -s <serial> install -r TelecomProbe.apk
```

在测试设备上启用两条模拟线路后，通话中可用广播触发探针动作：

```powershell
adb shell am broadcast -n org.telesip.probe/.VideoCommand `
  -a org.telesip.probe.VIDEO_COMMAND --es cmd remote_upgrade
adb shell am broadcast -n org.telesip.probe/.VideoCommand `
  -a org.telesip.probe.VIDEO_COMMAND --es cmd remote_downgrade
adb shell am broadcast -n org.telesip.probe/.VideoCommand `
  -a org.telesip.probe.VIDEO_COMMAND --es cmd direct_upgrade
adb shell am broadcast -n org.telesip.probe/.VideoCommand `
  -a org.telesip.probe.VIDEO_COMMAND --es cmd direct_downgrade
```

自动化且可用的设备可用 `cmd telecom set-phone-account-enabled org.telesip.probe/org.telesip.probe.Calls A 0` 和 `... B 0` 启用测试账户。

## 待补测

- 小米 2509FPN0BC（Android 17）和 Google Phone 以外的系统拨号器：本轮物理设备未连接，Android 17 真机结果待补。
- Android 17 独立模拟器上的回归、锁屏视频来电、真实摄像头采集、相机切换/缩放/方向、保持后恢复、会议和蓝牙外设。
- B 线路若某些系统未在 Telecom 层自动降级，探针会拒绝进入视频状态；本轮在 Google Phone 上未触发该分支，因为系统已提前降为语音。
