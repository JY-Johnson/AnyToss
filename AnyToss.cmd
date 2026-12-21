@echo off
setlocal
set "ANYTOSS_JAVA="
if exist "%JAVA_HOME%\bin\javac.exe" set "ANYTOSS_JAVA=%JAVA_HOME%\bin\java.exe"
if not defined ANYTOSS_JAVA for %%J in (javac.exe) do if not "%%~$PATH:J"=="" for %%P in ("%%~$PATH:J") do set "ANYTOSS_JAVA=%%~dpPjava.exe"
if not defined ANYTOSS_JAVA (
    echo Please set JAVA_HOME to a JDK 17 or 21 installation.
    exit /b 1
)
if not exist "%~dp0desktop\build\libs\AnyToss.jar" (
    echo Run gradlew.bat --configure-on-demand :desktop:jar first.
    exit /b 1
)
"%ANYTOSS_JAVA%" -jar "%~dp0desktop\build\libs\AnyToss.jar" %*
exit /b %errorlevel%
