@echo off
setlocal
cd /d "%~dp0" || exit /b 1
java DemoService.java
if errorlevel 1 (
    pause
    exit /b 1
)
