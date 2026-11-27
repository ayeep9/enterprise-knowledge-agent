# =============================================================================
# P32 Nacos 配置导入：pwsh deploy/scripts/import-nacos-config.ps1 -Env dev -BaseUrl http://127.0.0.1:18848
# 将 deploy/nacos-templates/rag-<env>.yaml 发布到三个 DataId（gateway/agent/kb），幂等覆盖。
# 三套环境各自运行独立 Nacos 容器与独立数据卷，天然隔离；若共用 Nacos，用 -Namespace 指定独立命名空间。
# =============================================================================
param(
    [ValidateSet("prod", "gray", "dev")][string]$Env = "dev",
    [string]$BaseUrl = "http://127.0.0.1:18848",
    [string]$Namespace = "",
    [string]$Group = "DEFAULT_GROUP",
    [string]$User = "",
    [string]$Password = ""
)
$ErrorActionPreference = "Stop"
$tpl = Join-Path (Resolve-Path (Join-Path $PSScriptRoot "..\nacos-templates")).Path "rag-$Env.yaml"
if (-not (Test-Path $tpl)) { throw "缺少模板: $tpl" }
$content = Get-Content $tpl -Raw -Encoding utf8
$dataIds = @("rag-gateway.yaml", "rag-agent.yaml", "rag-kb.yaml")
$headers = @{}
if ($User -and $Password) {
    $login = Invoke-RestMethod -Method Post -Uri "$BaseUrl/nacos/v1/auth/login" -Body @{ username = $User; password = $Password }
    $headers["Authorization"] = "Bearer $($login.accessToken)"
}
foreach ($dataId in $dataIds) {
    $body = @{ dataId = $dataId; group = $Group; content = $content; type = "yaml" }
    if ($Namespace) { $body["tenant"] = $Namespace }
    $r = Invoke-RestMethod -Method Post -Uri "$BaseUrl/nacos/v1/cs/configs" -Body $body -Headers $headers -ContentType "application/x-www-form-urlencoded"
    if ("$r" -ne "true") { throw "发布失败 dataId=$dataId response=$r" }
    Write-Host "[nacos] 已发布 $dataId group=$Group namespace=$(if ($Namespace) { $Namespace } else { 'public' })"
}
Write-Host "[nacos] 校验读取"
foreach ($dataId in $dataIds) {
    $q = "?dataId=$dataId&group=$Group"
    if ($Namespace) { $q += "&tenant=$Namespace" }
    $got = Invoke-RestMethod -Method Get -Uri "$BaseUrl/nacos/v1/cs/configs$q" -Headers $headers
    if (-not $got) { throw "读取为空 dataId=$dataId" }
    Write-Host "[nacos] OK $dataId ($($got.Length) chars)"
}
Write-Host "[nacos] $Env 配置导入完成"
