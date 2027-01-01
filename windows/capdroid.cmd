@echo off
rem capdroid on Windows: double-click friendly wrapper around capdroid.ps1.
rem Everything (WSL2, Android CLI, capdroid itself) is set up automatically.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0capdroid.ps1" %*
exit /b %ERRORLEVEL%
