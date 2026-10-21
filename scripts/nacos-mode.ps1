<#
.SYNOPSIS
  P6 Nacos 双模式开关辅助脚本（Windows PowerShell）。

.DESCRIPTION
  解析并验证 nacos.docker-mode 的两种取值：
    docker    -> 项目容器 rag-nacos（宿主映射 http://127.0.0.1:18848）
    external  -> 外部独立 Nacos（默认 http://127.0.0.1:8848，可用 -Addr 或 NACOS_EXTERNAL_ADDR 覆盖）
  脚本本身是「当前会话赋值 + 连通性探测」：
    - 直接运行：打印应设置的变量并在当前进程设置；
    - 点号加载（推荐）：. .\scripts\nacos-mode.ps1 -Mode external  -> 环境变量留在当前会话

.PARAMETER Mode
  docker | external | status（默认 status：只探测两个端点，不改变量）

.PARAMETER Addr
  覆盖所选模式的地址（例如 192.168.1.20:8848）。

.EXAMPLE
  . .\scripts\nacos-mode.ps1 -Mode docker
  . .\scripts\nacos-mode.ps1 -Mode external

.EXAMPLE
  .\scripts\nacos-mode.ps1 -Mode status
#>
[CmdletBinding()]
param(
    [ValidateSet('docker', 'external', 'status')]
    [string]$Mode = 'status',
    [string]$Addr
)

function Test-Nacos([string]$target) {
    $result = [ordered]@{ Target = $target; Reachable = $false; Http = ''; Version = ''; Configs = ''; Error = '' }
    try {
        $health = Invoke-WebRequest -Uri ("http://" + $target + "/nacos/v1/console/health/liveness") -TimeoutSec 4 -UseBasicParsing -ErrorAction Stop
        $result.Http = [int]$health.StatusCode
        $result.Reachable = $true
    } catch {
        $result.Error = $_.Exception.Message
        return [pscustomobject]$result
    }
    try {
        $state = Invoke-RestMethod -Uri ("http://" + $target + "/nacos/v1/console/server/state") -TimeoutSec 4 -ErrorAction Stop
        $result.Version = [string]$state.version
    } catch { }
    try {
        $list = Invoke-RestMethod -Uri ("http://" + $target + "/nacos/v1/ns/service/list?pageNo=1&pageSize=50&namespaceId=public&groupName=DEFAULT_GROUP") -TimeoutSec 4 -ErrorAction Stop
        $result.Configs = (@($list.doms) -join ',')
    } catch { }
    return [pscustomobject]$result
}

$dockerAddr = if ($env:NACOS_DOCKER_ADDR) { $env:NACOS_DOCKER_ADDR } else { '127.0.0.1:18848' }
$externalAddr = if ($Addr) { $Addr } elseif ($env:NACOS_EXTERNAL_ADDR) { $env:NACOS_EXTERNAL_ADDR } else { '127.0.0.1:8848' }

switch ($Mode) {
    'docker' {
        $env:NACOS_DOCKER_MODE = 'true'
        if ($Addr) { $env:NACOS_DOCKER_ADDR = $Addr; $dockerAddr = $Addr }
        Write-Host ("[NacosMode] docker 模式已生效：NACOS_DOCKER_MODE=true，地址 " + $dockerAddr) -ForegroundColor Green
        Write-Host ("[NacosMode] 容器：docker compose up -d rag-nacos ；控制台 http://127.0.0.1:18849/") -ForegroundColor DarkGray
        Test-Nacos $(if ($Addr) { $Addr } else { $dockerAddr }) | Format-List
    }
    'external' {
        $env:NACOS_DOCKER_MODE = 'false'
        $env:NACOS_EXTERNAL_ADDR = $externalAddr
        Write-Host ("[NacosMode] external 模式已生效：NACOS_DOCKER_MODE=false，地址 " + $externalAddr) -ForegroundColor Yellow
        Write-Host "[NacosMode] 请确认外部 Nacos 已独立启动（非本项目 compose 管理）" -ForegroundColor DarkGray
        Test-Nacos $externalAddr | Format-List
    }
    default {
        Write-Host "[NacosMode] 当前会话：NACOS_DOCKER_MODE=$($env:NACOS_DOCKER_MODE)  NACOS_SERVER_ADDR=$($env:NACOS_SERVER_ADDR)" -ForegroundColor Cyan
        Write-Host "[NacosMode] docker  端点：" ; Test-Nacos $dockerAddr | Format-List
        Write-Host "[NacosMode] external 端点：" ; Test-Nacos $externalAddr | Format-List
    }
}
