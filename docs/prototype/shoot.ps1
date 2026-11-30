# 用 Windows 无头 Edge 把 docs/prototype/*.html 渲染成 PNG
# 用法: pwsh -File docs/prototype/shoot.ps1 [-Only 01,02]
param(
  [string]$Only = "",
  [int]$Width = 1600,
  [int]$Height = 1000
)

$ErrorActionPreference = "Continue"
$edge = "C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"
$protoWsl = "\\wsl.localhost\Ubuntu-24.04\home\wangchong\projects\ai-development-hub\docs\prototype"
$outDir = Join-Path $protoWsl "shots"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

$files = Get-ChildItem -Path $protoWsl -Filter "*.html" | Sort-Object Name
if ($Only -ne "") {
  $keys = $Only.Split(",")
  $files = $files | Where-Object { $k = $_.BaseName.Substring(0,2); $keys -contains $k }
}

$tmp = Join-Path $env:TEMP "proto-shots"
New-Item -ItemType Directory -Force -Path $tmp | Out-Null

foreach ($f in $files) {
  $name = $f.BaseName
  $png = Join-Path $tmp "$name.png"
  Write-Host "→ $name" -NoNewline
  & $edge --headless --disable-gpu --hide-scrollbars --force-device-scale-factor=1 `
      --screenshot="$png" --window-size="$Width,$Height" `
      --virtual-time-budget=2500 `
      "$($f.FullName)" 2>&1 | Out-Null
  Start-Sleep -Milliseconds 400
  if (Test-Path $png) {
    $kb = [math]::Round((Get-Item $png).Length / 1KB, 1)
    Copy-Item $png (Join-Path $outDir "$name.png") -Force
    Write-Host "  ✓ ${kb} KB"
  } else {
    Write-Host "  ✗ FAILED"
  }
}
Write-Host ""
Write-Host "输出目录: docs/prototype/shots/"
Get-ChildItem $outDir -Filter "*.png" | ForEach-Object { "  {0}  {1} KB" -f $_.Name, [math]::Round($_.Length/1KB,1) }
