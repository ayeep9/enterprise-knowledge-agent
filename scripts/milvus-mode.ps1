<#
.SYNOPSIS
  P7 Milvus 双模式运维脚本（Windows PowerShell 7）：查看状态 / 切换模式 / Nacos 动态下发地址。

.DESCRIPTION
  milvus.docker-mode 两种取值：
    docker -> 项目容器 rag-milvus（宿主进程连 http://127.0.0.1:19531；容器内进程用 rag-milvus:19530）
    local  -> 原本地 Milvus 实例（默认 http://127.0.0.1:19530，可用 -Uri / MILVUS_EXTERNAL_URI 覆盖）
  生效方式：
    - 点号加载（推荐）：. .\scripts\milvus-mode.ps1 -Mode local    -> 环境变量留在当前会话，再启动服务
    - 直接运行：只在当前进程设置，用于探测与打印
    - 热切换（不重启）：.\scripts\milvus-mode.ps1 -Mode publish -Uri http://127.0.0.1:19530
      通过 Nacos 下发 rag.milvus.uri，服务端 @RefreshScope 重建 MilvusClientV2（无需重启）

.PARAMETER Mode
  docker | local | publish | status（默认 status：只探测，不改变量）

.PARAMETER Uri
  publish 模式要下发的地址；亦可用于覆盖 local 模式的连接地址。
  例：http://127.0.0.1:19530（本地）、http://rag-milvus:19530（容器内）

.PARAMETER NacosAddr
  Nacos 地址，默认 $env:NACOS_DOCKER_ADDR 或 127.0.0.1:18848。

.PARAMETER DataId
  publish 目标配置，默认 rag-rag.yaml（RAG 服务读取 Milvus 配置）。

.EXAMPLE
  . .\scripts\milvus-mode.ps1 -Mode docker

.EXAMPLE
  .\scripts\milvus-mode.ps1 -Mode status

.EXAMPLE
  .\scripts\milvus-mode.ps1 -Mode publish -Uri http://127.0.0.1:19531
#>
[CmdletBinding()]
param(
    [ValidateSet('docker', 'local', 'publish', 'status')]
    [string]$Mode = 'status',
    [string]$Uri,
    [string]$NacosAddr,
    [string]$DataId = 'rag-rag.yaml'
)

$ErrorActionPreference = 'Stop'

# Milvus gRPC 端口（19531/19530）不提供 /healthz；健康检查在 metrics 端口（宿主 19092 / 9091）
$script:HealthPortMap = @{ '19531' = '19092'; '19530' = '9091' }

function Get-HealthUrl([string]$uri) {
    $port = ([uri]$uri).Port
    $healthPort = if ($script:HealthPortMap.ContainsKey([string]$port)) { $script:HealthPortMap[[string]$port] } else { '9091' }
    $hostPart = ([uri]$uri).Host
    return ('http://' + $hostPart + ':' + $healthPort + '/healthz')
}

function Test-Milvus([string]$uri) {
    $result = [ordered]@{ Target = $uri; Healthy = $false; Http = ''; Detail = ''; Error = '' }
    $url = Get-HealthUrl $uri
    try {
        $resp = Invoke-WebRequest -Uri $url -TimeoutSec 5 -UseBasicParsing -ErrorAction Stop
        $result.Http = [int]$resp.StatusCode
        $result.Healthy = ($resp.StatusCode -eq 200)
        $result.Detail = ([string]$resp.Content).Trim()
    } catch {
        $result.Error = $_.Exception.Message
    }
    return [pscustomobject]$result
}

function Get-NacosConfig([string]$base, [string]$dataId) {
    $url = "$base/nacos/v1/cs/configs?dataId=$dataId&group=DEFAULT_GROUP&tenant="
    try {
        return [string](Invoke-RestMethod -Uri $url -TimeoutSec 5 -ErrorAction Stop)
    } catch {
        return $null
    }
}

function Set-NacosConfig([string]$base, [string]$dataId, [string]$content) {
    $url = "$base/nacos/v1/cs/configs"
    $body = @{
        dataId  = $dataId
        group   = 'DEFAULT_GROUP'
        tenant  = ''
        type    = 'yaml'
        content = $content
    }
    $resp = Invoke-RestMethod -Uri $url -Method Post -Body $body -TimeoutSec 8 -ErrorAction Stop
    return ($resp -eq $true -or "$resp" -eq 'true')
}

# 在 YAML 文本中写入 rag.milvus.uri：覆盖已有键 / 补 rag: 或 rag.milvus: 层级 / 新建最小配置
function Merge-MilvusUri([string]$content, [string]$newUri) {
    if ([string]::IsNullOrWhiteSpace($content)) {
        return "# P7: milvus-mode.ps1 动态下发`nrag:`n  milvus:`n    uri: $newUri`n"
    }
    $lines = $content -split "`r?`n"

    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match '^(\s*)rag\.milvus\.uri\s*:') {
            $lines[$i] = $matches[1] + 'rag.milvus.uri: ' + $newUri
            return ($lines -join "`n")
        }
    }
    $inRag = $false; $inMilvus = $false; $ragIdx = -1; $milvusIdx = -1
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        if ($line -match '^rag\s*:\s*$') { $inRag = $true; $ragIdx = $i; continue }
        if ($inRag -and $line -match '^  milvus\s*:\s*$') { $inMilvus = $true; $milvusIdx = $i; continue }
        if ($inMilvus -and $line -match '^\s{4}uri\s*:') {
            $lines[$i] = '    uri: ' + $newUri
            return ($lines -join "`n")
        }
        if ($line -match '^\S') { if ($inMilvus) { break }; $inRag = $false; $inMilvus = $false }
    }
    if ($ragIdx -ge 0 -and $milvusIdx -lt 0) {
        $head = @($lines[0..$ragIdx])
        $tail = if ($ragIdx + 1 -lt $lines.Count) { @($lines[($ragIdx + 1)..($lines.Count - 1)]) } else { @() }
        return ((@($head) + @('  milvus:', "    uri: $newUri") + @($tail)) -join "`n")
    }
    return ($content.TrimEnd() + "`n# P7: milvus uri 覆盖`nrag:`n  milvus:`n    uri: $newUri`n")
}

