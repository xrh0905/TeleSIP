#requires -Version 7.3
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$tag = $env:RELEASE_TAG
$repo = $env:GITHUB_REPOSITORY
$sha = $env:GITHUB_SHA
$manual = $env:GITHUB_EVENT_NAME -eq 'workflow_dispatch' -and $env:GITHUB_REF -eq 'refs/heads/main'
$pushed = $env:GITHUB_EVENT_NAME -eq 'push' -and $env:GITHUB_REF -ceq "refs/tags/$tag"
if ($env:GITHUB_ACTIONS -ne 'true' -or !($manual -or $pushed) -or !$env:GH_TOKEN -or
    $tag -cnotmatch '^v[A-Za-z0-9][A-Za-z0-9.+_-]*$' -or $sha -notmatch '^[0-9a-f]{40}$') {
    throw 'Expected a release run for a validated v* tag.'
}

# Never attach binaries to a tag that belongs to a different commit.
$refs = gh.exe api "repos/$repo/git/matching-refs/tags/$tag" | ConvertFrom-Json
$ref = $refs | Where-Object { $_.ref -ceq "refs/tags/$tag" }
$options = @('--repo', $repo)
if ($ref) {
    $target = $ref.object
    while ($target.type -eq 'tag') {
        $tagObject = gh.exe api "repos/$repo/git/tags/$($target.sha)" | ConvertFrom-Json
        $target = $tagObject.object
    }
    if ($target.type -ne 'commit' -or $target.sha -ne $sha) {
        throw 'The requested tag points to a different commit.'
    }
    $options += '--verify-tag'
} elseif ($manual) {
    $options += '--target', $sha
} else {
    throw 'The pushed tag no longer exists.'
}

