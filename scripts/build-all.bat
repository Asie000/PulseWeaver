@echo off
setlocal
set "ROOT=%~dp0.."

REM Locate a JDK 21+ (prefer current JAVA_HOME if >=21, otherwise ~/.jdks/jdk-21*)
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" goto check_java
goto find_java
:check_java
"%JAVA_HOME%\bin\java" -version 2>&1 | findstr /R "version \"2[1-9]\." >nul
if %errorlevel%==0 goto java_ready

:find_java
for /d %%D in ("%USERPROFILE%\.jdks\jdk-21*") do (
  if exist "%%~fD\bin\java.exe" set "JAVA_HOME=%%~fD"
)
if not exist "%JAVA_HOME%\bin\java.exe" (
  echo ERROR: JDK 21 not found. Set JAVA_HOME to a JDK 21+ installation.
  exit /b 1
)
:java_ready
set "PATH=%JAVA_HOME%\bin;%PATH%"

cd /d "%ROOT%\frontend"
if exist package-lock.json (call npm ci) else (call npm install)
call npm run build || exit /b 1
if exist "%ROOT%\src\main\resources\static" rd /s /q "%ROOT%\src\main\resources\static"
if not exist "%ROOT%\src\main\resources\static" mkdir "%ROOT%\src\main\resources\static"
xcopy /E /I /Y "%ROOT%\frontend\dist\*" "%ROOT%\src\main\resources\static\" >nul

cd /d "%ROOT%"
if exist mvnw.cmd (call mvnw.cmd -B package) else (call mvn -B package)
if errorlevel 1 exit /b 1
echo Built: %ROOT%\target\pulseweaver-1.0.0.jar
endlocal
