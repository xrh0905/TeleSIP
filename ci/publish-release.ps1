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
$notes = @"
适用于 Android 14 及以上的 arm64-v8a 和 x86_64 设备，主要面向 Android 17。下载 TeleSIP.apk 后使用 SHA256SUMS 核对文件。

支持单条 SIP 线路、两路通话、系统通话界面、语音信箱、后台接听、最近通话和 RTCP 质量通知。切网时在原通话内尝试恢复音频。TLS 默认验证证书，忽略证书错误会失去可靠的服务器身份验证。

使用正式发布密钥签名。若已安装开发签名的试用包，请先备妥账户配置。不同签名无法直接覆盖安装，卸载会清除应用数据。

[使用指南](https://github.com/$repo/blob/$sha/docs/使用指南.md) · [签名证书指纹](https://github.com/$repo/blob/$sha/ci/release-certificate.sha256) · [源码](https://github.com/$repo/tree/$sha)
"@
gh.exe release create $tag $asset 'release/SHA256SUMS' @options --title $title --notes $notes
