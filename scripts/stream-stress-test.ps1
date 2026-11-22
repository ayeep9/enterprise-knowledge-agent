# =============================================================================
# P16 流式压测脚本 stream-stress-test.ps1
# -----------------------------------------------------------------------------
# 覆盖三类场景（不破坏业务链路，仅产生临时会话/流记录）：
#   1) concurrent : 并发发起 N 条新标准 SSE 流（/internal/agent/stream/chat），
#                   统计事件数、分片数、字数、首分片时延、失败率；
#   2) disconnect : 单条流在指定毫秒后主动断连，随后查询调试面板确认
#                   审计状态为 INTERRUPTED（验证 P15 断连取消 + P16 观测）；
#   3) hotswitch  : 通过 Nacos 热切换 ai.agent.stream.legacy-route.enabled，
#                   验证旧接口 /api/chat/stream 在 false 时返回 503/6501、
#                   true 时恢复原逻辑，并最终把 Nacos 配置逐字复原。
#
# 依赖：PowerShell 7（Add-Type 编译 C# 并发助手）、网关已启动、Nacos 可达、
#       Ollama 可用（否则流会以 error 事件结束，压测指标仍会输出）。
# 用法：
#   pwsh -File scripts/stream-stress-test.ps1 -Mode all -Concurrency 4
#   pwsh -File scripts/stream-stress-test.ps1 -Mode concurrent -Concurrency 8
#   pwsh -File scripts/stream-stress-test.ps1 -Mode disconnect -DisconnectAfterMs 600
# =============================================================================

[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://127.0.0.1:18180',
    [string]$InternalToken = $(if ($env:RAG_INTERNAL_TOKEN) { $env:RAG_INTERNAL_TOKEN } else { 'rag-internal-2026' }),
    [string]$User = 'alice',
    [string]$Password = 'rag123456',
    [string]$DeviceFingerprint = 'p16-stress-fp',
    [ValidateSet('all', 'concurrent', 'disconnect', 'hotswitch')]
    [string]$Mode = 'all',
    [int]$Concurrency = 4,
    [string]$Query = '请简述员工手册中的请假流程',
    [int]$TimeoutSeconds = 60,
    [int]$DisconnectAfterMs = 800,
    [string]$NacosAddr = $(if ($env:NACOS_DOCKER_ADDR) { $env:NACOS_DOCKER_ADDR } else { '127.0.0.1:18848' }),
    [string]$DataId = 'rag-gateway.yaml',
    [switch]$Json
)

$ErrorActionPreference = 'Continue'
$ProgressPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$NL = [Environment]::NewLine

$BaseUrl = $BaseUrl.TrimEnd('/')
$NacosUrl = 'http://' + $NacosAddr.TrimEnd('/')
$script:Results = [System.Collections.ArrayList]::new()
$script:Token = $null
$script:StartedAt = Get-Date

function Add-Result {
    param([string]$Name, [bool]$Pass, [string]$Detail)
    [void]$script:Results.Add([pscustomobject]@{ name = $Name; pass = $Pass; detail = $Detail })
    $mark = if ($Pass) { 'PASS' } else { 'FAIL' }
    Write-Host ("[stress] [{0}] {1} -- {2}" -f $mark, $Name, $Detail)
}

function Write-Info { param([string]$Text) Write-Host ("[stress] " + $Text) }

function Get-Api {
    param([string]$Path)
    $headers = @{
        'X-Internal-Token'     = $InternalToken
        'X-Auth-Token'         = [string]$script:Token
        'X-Device-Fingerprint' = $DeviceFingerprint
    }
    return Invoke-RestMethod -Method Get -Uri ($BaseUrl + $Path) -Headers $headers -TimeoutSec 20
}

