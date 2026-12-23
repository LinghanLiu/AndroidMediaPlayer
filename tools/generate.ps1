param([string]$FFmpeg = 'ffmpeg')
Push-Location "$PSScriptRoot/.."
try {
    $filter = "drawtext=fontfile='C\:/Windows/Fonts/consolab.ttf':text='UHD  /  60p     FRAME  %{n}':fontsize=100:x=160:y=h-240:fontcolor=white:box=1:boxcolor=black@0.8:boxborderw=35"
    & $FFmpeg -hide_banner -loglevel warning -y -f lavfi -i 'testsrc2=size=3840x2160:rate=60:duration=12' -f lavfi -i 'anullsrc=r=48000:cl=stereo' -t 12 -vf $filter -pix_fmt yuv420p -c:v libx265 -preset ultrafast -b:v 24M -maxrate 36M -bufsize 36M -x265-params 'keyint=60:min-keyint=60:scenecut=0:level-idc=5.1' -tag:v hvc1 -c:a aac -b:a 96k -movflags +faststart app/src/main/res/raw/uhd60.mp4
    if ($LASTEXITCODE) { throw 'Encoding failed' }
} finally { Pop-Location }
