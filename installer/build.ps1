# 构建「服务端控制台.exe」与「远程控制服务端安装程序.exe」
# 依赖：Windows 自带 .NET Framework 4.x csc（C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe）
# 用法：在仓库根目录执行  powershell -ExecutionPolicy Bypass -File installer\build.ps1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path $csc)) { throw "未找到 csc.exe：$csc" }
$tmp = Join-Path $env:TEMP 'firefly-installer-build'
New-Item -ItemType Directory -Path $tmp -Force | Out-Null
$outDir = Join-Path $root 'dist-server'
New-Item -ItemType Directory -Path $outDir -Force | Out-Null

# 1) 打包服务端运行依赖（node_modules -> server-deps.zip，内嵌进安装程序）
Add-Type -AssemblyName System.IO.Compression.FileSystem
$nm = Join-Path $root 'node_modules'
if (-not (Test-Path $nm)) { throw "未找到 $nm（请先在仓库根目录执行 npm install --omit=dev）" }
$depsZip = Join-Path $tmp 'server-deps.zip'
Remove-Item $depsZip -Force -ErrorAction SilentlyContinue
$nmFull = (Resolve-Path $nm).Path
$z = [IO.Compression.ZipFile]::Open($depsZip, 'Create')
try {
  foreach ($it in Get-ChildItem $nmFull -Force) {
    if ($it.Name -eq '.bin' -or $it.Name -eq '.package-lock.json') { continue }
    if ($it.PSIsContainer) {
      foreach ($f in Get-ChildItem $it.FullName -Recurse -File) {
        $rel = $f.FullName.Substring($nmFull.Length + 1) -replace '\\', '/'
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($z, $f.FullName, $rel, 'Optimal') | Out-Null
      }
    } else {
      [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($z, $it.FullName, $it.Name, 'Optimal') | Out-Null
    }
  }
} finally { $z.Dispose() }
Write-Host "server-deps.zip: $([math]::Round((Get-Item $depsZip).Length/1MB,2)) MB"

# 2) 服务端控制台.exe
$consoleExe = Join-Path $tmp 'ServiceConsole.exe'
& $csc /nologo /platform:x64 /target:winexe /codepage:65001 /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll /out:$consoleExe (Join-Path $PSScriptRoot 'ServiceConsole.cs')
if ($LASTEXITCODE -ne 0) { throw 'ServiceConsole.cs 编译失败' }

# 3) 安装程序（内嵌控制台 exe 与依赖 zip）
$installerExe = Join-Path $outDir '远程控制服务端安装程序.exe'
& $csc /nologo /platform:x64 /target:winexe /codepage:65001 /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll /r:System.IO.Compression.dll /r:System.IO.Compression.FileSystem.dll "/resource:$consoleExe,ServiceConsole.exe" "/resource:$depsZip,server-deps.zip" "/out:$installerExe" (Join-Path $PSScriptRoot 'ServerInstaller.cs')
if ($LASTEXITCODE -ne 0) { throw 'ServerInstaller.cs 编译失败' }

Copy-Item $consoleExe (Join-Path $outDir '服务端控制台.exe') -Force
Write-Host "OK: $installerExe"
Write-Host "OK: $(Join-Path $outDir '服务端控制台.exe')"