function Invoke-Login {
    $headers = @{ 'X-Device-Fingerprint' = $DeviceFingerprint; 'Content-Type' = 'application/json; charset=utf-8' }
    $body = @{ userId = $User; password = $Password } | ConvertTo-Json -Compress
    $resp = Invoke-RestMethod -Method Post -Uri ($BaseUrl + '/api/auth/login') -Headers $headers -Body ([System.Text.Encoding]::UTF8.GetBytes($body))
    if ($null -eq $resp -or $resp.code -ne 0 -or $null -eq $resp.data.token) {
        throw ('登录失败：' + ($resp | ConvertTo-Json -Compress))
    }
    $script:Token = [string]$resp.data.token
    Write-Info ("登录成功 user={0} token={1}..." -f $User, $script:Token.Substring(0, [Math]::Min(8, $script:Token.Length)))
}

function New-AgentSession {
    # P15/P16 新流式链路走 P13 SessionManager（agent_session 表），必须用 /internal/session 创建；
    # 旧 /api/sessions 建的是 chat 会话表，新流会直接回 "会话不存在"。
    param([string]$Title)
    $headers = @{
        'X-Internal-Token'     = $InternalToken
        'X-Auth-Token'         = [string]$script:Token
        'X-Device-Fingerprint' = $DeviceFingerprint
        'Content-Type'         = 'application/json; charset=utf-8'
    }
    $body = @{ title = $Title } | ConvertTo-Json -Compress
    $resp = Invoke-RestMethod -Method Post -Uri ($BaseUrl + '/internal/session') -Headers $headers -Body ([System.Text.Encoding]::UTF8.GetBytes($body)) -TimeoutSec 20
    if ($null -eq $resp -or $resp.code -ne 0 -or $null -eq $resp.data.id) {
        throw ('创建 Agent 会话失败：' + ($resp | ConvertTo-Json -Compress))
    }
    return [long]$resp.data.id
}

function New-LegacySession {
    # 旧 /api/chat/stream 仍使用旧 chat 会话表，探测旧接口时需要旧会话 ID。
    param([string]$Title)
    $headers = @{
        'X-Auth-Token'         = [string]$script:Token
        'X-Device-Fingerprint' = $DeviceFingerprint
        'Content-Type'         = 'application/json; charset=utf-8'
    }
    $body = @{ userId = $User; title = $Title } | ConvertTo-Json -Compress
    $resp = Invoke-RestMethod -Method Post -Uri ($BaseUrl + '/api/sessions') -Headers $headers -Body ([System.Text.Encoding]::UTF8.GetBytes($body)) -TimeoutSec 20
    if ($null -eq $resp -or $resp.code -ne 0 -or $null -eq $resp.data.sessionId) {
        throw ('创建旧会话失败：' + ($resp | ConvertTo-Json -Compress))
    }
    return [long]$resp.data.sessionId
}

