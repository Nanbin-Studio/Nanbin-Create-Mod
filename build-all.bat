@echo off
REM Build every MC version x fabric/forge release jar in one go.
REM Usage: build-all.bat [extra gradle args]
REM Output: build\release\Nanbin-<version>+<mcversion>+<loader>+mtr4.jar
REM Worker count can be overridden with env var NANBIN_MAX_WORKERS (default 2).
setlocal
cd /d "%~dp0"
if "%NANBIN_MAX_WORKERS%"=="" set "NANBIN_MAX_WORKERS=2"
echo [build-all] building all versions, max workers %NANBIN_MAX_WORKERS% ...
call gradlew.bat --console=plain --max-workers=%NANBIN_MAX_WORKERS% buildAll %*
set "NANBIN_EXIT=%ERRORLEVEL%"
if not "%NANBIN_EXIT%"=="0" (
    echo [build-all] FAILED, exit code %NANBIN_EXIT%.
) else (
    echo [build-all] DONE. Artifacts are in build\release\.
)
endlocal & exit /b %NANBIN_EXIT%
