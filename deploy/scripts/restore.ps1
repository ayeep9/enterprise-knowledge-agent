# =============================================================================
# P32 环境恢复：pwsh deploy/scripts/restore.ps1 -Env dev -BackupPath backups/p32-dev-xxxx [-Force] [-DryRun]
# 步骤：校验 manifest -> down -> 恢复命名卷 -> 仅启动 MySQL 导入全库 -> 全栈 up -> 健康检查
# 安全：只恢复 manifest 中列出的 rag-agent-<env>-* 卷；默认要求输入 RESET。
#
# -Services 用法（P31 / D新-3）：
#   pwsh -File deploy/scripts/restore.ps1 -Env prod -BackupPath backups/p32-prod-xxx -Services rag-mysql,rag-redis
#     -- 外部进程调用时，逗号参数会作为一个字符串 "rag-mysql,rag-redis" 传进来；
#   & ./restore.ps1 -Env prod -BackupPath backups/p32-prod-xxx -Services @("rag-mysql", "rag-redis")
#     -- 进程内数组调用保持原样。
#   两种写法都走下面的归一化，最终得到去空白、去空项的服务名数组；不传则启动全套服务。
# =============================================================================
param(
    [ValidateSet("prod", "gray", "dev")][string]$Env = "dev",
    [Parameter(Mandatory = $true)][string]$BackupPath,
    [switch]$Force,
    [switch]$DryRun,
    [string[]]$Services = @()
)
$ErrorActionPreference = "Stop"

# 归一化 -Services：既支持 -File 传进来的 "a,b,c" 单串，也支持进程内 string[]。
# 不依赖 $MyInvocation（-File 与 & 调用形态不同），统一按逗号拆分。
$Services = @($Services |
    ForEach-Object { ("$_" -split ",") } |
    ForEach-Object { $_.Trim() } |
    Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
$root = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$src = (Resolve-Path $BackupPath).Path
$manifestPath = Join-Path $src "manifest.json"
if (-not (Test-Path $manifestPath)) { throw "缺少 manifest.json: $src" }
$manifest = Get-Content $manifestPath -Raw | ConvertFrom-Json
if ($manifest.env -ne $Env) { throw "备份环境($($manifest.env))与目标环境($Env)不一致" }
$compose = Join-Path $root "deploy\compose\docker-compose.$Env.yml"
$envFile = Join-Path $root "deploy\compose\.env.$Env"

Write-Host "[restore] 校验 SHA-256"
foreach ($f in $manifest.files) {
    $p = Join-Path $src $f.name
    if (-not (Test-Path $p)) { throw "备份文件缺失: $($f.name)" }
    $h = (Get-FileHash -Algorithm SHA256 -Path $p).Hash
    if ($h -ne $f.sha256) { throw "校验失败: $($f.name)" }
}
if (-not $Force -and -not $DryRun) {
    $answer = Read-Host "将用 $src 覆盖 $Env 环境数据。输入 RESET 继续"
    if ($answer -ne "RESET") { throw "已取消" }
}
if ($DryRun) {
    $svcText = if ($Services.Count -gt 0) { $Services -join "," } else { "<all>" }
    Write-Host "[restore] DryRun env=$Env from=$src volumes=$($manifest.volumes -join ',') services=$svcText"
    return
}
& docker compose -f $compose --env-file $envFile down --remove-orphans
if ($LASTEXITCODE -ne 0) { throw "compose down 失败" }

foreach ($v in $manifest.volumes) {
    if ($v -notmatch "^rag-agent-$Env-") { throw "卷名越界，拒绝恢复: $v" }
    $tgz = "vol-$v.tgz"
    if (-not (Test-Path (Join-Path $src $tgz))) { throw "缺少卷备份: $tgz" }
    Write-Host "[restore] 恢复卷 $v"
    & docker run --rm -v "${v}:/data" -v "${src}:/backup:ro" alpine:3.20 sh -c "rm -rf /data/* /data/.[!.]* 2>/dev/null; tar xzf /backup/$tgz -C /data"
    if ($LASTEXITCODE -ne 0) { throw "卷恢复失败: $v" }
}

Write-Host "[restore] 启动 MySQL 并导入全库"
& docker compose -f $compose --env-file $envFile up -d rag-mysql
if ($LASTEXITCODE -ne 0) { throw "启动 MySQL 失败" }
$mysqlId = (& docker compose -f $compose --env-file $envFile ps -q rag-mysql).Trim()
for ($i = 0; $i -lt 60; $i++) {
    $state = (& docker inspect --format "{{.State.Health.Status}}" $mysqlId 2>$null)
    if ($state -eq "healthy") { break }
    Start-Sleep -Seconds 2
}
if ($state -ne "healthy") { throw "MySQL 未就绪(status=$state)" }
& docker cp (Join-Path $src "mysql.sql") "${mysqlId}:/tmp/p32-restore.sql"
& docker exec $mysqlId sh -c "exec mysql -uroot -p`"`$MYSQL_ROOT_PASSWORD`" --default-character-set=utf8mb4 rag_agent < /tmp/p32-restore.sql"
if ($LASTEXITCODE -ne 0) { throw "MySQL 导入失败" }
& docker exec $mysqlId rm -f /tmp/p32-restore.sql | Out-Null

Write-Host "[restore] 全栈启动"
& docker compose -f $compose --env-file $envFile up -d --remove-orphans @Services
if ($LASTEXITCODE -ne 0) { throw "全栈启动失败" }
& docker compose -f $compose --env-file $envFile ps
Write-Host "[restore] 完成。网关健康：http://127.0.0.1:$(if ($Env -eq 'gray') { '18190' } else { '18180' })/actuator/health/readiness"