# =============================================================================
# P26 双引擎 E2E —— 校验 SpringAI Alibaba 主线 / 自研状态机在同一套接口下均可工作
# -----------------------------------------------------------------------------
# 用法：
#   pwsh -File scripts\e2e-agent-engine.ps1 -Engine self-built
#   pwsh -File scripts\e2e-agent-engine.ps1 -Engine spring-ai-alibaba -SkipDemo
# 参数：
#   -Engine     spring-ai-alibaba | self-built，目标引擎（默认 spring-ai-alibaba）
#   -SkipSwitch 跳过 Nacos 热切换（假定当前已是目标引擎，仍会断言）
#   -SkipDemo   跳过 scripts\e2e-demo.ps1 全链路（仅跑引擎/接口/诊断链路快检）
#   -Base       网关地址，默认 http://localhost:18180
#   -Nacos      Nacos 地址，默认 http://127.0.0.1:18848
# 流程：健康检查 -> 记录 Nacos 原配置 -> 热切换 engine-mode -> 断言 ENGINE 步骤与
#       fallback=false -> 断言进程未重启 -> 登录/建会话/RAG 问答 -> P25 诊断链路
#       (status/root-causes) -> 可选跑 e2e-demo 全链路 -> 恢复 Nacos 原配置 -> 汇总
# 兼容：PowerShell 5.1（禁用 && / ||，中文请求体写 UTF-8 无 BOM 临时文件）
# =============================================================================
param(
    [ValidateSet('spring-ai-alibaba','self-built')]
    [string]$Engine = 'spring-ai-alibaba',
    [switch]$SkipSwitch,
    [switch]$SkipDemo,
    [string]$Base = 'http://localhost:18180',
    [string]$Nacos = 'http://127.0.0.1:18848'
)

$ErrorActionPreference = 'Continue'
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Definition
$root      = Split-Path -Parent $scriptDir
$userId    = 'alice'
$password  = 'rag123456'
$fp        = 'p26-engine-e2e-fp'
$dataId    = 'rag-gateway.yaml'
$group     = 'DEFAULT_GROUP'
$script:token = $null
$tmp = Join-Path $env:TEMP 'rag_p26_engine'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$script:Results = New-Object System.Collections.ArrayList

function Step-Result {
    param([string]$Name, [bool]$Pass, [string]$Detail)
    [void]$script:Results.Add([pscustomobject]@{ Name = $Name; Pass = $Pass; Detail = $Detail })
    $mark = if ($Pass) { 'PASS' } else { 'FAIL' }
    Write-Host ('[P26] [{0}] {1} -- {2}' -f $mark, $Name, $Detail)
}

function Read-JsonFile {
    param([string]$Path)
    if (-not (Test-Path $Path)) { return $null }
    $text = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    if ([string]::IsNullOrWhiteSpace($text)) { return $null }
    try { return ($text | ConvertFrom-Json) } catch { return $null }
}

function Get-Api {
    param([string]$Path)
    $out = Join-Path $tmp ('out_' + [guid]::NewGuid().ToString('N') + '.json')
    & curl.exe -s -X GET ($Base + $Path) -H ('X-Auth-Token: ' + $script:token) -H ('X-Device-Fingerprint: ' + $fp) -o $out
    return Read-JsonFile $out
}

function Post-Api {
    param([string]$Path, $BodyObject)
    $json     = $BodyObject | ConvertTo-Json -Compress
    $bodyFile = Join-Path $tmp ('body_' + [guid]::NewGuid().ToString('N') + '.json')
    $out      = Join-Path $tmp ('out_' + [guid]::NewGuid().ToString('N') + '.json')
    [System.IO.File]::WriteAllText($bodyFile, $json, (New-Object System.Text.UTF8Encoding($false)))
    & curl.exe -s -X POST ($Base + $Path) -H 'Content-Type: application/json' -H ('X-Auth-Token: ' + $script:token) -H ('X-Device-Fingerprint: ' + $fp) --data-binary ('@' + $bodyFile) -o $out
    Remove-Item $bodyFile -ErrorAction SilentlyContinue
    return Read-JsonFile $out
}

