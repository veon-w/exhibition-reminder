<#
    release.ps1 — 台灣展覽提醒:出更新版的一鍵流程

    做這些事(任何一步失敗都會中止;還沒 commit 前失敗會把版本號還原,重跑不會跳號):
      0. 發佈前檢查:在 main、工作區乾淨、先和遠端同步
         (避免 push 被拒,也避免把沒說明的修改夾帶進 release commit)
      1. 把 app/build.gradle.kts 的 versionCode +1(versionName 可用參數指定)
      2. 跑單元測試並建置 release APK(同一次 Gradle 呼叫),內建正確的資料網址
      3. 驗證簽章:不是 debug 金鑰,而且憑證指紋和 android\release-cert.sha256 一致
         (用錯金鑰簽的 APK 裝不上朋友的手機;找不到 apksigner 也一律中止)
      4. 有連接手機就覆蓋安裝
      5. 只 commit 版本相關的檔案並 push
      6. 打 v<版本> tag;有 gh(GitHub CLI)時順便建立 GitHub Release 並上傳 APK
      7. 更新 data/app-version.json —— app 每天同步時會讀它,有新版就提示朋友下載

    用法:
      .\release.ps1 -VersionName 1.2 -Notes "修正短期活動的提醒"   # 一般發佈
      .\release.ps1 -UpdateUrl https://...   # APK 放在別處(雲端硬碟等):app 的更新提示改指向這裡
      .\release.ps1 -SkipInstall             # 不裝到手機
      .\release.ps1 -SkipPush                # 只在本機建置:不檢查工作區、不 commit、不 push、不發佈
      .\release.ps1 -NoBump -SkipPush        # 不動版本號,只想重新建置時用

    app 內的更新提示需要一個下載網址:裝了 gh 並登入(winget install GitHub.cli → gh auth login)
    就用 GitHub Release 頁;不然就給 -UpdateUrl。兩者都沒有時照樣 commit、push、打 tag,
    只是不更新 app-version.json(朋友的 app 不會提示)。

    注意:versionCode 一定要遞增,否則手機無法覆蓋安裝。

    實作備註:
      - gradle/adb/git 把進度寫到 stderr 是正常的,所以這裡刻意不用 $ErrorActionPreference='Stop',
        而是在每個關鍵步驟明確檢查 $LASTEXITCODE。PowerShell 5.1 用 Stop 會把那些正常輸出誤判成終止錯誤。
      - 這個檔案必須存成 UTF-8 with BOM,PowerShell 5.1 才讀得懂裡面的中文。
#>
[CmdletBinding()]
param(
    [string]$VersionName,
    [string]$JsonUrl = "https://raw.githubusercontent.com/veon-w/exhibition-reminder/main/data/exhibitions.json",
    [string]$Message,
    [string]$Notes = "",
    [string]$UpdateUrl,
    [switch]$SkipInstall,
    [switch]$SkipPush,
    [switch]$NoBump
)

$ProgressPreference = 'SilentlyContinue'

$repoRoot    = Split-Path -Parent $MyInvocation.MyCommand.Path
$androidDir  = Join-Path $repoRoot 'android'
$gradleFile  = Join-Path $androidDir 'app\build.gradle.kts'
$apkPath     = Join-Path $androidDir 'app\build\outputs\apk\release\app-release.apk'
$gradlew     = Join-Path $androidDir 'gradlew.bat'
$certPin     = Join-Path $androidDir 'release-cert.sha256'
$versionJson = Join-Path $repoRoot 'data\app-version.json'

$script:originalGradle = $null   # 改版本號前的內容;commit 前失敗就寫回去
$script:committed      = $false

