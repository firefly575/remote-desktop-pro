# 构建「FIREFLY公网服务端安装.exe」
# 依赖：Windows 自带 .NET Framework 4.x csc
# 用法：powershell -ExecutionPolicy Bypass -File public-server-installer\build.ps1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path $csc)) { throw "未找到 csc.exe：$csc" }
$outDir = Join-Path $root 'dist-public-server'
New-Item -ItemType Directory -Path $outDir -Force | Out-Null
$exe = Join-Path $outDir 'FIREFLY公网服务端安装.exe'
$pubServerDir = Join-Path $root 'public-server'
& $csc /nologo /platform:x64 /target:winexe /codepage:65001 /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.IO.Compression.dll /r:System.IO.Compression.FileSystem.dll "/resource:$pubServerDir\server.js,embedded-server.js" "/resource:$pubServerDir\config.example.json,embedded-config.example.json" "/resource:$pubServerDir\README.md,embedded-README.md" "/out:$exe" (Join-Path $PSScriptRoot 'FireflyPublicServerSetup.cs')
if ($LASTEXITCODE -ne 0) { throw 'FireflyPublicServerSetup.cs 编译失败' }
Write-Host "OK: $exe"