function Get-NacosContent {
    try {
        $r = Invoke-WebRequest -Uri ($Nacos + '/nacos/v1/cs/configs?dataId=' + $dataId + '&group=' + $group) -TimeoutSec 20 -UseBasicParsing
        if ($r.StatusCode -eq 200) { return [string]$r.Content }
        return ''
    } catch { return '' }
}

function Set-NacosContent {
    param([string]$Content)
    try {
        $r = Invoke-WebRequest -Uri ($Nacos + '/nacos/v1/cs/configs') -Method Post -Body @{ dataId = $dataId; group = $group; content = $Content } -TimeoutSec 20 -UseBasicParsing
        return ($r.StatusCode -eq 200 -and ([string]$r.Content).Trim() -eq 'true')
    } catch { return $false }
}

function Remove-NacosConfig {
    try {
        $r = Invoke-WebRequest -Uri ($Nacos + '/nacos/v1/cs/configs?dataId=' + $dataId + '&group=' + $group) -Method Delete -TimeoutSec 20 -UseBasicParsing
        return ($r.StatusCode -eq 200)
    } catch { return $false }
}

function Get-GatewayPid {
    try { return (Get-NetTCPConnection -State Listen -LocalPort 18180 -ErrorAction Stop).OwningProcess } catch { return 0 }
}

Write-Host ('[P26] ===== 双引擎 E2E 开始：engine=' + $Engine + ' base=' + $Base + ' =====')
$pidBefore = Get-GatewayPid
$originalContent = Get-NacosContent
$hadOriginal = -not [string]::IsNullOrWhiteSpace($originalContent)
Write-Host ('[P26] Nacos 原配置长度={0}（存在={1}） gateway pid={2}' -f $originalContent.Length, $hadOriginal, $pidBefore)

