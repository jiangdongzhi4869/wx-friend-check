@echo off
setlocal enableextensions

rem ============================================================
rem  WxFriendCheck - one-click build
rem  ASCII only. Do NOT put Chinese characters in this file:
rem  cmd.exe parses .bat with the GBK code page and UTF-8
rem  Chinese bytes break the script.
rem ============================================================

set "PROJ=%~dp0"
cd /d "%PROJ%"

set "JAVA_HOME=E:\AndroidBuild\jdk-25"
set "ANDROID_HOME=E:\AndroidBuild\android-sdk"
set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
set "GRADLE=E:\AndroidBuild\gradle-9.9.3\bin\gradle.bat"

if not exist "%JAVA_HOME%\bin\java.exe" (
  echo [ERROR] JDK not found: %JAVA_HOME%
  goto :fail
)
if not exist "%GRADLE%" (
  echo [ERROR] Gradle not found: %GRADLE%
  goto :fail
)

set "PATH=%JAVA_HOME%\bin;%PATH%"

rem ---- read versionName from app/build.gradle.kts ----
set "VERSION=unknown"
for /f "tokens=3" %%a in ('findstr /c:"versionName" app\build.gradle.kts') do set "VERSION=%%~a"

rem ---- date as yyyyMMdd ----
set "TODAY=unknown"
for /f %%a in ('powershell -NoProfile -Command "Get-Date -Format yyyyMMdd"') do set "TODAY=%%a"

echo.
echo ==========================================================
echo  WxFriendCheck build
echo  Version : %VERSION%
echo  Date    : %TODAY%
echo ==========================================================
echo.

call "%GRADLE%" assembleDebug
if errorlevel 1 (
  echo.
  echo [FAILED] Gradle build failed.
  goto :fail
)

set "APK=%PROJ%app\build\outputs\apk\debug\app-debug.apk"
if not exist "%APK%" (
  echo [FAILED] APK not found: %APK%
  goto :fail
)

set "DEST=%USERPROFILE%\Desktop\WxFriendCheck_Android_%VERSION%_%TODAY%.apk"
copy /y "%APK%" "%DEST%" >nul
if errorlevel 1 (
  echo [FAILED] Copy to Desktop failed: %DEST%
  goto :fail
)

echo.
echo [OK] APK : %APK%
for %%f in ("%APK%") do echo      Size: %%~zf bytes    Time: %%~tf
echo [OK] Copy: %DEST%
echo.
echo NOTE: On MIUI, reinstalling the APK clears the accessibility
echo       permission. Re-enable it in Settings after install.
echo.

if /i "%~1"=="nopause" exit /b 0
pause
exit /b 0

:fail
echo.
if /i "%~1"=="nopause" exit /b 1
pause
exit /b 1
