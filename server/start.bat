@echo off
chcp 65001 >nul
cd /d "%~dp0"
set "PY=python"
py -3.9 -V >nul 2>nul && set "PY=py -3.9"
if not exist ".venv" (
    echo Первый запуск: создаю окружение и ставлю библиотеки, подождите...
    %PY% -m venv .venv
    ".venv\Scripts\python.exe" -m pip install --upgrade pip
    ".venv\Scripts\python.exe" -m pip install -r requirements.txt
)
".venv\Scripts\python.exe" main.py %*
pause
