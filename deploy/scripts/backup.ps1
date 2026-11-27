# =============================================================================
# P32 环境备份：pwsh deploy/scripts/backup.ps1 -Env dev [-BackupRoot backups] [-DryRun]
# 产出：<BackupRoot>/p32-<env>-<yyyyMMdd-HHmmss>/ 下
#   mysql.sql（mysqldump 全库）、vol-rag-agent-<env>-<name>.tgz（每个命名卷）、
#   docker-compose.yml/.env/prometheus.yml 副本、manifest.json（SHA-256 + 镜像 + 卷清单）
# 只读挂载数据卷，不修改运行中容器与卷内容。
# =============================================================================
param(
    [ValidateSet("prod", "gray", "dev")][string]$Env = "dev",
    [string]$BackupRoot = "",
    [switch]$DryRun
)
$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
if (-not $BackupRoot) { $BackupRoot = Join-Path $root "backups" }
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$dest = Join-Path $BackupRoot "p32-$Env-$stamp"
$volumes = @("mysql-data","redis-data","minio-data","minio-cache-data","milvus-data","rabbitmq-data","seata-data","nacos-data","logs","data","prometheus-data","grafana-data") | ForEach-Object { "rag-agent-$Env-$_" }
if ($DryRun) {
    Write-Host "[backup] DryRun env=$Env dest=$dest"
    Write-Host "[backup] docker exec rag-$Env-mysql mysqldump -> mysql.sql"
    $volumes | ForEach-Object { Write-Host "[backup] docker run --rm -v $_`: /data:ro ... tar czf vol-$_.tgz" }
    return
}
New-Item -ItemType Directory -Path $dest -Force | Out-Null
$manifest = [ordered]@{ env = $Env; createdAt = (Get-Date).ToString("o"); host = $env:COMPUTERNAME; files = @(); images = @(); volumes = @() }

function Save-FileHash([string]$Path) {
    $h = Get-FileHash -Algorithm SHA256 -Path $Path
    $manifest.files += [ordered]@{ name = (Split-Path $Path -Leaf); sha256 = $h.Hash; size = (Get-Item $Path).Length }
}

Write-Host "[backup] 1/3 备份 MySQL 全库"
$dumpInContainer = "/tmp/p32-$stamp.sql"
& docker exec "rag-$Env-mysql" sh -c "exec mysqldump -uroot -p`"`$MYSQL_ROOT_PASSWORD`" --single-transaction --routines --triggers --default-character-set=utf8mb4 rag_agent > $dumpInContainer"
if ($LASTEXITCODE -ne 0) { throw "mysqldump 失败 exit=$LASTEXITCODE" }
& docker cp "rag-$Env-mysql`:$dumpInContainer" (Join-Path $dest "mysql.sql")
& docker exec "rag-$Env-mysql" rm -f $dumpInContainer | Out-Null
Save-FileHash (Join-Path $dest "mysql.sql")

Write-Host "[backup] 2/3 备份命名卷"
foreach ($v in $volumes) {
    $exists = & docker volume ls -q --filter "name=$v"
    if (-not $exists) { Write-Host "[backup] 跳过不存在的卷 $v"; continue }
    $tgz = Join-Path $dest "vol-$v.tgz"
    & docker run --rm -v "${v}:/data:ro" -v "${dest}:/backup" alpine:3.20 tar czf "/backup/vol-$v.tgz" -C /data .
    if ($LASTEXITCODE -ne 0) { throw "卷备份失败: $v" }
    $manifest.volumes += $v
    Save-FileHash $tgz
}

Write-Host "[backup] 3/3 备份编排与配置并写 manifest"
Copy-Item (Join-Path $root "deploy\compose\docker-compose.$Env.yml") (Join-Path $dest "docker-compose.yml")
Copy-Item (Join-Path $root "deploy\compose\.env.$Env") (Join-Path $dest ".env")
Copy-Item (Join-Path $root "deploy\compose\prometheus\prometheus.$Env.yml") (Join-Path $dest "prometheus.yml")
Copy-Item (Join-Path $root "deploy\nacos-templates\rag-$Env.yaml") (Join-Path $dest "rag-nacos.yaml")
Save-FileHash (Join-Path $dest "docker-compose.yml")
Save-FileHash (Join-Path $dest ".env")
Save-FileHash (Join-Path $dest "prometheus.yml")
Save-FileHash (Join-Path $dest "rag-nacos.yaml")
$manifest.images = @(& docker compose -f (Join-Path $root "deploy\compose\docker-compose.$Env.yml") --env-file (Join-Path $root "deploy\compose\.env.$Env") config --images 2>$null)
$manifest | ConvertTo-Json -Depth 6 | Set-Content -Path (Join-Path $dest "manifest.json") -Encoding utf8NoBOM
Write-Host "[backup] 完成: $dest"