# -----------------------------------------------------------------------------
# C# 并发 SSE 客户端（HttpClient + 逐行读取；避免 PowerShell 线程无 Runspace）
# -----------------------------------------------------------------------------
$csharp = @'
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace P16Stress
{
    public class SseResult
    {
        public string TraceId { get; set; }
        public string Status { get; set; } = "unknown";
        public int HttpStatus { get; set; }
        public int Events { get; set; }
        public int Chunks { get; set; }
        public long Chars { get; set; }
        public long FirstChunkMs { get; set; } = -1;
        public long ElapsedMs { get; set; }
        public int Code { get; set; }
        public string Error { get; set; }
        public long SessionId { get; set; }
    }

    public static class SseStress
    {
        public static async Task<SseResult> RunAsync(string url, string internalToken, string authToken,
            string fingerprint, long sessionId, int cancelAfterMs, int timeoutMs)
        {
            var result = new SseResult { TraceId = "p16-stress-" + Guid.NewGuid().ToString("N").Substring(0, 10), SessionId = sessionId };
            var watch = Stopwatch.StartNew();
            var handler = new HttpClientHandler();
            var client = new HttpClient(handler) { Timeout = TimeSpan.FromMilliseconds(timeoutMs) };
            var cts = new CancellationTokenSource();
            if (cancelAfterMs > 0) { cts.CancelAfter(cancelAfterMs); }
            try
            {
                using var request = new HttpRequestMessage(HttpMethod.Get, url);
                request.Headers.TryAddWithoutValidation("Accept", "text/event-stream");
                request.Headers.TryAddWithoutValidation("X-Internal-Token", internalToken);
                request.Headers.TryAddWithoutValidation("X-Auth-Token", authToken);
                request.Headers.TryAddWithoutValidation("X-Device-Fingerprint", fingerprint);
                request.Headers.TryAddWithoutValidation("X-Trace-Id", result.TraceId);
                using var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cts.Token).ConfigureAwait(false);
                result.HttpStatus = (int)response.StatusCode;
                if (!response.IsSuccessStatusCode)
                {
                    string body = string.Empty;
                    try { body = await response.Content.ReadAsStringAsync().ConfigureAwait(false); } catch { }
                    result.Status = "http-" + result.HttpStatus;
                    result.Error = body.Length > 300 ? body.Substring(0, 300) : body;
                    return result;
                }
                using var stream = await response.Content.ReadAsStreamAsync(cts.Token).ConfigureAwait(false);
                using var reader = new StreamReader(stream, Encoding.UTF8);
                string currentEvent = null;
                var data = new StringBuilder();
                string line;
                while ((line = await reader.ReadLineAsync().WaitAsync(cts.Token).ConfigureAwait(false)) != null)
                {
                    if (line.Length == 0)
                    {
                        if (currentEvent != null && data.Length > 0)
                        {
                            result.Events++;
                            string payload = data.ToString();
                            string text = ExtractText(payload);
                            if (currentEvent == "chunk")
                            {
                                result.Chunks++;
                                result.Chars += text == null ? 0 : text.Length;
                                if (result.FirstChunkMs < 0) { result.FirstChunkMs = watch.ElapsedMilliseconds; }
                            }
                            if (currentEvent == "error")
                            {
                                result.Status = "failed";
                                result.Code = ExtractInt(payload, "code");
                                result.Error = ExtractString(payload, "message");
                                return result;
                            }
                            if (currentEvent == "completion")
                            {
                                result.Status = "completed";
                                return result;
                            }
                        }
                        currentEvent = null;
                        data.Clear();
                        continue;
                    }
                    if (line.StartsWith("event:", StringComparison.Ordinal)) { currentEvent = line.Substring(6).Trim(); }
                    else if (line.StartsWith("data:", StringComparison.Ordinal)) { data.Append(line.Substring(5).TrimStart()); }
                }
                result.Status = "closed";
                return result;
            }
            catch (OperationCanceledException)
            {
                result.Status = cancelAfterMs > 0 ? "disconnected" : "timeout";
                result.Error = cancelAfterMs > 0 ? ("客户端在 " + cancelAfterMs + "ms 后主动断连") : ("超过 " + timeoutMs + "ms 未结束");
                return result;
            }
            catch (Exception ex)
            {
                result.Status = "exception";
                result.Error = ex.GetType().Name + ": " + ex.Message;
                return result;
            }
            finally
            {
                result.ElapsedMs = watch.ElapsedMilliseconds;
                cts.Dispose();
                client.Dispose();
                handler.Dispose();
            }
        }

        private static JsonElement? Root(string payload)
        {
            try
            {
                using var doc = JsonDocument.Parse(payload);
                return doc.RootElement.Clone();
            }
            catch { return null; }
        }

        private static string ExtractText(string payload)
        {
            var root = Root(payload);
            if (root == null) { return null; }
            if (root.Value.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object
                && data.TryGetProperty("text", out var text) && text.ValueKind == JsonValueKind.String)
            {
                return text.GetString();
            }
            return null;
        }

        private static int ExtractInt(string payload, string name)
        {
            var root = Root(payload);
            if (root != null && root.Value.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number)
            {
                return v.GetInt32();
            }
            return 0;
        }

        private static string ExtractString(string payload, string name)
        {
            var root = Root(payload);
            if (root != null && root.Value.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String)
            {
                return v.GetString();
            }
            return null;
        }
    }
}
'@

