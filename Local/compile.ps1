[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference='Stop'
Set-Location -LiteralPath $PSScriptRoot
$jar=(Resolve-Path '../server/target/server-0.0.1-SNAPSHOT.jar').Path
$bin=Split-Path (Get-Command javac.exe).Source
if(!(Test-Path 'BOOT-INF/lib')) {
    & "$bin\jar.exe" xf "$jar" BOOT-INF/lib BOOT-INF/classes/com
    if($LASTEXITCODE){throw 'Extract failed'}
}
New-Item classes,cache,generated -ItemType Directory -Force |Out-Null
# A desktop-only overlay keeps short slide changes at their exact frame time.
$ctx=[IO.File]::ReadAllText((Resolve-Path '../server/src/main/java/com/example/server/service/VideoContextService.java').Path)
$ctx=$ctx.Replace('FALLBACK_FRAME_INTERVAL_MS = 30_000L','FALLBACK_FRAME_INTERVAL_MS = 12_000L').Replace('previousHash ^ imageHash) <= 5','previousHash ^ imageHash) <= 0').Replace('windowStart(frame.timestampMs())','frame.timestampMs()').Replace('startMs + SEGMENT_MS','startMs + (transcripts.isEmpty() ? FALLBACK_FRAME_INTERVAL_MS : SEGMENT_MS)')
[IO.File]::WriteAllText("$PSScriptRoot\generated\VideoContextService.java",$ctx,[Text.UTF8Encoding]::new($false))
$src=@('generated/VideoContextService.java','Engine.java')
if(Test-Path 'Desktop.java'){$src+='Desktop.java'}
& "$bin\javac.exe" -encoding UTF-8 -parameters -proc:none -cp "BOOT-INF/classes;BOOT-INF/lib/*" -d classes @src
if($LASTEXITCODE){throw 'Compilation failed'}