$dockerUri = if ($env:MILVUS_DOCKER_URI) { $env:MILVUS_DOCKER_URI } else { 'http://127.0.0.1:19531' }
$localUri  = if ($Uri) { $Uri } elseif ($env:MILVUS_EXTERNAL_URI) { $env:MILVUS_EXTERNAL_URI } else { 'http://127.0.0.1:19530' }
$nacosBase = 'http://' + ($(if ($NacosAddr) { $NacosAddr } elseif ($env:NACOS_DOCKER_ADDR) { $env:NACOS_DOCKER_ADDR } else { '127.0.0.1:18848' }))

switch ($Mode) {
    'docker' {
        $env:MILVUS_DOCKER_MODE = 'true'
        $env:MILVUS_DOCKER_URI = $dockerUri
        Write-Host "[MilvusMode] docker 模式已生效：MILVUS_DOCKER_MODE=true，地址 $dockerUri" -ForegroundColor Green
        Write-Host "[MilvusMode] 容器：docker compose up -d rag-milvus；容器内进程请设 MILVUS_DOCKER_URI=http://rag-milvus:19530" -ForegroundColor DarkGray
        Test-Milvus $dockerUri | Format-List
    }
    'local' {
        $env:MILVUS_DOCKER_MODE = 'false'
        $env:MILVUS_EXTERNAL_URI = $localUri
        Write-Host "[MilvusMode] local 模式已生效：MILVUS_DOCKER_MODE=false，地址 $localUri" -ForegroundColor Yellow
        Write-Host "[MilvusMode] 注意：宿主 19530 可能被姊妹项目 kb-milvus 占用；本项目容器映射在 19531" -ForegroundColor DarkYellow
        Test-Milvus $localUri | Format-List
    }
    'publish' {
        if (-not $Uri) { throw "publish 模式必须指定 -Uri，例如 -Uri http://127.0.0.1:19530" }
        $old = Get-NacosConfig $nacosBase $DataId
        if ($null -eq $old) { throw "读取 Nacos 配置失败：$nacosBase dataId=$DataId（Nacos 是否运行？）" }
        $new = Merge-MilvusUri $old $Uri
        Write-Host "[MilvusMode] dataId=$DataId 原长度=$($old.Length) 新长度=$($new.Length)" -ForegroundColor Cyan
        Write-Host "----- 变更后的 milvus 相关行 -----" -ForegroundColor DarkGray
        ($new -split "`r?`n" | Select-String -Pattern 'rag|milvus|uri' | ForEach-Object { $_.Line })
        $ok = Set-NacosConfig $nacosBase $DataId $new
        if (-not $ok) { throw "Nacos 发布失败：$nacosBase dataId=$DataId" }
        Write-Host "[MilvusMode] 已发布 rag.milvus.uri=$Uri；服务侧应打印 '[MilvusConfig] (re)build MilvusClientV2, uri=$Uri'" -ForegroundColor Green
    }
    default {
        Write-Host "[MilvusMode] 当前会话：MILVUS_DOCKER_MODE=$($env:MILVUS_DOCKER_MODE)  MILVUS_DOCKER_URI=$($env:MILVUS_DOCKER_URI)  MILVUS_EXTERNAL_URI=$($env:MILVUS_EXTERNAL_URI)  MILVUS_URI=$($env:MILVUS_URI)" -ForegroundColor Cyan
        Write-Host "[MilvusMode] 容器 rag-milvus 实测：" -ForegroundColor DarkGray
        try {
            docker inspect rag-milvus --format '{{.State.Status}} | health={{if .State.Health}}{{.State.Health.Status}}{{else}}n/a{{end}} | restart={{.HostConfig.RestartPolicy.Name}} | mem={{.HostConfig.Memory}} | nanoCpus={{.HostConfig.NanoCpus}}' 2>$null
            docker inspect rag-milvus --format '{{range .Mounts}}{{.Type}}:{{.Name}}{{.Source}} -> {{.Destination}}{{"\n"}}{{end}}' 2>$null
            docker inspect rag-milvus --format 'nets={{range $k,$v := .NetworkSettings.Networks}}{{$k}} {{end}}' 2>$null
        } catch { Write-Host "[MilvusMode] docker 不可用或容器不存在" -ForegroundColor DarkYellow }
        Write-Host "[MilvusMode] docker 端点 $dockerUri：" -ForegroundColor DarkGray
        Test-Milvus $dockerUri | Format-List
        Write-Host "[MilvusMode] local 端点 $localUri（若被 kb-milvus 占用请勿写入数据）：" -ForegroundColor DarkGray
        Test-Milvus $localUri | Format-List
        Write-Host "[MilvusMode] Nacos $DataId 中 milvus 相关行：" -ForegroundColor DarkGray
        $cfg = Get-NacosConfig $nacosBase $DataId
        if ($null -eq $cfg) { Write-Host "  (读取失败，Nacos 未运行？)" -ForegroundColor DarkYellow }
        elseif ([string]::IsNullOrWhiteSpace($cfg)) { Write-Host "  (空配置：使用本地 application.yml，rag.milvus.uri 由 MILVUS_DOCKER_MODE 决定)" }
        else { ($cfg -split "`r?`n" | Select-String -Pattern 'milvus|uri' | ForEach-Object { '  ' + $_.Line }) }
    }
}
