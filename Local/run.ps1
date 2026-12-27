param([switch]$CheckOnly,[switch]$Stop,[switch]$NoBrowser)
$ErrorActionPreference='Stop'
[Console]::OutputEncoding=[System.Text.Encoding]::UTF8
Set-Location -LiteralPath $PSScriptRoot
$base='http://127.0.0.1:5173'
$pidFile="$PSScriptRoot\cache\desktop.pid"
function Test-DovideoService {
    try {return ((Invoke-RestMethod -Uri "$base/health" -TimeoutSec 2 -NoProxy).edition -eq 'DOVideo-Local')}catch{return $false}
}
if($Stop){
    if(Test-Path -LiteralPath $pidFile){
        $appId=[int](Get-Content -LiteralPath $pidFile)
        $app=Get-CimInstance Win32_Process -Filter "ProcessId=$appId"
        if($app.Name -eq 'java.exe' -and $app.CommandLine.Contains('desktop.Desktop') -and $app.CommandLine.Contains($PSScriptRoot)){
            & taskkill.exe /PID "$appId" /T /F | Out-Null
            Write-Host '本地服务已停止。'
        }else{Write-Host '项目进程已退出。'}
    }
    exit 0
}
$java='D:\java\jdk-21.0.12.1+1\bin\java.exe'
if(!(Test-Path $java)){$java=(Get-Command java.exe).Source}
$ff='D:\ffmpeg\ffmpeg-9.0.1-essentials_build\bin'
if(!(Test-Path "$ff\ffmpeg.exe")){$ff=Split-Path (Get-Command ffmpeg.exe).Source}
foreach($p in @($java,"$ff\ffmpeg.exe","$ff\ffprobe.exe",'.venv\Scripts\python.exe','.venv\Scripts\yt-dlp.exe','classes\desktop\Desktop.class','BOOT-INF\lib','web\index.html','worker.py','llama\llama-server.exe','llama\llama-completion.exe','models\tokens.txt','models\bge-small-zh-v1.5\model_quantized.onnx','models\bge-small-zh-v1.5\tokenizer.json')){
    if(!(Test-Path -LiteralPath $p)){throw "缺少 $p"}
}
if((Get-Item models/model.int8.onnx).Length -ne 239233841){throw '语音模型不完整'}
if((Get-Item Qwen3.gguf).Length -ne 1107409472){throw '语言模型不完整'}
if((Get-Item models/bge-small-zh-v1.5/model_quantized.onnx).Length -ne 24010842){throw '向量模型不完整'}
if($CheckOnly) {
    foreach($v in @(
        @('Qwen3.gguf','b139949c5bd74937ad8ed8c8cf3d9ffb1e99c866c823204dc42c0d91fa181897'),
        @('models/model.int8.onnx','c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51'),
        @('models/bge-small-zh-v1.5/model_quantized.onnx','15b717c382bcb518ba457b93ea6850ede7f4f1cd8937454aa06972366cd19bcc')
    )){
        if((Get-FileHash $v[0]).Hash -ne $v[1]){throw "模型校验失败 $($v[0])"}
    }
    & $java -version
    & .\.venv\Scripts\yt-dlp.exe --version
    & .\.venv\Scripts\python.exe -B -c 'import rapidocr_onnxruntime, sherpa_onnx, tokenizers, onnxruntime; print("OCR + ASR + BGE-ONNX OK")'
    if($LASTEXITCODE){throw '识别环境异常'}
    Write-Host "自检通过。服务在线 $(Test-DovideoService)"
    exit 0
}
if(!(Test-DovideoService)){
    New-Item cache -ItemType Directory -Force|Out-Null
    $argList=@('-Xms64m','-Xmx640m','-Dfile.encoding=UTF-8','-Dstdout.encoding=UTF-8','-Dstderr.encoding=UTF-8',('"-Dmedia.bin='+$ff+'"'),('"-Djava.io.tmpdir='+$PSScriptRoot+'\cache"'),'-cp','"classes;BOOT-INF/classes;BOOT-INF/lib/*"','desktop.Desktop')
    $server=Start-Process -FilePath $java -WorkingDirectory $PSScriptRoot -ArgumentList $argList -PassThru -WindowStyle Hidden -RedirectStandardOutput "$PSScriptRoot\cache\out.log" -RedirectStandardError "$PSScriptRoot\cache\err.log"
    for($i=0;$i -lt 30;$i++){
        Start-Sleep -Milliseconds 600
        if($server.HasExited){throw '启动失败，请检查端口和 Local\cache\out.log'}
        if(Test-DovideoService){break}
    }
    if(!(Test-DovideoService)){throw '启动超时，请检查 Local\cache\out.log'}
    [IO.File]::WriteAllText($pidFile,[string]$server.Id)
}
Write-Host "DOVideo-AI 已就绪 $base"
if(!$NoBrowser){
    $edge='C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe'
    if(Test-Path $edge){Start-Process -FilePath $edge -ArgumentList "$base/"}else{Start-Process "$base/"}
}