function Step($n, $text) { Write-Host "`n[$n] $text" -ForegroundColor Cyan }
function Ok($text)        { Write-Host "    OK  $text" -ForegroundColor Green }
function Warn($text)      { Write-Host "    !!  $text" -ForegroundColor Yellow }
function Detail($text)    { Write-Host "        $text" -ForegroundColor DarkGray }
function Show-Lines($raw, [int]$last = 12) {
    ($raw -split "`r?`n") | Where-Object { $_.Trim() } | Select-Object -Last $last | ForEach-Object { Detail $_ }
}
function Write-Utf8NoBom($path, $text) {
    [System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding $false))
}
function Die($text) {
    Write-Host "`n失敗: $text" -ForegroundColor Red
    if ($script:originalGradle -and -not $script:committed) {
        Write-Utf8NoBom $gradleFile $script:originalGradle
        Write-Host "        已還原 build.gradle.kts 的版本號,重跑不會跳號" -ForegroundColor DarkGray
    }
    exit 1
}
# 呼叫後看 $LASTEXITCODE。名字不能叫 Git:PowerShell 不分大小寫,裡面的 git 會遞迴呼叫自己
function Invoke-Git { & git -C $repoRoot @args 2>&1 | Out-String }

function Push-Main {
    $out = Invoke-Git push origin main
    if ($LASTEXITCODE -eq 0) { return $true }
    Warn 'push 被拒(可能 Actions 剛好也更新了資料),先 rebase 再重試'
    $pull = Invoke-Git pull --rebase origin main
    if ($LASTEXITCODE -ne 0) {
        Show-Lines $pull 8
        Invoke-Git rebase --abort | Out-Null
        Warn 'rebase 失敗,已退回 rebase 前的狀態。請手動 git pull --rebase 後再 git push'
        return $false
    }
    $out = Invoke-Git push origin main
    if ($LASTEXITCODE -ne 0) { Show-Lines $out 8; Warn 'push 仍然失敗,請手動處理'; return $false }
    return $true
}

if (-not (Test-Path $gradleFile)) { Die "找不到 $gradleFile,請確認腳本放在專案根目錄" }

# ---------- 0. 發佈前檢查 ----------
Step 0 '發佈前檢查'
if ($SkipPush) {
    Warn '-SkipPush:只在本機建置,不檢查工作區、不 commit、不 push、不發佈'
} else {
    # 只看已追蹤的檔案;未追蹤的不會被 commit(只 add 版本相關檔案)
    $dirty = Invoke-Git status --porcelain --untracked-files=no
    if ($LASTEXITCODE -ne 0) { Show-Lines $dirty; Die 'git status 失敗' }
    if ($dirty.Trim()) {
        Show-Lines $dirty 10
        Die '工作區有還沒 commit 的修改。請先 commit(或 stash)再發佈 —— APK 必須對得上某個 commit,release 也只會 commit 版本相關的檔案'
    }
    $branch = (Invoke-Git rev-parse --abbrev-ref HEAD).Trim()
    if ($branch -ne 'main') { Die "目前在 $branch 分支。請切到 main 再發佈(app 讀的是 main 上的資料與版本檔)" }
    $pull = Invoke-Git pull --rebase origin main
    if ($LASTEXITCODE -ne 0) {
        Show-Lines $pull 8
        Invoke-Git rebase --abort | Out-Null
        Die '和遠端同步失敗(git pull --rebase)。請手動處理後再跑'
    }
    Ok 'main 已和遠端同步,工作區乾淨'
}

# ---------- 1. 版本號 ----------
Step 1 '版本號'
$content   = [System.IO.File]::ReadAllText($gradleFile)
$codeRe    = [regex]'(versionCode\s*=\s*)(\d+)'
$nameRe    = [regex]'(versionName\s*=\s*")([^"]*)(")'
$codeMatch = $codeRe.Match($content)
$nameMatch = $nameRe.Match($content)
if (-not $codeMatch.Success) { Die 'build.gradle.kts 裡找不到 versionCode' }
if ($VersionName -and -not $nameMatch.Success) { Die 'build.gradle.kts 裡找不到 versionName,無法套用 -VersionName' }

$oldCode = [int]$codeMatch.Groups[2].Value
$oldName = if ($nameMatch.Success) { $nameMatch.Groups[2].Value } else { '(未設定)' }
$newCode = if ($NoBump) { $oldCode } else { $oldCode + 1 }
$newName = if ($VersionName) { $VersionName } else { $oldName }

