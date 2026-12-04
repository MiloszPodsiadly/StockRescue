param(
  [string]$SourceDirectory = '.tools/sr007-p05-source',
  [string]$FfmpegDirectory = '.tools/ffmpeg-9.1/ffmpeg-9.1-essentials_build/bin'
)

$ErrorActionPreference = 'Stop'
$repositoryRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$sourceRoot = Join-Path $repositoryRoot $SourceDirectory
$ffmpegRoot = Join-Path $repositoryRoot $FfmpegDirectory
$ffmpeg = Join-Path $ffmpegRoot 'ffmpeg.exe'
$ffprobe = Join-Path $ffmpegRoot 'ffprobe.exe'
$outputRoot = Join-Path $repositoryRoot 'frontend/public/media'

if (-not (Test-Path -LiteralPath $ffmpeg) -or -not (Test-Path -LiteralPath $ffprobe)) {
  throw "FFmpeg 9.1 and FFprobe 9.1 are required in '$ffmpegRoot'."
}

$sources = @(
  @{ Name = 'pexels-8675105.mp4'; Sha256 = '1ed30184bd767d51d651c7fe4d1e3befc8399fd46529d28bfe718f3f9ad27ba3' },
  @{ Name = 'pexels-32625691.mp4'; Sha256 = '8c1dbb3b40c102c798bfc20173d6776ca0a9c3fd310f1ac565f707a82b114efc' },
  @{ Name = 'pexels-10576691.mp4'; Sha256 = '587f4262e7dd7877801bd62cb14dfecfa663e5d61140928a738b3617f4236424' },
  @{ Name = 'pexels-8801819.mp4'; Sha256 = '7403d99e91a17818a047a6e67a01aaf1111e1ff829a3db648da583c7f72b8ab5' }
)

foreach ($source in $sources) {
  $path = Join-Path $sourceRoot $source.Name
  if (-not (Test-Path -LiteralPath $path)) { throw "Missing licensed source clip '$path'. See documents/media-credits.md." }
  $actualHash = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
  if ($actualHash -ne $source.Sha256) { throw "SHA-256 mismatch for '$path'. Refusing to encode an unreviewed source." }
}

New-Item -ItemType Directory -Force -Path $outputRoot | Out-Null
$tomatoes = Join-Path $sourceRoot 'pexels-8675105.mp4'
$peaches = Join-Path $sourceRoot 'pexels-32625691.mp4'
$oranges = Join-Path $sourceRoot 'pexels-10576691.mp4'
$market = Join-Path $sourceRoot 'pexels-8801819.mp4'

$desktopFilter = '[0:v]trim=start=0:duration=4.7,setpts=PTS-STARTPTS,scale=1920:1080:force_original_aspect_ratio=increase,crop=1920:1080,fps=24,setsar=1,format=yuv420p[v0];' +
  '[1:v]trim=start=0.25:duration=10.8,setpts=PTS-STARTPTS,scale=1920:1080:force_original_aspect_ratio=increase,crop=1920:1080,fps=24,setsar=1,format=yuv420p[v1];' +
  '[2:v]trim=start=0:duration=4.5,setpts=PTS-STARTPTS,scale=1920:1080:force_original_aspect_ratio=increase,crop=1920:1080,fps=24,setsar=1,format=yuv420p[v2];' +
  '[v0][v1][v2]concat=n=3:v=1:a=0[outv]'

$mobileFilter = '[0:v]trim=start=0:duration=4.7,setpts=PTS-STARTPTS,scale=540:960:force_original_aspect_ratio=increase,crop=540:960,fps=24,setsar=1,format=yuv420p[v0];' +
  '[1:v]trim=start=0.25:duration=9.5,setpts=PTS-STARTPTS,scale=540:960:force_original_aspect_ratio=increase,crop=540:960,fps=24,setsar=1,format=yuv420p[v1];' +
  '[2:v]trim=start=0:duration=4.5,setpts=PTS-STARTPTS,scale=540:960:force_original_aspect_ratio=increase,crop=540:960,fps=24,setsar=1,format=yuv420p[v2];' +
  '[v0][v1][v2]concat=n=3:v=1:a=0[outv]'

function Invoke-Ffmpeg([string[]]$Arguments) {
  & $ffmpeg -hide_banner -loglevel warning @Arguments
  if ($LASTEXITCODE -ne 0) { throw "FFmpeg failed with exit code $LASTEXITCODE." }
}

function Assert-Media([string]$Path, [string]$Codec, [int]$Width, [int]$Height, [double]$Duration, [long]$MaximumBytes) {
  $probeOutput = & $ffprobe -v error -show_entries 'format=duration:stream=codec_type,codec_name,width,height' -of json $Path
  if ($LASTEXITCODE -ne 0) { throw "FFprobe failed for '$Path'." }
  $probe = ($probeOutput -join "`n") | ConvertFrom-Json
  $video = @($probe.streams | Where-Object codec_type -eq 'video')
  $audio = @($probe.streams | Where-Object codec_type -eq 'audio')
  $bytes = (Get-Item -LiteralPath $Path).Length
  if ($video.Count -ne 1 -or $audio.Count -ne 0) { throw "Expected one silent video stream in '$Path'." }
  if ($video[0].codec_name -ne $Codec) { throw "Unexpected codec in '$Path': $($video[0].codec_name)." }
  if ($video[0].width -ne $Width -or $video[0].height -ne $Height) { throw "Unexpected dimensions in '$Path'." }
  if ([Math]::Abs([double]$probe.format.duration - $Duration) -gt 0.2) { throw "Unexpected duration in '$Path': $($probe.format.duration)s." }
  if ($bytes -gt $MaximumBytes) { throw "'$Path' is $bytes bytes; limit is $MaximumBytes." }
  Write-Output ("PASS {0}: {1}, {2}x{3}, {4:N2}s, no audio, {5:N0} bytes" -f (Split-Path $Path -Leaf), $Codec, $Width, $Height, [double]$probe.format.duration, $bytes)
}

