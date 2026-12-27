@echo off
cd /d "%~dp0"
set "VENV=%USERPROFILE%\.game-translator\venv-cn"
if not exist "%VENV%\ready" (
  py -3.12 -m venv "%VENV%" || goto fail
  "%VENV%\Scripts\python" -m pip install -r requirements.txt || goto fail
  echo ok> "%VENV%\ready"
)
start "" "%VENV%\Scripts\pythonw.exe" translator.py
exit /b
:fail
echo Setup failed.
pause
