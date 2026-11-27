# =============================================================================
# P32 一键部署/停止/查看（幂等）：pwsh deploy/scripts/deploy.ps1 -Env dev -Action up
# 约束：只操作 deploy/compose 下对应环境编排；不触碰根 docker-compose.yml（现存基线）。
# =============================================================================
param(
    [ValidateSet("prod", "gray", "dev")][string]$Env = "dev",
    [ValidateSet("up", "down", "ps", "logs", "restart")][string]$Action = "up",
    [switch]$Build,
    [string[]]$Services = @()
)
$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$compose = Join-Path $root "deploy\compose\docker-compose.$Env.yml"
$envFile = Join-Path $root "deploy\compose\.env.$Env"
if (-not (Test-Path $compose)) { throw "缺少编排文件: $compose" }
if (-not (Test-Path $envFile)) {
    $example = "$envFile.example"
    $hint = if (Test-Path $example) { "请先复制模板并填入凭据: Copy-Item '$example' '$envFile'" } else { "缺少环境变量文件" }
    throw "缺少环境变量文件: $envFile；$hint"
}

function Invoke-Compose([string[]]$Arguments) {
    & docker compose -f $compose --env-file $envFile @Arguments
    if ($LASTEXITCODE -ne 0) { throw "docker compose 执行失败(exit=$LASTEXITCODE): $($Arguments -join ' ')" }
}

Write-Host "[deploy] env=$Env action=$Action compose=$compose"
$imagePrefix = "rag-agent"; $imageTag = "1.0.0"
Get-Content $envFile | ForEach-Object {
    if ($_ -match '^RAG_IMAGE_PREFIX=(.+)$') { $imagePrefix = $Matches[1].Trim() }
    if ($_ -match '^RAG_IMAGE_TAG=(.+)$') { $imageTag = $Matches[1].Trim() }
}
function Invoke-ImageBuild([string]$Service) {
    $dockerfile = Join-Path $root "deploy\docker\Dockerfile.$Service"
    if (-not (Test-Path $dockerfile)) { throw "缺少镜像定义: $dockerfile" }
    $tag = "$imagePrefix/$Service" + ":" + $imageTag
    Write-Host "[deploy] docker build -t $tag -f $dockerfile"
    & docker build -t $tag -f $dockerfile $root
    if ($LASTEXITCODE -ne 0) { throw "镜像构建失败(exit=$LASTEXITCODE): $Service" }
}
switch ($Action) {
    "up" {
        if ($Build) {
            $targets = if ($Services.Count -gt 0) { $Services | Where-Object { $_ -in @("gateway", "agent", "rag") } } else { @("gateway", "agent", "rag") }
            foreach ($s in $targets) { Invoke-ImageBuild $s }
        }
        Invoke-Compose (@("up", "-d", "--remove-orphans") + $Services)
        Invoke-Compose @("ps")
        Write-Host "[deploy] 已拉起。健康检查：docker compose -f $compose ps；网关：http://127.0.0.1:$(if ($Env -eq 'gray') { '18190' } else { '18180' })"
    }
    "down" { Invoke-Compose @("down", "--remove-orphans") }
    "restart" { Invoke-Compose @("restart") }
    "ps" { Invoke-Compose @("ps") }
    "logs" { Invoke-Compose @("logs", "--tail", "200") }
}