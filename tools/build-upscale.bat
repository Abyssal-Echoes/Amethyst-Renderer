@echo off
setlocal
rem Builds dlss_bridge.dll from src/native/windows. Needs the Visual Studio C++ x64 tools, version 14.44, and the SDKs that
rem tools/fetch-sdks.ps1 downloads: pass their folder as the first argument. The same sources, tools and SDKs always give
rem the same file, byte for byte.
set "SDK=%~f1"
set "OUT=%~dp0..\build\native"
set "SRC=%~dp0..\src\native\windows"
set "RES=%~dp0..\src\main\resources\natives\windows-x64"
set "TOOLS=14.44"
set "VSDIR="
for /f "usebackq tokens=*" %%i in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -products * -property installationPath`) do if exist "%%i\VC\Tools\MSVC\%TOOLS%*" set "VSDIR=%%i"
if not defined VSDIR echo The Visual Studio C++ tools %TOOLS% are not installed. & exit /b 1
call "%VSDIR%\VC\Auxiliary\Build\vcvars64.bat" -vcvars_ver=%TOOLS% >nul || exit /b 1
if exist "%SDK%\vulkan\include" (set "VULKAN=%SDK%\vulkan\include") else set "VULKAN=%VULKAN_SDK%\Include"
for /f "tokens=*" %%i in ('cl 2^>^&1 ^| findstr /r "19\.[0-9]"') do echo %%i
echo Visual C++ tools %VCToolsVersion%, Windows SDK %WindowsSDKVersion:\=%
if not exist "%OUT%" mkdir "%OUT%"
pushd "%OUT%"
cl /nologo /Brepro /LD /EHsc /MT /O2 /W3 /std:c++17 /DNDEBUG /I"%SDK%\dlss\include" /I"%SDK%\ffx\ffx-api\include" /I"%SDK%\intel\inc" /I"%VULKAN%" ^
 "%SRC%\bridge.cpp" "%SRC%\super_resolution.cpp" "%SRC%\frame_gen.cpp" "%SRC%\fsr.cpp" "%SRC%\xess.cpp" ^
 /Fe"dlss_bridge.dll" /link /Brepro "%SDK%\dlss\lib\Windows_x86_64\x64\nvsdk_ngx_s.lib" advapi32.lib user32.lib || exit /b 1
copy /y "dlss_bridge.dll" "%RES%\dlss_bridge.dll" >nul || exit /b 1
popd
