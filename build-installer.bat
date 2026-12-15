@echo off
setlocal
set "JAVA_HOME=C:\Program Files\Java\jdk-25"
set "MVN=C:\Maven\apache-maven-3.10.3\bin\mvn.cmd"

set "TYPE=app-image"
set "EXTRA="
if /i "%~1"=="installer" (
  set "TYPE=exe"
  set "EXTRA=--win-shortcut --win-menu --win-dir-chooser"
)

echo [1/3] Building the program...
call "%MVN%" -q clean package
if errorlevel 1 goto :fail

echo [2/3] Preparing files...
if exist dist rmdir /s /q dist
mkdir target\app-input
copy /y target\videovault.jar target\app-input\ >nul

echo [3/3] Packaging (%TYPE%)...
"%JAVA_HOME%\bin\jpackage" --type %TYPE% --name VideoVault --app-version 1.0 ^
  --input target\app-input --main-jar videovault.jar --main-class vault.Launcher ^
  --dest dist --java-options "--enable-native-access=ALL-UNNAMED" %EXTRA%
if errorlevel 1 goto :fail

echo.
echo Done. Output is in the "dist" folder.
pause
exit /b 0

:fail
echo.
echo Build failed. See the messages above.
pause
exit /b 1