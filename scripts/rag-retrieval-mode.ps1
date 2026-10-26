<#
.SYNOPSIS
  P8 检索模式运维脚本（Windows PowerShell 7）：查看检索模式 / 一键开关混合检索与重排 / Nacos 动态下发检索参数。

.DESCRIPTION
  P8 检索链路（全部参数支持 Nacos 热刷新，改完即生效、无需重启）：
    hybrid.enabled=true  -> 向量召回 + BM25 召回 -> 融合(rrf|weighted) -> 重排(bge-m3) -> top-n
    hybrid.enabled=false -> 纯向量（P7 基线，自动降级路径之一）
    rerank.enabled=false -> 保留融合召回，只关精排（第二级降级）

  生效方式：
    - 一键开关：.\scripts\rag-retrieval-mode.ps1 -Mode hybrid-off
      -> 通过 Nacos v1 接口发布 rag.retrieval.hybrid.enabled=false，服务端打印
         '[RetrievalConfig] 配置热刷新生效（免重启）' 后，下一请求立即走纯向量。
    - 任意参数：.\scripts\rag-retrieval-mode.ps1 -Mode publish -Set 'rag.retrieval.vector.top-k=30','rag.retrieval.fusion.strategy=weighted'
    - 查看状态：.\scripts\rag-retrieval-mode.ps1 -Mode status

  脚本只维护自己的一段「受管配置块」（末尾以注释标记），不会破坏 Nacos 中已有内容。

.PARAMETER Mode
  status | hybrid-on | hybrid-off | rerank-on | rerank-off | publish

.PARAMETER Set
  publish 模式下的键值对数组，格式 'rag.retrieval.xxx=值'。

.PARAMETER NacosAddr
  Nacos 地址，默认 $env:NACOS_DOCKER_ADDR 或 127.0.0.1:18848。

.PARAMETER DataId
  目标配置，默认 rag-gateway.yaml（gateway 单进程读取）；rag 独立进程用 rag-rag.yaml。

.PARAMETER BaseUrl
  gateway 地址，默认 http://127.0.0.1:18180（仅 status 用于健康探测）。

.EXAMPLE
  .\scripts\rag-retrieval-mode.ps1 -Mode status

.EXAMPLE
  .\scripts\rag-retrieval-mode.ps1 -Mode hybrid-off

.EXAMPLE
  .\scripts\rag-retrieval-mode.ps1 -Mode publish -Set 'rag.retrieval.rerank.top-n=8'
#>
[CmdletBinding()]
param(
    [ValidateSet('status', 'hybrid-on', 'hybrid-off', 'rerank-on', 'rerank-off', 'publish', 'reset')]
    [string]$Mode = 'status',
    [string[]]$Set,
    [string]$NacosAddr,
    [string]$DataId = 'rag-gateway.yaml',
    [string]$BaseUrl = 'http://127.0.0.1:18180'
)

$ErrorActionPreference = 'Stop'

# 受管配置块标记（重复下发时整体替换，避免键值堆积）
$script:BeginMark = '# >>> P8 retrieval-mode.ps1 managed block (auto-replaced) >>>'
$script:EndMark = '# <<< P8 retrieval-mode.ps1 managed block <<<'

# 可热刷新的检索参数清单（与 RetrievalParams.KEY_* 一一对应）
$script:KnownKeys = @(
    'rag.retrieval.hybrid.enabled',
    'rag.retrieval.vector.top-k',
    'rag.retrieval.bm25.top-k',
    'rag.retrieval.fusion.strategy',
    'rag.retrieval.fusion.alpha',
    'rag.retrieval.fusion.beta',
    'rag.retrieval.rrf-k',
    'rag.retrieval.rerank.enabled',
    'rag.retrieval.rerank.model',
    'rag.retrieval.rerank.top-n',
    'rag.retrieval.rerank.max-candidates',
    'rag.retrieval.rerank.breaker-threshold',
    'rag.retrieval.rerank.breaker-cooldown-seconds',
    'rag.retrieval.fallback.vector-only',
    'rag.retrieval.reranker'
)

