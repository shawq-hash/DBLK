@echo off
setlocal

cd /d "%~dp0"

title DBLK Release Builder
set VERSION=1.0.2
set APP_NAME=DBLK

set JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.10.7-hotspot
set PATH=%JAVA_HOME%\bin;%PATH%

set WIX_BIN=C:\Program Files (x86)\WiX Toolset v3.14\bin
set PATH=%WIX_BIN%;%PATH%

set MAVEN_CMD=C:\tools\apache-maven-3.9.16-bin\apache-maven-3.9.16\bin\mvn.cmd

echo ============================================
echo           DBLK RELEASE BUILDER
echo ============================================
echo Version: %VERSION%
echo Current folder: %cd%
echo.

echo [1/4] Maven build...
call "%MAVEN_CMD%" clean package
if errorlevel 1 goto error

echo.
echo [2/4] Preparing jpackage input...

if exist jpkg-input rmdir /s /q jpkg-input
mkdir jpkg-input

for %%f in (target\dblk-*-app.jar) do set JAR_FILE=%%f

if not defined JAR_FILE (
    echo.
    echo ERROR: Cannot find target\dblk-*-app.jar
    goto error
)

echo Found JAR: %JAR_FILE%
copy "%JAR_FILE%" jpkg-input\app.jar
if errorlevel 1 goto error

echo.
echo [3/4] Building MSI...

"%JAVA_HOME%\bin\jpackage.exe" ^
--type msi ^
--name %APP_NAME% ^
--app-version %VERSION% ^
--input jpkg-input ^
--main-jar app.jar ^
--main-class org.example.App ^
--module-path "C:\javafx-jmods-21.0.11" ^
--add-modules javafx.controls,javafx.fxml,javafx.graphics,javafx.base ^
--icon DBLK_final_flat_icon.ico ^
--win-menu ^
--win-shortcut ^
--win-dir-chooser

if errorlevel 1 goto error

echo.
echo ============================================
echo            BUILD SUCCESSFUL
echo ============================================
echo.
echo MSI files in current folder:
dir *.msi

echo.
pause
exit /b 0

:error
echo.
echo ============================================
echo               BUILD FAILED
echo ============================================
echo.
pause
exit /b 1