# 兩個替換都對「目前的內容」重新比對:versionCode 位數改變(9→10)時,versionName 的位置不會跑掉
$updated = $content
if (-not $NoBump) { $updated = $codeRe.Replace($updated, ('${1}' + $newCode), 1) }
if ($VersionName) { $updated = $nameRe.Replace($updated, ('${1}' + $VersionName + '${3}'), 1) }
if ($updated -ne $content) {
    $script:originalGradle = $content
    Write-Utf8NoBom $gradleFile $updated
}

if ($NoBump) { Warn "-NoBump:versionCode 維持 $newCode(手機可能拒絕覆蓋安裝)" } else { Ok "versionCode $oldCode -> $newCode" }
if ($VersionName) {
    Ok "versionName $oldName -> $newName"
} elseif (-not $NoBump) {
    Warn "versionName 維持 $oldName。有功能更新時建議加 -VersionName,朋友才分得出新舊版"
}

# ---------- 2. 測試 + 建置 ----------
Step 2 '單元測試 + 建置 release APK'
$studioJbr = 'C:\Program Files\Android\Android Studio\jbr'
if (Test-Path $studioJbr) {
    $env:JAVA_HOME = $studioJbr
    Ok "JAVA_HOME = Android Studio jbr"
} else {
    Warn "找不到 Android Studio 的 jbr,沿用目前的 JAVA_HOME = $env:JAVA_HOME"
}
Detail 'gradlew testReleaseUnitTest assembleRelease ...'

# Gradle 必須在 android 目錄執行(settings.gradle.kts 在那裡)
Push-Location $androidDir
try {
    $buildRaw  = (& $gradlew testReleaseUnitTest assembleRelease "-PexpoJsonUrl=$JsonUrl" --console=plain 2>&1 | Out-String)
    $buildCode = $LASTEXITCODE
} finally {
    Pop-Location
}
($buildRaw -split "`r?`n") | Where-Object { $_ -match '^e: |FAILED|tests completed|BUILD SUCCESSFUL' } | ForEach-Object { Detail $_.Trim() }
if ($buildCode -ne 0) {
    Write-Host ''
    Show-Lines $buildRaw 20
    Die "測試或建置失敗(exit $buildCode)"
}
if (-not (Test-Path $apkPath)) { Die "建置回報成功但找不到 APK:$apkPath" }
$apkMb = [math]::Round((Get-Item $apkPath).Length / 1MB, 1)
Ok "單元測試通過,APK 產出 $apkMb MB"

