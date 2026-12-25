@echo off
:: setup-dev.bat — Obtain SweetHome3D.jar required for building the plugin.
::
:: Tries in order:
::   1. Already exists in lib\ -> nothing to do
::   2. Copies from an installed Sweet Home 3D (fastest, works offline)
::   3. Downloads from SourceForge using curl (built-in on Windows 10+)
::
:: Usage:
::   scripts\setup-dev.bat

setlocal

set DEST=lib\SweetHome3D.jar
set SH3D_VERSION=7.5
set SOURCEFORGE_URL=https://unlimited.dl.sourceforge.net/project/sweethome3d/SweetHome3D/SweetHome3D-%SH3D_VERSION%/SweetHome3D-%SH3D_VERSION%.jar

:: 1. Already present
if exist "%DEST%" (
    echo [OK] %DEST% already exists.
    goto jmf
)

if not exist lib mkdir lib

:: 2. Try known installation paths
call :try_copy_sh3d "%ProgramFiles%\Sweet Home 3D\SweetHome3D.jar"
if exist "%DEST%" goto jmf
if defined ProgramFiles(x86) call :try_copy_sh3d "%ProgramFiles(x86)%\Sweet Home 3D\SweetHome3D.jar"
if exist "%DEST%" goto jmf

:: 3. Download from SourceForge (curl is built-in on Windows 10+)
echo Sweet Home 3D installation not found. Downloading SweetHome3D-%SH3D_VERSION%.jar from SourceForge...
echo URL: %SOURCEFORGE_URL%
curl -L --progress-bar "%SOURCEFORGE_URL%" -o "%DEST%"
if errorlevel 1 (
    echo [ERROR] Download failed. Please download SweetHome3D.jar manually:
    echo   %SOURCEFORGE_URL%
    echo and place it at: %DEST%
    exit /b 1
)
echo [OK] Downloaded to %DEST%

:jmf
:: lib\jmf.jar (the movie writer used by export_video) is nested in the SourceForge jar
if not exist lib\jmf.jar tar -xf "%DEST%" -C lib jmf.jar 2>nul
:: ...or sits next to SweetHome3D.jar in an installed Sweet Home 3D
call :try_copy_jmf "%ProgramFiles%\Sweet Home 3D\jmf.jar"
if defined ProgramFiles(x86) call :try_copy_jmf "%ProgramFiles(x86)%\Sweet Home 3D\jmf.jar"
if not exist lib\jmf.jar (
    echo [ERROR] jmf.jar not found: copy it from your Sweet Home 3D installation to lib\jmf.jar
    exit /b 1
)
echo [OK] lib\jmf.jar ready
endlocal
exit /b 0

:try_copy_sh3d
if not exist "%~1" exit /b 0
echo Found Sweet Home 3D at: %1
copy "%~1" "%DEST%" >nul
if not errorlevel 1 echo [OK] Copied to %DEST%
exit /b 0

:try_copy_jmf
if exist lib\jmf.jar exit /b 0
if not exist "%~1" exit /b 0
copy "%~1" lib\jmf.jar >nul
exit /b 0
