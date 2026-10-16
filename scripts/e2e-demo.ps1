# =============================================================================
# 企业私有知识库 Agent —— 端到端 Demo 自动化脚本（PowerShell 5.1）
# -----------------------------------------------------------------------------
# 前置：docker compose 依赖栈已起、后端 jar 运行在 http://localhost:18080、
#       宿主机 Ollama（qwen2.5-3b-instruct + bge-m3）可用。
#
# 流程：health 检查 → 创建会话 → 上传员工手册 → 知识库问答（断言 SUB_AGENT）
#       → 天气问答（断言城市+温度）→ 上传一次性文档 → 高危删除聊天（断言含“审批”
#       并解析审批 ID）→ approve → 断言删除成功 → 输出 PASS/FAIL 汇总并设置退出码。
#
# 关键陷阱（PS5.1）：
#   1) 中文请求体先写成 UTF-8(无 BOM) 临时文件，再用 curl.exe --data-binary @file 发送；
#   2) 响应也先落盘为 UTF-8 文件再用 [System.IO.File]::ReadAllText(UTF8) 读取，
#      避免控制台 GBK 把 curl 输出里的中文解码成乱码；断言一律基于服务器返回的 JSON；
#   3) 全程 PowerShell 5.1 语法：禁止 && / ||，用分号与 if ($?)。
# =============================================================================

$ErrorActionPreference = 'Continue'

# ---- 路径与常量 ----
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Definition
$root      = Split-Path -Parent $scriptDir
$base      = 'http://localhost:18080'
$userId    = 'alice'
# R2 阶段B-B1：种子用户演示默认密码（DataSeeder 启动 backfill BCrypt 哈希）
$password  = 'rag123456'
# R2 阶段B-B2：设备指纹（登录时绑定；后续所有请求必须带同一指纹，否则 TOKEN_DEVICE_MISMATCH）
$fp        = 'e2e-demo-fp-001'
# 登录后拿到的 X-Auth-Token（步骤 1.5 写入）
$script:token = $null
$tmp       = Join-Path $env:TEMP 'rag_e2e'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null

# 用例结果收集：@( [pscustomobject]@{ Name=...; Pass=[bool]; Detail=... } )
$script:Results = New-Object System.Collections.ArrayList

function Step-Result {
    param([string]$Name, [bool]$Pass, [string]$Detail)
    [void]$script:Results.Add([pscustomobject]@{ Name = $Name; Pass = $Pass; Detail = $Detail })
    $mark = if ($Pass) { 'PASS' } else { 'FAIL' }
    Write-Host ("[E2E] [{0}] {1} -- {2}" -f $mark, $Name, $Detail)
}

# 读取 curl 落盘的响应 JSON（UTF-8，容错空文件/连接失败）
function Read-JsonFile {
    param([string]$Path)
    if (-not (Test-Path $Path)) { return $null }
    $text = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    if ([string]::IsNullOrWhiteSpace($text)) { return $null }
    try { return ($text | ConvertFrom-Json) } catch { return $null }
}

# 通用：GET，响应落盘后按 UTF-8 读回（R2-B 起统一用 X-Auth-Token + 设备指纹头）
function Get-Api {
    param([string]$Path)
    $out = Join-Path $tmp ("out_" + [guid]::NewGuid().ToString('N') + ".json")
    & curl.exe -s -X GET "$base$Path" -H "X-Auth-Token: $script:token" -H "X-Device-Fingerprint: $fp" -o $out
    return Read-JsonFile $out
}

# 通用：POST JSON，对象序列化为 UTF-8(无 BOM) 文件后 --data-binary 发送
function Post-Api {
    param([string]$Path, $BodyObject)
    $json     = $BodyObject | ConvertTo-Json -Compress
    $bodyFile = Join-Path $tmp ("body_" + [guid]::NewGuid().ToString('N') + ".json")
    $out      = Join-Path $tmp ("out_" + [guid]::NewGuid().ToString('N') + ".json")
    [System.IO.File]::WriteAllText($bodyFile, $json, (New-Object System.Text.UTF8Encoding($false)))
    & curl.exe -s -X POST "$base$Path" `
        -H "Content-Type: application/json" `
        -H "X-Auth-Token: $script:token" `
        -H "X-Device-Fingerprint: $fp" `
        --data-binary "@$bodyFile" -o $out
    Remove-Item $bodyFile -ErrorAction SilentlyContinue
    return Read-JsonFile $out
}

