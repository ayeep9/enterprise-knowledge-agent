$ErrorActionPreference = 'Continue'
$base = 'http://localhost:18080'
$fp = 'mq-persist-fp-001'
$tmp = Join-Path $env:TEMP 'rag_mq'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
function RJ($p){ if(-not(Test-Path $p)){return $null}; $t=[System.IO.File]::ReadAllText($p,[Text.Encoding]::UTF8); if(!$t){return $null}; try{ $t|ConvertFrom-Json }catch{ $null } }
function PostJ($Path,$obj,$tok){ $json=$obj|ConvertTo-Json -Compress; $bf=Join-Path $tmp ('b_'+[guid]::NewGuid().ToString('N')+'.json'); $of=Join-Path $tmp ('o_'+[guid]::NewGuid().ToString('N')+'.json'); [IO.File]::WriteAllText($bf,$json,(New-Object Text.UTF8Encoding($false))); if($tok){& curl.exe -s -X POST "$base$Path" -H "Content-Type: application/json" -H "X-Auth-Token: $tok" -H "X-Device-Fingerprint: $fp" --data-binary "@$bf" -o $of}else{& curl.exe -s -X POST "$base$Path" -H "Content-Type: application/json" -H "X-Device-Fingerprint: $fp" --data-binary "@$bf" -o $of}; return (RJ $of) }
function GetJ($Path,$tok){ $of=Join-Path $tmp ('o_'+[guid]::NewGuid().ToString('N')+'.json'); & curl.exe -s -X GET "$base$Path" -H "X-Auth-Token: $tok" -H "X-Device-Fingerprint: $fp" -o $of; return (RJ $of) }

$login = PostJ '/api/auth/login' @{userId='alice';password='rag123456'} $null
$tok = [string]$login.data.token
Write-Output "login ok user=$($login.data.userId)"
$s = PostJ '/api/sessions' @{userId='alice';title='mq-persist'} $tok
$sid = [long]$s.data.sessionId
Write-Output "session=$sid"

$oneoff = Join-Path $tmp 'mq_oneoff.txt'
[IO.File]::WriteAllText($oneoff,'MQ persistence verification doc. Will be deleted after approve.',(New-Object Text.UTF8Encoding($false)))
$up = Join-Path $tmp ('up_'+[guid]::NewGuid().ToString('N')+'.json')
& curl.exe -s -X POST "$base/api/docs/upload" -H "X-Auth-Token: $tok" -H "X-Device-Fingerprint: $fp" -F "file=@$oneoff" -o $up
$upR = RJ $up
$docId = [long]$upR.data.docId
Write-Output "uploaded docId=$docId status=$($upR.data.status)"

$delMsg = [string]::Concat([char]0x8BF7,[char]0x628A,[char]0x6587,[char]0x6863," $docId ",[char]0x5220,[char]0x9664,[char]0x6389)
$r3 = PostJ '/api/chat' @{sessionId=$sid;message=$delMsg} $tok
$reply=[string]$r3.data.reply
$apprId=$null
foreach($st in $r3.data.agentSteps){ if($st.type -eq 'ANSWER' -and $st.detail.approvalId){ $apprId=[long]$st.detail.approvalId } }
if(-not $apprId){ foreach($st in $r3.data.agentSteps){ Write-Output ("STEP type="+$st.type+" detail="+($st.detail|ConvertTo-Json -Compress)) } }
Write-Output "delete-chat approvalId=$apprId"
Write-Output "reply_head=$($reply.Substring(0,[Math]::Min(120,$reply.Length)))"

$ap = PostJ "/api/approvals/$apprId/approve" @{userId='alice';note='mq persist test'} $tok
Write-Output "approve status=$($ap.data.status)"

Start-Sleep -Seconds 2
$det = GetJ "/api/approvals/$apprId" $tok
Write-Output "AFTER_APPROVAL id=$apprId status=$($det.data.status) execState=$($det.data.executionState) finalAnswer=[$($det.data.finalAnswer)]"
Write-Output "DOCID=$docId"
Write-Output "APPRID=$apprId"