if (-not ('P16Stress.SseStress' -as [type])) {
    Add-Type -TypeDefinition $csharp -Language CSharp
}

function Invoke-StreamTasks {
    param([long[]]$SessionIds, [int]$CancelAfterMs)
    $tasks = [System.Collections.Generic.List[System.Threading.Tasks.Task[P16Stress.SseResult]]]::new()
    foreach ($sid in $SessionIds) {
        $url = $BaseUrl + '/internal/agent/stream/chat?sessionId=' + $sid + '&query=' + [uri]::EscapeDataString($Query)
        $tasks.Add([P16Stress.SseStress]::RunAsync($url, $InternalToken, [string]$script:Token, $DeviceFingerprint, $sid,
            $CancelAfterMs, ($TimeoutSeconds * 1000)))
    }
    [void][System.Threading.Tasks.Task]::WaitAll([System.Threading.Tasks.Task[]]$tasks.ToArray(), [TimeSpan]::FromSeconds($TimeoutSeconds + 15))
    $list = [System.Collections.ArrayList]::new()
    foreach ($t in $tasks) {
        if ($t.Status -eq [System.Threading.Tasks.TaskStatus]::RanToCompletion) { [void]$list.Add($t.Result) }
        else { [void]$list.Add([pscustomobject]@{ TraceId = 'n/a'; Status = 'unfinished'; HttpStatus = 0; Events = 0; Chunks = 0; Chars = 0; FirstChunkMs = -1; ElapsedMs = 0; Code = 0; Error = '任务未在超时前结束'; SessionId = 0 }) }
    }
    return $list
}

function Test-Concurrent {
    $n = [Math]::Max(1, [Math]::Min(16, $Concurrency))
    Write-Info ("并发压测开始 concurrency={0} query={1}" -f $n, $Query)
    $sessions = @()
    for ($i = 0; $i -lt $n; $i++) { $sessions += (New-AgentSession ('P16 压测会话 ' + ($i + 1))) }
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $results = Invoke-StreamTasks -SessionIds $sessions -CancelAfterMs 0
    $watch.Stop()
    $completed = @($results | Where-Object { $_.Status -eq 'completed' })
    $failed = @($results | Where-Object { $_.Status -eq 'failed' -or $_.Status -like 'http-*' -or $_.Status -eq 'exception' -or $_.Status -eq 'unfinished' })
    $firsts = @($results | Where-Object { $_.FirstChunkMs -ge 0 } | ForEach-Object { $_.FirstChunkMs })
    $avgFirst = if ($firsts.Count -gt 0) { [int](($firsts | Measure-Object -Average).Average) } else { -1 }
    $summary = ("completed={0}/{1} failed={2} 平均首分片={3}ms 总耗时={4}ms" -f $completed.Count, $n, $failed.Count, $avgFirst, $watch.ElapsedMilliseconds)
    Write-Info ('并发结果：' + $summary)
    foreach ($r in $results) {
        Write-Host ("[stress]   trace={0} session={1} status={2} http={3} events={4} chunks={5} chars={6} first={7}ms elapsed={8}ms {9}" -f
            $r.TraceId, $r.SessionId, $r.Status, $r.HttpStatus, $r.Events, $r.Chunks, $r.Chars, $r.FirstChunkMs, $r.ElapsedMs, $(if ($r.Error) { 'err=' + $r.Error } else { '' }))
    }
    $pass = ($completed.Count -eq $n)
    Add-Result '并发流式' $pass $summary
    return $results
}

