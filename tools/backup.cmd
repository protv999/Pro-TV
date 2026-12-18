@echo off
chcp 65001 >nul
rem Pro-TV backup: double-click to run. Uses the project folder next to this file.
set "NODE=%USERPROFILE%\tools\node\node.exe"
if not exist "%NODE%" set "NODE=node"
"%NODE%" "%USERPROFILE%\Documents\Pro-TV\tools\backup.mjs"
echo.
pause
