@echo off
setlocal
cd /d "%~dp0"
if not defined OPS_AGENT_WSL_DISTRO set "OPS_AGENT_WSL_DISTRO=Ubuntu-22.04"

powershell.exe -NoProfile -Command "& wsl.exe -d $env:OPS_AGENT_WSL_DISTRO --exec /bin/bash deploy/wsl-agent.sh stop; exit $LASTEXITCODE" || (
    pause
    exit /b 1
)