function Test-Disconnect {
    Write-Info ("断连压测开始 断连时延={0}ms" -f $DisconnectAfterMs)
    $sid = New-AgentSession 'P16 断连会话'
    $results = Invoke-StreamTasks -SessionIds @($sid) -CancelAfterMs $DisconnectAfterMs
    $r = $results[0]
    Write-Info ("断连结果：trace={0} status={1} chunks={2} elapsed={3}ms" -f $r.TraceId, $r.Status, $r.Chunks, $r.ElapsedMs)
    $disconnected = ($r.Status -eq 'disconnected' -or $r.Status -eq 'timeout')
    Add-Result '主动断连' $disconnected ("status=" + $r.Status + " 断连前分片=" + $r.Chunks)
    # 服务端取消不是立即感知的：它在「下一次向已断开连接写分片」时才失败并回调 onCancelled，
    # 实测冷启动首片约 4-5s，因此这里必须轮询 auditStatus（最长 20s），不能固定 sleep 1.5s。
    $auditStatus = $null
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.ElapsedMilliseconds -lt 20000) {
        try {
            $detail = Get-Api ('/internal/stream-debug/detail/' + $r.TraceId)
            if ($detail.code -eq 0 -and $null -ne $detail.data -and $detail.data.auditStatus) {
                $auditStatus = [string]$detail.data.auditStatus
                break
            }
        } catch {
            Write-Info ('调试详情查询失败：' + $_.Exception.Message)
        }
        Start-Sleep -Milliseconds 500
    }
    Write-Info ('调试面板审计状态：' + $(if ($auditStatus) { $auditStatus } else { '<空>' }))
    Add-Result '断连审计' ($auditStatus -eq 'INTERRUPTED') ("auditStatus=" + $auditStatus + " traceId=" + $r.TraceId)
}

function Get-NacosContent {
    $uri = $NacosUrl + '/nacos/v1/cs/configs?dataId=' + [uri]::EscapeDataString($DataId) + '&group=DEFAULT_GROUP&tenant='
    return [string](Invoke-WebRequest -Method Get -Uri $uri -TimeoutSec 15 -UseBasicParsing).Content
}

function Publish-NacosContent {
    param([string]$Content)
    $body = @{
        dataId  = $DataId
        group   = 'DEFAULT_GROUP'
        tenant  = ''
        type    = 'yaml'
        content = $Content
    }
    $resp = Invoke-WebRequest -Method Post -Uri ($NacosUrl + '/nacos/v1/cs/configs') -Body $body -TimeoutSec 20 -UseBasicParsing
    return ([string]$resp.Content).Trim() -eq 'true'
}

function Set-LegacyRouteManaged {
    param([string]$BaseContent, [bool]$Enabled)
    $begin = '# >>> P16 stream-stress managed block (auto-replaced) >>>'
    $end = '# <<< P16 stream-stress managed block <<<'
    $block = $begin + $NL + 'ai.agent.stream.legacy-route.enabled: ' + $(if ($Enabled) { 'true' } else { 'false' }) + $NL + $end
    if ($BaseContent -match [regex]::Escape($begin)) {
        return [regex]::Replace($BaseContent, '(?s)' + [regex]::Escape($begin) + '.*?' + [regex]::Escape($end), $block)
    }
    return $BaseContent.TrimEnd() + $NL + $NL + $block + $NL
}

function Get-LegacyRouteState {
    $status = Get-Api '/internal/stream-debug/status'
    if ($status.code -eq 0) { return [bool]$status.data.legacyRouteEnabled }
    return $null
}

function Wait-LegacyRouteState {
    # Nacos 单机推送 + Spring 侧绑定生效约 2-3s（实测），status 可能先于 properties 生效被读到，
    # 因此必须轮询到期望值再探测旧接口，否则会把刚发布的配置判成未生效。
    param([bool]$Expected, [int]$TimeoutMs = 12000)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $last = $null
    while ($sw.ElapsedMilliseconds -lt $TimeoutMs) {
        $last = Get-LegacyRouteState
        if ($last -eq $Expected) { return $last }
        Start-Sleep -Milliseconds 400
    }
    return $last
}

