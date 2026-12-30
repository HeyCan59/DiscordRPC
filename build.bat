@echo off
cd /d "%~dp0"
set "JAR_NAME=DiscordRPC v1.0.jar"

if not exist dist mkdir dist
javac --release 17 -encoding UTF-8 -d dist src\DiscordRPC.java
if errorlevel 1 goto fail

jar --create --file "%JAR_NAME%" --main-class DiscordRPC -C dist . assets/github.png assets/discord.png
if errorlevel 1 goto fail

java -jar "%JAR_NAME%" --self-test
if errorlevel 1 goto fail
echo Build completed.
pause
exit /b 0
:fail
echo Build failed. Make sure JDK 17 or newer is installed.
pause
exit /b 1