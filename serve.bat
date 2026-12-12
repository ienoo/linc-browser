@echo off
cd /d "%~dp0"
python tools\serve.py
echo.
echo Server stopped.
pause
