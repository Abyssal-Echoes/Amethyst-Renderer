@echo off
setlocal
rem Vulkan SDK, Visual Studio C++ x64, NVIDIA DLSS v310.9.1, FidelityFX v1.1.4 and Intel XeSS 3.
rem Pass the directory containing dlss/, ffx/ and intel/ as the first argument.
set "SDK=%~f1"
set "OUT=%~dp0..\build\native"
set "SRC=%~dp0..\src\native\windows"
set "RES=%~dp0..\src\main\resources\natives\windows-x64"
for /f "usebackq tokens=*" %%i in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VSDIR=%%i"
call "%VSDIR%\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1
if not exist "%OUT%" mkdir "%OUT%"
pushd "%OUT%"
cl /nologo /LD /EHsc /MT /O2 /W3 /std:c++17 /DNDEBUG /I"%SDK%\dlss\include" /I"%SDK%\ffx\ffx-api\include" /I"%SDK%\intel\inc" /I"%VULKAN_SDK%\Include" ^
 "%SRC%\bridge.cpp" "%SRC%\super_resolution.cpp" "%SRC%\frame_gen.cpp" "%SRC%\fsr.cpp" "%SRC%\xess.cpp" ^
 /Fe"dlss_bridge.dll" /link "%SDK%\dlss\lib\Windows_x86_64\x64\nvsdk_ngx_s.lib" advapi32.lib user32.lib || exit /b 1
copy /y "dlss_bridge.dll" "%RES%\dlss_bridge.dll"
popd