$desktopInputs = @('-i', $tomatoes, '-i', $peaches, '-i', $oranges)
$desktop = @('-y') + $desktopInputs + @('-filter_complex', $desktopFilter, '-map', '[outv]', '-an', '-movflags', '+faststart', '-c:v', 'libx264', '-preset', 'slow', '-crf', '25', '-maxrate', '1800k', '-bufsize', '3600k', (Join-Path $outputRoot 'landing-film.mp4'))
Invoke-Ffmpeg $desktop

$desktopWebmFilter = $desktopFilter.Replace('1920:1080', '1280:720')
$desktopWebm = @('-y') + $desktopInputs + @('-filter_complex', $desktopWebmFilter, '-map', '[outv]', '-an', '-c:v', 'libvpx-vp9', '-deadline', 'good', '-cpu-used', '4', '-row-mt', '1', '-crf', '38', '-b:v', '0', (Join-Path $outputRoot 'landing-film.webm'))
Invoke-Ffmpeg $desktopWebm

$mobileInputs = @('-i', $tomatoes, '-i', $market, '-i', $oranges)
$mobile = @('-y') + $mobileInputs + @('-filter_complex', $mobileFilter, '-map', '[outv]', '-an', '-movflags', '+faststart', '-c:v', 'libx264', '-preset', 'slow', '-crf', '30', '-maxrate', '550k', '-bufsize', '1100k', (Join-Path $outputRoot 'landing-film-mobile.mp4'))
Invoke-Ffmpeg $mobile

Invoke-Ffmpeg @('-y', '-ss', '00:00:01.5', '-i', $tomatoes, '-frames:v', '1', '-vf', 'scale=1920:1080:force_original_aspect_ratio=increase,crop=1920:1080', '-c:v', 'libwebp', '-quality', '82', (Join-Path $outputRoot 'landing-film-poster.webp'))
Invoke-Ffmpeg @('-y', '-ss', '00:00:06', '-i', $peaches, '-frames:v', '1', '-vf', 'scale=960:1024:force_original_aspect_ratio=increase,crop=960:1024', '-c:v', 'libwebp', '-quality', '82', '-compression_level', '6', (Join-Path $outputRoot 'landing-journey-still.webp'))

Assert-Media (Join-Path $outputRoot 'landing-film.mp4') 'h264' 1920 1080 20.0 5242880
Assert-Media (Join-Path $outputRoot 'landing-film.webm') 'vp9' 1280 720 20.0 5242880
Assert-Media (Join-Path $outputRoot 'landing-film-mobile.mp4') 'h264' 540 960 18.7 2097152

$posterProbe = & $ffprobe -v error -show_entries 'stream=codec_type,codec_name,width,height' -of json (Join-Path $outputRoot 'landing-film-poster.webp')
if ($LASTEXITCODE -ne 0) { throw 'FFprobe failed for the poster.' }
$poster = (($posterProbe -join "`n") | ConvertFrom-Json).streams
if ($poster.Count -ne 1 -or $poster[0].codec_type -ne 'video' -or $poster[0].codec_name -ne 'webp' -or $poster[0].width -ne 1920 -or $poster[0].height -ne 1080) { throw 'The poster must be a single 1920x1080 WebP image.' }
Write-Output ("PASS poster: WebP, 1920x1080, {0:N0} bytes" -f (Get-Item -LiteralPath (Join-Path $outputRoot 'landing-film-poster.webp')).Length)

$journeyStillPath = Join-Path $outputRoot 'landing-journey-still.webp'
$journeyStillProbe = & $ffprobe -v error -show_entries 'stream=codec_type,codec_name,width,height' -of json $journeyStillPath
if ($LASTEXITCODE -ne 0) { throw 'FFprobe failed for the journey still.' }
$journeyStill = (($journeyStillProbe -join "`n") | ConvertFrom-Json).streams
$journeyStillBytes = (Get-Item -LiteralPath $journeyStillPath).Length
if ($journeyStill.Count -ne 1 -or $journeyStill[0].codec_type -ne 'video' -or $journeyStill[0].codec_name -ne 'webp' -or $journeyStill[0].width -ne 960 -or $journeyStill[0].height -ne 1024 -or $journeyStillBytes -gt 262144) { throw 'The journey still must be one 960x1024 WebP image below 256 KiB.' }
Write-Output ("PASS journey still: WebP, 960x1024, {0:N0} bytes" -f $journeyStillBytes)

Write-Output 'Poster: WebP, 1920x1080, derived from the reviewed tomato source clip.'
Write-Output 'Journey still: WebP, 960x1024, derived from the reviewed peach-sorting source clip.'
