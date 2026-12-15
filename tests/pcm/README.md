# 主机 PCM 回归测试

在仓库根目录执行。Windows x64 需要 PowerShell 7.3 及以上、Android NDK 30.0.16248370、带有 x64 C++ 工具的 Visual Studio 或 Build Tools，以及 Windows SDK。脚本用 NDK Clang 生成 Windows 主机目标文件，再用本机 MSVC 和 Windows SDK 链接。

```powershell
pwsh -File native/build.ps1 -Sdk "$env:ANDROID_HOME" -Abi x86_64
pwsh -File tests/pcm/run.ps1 -Sdk "$env:ANDROID_HOME"
```

第一行按照 [原生依赖说明](../../native/README.md) 取回固定版本的源代码。若已有 `build/native/source/re/include` 和 `build/native/source/baresip/include`，直接运行第二行即可。未设置 `ANDROID_HOME` 时，把两处参数改为本机 Android SDK 路径。输出在 `build/pcm-test/`，任何编译失败或断言失败都会返回非零退出码。

测试直接包含生产代码 [pcm.c](../../engine-baresip/src/main/cpp/pcm.c)，使用上游真实头文件。主机只替代过滤器注册、分配及链表操作。输入是合成的 16 位 PCM 帧，不打开麦克风，不采集用户音频，不需要模拟器或 SIP 凭据。

- 验证 16 个 DTMF 键在 8、16、48 kHz 以及单声道和双声道中的 96 种组合。连续生成 5 帧，每帧 20 ms，测量两个目标频率的幅度和其他六个频率的抑制情况。
- 验证松开按键后停止发音、双声道一致、两路通话相互独立、过滤器释放后不再接受操作。
- 验证发送和接收各 480 帧的非静音计数，以及绝对幅度 255 和 256 的计数边界。

此测试覆盖带内双音合成和非静音计数。RTP telephone-event、SIP INFO、音频设备路由和实际通话仍需设备联调。
