@echo off
chcp 65001 >nul
setlocal
set "PYTHONUTF8=1"
cd /d "%~dp0"
set "PY=%MUSEUM_PYTHON%"
if not defined PY if exist python_path.txt set /p PY=<python_path.txt
if not defined PY set "PY=python"

rem 本机真实 SSH 主机与用户名放在 local.env.bat（已被 .gitignore 排除，不进仓库）
if exist "%~dp0local.env.bat" call "%~dp0local.env.bat"
if not defined MUSEUM_SSH_HOST set "MUSEUM_SSH_HOST=127.0.0.1"
if not defined MUSEUM_SSH_USER set "MUSEUM_SSH_USER=user"

"%PY%" -B run_gateway.py --ssh-host %MUSEUM_SSH_HOST% --ssh-user %MUSEUM_SSH_USER% %*
pause
