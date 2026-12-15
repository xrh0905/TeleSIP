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

if (Test-Path -LiteralPath 'release/TeleSIP-test.apk') {
    $asset = 'release/TeleSIP-test.apk'
    $title = "TeleSIP $tag · 测试版（临时签名）"
    $notes = '仅供试用。此 APK 使用本次构建的临时开发密钥签名。不同构建可能无法覆盖安装，卸载会清除本地配置。'
    $options += '--prerelease', '--latest=false'
} else {
    $asset = 'release/TeleSIP.apk'
    $title = "TeleSIP $tag"
    $notes = '使用维护者配置的 Android 发布密钥签名。'
    if ($tag.Contains('-')) { $options += '--prerelease', '--latest=false' }
}
$notes += " 支持 Android 14 及以上的 arm64-v8a 和 x86_64。提交 $sha。请用 SHA256SUMS 核对文件。"
gh.exe release create $tag $asset 'release/SHA256SUMS' @options --title $title --notes $notes