# ---------- 3. 簽章 ----------
Step 3 '驗證簽章'
$sdkRoot = $env:ANDROID_SDK_ROOT
if (-not $sdkRoot) { $sdkRoot = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$apksigner = Get-ChildItem (Join-Path $sdkRoot 'build-tools\*\apksigner.bat') -ErrorAction SilentlyContinue |
             Sort-Object FullName -Descending | Select-Object -First 1
if (-not $apksigner) { Die "找不到 apksigner($sdkRoot\build-tools)。無法確認 APK 是用 release 金鑰簽的,不能發佈" }

$sig = (& $apksigner.FullName verify --print-certs $apkPath 2>&1 | Out-String)
if ($LASTEXITCODE -ne 0) { Show-Lines $sig 5; Die 'apksigner 驗證失敗(APK 沒有有效的簽章)' }
$sigLines = $sig -split "`r?`n"
$dnLine   = $sigLines | Where-Object { $_ -match 'Signer #1 certificate DN' } | Select-Object -First 1
$shaLine  = $sigLines | Where-Object { $_ -match 'Signer #1 certificate SHA-256 digest' } | Select-Object -First 1
if (-not $dnLine -or -not $shaLine) { Show-Lines $sig 5; Die 'apksigner 沒有回報簽章資訊,不能確認是哪把金鑰' }
if ($dnLine -match 'CN=Android Debug') {
    Die 'APK 是用 debug 金鑰簽的,不能拿去更新已安裝的 App。請檢查 android\keystore.properties 是否存在且內容正確'
}
$sha = ([regex]::Match($shaLine, 'digest:\s*([0-9a-fA-F]+)')).Groups[1].Value.ToLower()
if (Test-Path $certPin) {
    $pinned = ([System.IO.File]::ReadAllText($certPin)).Trim().ToLower()
    if ($pinned -ne $sha) {
        Die "簽章憑證和之前發佈的不同(預期 $pinned,實際 $sha)。用不同金鑰簽的 APK 無法覆蓋安裝在朋友的手機上"
    }
    Ok "$($dnLine.Trim())(憑證與 release-cert.sha256 一致)"
} else {
    Write-Utf8NoBom $certPin ($sha + "`n")
    Warn '第一次記錄 release 憑證指紋 → android\release-cert.sha256(之後每次發佈都會比對)'
    Ok $dnLine.Trim()
}

# ---------- 4. 安裝 ----------
Step 4 '安裝到手機'
$adb = Join-Path $sdkRoot 'platform-tools\adb.exe'
if ($SkipInstall) {
    Warn '-SkipInstall,跳過'
} elseif (-not (Test-Path $adb)) {
    Warn '找不到 adb,請手動把 APK 傳到手機安裝:'
    Detail $apkPath
} else {
    $device = ((& $adb devices 2>&1 | Out-String) -split "`r?`n") |
              Where-Object { $_ -match '^\S+\s+device$' } | Select-Object -First 1
    if (-not $device) {
        Warn '沒有連接的手機,請手動把 APK 傳到手機安裝:'
        Detail $apkPath
    } else {
        $serial = ($device -split '\s+')[0].Trim()
        Ok "裝置 $serial"
        $installRaw = (& $adb -s $serial install -r $apkPath 2>&1 | Out-String)
        if ($LASTEXITCODE -ne 0) {
            Show-Lines $installRaw
            Warn '安裝失敗。若訊息是 User rejected permissions,請到手機的 開發人員選項 開啟「USB 安裝」'
        } else {
            Ok '已覆蓋安裝(追蹤清單保留)'
        }
    }
}

if ($SkipPush) {
    Write-Host "`n完成(只在本機建置): v$newName (versionCode $newCode)" -ForegroundColor Green
    if ($script:originalGradle) { Detail '版本號的修改留在工作區,沒有 commit' }
    Detail "APK: $apkPath"
    exit 0
}

# ---------- 5. commit + push ----------
Step 5 '推送到 GitHub'
# 只 add 版本相關的檔案。以前用 git add -A,曾把沒說明的程式修改一起夾帶進 release commit。
$toAdd = @('android/app/build.gradle.kts', 'android/release-cert.sha256') |
         Where-Object { Test-Path (Join-Path $repoRoot $_) }
$addOut = Invoke-Git add -- @toAdd
if ($LASTEXITCODE -ne 0) { Show-Lines $addOut; Die 'git add 失敗' }
& git -C $repoRoot diff --cached --quiet 2>&1 | Out-Null
if ($LASTEXITCODE -eq 0) {
    Warn '沒有版本相關的變更需要 commit'
} else {
    if (-not $Message) { $Message = "release: v$newName (versionCode $newCode)" }
    $commitRaw = Invoke-Git commit -q -m $Message
    if ($LASTEXITCODE -ne 0) {
        Show-Lines $commitRaw
        Die 'commit 失敗。若被 pre-commit hook 擋下,請照它印出的指示修正 git 身分'
    }
    $script:committed = $true
    Ok "commit:$Message"
    if (-not (Push-Main)) {
        Write-Host "`n版本 commit 已在本機建立,但沒推上去。請手動 git pull --rebase、git push,再補打 tag、更新 app-version.json" -ForegroundColor Red
        exit 1
    }
    Ok '已推上 GitHub'
}

if ($NoBump) {
    Write-Host "`n完成: v$newName (versionCode $newCode)(-NoBump:不打 tag、不更新 app 內的更新提示)" -ForegroundColor Green
    Detail "APK: $apkPath"
    exit 0
}

# ---------- 6. tag / GitHub Release ----------
Step 6 '打 tag、建立 GitHub Release'
$headSha = (Invoke-Git rev-parse HEAD).Trim()
$tag = "v$newName"
& git -C $repoRoot rev-parse -q --verify "refs/tags/$tag" 2>&1 | Out-Null
if ($LASTEXITCODE -eq 0) { $tag = "v$newName-build$newCode" }   # 同一個版本名稱發過了

$remote   = (Invoke-Git remote get-url origin).Trim()
$repoSlug = ([regex]::Match($remote, 'github\.com[:/](.+?)(\.git)?$')).Groups[1].Value
$releaseUrl = $null
$gh = Get-Command gh -ErrorAction SilentlyContinue
$ghReady = $false
if ($gh -and $repoSlug) {
    & gh auth status 2>&1 | Out-Null
    $ghReady = ($LASTEXITCODE -eq 0)
    if (-not $ghReady) { Warn 'gh 還沒登入(gh auth login),改用 git tag,不建立 GitHub Release' }
} else {
    Warn '沒有安裝 gh(GitHub CLI):改用 git tag,不建立 GitHub Release'
}

if ($ghReady) {
    $asset = Join-Path $env:TEMP "expo-reminder-v$newName.apk"
    Copy-Item $apkPath $asset -Force
    $relNotes = if ($Notes) { $Notes } else { "v$newName" }
    $relOut = (& gh release create $tag $asset --repo $repoSlug --target $headSha --title "v$newName" --notes $relNotes 2>&1 | Out-String)
    if ($LASTEXITCODE -eq 0) {
        $releaseUrl = "https://github.com/$repoSlug/releases/tag/$tag"
        Ok "GitHub Release:$releaseUrl"
        Invoke-Git fetch --tags -q | Out-Null
    } else {
        Show-Lines $relOut 6
        Warn '建立 GitHub Release 失敗,改用 git tag'
        $ghReady = $false
    }
}
if (-not $ghReady) {
    $tagOut = Invoke-Git tag -a $tag -m "v$newName (versionCode $newCode)" $headSha
    if ($LASTEXITCODE -ne 0) { Show-Lines $tagOut 4; Warn "建立 tag $tag 失敗" }
    else {
        $tagPush = Invoke-Git push origin $tag
        if ($LASTEXITCODE -eq 0) { Ok "tag $tag" } else { Show-Lines $tagPush 4; Warn "tag $tag 推送失敗,請手動 git push origin $tag" }
    }
}

# ---------- 7. app 內的更新提示 ----------
Step 7 '更新 app 內的更新提示(data/app-version.json)'
$url = if ($UpdateUrl) { $UpdateUrl } else { $releaseUrl }
if (-not $url) {
    Warn '沒有下載網址(沒有 GitHub Release,也沒給 -UpdateUrl),這次不更新 app-version.json,朋友的 app 不會提示更新'
    Detail "要提示的話:把 APK 放到朋友下載得到的地方,手動編輯 data\app-version.json"
    Detail "(versionCode $newCode、versionName $newName、url 填下載網址)後 commit、push。"
    Detail '裝好 gh 並執行 gh auth login 之後,下次發佈會自動建立 GitHub Release 並更新它'
} else {
    $info = [ordered]@{
        versionCode = $newCode
        versionName = $newName
        url         = $url
        notes       = $Notes
        publishedAt = (Get-Date).ToString("yyyy-MM-dd'T'HH:mm:sszzz")
    }
    Write-Utf8NoBom $versionJson (($info | ConvertTo-Json) + "`n")
    $addOut = Invoke-Git add -- 'data/app-version.json'
    $commitRaw = Invoke-Git commit -q -m "release: v$newName app-version.json"
    if ($LASTEXITCODE -ne 0) {
        Show-Lines $commitRaw
        Warn 'app-version.json 的 commit 失敗,請手動 commit、push'
    } elseif (Push-Main) {
        Ok "app-version.json → v$newName($url)"
    }
}

Write-Host "`n完成: v$newName (versionCode $newCode)" -ForegroundColor Green
Detail "APK: $apkPath"