$switched = $false
try {
    # 1) 健康检查
    $health = $null
    try {
        $hout = Join-Path $tmp 'health.json'
        & curl.exe -s -X GET ($Base + '/api/health') -o $hout
        $health = Read-JsonFile $hout
    } catch { }
    $healthStatus = $null
    if ($null -ne $health -and $null -ne $health.data) { $healthStatus = $health.data.status }
    if ($null -eq $healthStatus -and $null -ne $health) { $healthStatus = $health.status }
    $healthOk = ($healthStatus -eq 'UP')
    Step-Result '网关健康检查' $healthOk ('status=' + $healthStatus)

    # 2) Nacos 热切换
    if (-not $SkipSwitch) {
        $content = 'rag.agent.engine-mode: ' + $Engine + "`n"
        $published = Set-NacosContent $content
        $switched = $published
        Step-Result ('Nacos 热切换 engine-mode=' + $Engine) $published ('dataId=' + $dataId)
        Start-Sleep -Seconds 6
    } else {
        Write-Host '[P26] 跳过 Nacos 发布（-SkipSwitch），直接按当前进程配置断言。'
    }

    # 3) 登录 + 建会话
    $loginBody = @{ userId = $userId; password = $password }
    $loginJson = $loginBody | ConvertTo-Json -Compress
    $loginFile = Join-Path $tmp 'login.json'
    [System.IO.File]::WriteAllText($loginFile, $loginJson, (New-Object System.Text.UTF8Encoding($false)))
    $lout = Join-Path $tmp 'login.out'
    & curl.exe -s -X POST ($Base + '/api/auth/login') -H 'Content-Type: application/json' -H ('X-Device-Fingerprint: ' + $fp) --data-binary ('@' + $loginFile) -o $lout
    $login = Read-JsonFile $lout
    if ($null -ne $login -and $login.code -eq 0) { $script:token = $login.data.token }
    Step-Result '登录' ($null -ne $script:token) ('userId=' + $userId)

    $session = Post-Api '/api/sessions' @{ userId = $userId; title = ('P26 ' + $Engine + ' 引擎验证') }
    $sid = $null
    if ($null -ne $session -and $session.code -eq 0) { $sid = $session.data.sessionId }
    Step-Result '创建会话' ($null -ne $sid) ('sessionId=' + $sid)

    # 4) RAG 问答：断言引擎标识 + 无回退 + 有答案
    $chat = Post-Api '/api/chat' @{ sessionId = $sid; message = '请假的流程是什么？' }
    $engineStep = $null
    $hasAnswer = $false
    if ($null -ne $chat -and $null -ne $chat.data) {
        foreach ($st in $chat.data.agentSteps) {
            if ($st.type -eq 'ENGINE') { $engineStep = $st.detail }
            if ($st.type -eq 'ANSWER') { $hasAnswer = $true }
        }
    }
    $engineOk = ($null -ne $engineStep -and $engineStep.engine -eq $Engine -and $engineStep.fallback -eq $false)
    Step-Result 'ENGINE 步骤命中目标引擎' $engineOk ('detail=' + ($engineStep | ConvertTo-Json -Compress))
    $replyOk = ($null -ne $chat -and -not [string]::IsNullOrWhiteSpace([string]$chat.data.reply) -and $hasAnswer)
    Step-Result 'RAG 问答有答案' $replyOk ('replyLen=' + $(if ($null -ne $chat -and $null -ne $chat.data) { ([string]$chat.data.reply).Length } else { 0 }))

    # 5) 进程未重启（热切换有效性）
    $pidAfter = Get-GatewayPid
    $pidOk = ($pidBefore -gt 0 -and $pidBefore -eq $pidAfter)
    Step-Result '热切换未重启进程' $pidOk ('before=' + $pidBefore + ' after=' + $pidAfter)

    # 6) P25 诊断链路可用（status + root-causes）
    $diag = Get-Api '/api/kb/diagnose/status'
    $diagOk = ($null -ne $diag -and $diag.code -eq 0 -and $null -ne $diag.data)
    Step-Result 'P25 诊断 status' $diagOk ('code=' + $(if ($null -ne $diag) { $diag.code } else { 'null' }))
    $rc = Get-Api '/api/kb/diagnose/root-causes'
    $rcCount = 0
    if ($null -ne $rc -and $null -ne $rc.data -and $null -ne $rc.data.rootCauses) { $rcCount = @($rc.data.rootCauses).Count }
    Step-Result 'P25 根因字典' ($null -ne $rc -and $rc.code -eq 0 -and $rcCount -gt 0) ('rootCauses=' + $rcCount)

    # 7) 可选全链路 E2E
    if (-not $SkipDemo) {
        Write-Host '[P26] 运行 scripts/e2e-demo.ps1 全链路（约 2-4 分钟）...'
        & pwsh -NoProfile -ExecutionPolicy Bypass -File (Join-Path $scriptDir 'e2e-demo.ps1')
        $demoExit = $LASTEXITCODE
        Step-Result 'e2e-demo 全链路' ($demoExit -eq 0) ('exit=' + $demoExit)
    } else {
        Write-Host '[P26] 跳过 e2e-demo 全链路（-SkipDemo）。'
    }
} finally {
    # 8) 恢复 Nacos 原配置（存在则回写原内容，不存在则删除本次创建的 dataId）
    if ($switched) {
        $restored = $false
        if ($hadOriginal) {
            $restored = Set-NacosContent $originalContent
        } else {
            $restored = Remove-NacosConfig
        }
        Step-Result '恢复 Nacos 原配置' $restored ('hadOriginal=' + $hadOriginal)
    }
}

Write-Host '[P26] ===== 汇总 ====='
$passCount = ($script:Results | Where-Object { $_.Pass }).Count
$failCount = ($script:Results | Where-Object { -not $_.Pass }).Count
foreach ($r in $script:Results) {
    $mark = if ($r.Pass) { 'PASS' } else { 'FAIL' }
    Write-Host ('[P26]   {0,-30} {1}' -f $r.Name, $mark)
}
Write-Host ('[P26] engine={0} 合计: PASS={1} FAIL={2}' -f $Engine, $passCount, $failCount)
if ($failCount -eq 0) { Write-Host '[P26] 全部通过。'; exit 0 } else { Write-Host '[P26] 存在失败用例。'; exit 1 }