function Test-OldPathStatus {
    $url = $BaseUrl + '/api/chat/stream?sessionId=' + $script:LegacyCheckSession + '&message=' + [uri]::EscapeDataString('ping')
    $handler = [System.Net.Http.HttpClientHandler]::new()
    $client = [System.Net.Http.HttpClient]::new($handler)
    # 旧 SSE 接口在 handler 内同步跑完 RAG+模型才返回响应头（实测 30s+），探测超时不能按普通接口设 10s
    $client.Timeout = [TimeSpan]::FromSeconds(90)
    try {
        $req = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::Get, $url)
        [void]$req.Headers.TryAddWithoutValidation('X-Auth-Token', [string]$script:Token)
        [void]$req.Headers.TryAddWithoutValidation('X-Device-Fingerprint', $DeviceFingerprint)
        [void]$req.Headers.TryAddWithoutValidation('Accept', 'text/event-stream')
        $resp = $client.SendAsync($req, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead).GetAwaiter().GetResult()
        $status = [int]$resp.StatusCode
        $ctype = $resp.Content.Headers.ContentType
        $body = ''
        if ($status -ge 400) { $body = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult() }
        $resp.Dispose()
        return [pscustomobject]@{ Status = $status; ContentType = $(if ($ctype) { $ctype.MediaType } else { '' }); Body = $body }
    } finally {
        $client.Dispose(); $handler.Dispose()
    }
}

function Test-OldPathStatusRetry {
    # 连续探测会撞上 Sentinel 入口 QPS 规则（实测恢复探测返回 429），429 不是路由逻辑问题，重试即可。
    param([int]$Retries = 4)
    $probe = $null
    for ($i = 0; $i -lt $Retries; $i++) {
        $probe = Test-OldPathStatus
        if ($probe.Status -ne 429) { return $probe }
        Write-Info ('旧接口探测被 Sentinel 限流(429)，2s 后重试 ' + ($i + 1) + '/' + $Retries)
        Start-Sleep -Milliseconds 2000
    }
    return $probe
}

function Test-HotSwitch {
    Write-Info ('Nacos 热切换验证 dataId={0} addr={1}' -f $DataId, $NacosAddr)
    $origin = Get-NacosContent
    $sha1 = [System.Security.Cryptography.SHA1]::Create()
    $originHash = [Convert]::ToHexString($sha1.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($origin)))
    Write-Info ("原始配置长度={0} sha1={1}" -f $origin.Length, $originHash.Substring(0, 12))
    if ($origin -match '(?m)^ai:\s*$') {
        Write-Info '警告：Nacos 配置已存在顶层 ai: 段，扁平键可能与其冲突，请人工确认。'
    }
    $script:LegacyCheckSession = New-LegacySession 'P16 旧路由灰度会话'
    try {
        $disabled = Set-LegacyRouteManaged -BaseContent $origin -Enabled $false
        if (-not (Publish-NacosContent -Content $disabled)) { throw 'Nacos 发布失败（关闭 legacy-route）' }
        $stateOff = Wait-LegacyRouteState -Expected $false -TimeoutMs 12000
        Write-Info ('热切换后 status.legacyRouteEnabled=' + $stateOff + '（已轮询等待生效）')
        $offProbe = Test-OldPathStatusRetry
        Write-Info ("legacy-route=false 时旧接口：HTTP={0} content-type={1} body={2}" -f $offProbe.Status, $offProbe.ContentType, $offProbe.Body)
        $offOk = ($stateOff -eq $false) -and ($offProbe.Status -eq 503) -and ($offProbe.Body -match '6501')
        Add-Result '热切换-关闭旧路由' $offOk ("status.legacyRouteEnabled={0} HTTP={1} code6501={2}" -f $stateOff, $offProbe.Status, ($offProbe.Body -match '6501'))

        $enabled = Set-LegacyRouteManaged -BaseContent $origin -Enabled $true
        if (-not (Publish-NacosContent -Content $enabled)) { throw 'Nacos 发布失败（恢复 legacy-route）' }
        $stateOn = Wait-LegacyRouteState -Expected $true -TimeoutMs 12000
        $onProbe = Test-OldPathStatusRetry
        Write-Info ("legacy-route=true 时旧接口：HTTP={0} content-type={1}" -f $onProbe.Status, $onProbe.ContentType)
        $onOk = ($stateOn -eq $true) -and ($onProbe.Status -eq 200) -and ($onProbe.ContentType -like 'text/event-stream*')
        Add-Result '热切换-恢复旧路由' $onOk ("status.legacyRouteEnabled={0} HTTP={1} content-type={2} 未重启" -f $stateOn, $onProbe.Status, $onProbe.ContentType)
    } finally {
        # 无论成败都逐字复原原始配置（P16 红线：不得留下灰度残留）
        $restored = Publish-NacosContent -Content $origin
        Start-Sleep -Milliseconds 1200
        $after = Get-NacosContent
        $afterHash = [Convert]::ToHexString($sha1.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($after)))
        $same = ($afterHash -eq $originHash)
        Write-Info ("配置复原：发布={0} 内容一致={1} 长度={2} sha1={3}" -f $restored, $same, $after.Length, $afterHash.Substring(0, 12))
        Add-Result 'Nacos 配置复原' $same ("sha1 一致={0} 长度={1}" -f $same, $after.Length)
        $sha1.Dispose()
    }
}