# 默认值（与三份 application.yml 的 P8 段一致；status 用于展示「未下发时的生效值」）
$script:Defaults = [ordered]@{
    'rag.retrieval.hybrid.enabled'                  = 'true'
    'rag.retrieval.vector.top-k'                    = '20'
    'rag.retrieval.bm25.top-k'                      = '20'
    'rag.retrieval.fusion.strategy'                 = 'rrf'
    'rag.retrieval.fusion.alpha'                    = '0.5'
    'rag.retrieval.fusion.beta'                     = '0.5'
    'rag.retrieval.rrf-k'                           = '60'
    'rag.retrieval.rerank.enabled'                  = 'true'
    'rag.retrieval.rerank.model'                    = 'bge-m3'
    'rag.retrieval.rerank.top-n'                    = '5'
    'rag.retrieval.rerank.max-candidates'           = '20'
    'rag.retrieval.rerank.breaker-threshold'        = '3'
    'rag.retrieval.rerank.breaker-cooldown-seconds' = '30'
    'rag.retrieval.fallback.vector-only'            = 'true'
    'rag.retrieval.reranker'                        = 'demo'
}

$nacosBase = 'http://' + ($(if ($NacosAddr) { $NacosAddr } elseif ($env:NACOS_DOCKER_ADDR) { $env:NACOS_DOCKER_ADDR } else { '127.0.0.1:18848' }))

function Get-NacosConfig([string]$base, [string]$dataId) {
    $url = "$base/nacos/v1/cs/configs?dataId=$dataId&group=DEFAULT_GROUP&tenant="
    try {
        return [string](Invoke-RestMethod -Uri $url -TimeoutSec 5 -ErrorAction Stop)
    } catch {
        return $null
    }
}

function Set-NacosConfig([string]$base, [string]$dataId, [string]$content) {
    $body = @{ dataId = $dataId; group = 'DEFAULT_GROUP'; tenant = ''; type = 'yaml'; content = $content }
    $resp = Invoke-RestMethod -Uri "$base/nacos/v1/cs/configs" -Method Post -Body $body -TimeoutSec 8 -ErrorAction Stop
    return ($resp -eq $true -or "$resp" -eq 'true')
}

# 从配置文本中解析受管块的键值（返回 ordered hashtable）
function Read-ManagedBlock([string]$content) {
    $result = [ordered]@{}
    if ([string]::IsNullOrWhiteSpace($content)) { return $result }
    $inBlock = $false
    foreach ($line in ($content -split "`r?`n")) {
        if ($line.Trim() -eq $script:BeginMark) { $inBlock = $true; continue }
        if ($line.Trim() -eq $script:EndMark) { break }
        if ($inBlock -and $line -match '^\s*([\w\.\-]+)\s*:\s*(.*)$') {
            $result[$matches[1].Trim()] = $matches[2].Trim()
        }
    }
    return $result
}

# 去掉旧受管块，保留其余内容
function Remove-ManagedBlock([string]$content) {
    if ([string]::IsNullOrWhiteSpace($content)) { return '' }
    $out = New-Object System.Collections.Generic.List[string]
    $inBlock = $false
    foreach ($line in ($content -split "`r?`n")) {
        if ($line.Trim() -eq $script:BeginMark) { $inBlock = $true; continue }
        if ($line.Trim() -eq $script:EndMark) { $inBlock = $false; continue }
        if (-not $inBlock) { $out.Add($line) }
    }
    return (($out -join "`n").TrimEnd())
}

