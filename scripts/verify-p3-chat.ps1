# P3 聊天回归：知识库 RAG + 天气工具
$base = 'http://localhost:18080'
$tmp = Join-Path $env:TEMP 'rag_p3'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
function Read-Json($p) {
    $t = [System.IO.File]::ReadAllText($p, [System.Text.Encoding]::UTF8)
    return ($t | ConvertFrom-Json)
}
$body = Join-Path $tmp 'login.json'
[System.IO.File]::WriteAllText($body, '{"userId":"alice"}', (New-Object System.Text.UTF8Encoding($false)))
$out = Join-Path $tmp 'login_out.json'
& curl.exe -s -X POST "$base/api/auth/login" -H "Content-Type: application/json" --data-binary "@$body" -o $out
$token = (Read-Json $out).data.token

# 创建会话
$sbody = Join-Path $tmp 'sess.json'
[System.IO.File]::WriteAllText($sbody, '{"title":"P3回归"}', (New-Object System.Text.UTF8Encoding($false)))
$sout = Join-Path $tmp 'sess_out.json'
& curl.exe -s -X POST "$base/api/sessions" -H "Content-Type: application/json" -H "X-Auth-Token: $token" --data-binary "@$sbody" -o $sout
$sess = Read-Json $sout
$sid = $sess.data.sessionId
Write-Host "[P3] sessionId=$sid"

# 知识库问答
$q1 = Join-Path $tmp 'q1.json'
[System.IO.File]::WriteAllText($q1, "{`"sessionId`":$sid,`"message`":`"请假的流程是什么？`"}", (New-Object System.Text.UTF8Encoding($false)))
$q1out = Join-Path $tmp 'q1_out.json'
& curl.exe -s -X POST "$base/api/chat" -H "Content-Type: application/json" -H "X-Auth-Token: $token" --data-binary "@$q1" -o $q1out
$r1 = Read-Json $q1out
$raw1 = [System.IO.File]::ReadAllText($q1out, [System.Text.Encoding]::UTF8)
Write-Host "[P3] KB chat code=$($r1.code) raw=$($raw1.Substring(0,[Math]::Min(300,$raw1.Length)))"

# 天气问答
$q2 = Join-Path $tmp 'q2.json'
[System.IO.File]::WriteAllText($q2, "{`"sessionId`":$sid,`"message`":`"今天乌鲁木齐天气怎么样？`"}", (New-Object System.Text.UTF8Encoding($false)))
$q2out = Join-Path $tmp 'q2_out.json'
& curl.exe -s -X POST "$base/api/chat" -H "Content-Type: application/json" -H "X-Auth-Token: $token" --data-binary "@$q2" -o $q2out
$r2 = Read-Json $q2out
$raw2 = [System.IO.File]::ReadAllText($q2out, [System.Text.Encoding]::UTF8)
Write-Host "[P3] weather chat code=$($r2.code) raw=$($raw2.Substring(0,[Math]::Min(300,$raw2.Length)))"