# -----------------------------------------------------------------------------
# 主流程
# -----------------------------------------------------------------------------
Write-Info ("===== P16 流式压测开始 base={0} mode={1} =====" -f $BaseUrl, $Mode)
try {
    Invoke-Login
} catch {
    Write-Host ('[stress] [FAIL] 登录 -- ' + $_.Exception.Message)
    exit 1
}

$health = $null
try { $health = Get-Api '/api/health' } catch { }
if ($null -ne $health -and $health.code -eq 0) {
    $svc = $health.data.services
    Write-Info ("健康检查 status={0} mysql={1} redis={2} milvus={3} minio={4} ollama={5}" -f $health.data.status, $svc.mysql, $svc.redis, $svc.milvus, $svc.minio, $svc.ollama)
    Add-Result '健康检查' ($health.data.status -eq 'UP') ("status=" + $health.data.status + " ollama=" + $svc.ollama)
} else {
    Add-Result '健康检查' $false '无法获取 /api/health'
}

$streamStatus = $null
try { $streamStatus = Get-Api '/internal/agent/stream/status' } catch { }
if ($null -ne $streamStatus -and $streamStatus.code -eq 0) {
    Write-Info ('流式运行态：' + ($streamStatus.data | ConvertTo-Json -Compress -Depth 4))
}

if ($Mode -eq 'all' -or $Mode -eq 'concurrent') { [void](Test-Concurrent) }
if ($Mode -eq 'all' -or $Mode -eq 'disconnect') { Test-Disconnect }
if ($Mode -eq 'all' -or $Mode -eq 'hotswitch') { Test-HotSwitch }

# -----------------------------------------------------------------------------
# 汇总
# -----------------------------------------------------------------------------
$total = $script:Results.Count
$passed = @($script:Results | Where-Object { $_.pass }).Count
$elapsed = [int]((Get-Date) - $script:StartedAt).TotalSeconds
Write-Host ''
Write-Info ("===== 压测汇总：{0}/{1} 通过，耗时 {2}s =====" -f $passed, $total, $elapsed)
foreach ($r in $script:Results) {
    Write-Info ("  [{0}] {1} -- {2}" -f $(if ($r.pass) { 'PASS' } else { 'FAIL' }), $r.name, $r.detail)
}
if ($Json) {
    [pscustomobject]@{
        baseUrl = $BaseUrl
        mode    = $Mode
        passed  = $passed
        total   = $total
        elapsedSeconds = $elapsed
        results = $script:Results
    } | ConvertTo-Json -Depth 6
}
if ($passed -ne $total) { exit 1 }
exit 0
