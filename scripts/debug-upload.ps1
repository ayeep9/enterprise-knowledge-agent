$tmp = Join-Path $env:TEMP 'rag_p3'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$body = Join-Path $tmp 'login.json'
[System.IO.File]::WriteAllText($body, '{"userId":"alice"}', (New-Object System.Text.UTF8Encoding($false)))
$out = Join-Path $tmp 'login_out.json'
& curl.exe -s -X POST "http://localhost:18180/api/auth/login" -H "Content-Type: application/json" --data-binary "@$body" -o $out
$login = Get-Content $out -Raw -Encoding UTF8 | ConvertFrom-Json
$token = $login.data.token
Write-Host "token ok: $($token.Substring(0,8))"
$sample = 'D:\C_Userfiles\desktop\DSH\agent\sample-docs\员工手册.txt'
Write-Host "sample exists: $(Test-Path $sample)"
$uout = Join-Path $tmp 'up2.json'
& curl.exe -s -X POST "http://localhost:18180/api/docs/upload" -H "X-Auth-Token: $token" -F "file=@$sample" -o $uout
Write-Host "--- upload response ---"
Get-Content $uout -Raw -Encoding UTF8