# 计算「当前生效值」：受管块 > 根级点号键 > 默认值
function Resolve-Effective([string]$content, [string]$key) {
    $managed = Read-ManagedBlock $content
    if ($managed.Contains($key)) { return $managed[$key] }
    if (-not [string]::IsNullOrWhiteSpace($content)) {
        foreach ($line in ($content -split "`r?`n")) {
            if ($line -match ('^\s*' + [regex]::Escape($key) + '\s*:\s*(.+)$')) { return $matches[1].Trim() }
        }
    }
    return $script:Defaults[$key]
}

# 发布：合并受管块（覆盖指定键，其余保留已下发值）
function Publish-Overrides([hashtable]$overrides) {
    $old = Get-NacosConfig $nacosBase $DataId
    if ($null -eq $old) { throw "读取 Nacos 配置失败：${nacosBase} dataId=${DataId}（Nacos 是否运行？）" }
    $merged = Read-ManagedBlock $old
    foreach ($k in $overrides.Keys) {
        if ($script:KnownKeys -notcontains $k) { throw "未知检索参数键：${k}（可用键见 -Mode status 输出）" }
        $merged[$k] = [string]$overrides[$k]
    }
    $body = New-Object System.Collections.Generic.List[string]
    $body.Add($script:BeginMark)
    foreach ($k in $script:KnownKeys) {
        if ($merged.Contains($k)) { $body.Add(('{0}: {1}' -f $k, $merged[$k])) }
    }
    $body.Add($script:EndMark)
    $new = (Remove-ManagedBlock $old)
    if ($new.Length -gt 0) { $new += "`n" }
    $new += (($body -join "`n") + "`n")

    Write-Host "[RetrievalMode] dataId=$DataId 原长度=$($old.Length) 新长度=$($new.Length)" -ForegroundColor Cyan
    Write-Host "----- 受管块（本次下发） -----" -ForegroundColor DarkGray
    ($body -join "`n") -split "`n" | ForEach-Object { Write-Host ('  ' + $_) }
    if (-not (Set-NacosConfig $nacosBase $DataId $new)) { throw "Nacos 发布失败：$nacosBase dataId=$DataId" }
    Write-Host "[RetrievalMode] 已发布，共 $($body.Count - 2) 项；服务侧应打印 '[RetrievalConfig] 配置热刷新生效（免重启）'" -ForegroundColor Green
    Write-Host "[RetrievalMode] 判据：下一请求日志出现 '[RetrievalPipeline] ... hybrid=... 策略=... 向量N片 BM25M片' 即为新参数生效" -ForegroundColor DarkGray
}

