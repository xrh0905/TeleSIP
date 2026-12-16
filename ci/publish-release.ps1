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
$changes = if ($tag -ceq 'v0.1.2') {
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

支持单条 SIP 线路、两路通话、系统通话界面、语音信箱、后台接听、最近通话和 RTCP 质量通知。切网时在原通话内尝试恢复音频。TLS 默认验证证书，忽略证书错误会失去可靠的服务器身份验证。

使用正式发布密钥签名。若已安装开发签名的试用包，请先备妥账户配置。不同签名无法直接覆盖安装，卸载会清除应用数据。

[使用指南](https://github.com/$repo/blob/$sha/docs/使用指南.md) · [签名证书指纹](https://github.com/$repo/blob/$sha/ci/release-certificate.sha256) · [源码](https://github.com/$repo/tree/$sha)
"@
gh.exe release create $tag $asset 'release/SHA256SUMS' @options --title $title --notes $notes
