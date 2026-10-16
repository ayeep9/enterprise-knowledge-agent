# P3 项9 运行时验证脚本：上传→软删→断言 /docs 无 /recycle 有→restore→purge→鉴权 401
$ErrorActionPreference = 'Continue'
$base = 'http://localhost:18080'
$root = 'D:\C_Userfiles\desktop\DSH\agent'
$tmp = Join-Path $env:TEMP 'rag_p3'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null

function Read-Json($p) {
    if (-not (Test-Path $p)) { return $null }
    $t = [System.IO.File]::ReadAllText($p, [System.Text.Encoding]::UTF8)
    if ([string]::IsNullOrWhiteSpace($t)) { return $null }
    try { return ($t | ConvertFrom-Json) } catch { return $null }
}

# 1) 登录 alice 拿 token
$body = Join-Path $tmp 'login.json'
[System.IO.File]::WriteAllText($body, '{"userId":"alice"}', (New-Object System.Text.UTF8Encoding($false)))
$out = Join-Path $tmp 'login_out.json'
& curl.exe -s -X POST "$base/api/auth/login" -H "Content-Type: application/json" --data-binary "@$body" -o $out
$login = Read-Json $out
$token = $login.data.token
Write-Host "[P3] login ok token=$([string]$token).Substring(0,8)"

# 2) 上传验证文档（动态取 sample-docs 下第一个 txt，避免脚本中文路径乱码）
$sample = (Get-ChildItem (Join-Path $root 'sample-docs') -Filter *.txt | Select-Object -First 1).FullName
Write-Host "[P3] sample=$sample"
$uout = Join-Path $tmp 'up.json'
& curl.exe -s -X POST "$base/api/docs/upload" -H "X-Auth-Token: $token" -F "file=@$sample" -o $uout
$up = Read-Json $uout
$docId = [long]$up.data.docId
Write-Host "[P3] upload docId=$docId status=$($up.data.status)"
if ($docId -eq 0) { Write-Host "[P3] UPLOAD FAILED: $(Get-Content $uout -Raw -Encoding UTF8)"; exit 1 }

# 3) 软删（直接 DELETE 端点 → 软删除）
$dout = Join-Path $tmp 'del.json'
& curl.exe -s -X DELETE "$base/api/docs/$docId" -H "X-Auth-Token: $token" -o $dout
$del = Read-Json $dout
Write-Host "[P3] soft-delete code=$($del.code)"

# 4) 断言 /api/docs 无、/api/recycle 有
Start-Sleep -Milliseconds 800
$dout2 = Join-Path $tmp 'docs.json'
& curl.exe -s "$base/api/docs" -H "X-Auth-Token: $token" -o $dout2
$docs = Read-Json $dout2
$inDocs = $false
foreach ($d in $docs.data) { if ([long]$d.docId -eq $docId) { $inDocs = $true } }
$rout = Join-Path $tmp 'rec.json'
& curl.exe -s "$base/api/recycle?limit=50" -H "X-Auth-Token: $token" -o $rout
$rec = Read-Json $rout
$inRecycle = $false
foreach ($r in $rec.data.records) {
    if ([long]$r.docId -eq $docId) {
        $inRecycle = $true
        Write-Host "[P3] recycle record: docId=$($r.docId) deletedAt=$($r.deletedAt) by=$($r.deletedBy)"
    }
}
Write-Host "[P3] ASSERT soft-delete: inDocs=$inDocs (expect False), inRecycle=$inRecycle (expect True)"

# 5) restore
$restout = Join-Path $tmp 'rest.json'
& curl.exe -s -X POST "$base/api/recycle/$docId/restore" -H "X-Auth-Token: $token" -o $restout
$res = Read-Json $restout
Write-Host "[P3] restore code=$($res.code) status=$($res.data.status)"
Start-Sleep -Milliseconds 800
$dout3 = Join-Path $tmp 'docs2.json'
& curl.exe -s "$base/api/docs" -H "X-Auth-Token: $token" -o $dout3
$docs2 = Read-Json $dout3
$inDocs2 = $false
foreach ($d in $docs2.data) { if ([long]$d.docId -eq $docId) { $inDocs2 = $true } }
$rout2 = Join-Path $tmp 'rec2.json'
& curl.exe -s "$base/api/recycle?limit=50" -H "X-Auth-Token: $token" -o $rout2
$rec2 = Read-Json $rout2
$inRecycle2 = $false
foreach ($r in $rec2.data.records) { if ([long]$r.docId -eq $docId) { $inRecycle2 = $true } }
Write-Host "[P3] ASSERT restore: inDocs=$inDocs2 (expect True), inRecycle=$inRecycle2 (expect False)"

# 6) 再软删 → purge
& curl.exe -s -X DELETE "$base/api/docs/$docId" -H "X-Auth-Token: $token" -o $null
Start-Sleep -Milliseconds 800
$pout = Join-Path $tmp 'purge.json'
& curl.exe -s -X POST "$base/api/recycle/$docId/purge" -H "X-Auth-Token: $token" -o $pout
$pg = Read-Json $pout
Write-Host "[P3] purge code=$($pg.code)"
Start-Sleep -Milliseconds 800
$rout3 = Join-Path $tmp 'rec3.json'
& curl.exe -s "$base/api/recycle?limit=50" -H "X-Auth-Token: $token" -o $rout3
$rec3 = Read-Json $rout3
$inRecycle3 = $false
foreach ($r in $rec3.data.records) { if ([long]$r.docId -eq $docId) { $inRecycle3 = $true } }
Write-Host "[P3] ASSERT purge: inRecycle=$inRecycle3 (expect False)"

# 7) 鉴权：无 token → 401
$n401 = Join-Path $tmp 'n401.json'
$codeFile = Join-Path $tmp 'code.txt'
& curl.exe -s -o $n401 -w "%{http_code}" "$base/api/recycle" > $codeFile
$httpCode = (Get-Content $codeFile).Trim()
$body401 = Read-Json $n401
Write-Host "[P3] ASSERT no-token /api/recycle: http=$httpCode (expect 401), bizCode=$($body401.code)"