switch ($Mode) {
    'hybrid-on'  { Publish-Overrides @{ 'rag.retrieval.hybrid.enabled' = 'true'; 'rag.retrieval.fallback.vector-only' = 'true' } }
    'hybrid-off' { Publish-Overrides @{ 'rag.retrieval.hybrid.enabled' = 'false' } }
    'rerank-on'  { Publish-Overrides @{ 'rag.retrieval.rerank.enabled' = 'true' } }
    'rerank-off' { Publish-Overrides @{ 'rag.retrieval.rerank.enabled' = 'false' } }
    'reset' {
        # 清除本脚本下发的受管块，回到「未下发」状态（服务端回落到 yml 默认值）
        $old = Get-NacosConfig $nacosBase $DataId
        if ($null -eq $old) { throw "读取 Nacos 配置失败：${nacosBase} dataId=${DataId}" }
        $new = (Remove-ManagedBlock $old)
        if ($new.Length -gt 0) { $new += "`n" }
        Write-Host "[RetrievalMode] reset：$($old.Length) -> $($new.Length) 字节（已移除受管块）" -ForegroundColor Cyan
        if (-not (Set-NacosConfig $nacosBase $DataId $new)) { throw "Nacos 发布失败：${nacosBase} dataId=${DataId}" }
        Write-Host "[RetrievalMode] 已复原；服务端将回落到 application.yml 的 P8 默认值（hybrid=true, rerank=true）" -ForegroundColor Green
    }
    'publish' {
        if (-not $Set -or $Set.Count -eq 0) { throw "publish 模式必须指定 -Set '键=值'，例如 -Set 'rag.retrieval.vector.top-k=30'" }
        # 兼容两种传参形态：真数组（-Set 'a=1' 'b=2'）与被整体引号包裹的单串（-Set 'a=1','b=2' 经 -File 时）
        $raw = ($Set -join ';')
        $raw = [regex]::Replace($raw, "'\s*[,;]\s*'", ';')
        $raw = [regex]::Replace($raw, '"\s*[,;]\s*"', ';')
        $overrides = @{}
        foreach ($pair in ($raw -split ';')) {
            $pair = $pair.Trim().Trim([char]39).Trim([char]34).Trim()
            if ([string]::IsNullOrWhiteSpace($pair)) { continue }
            $idx = $pair.IndexOf('=')
            if ($idx -lt 1) { throw "无法解析 -Set 项：${pair}（格式 '键=值'）" }
            $overrides[$pair.Substring(0, $idx).Trim()] = $pair.Substring($idx + 1).Trim()
        }
        if ($overrides.Count -eq 0) { throw "publish 模式未解析到任何 '键=值'" }
        Publish-Overrides $overrides
    }
    default {
        Write-Host "[RetrievalMode] Nacos=$nacosBase dataId=$DataId" -ForegroundColor Cyan
        $cfg = Get-NacosConfig $nacosBase $DataId
        if ($null -eq $cfg) {
            Write-Host "  (读取 Nacos 失败：Nacos 未运行？下面按本地默认值展示)" -ForegroundColor DarkYellow
        }
        Write-Host "----- 当前生效的检索参数（受管块 > 根级点号键 > 本地默认） -----" -ForegroundColor DarkGray
        $managed = Read-ManagedBlock $cfg
        foreach ($k in $script:KnownKeys) {
            $eff = Resolve-Effective $cfg $k
            $src = if ($managed.Contains($k)) { 'Nacos(受管块)' } else { '默认/本地' }
            Write-Host ('  {0,-46} = {1,-8} [{2}]' -f $k, $eff, $src)
        }
        $hybrid = Resolve-Effective $cfg 'rag.retrieval.hybrid.enabled'
        $rerank = Resolve-Effective $cfg 'rag.retrieval.rerank.enabled'
        $chain = if ($hybrid -eq 'false') { '纯向量（P7 基线）' } elseif ($rerank -eq 'false') { '向量+BM25 融合（无精排）' } else { '向量+BM25 -> 融合 -> BGE-M3 重排' }
        Write-Host "[RetrievalMode] 当前链路：$chain" -ForegroundColor Green

        Write-Host "----- 进程环境变量（启动前覆盖用） -----" -ForegroundColor DarkGray
        Write-Host ("  RAG_RETRIEVAL_HYBRID_ENABLED=$($env:RAG_RETRIEVAL_HYBRID_ENABLED)  RAG_RETRIEVAL_RERANK_ENABLED=$($env:RAG_RETRIEVAL_RERANK_ENABLED)")

        Write-Host "----- gateway 健康探测 $BaseUrl/api/health -----" -ForegroundColor DarkGray
        try {
            $health = Invoke-RestMethod -Uri "$BaseUrl/api/health" -TimeoutSec 5 -ErrorAction Stop
            Write-Host ("  status={0} services={1}" -f $health.status, (($health.services.PSObject.Properties | ForEach-Object { "$($_.Name)=$($_.Value)" }) -join ', '))
        } catch {
            Write-Host "  (gateway 未运行或不可达)" -ForegroundColor DarkYellow
        }
        Write-Host "[RetrievalMode] 日志判据：'[RetrievalConfig] 初始化检索参数: hybrid=...'（启动）；'[RetrievalConfig] 配置热刷新生效（免重启）'（下发）" -ForegroundColor DarkGray
    }
}
