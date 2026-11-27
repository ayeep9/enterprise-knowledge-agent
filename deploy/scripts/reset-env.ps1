# =============================================================================
# P32 环境重置：pwsh deploy/scripts/reset-env.ps1 -Env dev [-KeepData] [-Force]
# 默认删除容器+网络+命名卷（数据全部清空）；-KeepData 仅停容器保留卷。
# 删除前逐一校验卷名前缀 rag-agent-{env}-，绝不触碰其他项目卷。
# =============================================================================
param(
    [ValidateSet("prod", "gray", "dev")][string]$Env = "dev",
    [switch]$KeepData,
    [switch]$Force,
    [switch]$DryRun
)
$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$compose = Join-Path $root "deploy\compose\docker-compose.$Env.yml"
$envFile = Join-Path $root "deploy\compose\.env.$Env"
if (-not $Force -and -not $DryRun) {
    $answer = Read-Host "将重置 $Env 环境（KeepData=$KeepData）。输入 RESET 继续"
    if ($answer -ne "RESET") { throw "已取消" }
}
$volumes = @("mysql-data","redis-data","minio-data","minio-cache-data","milvus-data","rabbitmq-data","seata-data","nacos-data","logs","data","prometheus-data","grafana-data") | ForEach-Object { "rag-agent-$Env-$_" }
if ($DryRun) {
    Write-Host "[reset] DryRun env=$Env keepData=$KeepData"
    Write-Host "[reset] compose down --remove-orphans"
    $volumes | ForEach-Object { Write-Host "[reset] docker volume rm $_" }
    return
}
& docker compose -f $compose --env-file $envFile down --remove-orphans
if ($LASTEXITCODE -ne 0) { throw "compose down 失败 exit=$LASTEXITCODE" }
if ($KeepData) { Write-Host "[reset] 已保留命名卷（KeepData）"; return }
foreach ($v in $volumes) {
    if ($v -notmatch "^rag-agent-$Env-") { throw "卷名越界，拒绝删除: $v" }
    $exists = & docker volume ls -q --filter "name=$v"
    if ($exists) {
        & docker volume rm $v | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "删除卷失败: $v" }
        Write-Host "[reset] 已删除卷 $v"
    }
}
Write-Host "[reset] $Env 环境已重置"
