param(
    [Parameter(Mandatory = $true)]
    [string]$OutDir,
    [string]$FfmpegIncludeDir = "",
    [string]$NvapiDir = "",
    [string]$VcvarsPath = ""
)

$ErrorActionPreference = 'Stop'

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Resolve-Path (Join-Path $ScriptDir "..\..\..\..\..\..")

if ([string]::IsNullOrWhiteSpace($NvapiDir)) {
    $NvapiDir = Join-Path $RepoRoot "vendor\nvapi"
}
if ([string]::IsNullOrWhiteSpace($FfmpegIncludeDir)) {
    foreach ($candidate in @("C:\msys64\ucrt64\include", "C:\msys64\mingw64\include")) {
        if (Test-Path -LiteralPath (Join-Path $candidate "libavutil\dovi_meta.h")) {
            $FfmpegIncludeDir = $candidate
            break
        }
    }
}
if ([string]::IsNullOrWhiteSpace($FfmpegIncludeDir) -or -not (Test-Path -LiteralPath (Join-Path $FfmpegIncludeDir "libavutil\dovi_meta.h"))) {
    Write-Error "FFmpeg headers (libavutil/dovi_meta.h) not found. Pass -FfmpegIncludeDir C:\msys64\ucrt64\include."
    exit 1
}
if (-not (Test-Path -LiteralPath (Join-Path $NvapiDir "nvapi.h"))) {
    Write-Error "NVIDIA NVAPI headers not found at $NvapiDir."
    exit 1
}

if ([string]::IsNullOrWhiteSpace($VcvarsPath)) {
    $vswhere = "C:\Program Files (x86)\Microsoft Visual Studio\Installer\vswhere.exe"
    if (Test-Path -LiteralPath $vswhere) {
        $VcvarsPath = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -find "VC\Auxiliary\Build\vcvars64.bat" | Select-Object -First 1
    }
}
if ([string]::IsNullOrWhiteSpace($VcvarsPath) -or -not (Test-Path -LiteralPath $VcvarsPath)) {
    Write-Error "Visual Studio C++ toolchain (vcvars64.bat) not found."
    exit 1
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$GenDir = Join-Path $OutDir "gen"
$ObjDir = Join-Path $OutDir "obj"
$FfmpegIncStage = Join-Path $GenDir "ffmpeg-inc"
$FfmpegAvutilStage = Join-Path $FfmpegIncStage "libavutil"
New-Item -ItemType Directory -Force -Path $GenDir, $ObjDir, $FfmpegAvutilStage | Out-Null
# Copy only libavutil headers so MSVC never sees MinGW's CRT/Win32 headers in ucrt64/include.
Copy-Item -Path (Join-Path $FfmpegIncludeDir "libavutil\*.h") -Destination $FfmpegAvutilStage -Force

$Shaders = @(
    @{ Name = "dovi_capture_ps";     Profile = "ps_5_0"; Flags = "" },
    @{ Name = "dovi_compose_chroma"; Profile = "cs_5_0"; Flags = "/Gis" },
    @{ Name = "dovi_compose_luma";   Profile = "cs_5_0"; Flags = "" },
    @{ Name = "dovi_copy_ps";        Profile = "ps_5_0"; Flags = "" },
    @{ Name = "dovi_el_vertical";    Profile = "cs_5_0"; Flags = "" },
    @{ Name = "dovi_fullscreen_vs";  Profile = "vs_5_0"; Flags = "" },
    @{ Name = "dovi_gui_ps";         Profile = "ps_5_0"; Flags = "" },
    @{ Name = "dovi_pack";           Profile = "cs_5_0"; Flags = "" },
    @{ Name = "dovi_reshape";        Profile = "cs_5_0"; Flags = "" },
    @{ Name = "dovi_scale";          Profile = "cs_5_0"; Flags = "" },
    @{ Name = "dovi_unpack_p010";    Profile = "cs_5_0"; Flags = "" }
)

$ShaderDir = Join-Path $ScriptDir "shaders"
$BatPath = Join-Path $OutDir "build_dv_tunnel.bat"
$Lines = [System.Collections.Generic.List[string]]::new()
$Lines.Add('@echo off')
$Lines.Add("call `"$VcvarsPath`" >nul")
$Lines.Add('if errorlevel 1 exit /b %errorlevel%')

foreach ($s in $Shaders) {
    $hlsl = Join-Path $ShaderDir "$($s.Name).hlsl"
    $hdr = Join-Path $GenDir "$($s.Name).h"
    $extra = if ($s.Flags) { " $($s.Flags)" } else { "" }
    $Lines.Add("fxc /nologo /Fh `"$hdr`" /E main /T $($s.Profile) /O3$extra /Vn $($s.Name) /Qstrip_reflect `"$hlsl`"")
    $Lines.Add('if errorlevel 1 exit /b %errorlevel%')
}

$Sources = @(
    "DvMappingTables.cpp",
    "DvRpuTransport.cpp",
    "DvGpuCarrier.cpp",
    "DvTunnelStats.cpp",
    "NvDvOutput.cpp",
    "NuvioDvTunnel.cpp"
) | ForEach-Object { "`"$(Join-Path $ScriptDir $_)`"" }

$DllOut = Join-Path $OutDir "nuvio_dv_tunnel.dll"
$LibOut = Join-Path $OutDir "nuvio_dv_tunnel.lib"
$PdbOut = Join-Path $OutDir "nuvio_dv_tunnel.pdb"
$NvapiLib = Join-Path $NvapiDir "amd64\nvapi64.lib"

$CompileDll = "cl /nologo /O2 /EHsc /std:c++17 /LD /DUNICODE /D_UNICODE /DNOMINMAX /DWIN32_LEAN_AND_MEAN /permissive- " +
    ($Sources -join " ") +
    " /I`"$ScriptDir`" /I`"$GenDir`" /I`"$FfmpegIncStage`" /I`"$NvapiDir`" " +
    "/Fo`"$ObjDir\\`" /Fd`"$PdbOut`" /Fe`"$DllOut`" " +
    "/link /NOLOGO /INCREMENTAL:NO /IMPLIB:`"$LibOut`" `"$NvapiLib`" d3d11.lib dxgi.lib dwmapi.lib user32.lib gdi32.lib shell32.lib ole32.lib"
$Lines.Add($CompileDll)
$Lines.Add('if errorlevel 1 exit /b %errorlevel%')

$HelperSrc = Join-Path $ScriptDir "dv_exit_helper.cpp"
$HelperOut = Join-Path $OutDir "nuvio-dv-exit-helper.exe"
$HelperPdb = Join-Path $OutDir "nuvio-dv-exit-helper.pdb"
$CompileHelper = "cl /nologo /O2 /EHsc /std:c++17 /DUNICODE /D_UNICODE /DNOMINMAX /DWIN32_LEAN_AND_MEAN /permissive- " +
    "`"$HelperSrc`" /I`"$NvapiDir`" /Fo`"$ObjDir\\`" /Fd`"$HelperPdb`" /Fe`"$HelperOut`" " +
    "/link /NOLOGO /INCREMENTAL:NO /SUBSYSTEM:WINDOWS `"$NvapiLib`" user32.lib shell32.lib"
$Lines.Add($CompileHelper)
$Lines.Add('if errorlevel 1 exit /b %errorlevel%')

Set-Content -LiteralPath $BatPath -Value $Lines -Encoding ASCII
& cmd.exe /d /c $BatPath
exit $LASTEXITCODE