$asset = 'release/TeleSIP.apk'
$title = "TeleSIP $tag"
if ($tag.Contains('-')) { $options += '--prerelease', '--latest=false' }
$changes = if ($tag -ceq 'v0.2.2') {
    @"
### 来电兼容性修复

- 修复 SIP 服务器信令使用 IPv6、而 SDP 媒体连接地址为 IPv4 域名时，来电被错误拒绝并返回 `488 Not Acceptable Here`、直接转入语音信箱的问题。现在来电可正常振铃、显示主叫名称并接听。
- 新增 baresip 补丁，在呼叫分配阶段解析 SDP Connection 中的域名，按 SDP 声明的地址族选择本机媒体地址；修复 0.2.1 仅处理 SDP 解码、遗漏呼叫分配前置解析的问题。

可从 v0.1.0 至 v0.2.1 正式版直接覆盖升级。无需清除数据或重新填写账户。
"@
} elseif ($tag -ceq 'v0.2.1') {
    @"
### 媒体兼容性修复

- 修复 SIP 服务器在 SDP 中使用域名填写媒体连接地址时（例如 FreeSWITCH 的 `ext-rtp-ip` 为域名），接通后无法建立 RTP、听不到声音的问题。客户端现在按地址族解析 SDP 连接地址域名。
- 服务端要求强制 SRTP 时，请在账户“音频与安全”中将媒体加密设为“强制使用 SRTP”；仅在服务端允许可选 SRTP 时才使用“无”或“优先使用 SRTP”。

可从 v0.1.0 至 v0.2.0 正式版直接覆盖升级。无需清除数据或重新填写账户。
"@
} elseif ($tag -ceq 'v0.2.0') {
    @"
### 视频通话

- 支持 H.264 与 VP8 双向视频通话、系统电话界面视频来电与呼出、本地预览和远端画面；视频固定 640×360、约 15 帧/秒和 600 kbit/s，本地预览按摄像头方向正向显示。
- “视频通话”开关默认关闭。可在账户设置的“音频与安全”中开启；开启后系统线路声明视频能力，拨号盘显示视频呼出按钮。关闭时线路仅声明语音能力，拨号盘隐藏视频按钮。
- 缺少相机权限时仍可接听视频来电，但只接收远端画面、不发送本地视频。
- 支持本地或远端将视频通话降级为纯语音；降级后保持纯语音直到通话结束，本版不支持从音频通话升级到视频或暂停视频。
- 视频在保持、失去焦点、降级和媒体恢复期间暂停采集与显示，恢复后重新启动并请求关键帧。Android 17 从后台接听时若系统限制相机前台服务，通话回退到通话类型前台服务，保持音频和远端视频；本地摄像头可能需将 TeleSIP 置于前台后才可用。

可从 v0.1.0、v0.1.1、v0.1.2、v0.1.3、v0.1.4 或 v0.1.5 正式版直接覆盖升级。无需清除数据或重新填写账户；升级后“视频通话”默认关闭，可在账户设置中手动开启。
"@
} elseif ($tag -ceq 'v0.1.5') {
    @"
### 网页电话链接

- 注册 tel:、sip:、sips: 的浏览器链接入口（ACTION_VIEW + BROWSABLE），网页中的电话链接可选择由 TeleSIP 打开并跳转到拨号盘。
- 浏览器传入的号码按 URI 解码后填入拨号盘，并沿用外部来源确认流程：确认后才会呼出，网页不能直接发起通话。
- 浏览器打开这类链接时，Android 可能在系统拨号盘与 TeleSIP 之间显示选择器，由用户选择或设为默认。

可从 v0.1.0、v0.1.1、v0.1.2、v0.1.3 或 v0.1.4 正式版直接覆盖升级。无需清除数据或重新填写账户。
"@
} elseif ($tag -ceq 'v0.1.4') {
    @"
### 拨号与后拨

- 含 P/W 的号码呼出前不再二次确认；应用内不再提供 W 确认 fallback，W 仅由系统电话界面确认，且等待不再 60 秒超时，随通话结束、拒绝或手动按键清理剩余序列。
- 粘贴的号码、联系人选择器（单号或多号选择后）及最近通话选择的号码不再二次确认；最近通话选择不再显示拨号盘核对小字。
- 语音信箱号码允许保存 P/W 等后拨序列，拨打时完整执行。

### 响铃改向

- 系统电话应用提供响铃改向操作时，TeleSIP 会用 SIP 302 将未接听的来电指向选定号码或 SIP 地址，并转换为当前账户的 SIP URI。

可从 v0.1.0、v0.1.1、v0.1.2 或 v0.1.3 正式版直接覆盖升级。无需清除数据或重新填写账户。
"@
} elseif ($tag -ceq 'v0.1.3') {
    @"
### 通话质量报告

- 通知标题行不再显示码率或 HD（HD 仍通过系统通话属性提供给系统电话应用）；当前码率（kbit/s）移到抖动明细行。
- 修复上行丢包、往返时间和上行抖动在媒体中继使用独立 RTCP 报告者 SSRC 时一直显示“暂无数据”的问题；重复报告保留上次样本。对端完全不发送 RTCP 时这些字段仍显示“暂无数据”。

### 早期媒体

- 早期媒体阶段也会显示协商编码及其系统通话属性，但不显示质量统计。
- 在保持麦克风关闭的前提下发送由协商编码器生成的静音 RTP，维持 NAT 映射和对称 RTP，修复听不到早期媒体的问题。

### 后台接听

- 修复系统或厂商省电策略强制停止应用后，重新打开应用会误判为用户主动关闭后台接听并提示重试的问题。开关不再被自动关闭，重新打开应用会按已保存的开启状态自动恢复监听。
- 后台接听开启且应用仍受电池优化或后台限制时，设置页会提示进入系统电池设置；小米手机还需开启自启动并将省电策略设为无限制。
- 系统强行停止后，在重新打开应用前 Android 仍可能阻止后台启动，因此长时间息屏接听需要允许 TeleSIP 无限制运行。

可从 v0.1.0、v0.1.1 或 v0.1.2 正式版直接覆盖升级。无需清除数据或重新填写账户。
"@
} elseif ($tag -ceq 'v0.1.2') {
    @"
### 线路修复

- 修复清除应用数据后，重新配置账户时系统电话列表可能出现多个 TeleSIP 选项的问题。
- 在 Android 15 及以上版本，解锁并打开应用后会核对当前用户的 TeleSIP 线路。仅清理已失效的旧线路，保留现用线路、启用状态和其他应用的电话账户。配置读取失败时跳过清理。

### 语音与通话状态

- 增大接收音频缓冲并预蓄发送帧，降低 Opus 编码复杂度，减轻 Opus、G.722 与 G.711 通话中的卡顿和丢帧。
- 不再把线路名称、编码或通话阶段拼成“TeleSIP · 早期媒体呼叫”一类状态提示。拨号、回铃、早期媒体和普通通话由系统显示原生线路或应用标识，保持、对方保持和正在恢复音频时只显示简短状态；编码、HD、码率和质量统计继续在通话属性和独立通知中展示。

可从 v0.1.0 或 v0.1.1 正式版直接覆盖升级。无需清除数据或重新填写账户。
"@
} elseif ($tag -ceq 'v0.1.1') {
    @"
### 本版改进

- 修复同时启用多种编码时跳过 Opus 和 G.722 的问题，按用户偏好选择双方共同支持的发送编码。
- 向 Android 提供通话编码、码率及 HD 标识。G.722 和宽带以上的 Opus 通话会标记 HD，窄带 Opus 仍可正确区分。通话通知同步显示 HD 和码率。
- 国际号码按国家码分组，保留分机、特服码、SIP 地址和后拨按键。
- 增加对外 SIP 显示名称、本机线路名称、线路简述、图标和高亮色。系统可读取来电名称、简短状态与通话指标，具体显示由拨号器决定。
- 后台接听和通话通知分开设置。主页和待机通知可切换本线路免打扰，新来电回复忙线。要停止待机，请在设置里关闭后台接听。

v0.1.0 正式版可以直接覆盖升级。
"@
} else { '' }
$notes = @"
适用于 Android 14 及以上的 arm64-v8a 和 x86_64 设备，主要面向 Android 17。下载 TeleSIP.apk 后使用 SHA256SUMS 核对文件。

$changes

支持单条 SIP 线路、两路语音或视频通话、系统通话界面、语音信箱、后台接听、最近通话和 RTCP 质量通知。切网时在原通话内尝试恢复音频和视频。TLS 默认验证证书，忽略证书错误会失去可靠的服务器身份验证。

使用正式发布密钥签名。若已安装开发签名的试用包，请先备妥账户配置。不同签名无法直接覆盖安装，卸载会清除应用数据。

[使用指南](https://github.com/$repo/blob/$sha/docs/使用指南.md) · [签名证书指纹](https://github.com/$repo/blob/$sha/ci/release-certificate.sha256) · [源码](https://github.com/$repo/tree/$sha)
"@
gh.exe release create $tag $asset 'release/SHA256SUMS' @options --title $title --notes $notes
