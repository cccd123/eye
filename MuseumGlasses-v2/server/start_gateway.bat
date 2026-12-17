@echo off
chcp 65001 >nul
setlocal
set "PYTHONUTF8=1"
cd /d "%~dp0"
set "PY=%MUSEUM_PYTHON%"
if not defined PY if exist python_path.txt set /p PY=<python_path.txt
if not defined PY set "PY=python"
"%PY%" -B run_gateway.py --ssh-host 183.36.243.124 --ssh-user zhong %*
pause
