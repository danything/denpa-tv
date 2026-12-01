# art/banner.svg を app/src/main/res/drawable-xhdpi/banner.png (640x360) に描く。
# Windows の WPF で描くので、Windows でだけ動く (ほかに何も入れなくてよい)。読むのは art/banner.svg の <g> (translate と scale) と
# <path> (d・fill・stroke・stroke-width) だけ。線の端は丸める。
#   pwsh scripts/banner.ps1
Add-Type -AssemblyName PresentationCore, WindowsBase
$root = Split-Path -Parent $PSScriptRoot
[xml]$svg = Get-Content -Raw (Join-Path $root 'art/banner.svg')
$out = Join-Path $root 'app/src/main/res/drawable-xhdpi/banner.png'

function Get-Brush([string]$color) {
    New-Object System.Windows.Media.SolidColorBrush ([System.Windows.Media.ColorConverter]::ConvertFromString($color))
}

$visual = New-Object System.Windows.Media.DrawingVisual
$dc = $visual.RenderOpen()
# viewBox (320x180) を 640x360 に
$dc.PushTransform((New-Object System.Windows.Media.ScaleTransform 2, 2))

function Write-Node($node) {
    foreach ($n in $node.ChildNodes) {
        if ($n.LocalName -eq 'g') {
            $m = [regex]::Match($n.transform, 'translate\(([-\d.]+) ([-\d.]+)\)(?: scale\(([-\d.]+) ([-\d.]+)\))?')
            $group = New-Object System.Windows.Media.TransformGroup
            if ($m.Groups[3].Success) {
                $group.Children.Add((New-Object System.Windows.Media.ScaleTransform ([double]$m.Groups[3].Value), ([double]$m.Groups[4].Value)))
            }
            $group.Children.Add((New-Object System.Windows.Media.TranslateTransform ([double]$m.Groups[1].Value), ([double]$m.Groups[2].Value)))
            $dc.PushTransform($group)
            Write-Node $n
            $dc.Pop()
        } elseif ($n.LocalName -eq 'path') {
            $fill = if ($n.fill -and $n.fill -ne 'none') { Get-Brush $n.fill } else { $null }
            $pen = $null
            if ($n.stroke) {
                $pen = New-Object System.Windows.Media.Pen (Get-Brush $n.stroke), ([double]$n.'stroke-width')
                $pen.StartLineCap = 'Round'
                $pen.EndLineCap = 'Round'
            }
            $dc.DrawGeometry($fill, $pen, [System.Windows.Media.Geometry]::Parse($n.d))
        }
    }
}

Write-Node $svg.svg
$dc.Pop()
$dc.Close()
$bitmap = New-Object System.Windows.Media.Imaging.RenderTargetBitmap 640, 360, 96, 96, ([System.Windows.Media.PixelFormats]::Pbgra32)
$bitmap.Render($visual)
$encoder = New-Object System.Windows.Media.Imaging.PngBitmapEncoder
$encoder.Frames.Add([System.Windows.Media.Imaging.BitmapFrame]::Create($bitmap))
$stream = [System.IO.File]::Create($out)
try { $encoder.Save($stream) } finally { $stream.Close() }