# 上传文档（multipart），响应落盘按 UTF-8 读回
function Upload-Doc {
    param([string]$FilePath)
    $out = Join-Path $tmp ("out_" + [guid]::NewGuid().ToString('N') + ".json")
    & curl.exe -s -X POST "$base/api/docs/upload" `
        -H "X-Auth-Token: $script:token" `
        -H "X-Device-Fingerprint: $fp" `
        -F "file=@$FilePath" `
        -o $out
    return Read-JsonFile $out
}

Write-Host "[E2E] ===== 企业私有知识库 Agent 端到端 Demo 开始 ====="
Write-Host ("[E2E] base={0}  user={1}  root={2}" -f $base, $userId, $root)

# -----------------------------------------------------------------------------
# 步骤 1：健康检查
# -----------------------------------------------------------------------------
$sessionId = $null
try {
    $h = Get-Api '/api/health'
    if ($null -eq $h -or $h.code -ne 0) {
        Step-Result '健康检查' $false "无法获取 /api/health（后端是否已启动？）"
        Write-Host "[E2E] 后端不可用，终止后续步骤。"
        exit 1
    }
    $svc = $h.data.services
    $allUp = ($svc.mysql -eq 'UP' -and $svc.redis -eq 'UP' -and $svc.milvus -eq 'UP' `
              -and $svc.minio -eq 'UP' -and $svc.ollama -eq 'UP')
    Step-Result '健康检查' $allUp `
        ("status={0} mysql={1} redis={2} milvus={3} minio={4} ollama={5}" -f `
            $h.data.status, $svc.mysql, $svc.redis, $svc.milvus, $svc.minio, $svc.ollama)
    if (-not $allUp) { Write-Host "[E2E] 依赖未全 UP，仍继续尝试（部分场景可容忍）。" }
} catch {
    Step-Result '健康检查' $false $_.Exception.Message
    Write-Host "[E2E] 健康检查异常，终止。"
    exit 1
}

# -----------------------------------------------------------------------------
# 步骤 1.5：R2-B1 密码登录（alice/rag123456），绑定设备指纹，拿 X-Auth-Token
# -----------------------------------------------------------------------------
try {
    $loginBody = @{ userId = 'alice'; password = $password } | ConvertTo-Json -Compress
    $loginBodyFile = Join-Path $tmp 'rag_login_body.json'
    $loginOut      = Join-Path $tmp 'rag_login_out.json'
    [System.IO.File]::WriteAllText($loginBodyFile, $loginBody, (New-Object System.Text.UTF8Encoding($false)))
    & curl.exe -s -X POST "$base/api/auth/login" `
        -H "Content-Type: application/json" `
        -H "X-Device-Fingerprint: $fp" `
        --data-binary "@$loginBodyFile" -o $loginOut
    $loginResp = Read-JsonFile $loginOut
    if ($null -ne $loginResp -and $loginResp.code -eq 0 -and $null -ne $loginResp.data.token) {
        $script:token = [string]$loginResp.data.token
        Step-Result '密码登录(alice)' $true ("userId=" + $loginResp.data.userId)
    } else {
        Step-Result '密码登录(alice)' $false ("响应=" + ($loginResp | ConvertTo-Json -Compress))
        Write-Host "[E2E] 登录失败，终止。"
        exit 1
    }
} catch {
    Step-Result '密码登录(alice)' $false $_.Exception.Message
    Write-Host "[E2E] 登录异常，终止。"
    exit 1
}

# -----------------------------------------------------------------------------
# 步骤 2：创建会话（alice）
# -----------------------------------------------------------------------------
try {
    $s = Post-Api '/api/sessions' @{ userId = 'alice'; title = 'E2E Demo 会话' }
    if ($null -ne $s -and $s.code -eq 0 -and $null -ne $s.data.sessionId) {
        $sessionId = [long]$s.data.sessionId
        Step-Result '创建会话' $true ("sessionId=" + $sessionId)
    } else {
        Step-Result '创建会话' $false ("响应=" + ($s | ConvertTo-Json -Compress))
    }
} catch {
    Step-Result '创建会话' $false $_.Exception.Message
}

if ($null -eq $sessionId) {
    Write-Host "[E2E] 无可用 sessionId，终止。"
    exit 1
}

# -----------------------------------------------------------------------------
# 步骤 3：上传 sample-docs\员工手册.txt（alice）
# -----------------------------------------------------------------------------
$handbookPath = Join-Path $root 'sample-docs\员工手册.txt'
try {
    if (-not (Test-Path $handbookPath)) {
        Step-Result '上传员工手册' $false "未找到文件: $handbookPath"
    } else {
        $up = Upload-Doc $handbookPath
        if ($null -ne $up -and $up.code -eq 0 -and $up.data.status -eq 'PROCESSED') {
            Step-Result '上传员工手册' $true `
                ("docId={0}, chunkCount={1}, status={2}" -f $up.data.docId, $up.data.chunkCount, $up.data.status)
        } else {
            Step-Result '上传员工手册' $false ("响应=" + ($up | ConvertTo-Json -Compress))
        }
    }
} catch {
    Step-Result '上传员工手册' $false $_.Exception.Message
}

# -----------------------------------------------------------------------------
# 步骤 4：知识库问题聊天 —— 断言回复含 请假/审批/OA，且 agentSteps 含 SUB_AGENT
# -----------------------------------------------------------------------------
try {
    $r1 = Post-Api '/api/chat' @{ sessionId = $sessionId; message = '请假的流程是什么？' }
    if ($null -eq $r1 -or $r1.code -ne 0) {
        Step-Result '知识库问答(请假流程)' $false ("响应=" + ($r1 | ConvertTo-Json -Compress))
    } else {
        $reply1 = [string]$r1.data.reply
        $kwHit  = ($reply1 -match '请假' -or $reply1 -match '审批' -or $reply1 -match 'OA')
        $hasSub = $false
        foreach ($st in $r1.data.agentSteps) { if ($st.type -eq 'SUB_AGENT') { $hasSub = $true } }
        $ok = $kwHit -and $hasSub
        Step-Result '知识库问答(请假流程)' $ok `
            ("kwHit={0}, subAgent={1}, reply={2}" -f $kwHit, $hasSub, $reply1)
    }
} catch {
    Step-Result '知识库问答(请假流程)' $false $_.Exception.Message
}

# -----------------------------------------------------------------------------
# 步骤 5：天气问题聊天 —— 断言回复含城市(乌鲁木齐)与温度(℃)
# -----------------------------------------------------------------------------
try {
    $r2 = Post-Api '/api/chat' @{ sessionId = $sessionId; message = '今天乌鲁木齐天气怎么样？' }
    if ($null -eq $r2 -or $r2.code -ne 0) {
        Step-Result '天气问答' $false ("响应=" + ($r2 | ConvertTo-Json -Compress))
    } else {
        $reply2 = [string]$r2.data.reply
        $hasCity = $reply2.Contains('乌鲁木齐')
        $hasTemp = $reply2.Contains([char]0x2103)   # ℃
        $ok = $hasCity -and $hasTemp
        Step-Result '天气问答' $ok ("city={0}, temp={1}, reply={2}" -f $hasCity, $hasTemp, $reply2)
    }
} catch {
    Step-Result '天气问答' $false $_.Exception.Message
}

# -----------------------------------------------------------------------------
# 步骤 6：上传一次性文档（拿到一个待删 docId）
# -----------------------------------------------------------------------------
$oneoffDocId = $null
try {
    $oneoffPath = Join-Path $tmp 'rag_e2e_oneoff.txt'
    [System.IO.File]::WriteAllText($oneoffPath,
        'E2E 一次性文档：此文件仅用于演示高危删除审批闭环，用完即删。',
        (New-Object System.Text.UTF8Encoding($false)))
    $up2 = Upload-Doc $oneoffPath
    if ($null -ne $up2 -and $up2.code -eq 0 -and $up2.data.status -eq 'PROCESSED') {
        $oneoffDocId = [long]$up2.data.docId
        Step-Result '上传一次性文档' $true ("docId=" + $oneoffDocId)
    } else {
        Step-Result '上传一次性文档' $false ("响应=" + ($up2 | ConvertTo-Json -Compress))
    }
} catch {
    Step-Result '上传一次性文档' $false $_.Exception.Message
}

# -----------------------------------------------------------------------------
# 步骤 7：高危删除聊天 —— 断言回复含“审批”，并解析出审批 ID
# -----------------------------------------------------------------------------
$approvalId = $null
try {
    if ($null -eq $oneoffDocId) {
        Step-Result '高危删除聊天' $false "无一次性文档 docId，跳过"
    } else {
        $delMsg = "请把文档 $oneoffDocId 删除掉"
        $r3 = Post-Api '/api/chat' @{ sessionId = $sessionId; message = $delMsg }
        if ($null -eq $r3 -or $r3.code -ne 0) {
            Step-Result '高危删除聊天' $false ("响应=" + ($r3 | ConvertTo-Json -Compress))
        } else {
            $reply3 = [string]$r3.data.reply
            $hasApprovalWord = $reply3.Contains('审批')
            # 优先从回复文案“审批编号 N”解析；兜底从 ANSWER 步骤 detail.approvalId 取
            $m = [regex]::Match($reply3, '审批编号\s*(\d+)')
            if ($m.Success) {
                $approvalId = [long]$m.Groups[1].Value
            } else {
                foreach ($st in $r3.data.agentSteps) {
                    if ($st.type -eq 'ANSWER' -and $null -ne $st.detail.approvalId) {
                        $approvalId = [long]$st.detail.approvalId
                    }
                }
            }
            $ok = $hasApprovalWord -and ($null -ne $approvalId)
            Step-Result '高危删除聊天' $ok `
                ("hasApprovalWord={0}, approvalId={1}, reply={2}" -f $hasApprovalWord, $approvalId, $reply3)
        }
    }
} catch {
    Step-Result '高危删除聊天' $false $_.Exception.Message
}

# -----------------------------------------------------------------------------
# 步骤 8：批准审批单 —— P3 项9：approve 后异步执行软删除，轮询执行态直到 SUCCEEDED，
#         再断言「/api/docs 无该文档 且 /api/recycle 有该文档」（软删除语义，不再断言「已彻底删除」）
# -----------------------------------------------------------------------------
try {
    if ($null -eq $approvalId) {
        Step-Result '批准审批' $false "未拿到 approvalId，跳过"
    } else {
        $ap = Post-Api "/api/approvals/$approvalId/approve" @{ userId = 'alice'; note = 'e2e 确认删除' }
        if ($null -eq $ap -or $ap.code -ne 0) {
            Step-Result '批准审批' $false ("响应=" + ($ap | ConvertTo-Json -Compress))
        } else {
            # approve 仅受理（QUEUED），轮询审批详情直到 executionState=SUCCEEDED/FAILED
            $execState = 'QUEUED'
            $finalAnswer = $null
            for ($i = 0; $i -lt 30; $i++) {
                Start-Sleep -Milliseconds 800
                $det = Get-Api "/api/approvals/$approvalId"
                if ($null -ne $det -and $det.code -eq 0) {
                    $execState = [string]$det.data.executionState
                    $finalAnswer = [string]$det.data.finalAnswer
                    if ($execState -eq 'SUCCEEDED' -or $execState -eq 'FAILED') { break }
                }
            }
            $statusOk = ($ap.data.status -eq 'APPROVED') -and ($execState -eq 'SUCCEEDED')
            Step-Result '批准审批(软删除受理)' $statusOk `
                ("status={0}, execState={1}, finalAnswer={2}" -f $ap.data.status, $execState, $finalAnswer)
        }

        # P3 项9 断言：/api/docs 无该文档 且 /api/recycle 有该文档
        if ($null -ne $oneoffDocId) {
            $docs = Get-Api '/api/docs'
            $inDocs = $false
            if ($null -ne $docs -and $docs.code -eq 0) {
                foreach ($d in $docs.data) { if ([long]$d.docId -eq $oneoffDocId) { $inDocs = $true } }
            }
            $recycle = Get-Api '/api/recycle?limit=50'
            $inRecycle = $false
            if ($null -ne $recycle -and $recycle.code -eq 0) {
                foreach ($r in $recycle.data.records) { if ([long]$r.docId -eq $oneoffDocId) { $inRecycle = $true } }
            }
            $recycleOk = (-not $inDocs) -and $inRecycle
            Step-Result '软删除语义(/docs无且/recycle有)' $recycleOk `
                ("docId={0}, inDocs={1}, inRecycle={2}" -f $oneoffDocId, $inDocs, $inRecycle)
        }
    }
} catch {
    Step-Result '批准审批' $false $_.Exception.Message
}

# -----------------------------------------------------------------------------
# 汇总
# -----------------------------------------------------------------------------
Write-Host "[E2E] ===== 汇总 ====="
$passCount = ($script:Results | Where-Object { $_.Pass }).Count
$failCount = ($script:Results | Where-Object { -not $_.Pass }).Count
foreach ($r in $script:Results) {
    $mark = if ($r.Pass) { 'PASS' } else { 'FAIL' }
    Write-Host ("[E2E]   {0,-22} {1}" -f $r.Name, $mark)
}
Write-Host ("[E2E] 合计: PASS={0} FAIL={1}" -f $passCount, $failCount)

if ($failCount -eq 0) {
    Write-Host "[E2E] 全部通过。"
    exit 0
} else {
    Write-Host "[E2E] 存在失败用例。"
    exit 1
}
