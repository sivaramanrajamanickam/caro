@echo off
REM ============================================================
REM  CARO server - first-time setup. Double-click once.
REM  Needs: Docker Desktop running, ~30 GB free disk, 16 GB RAM.
REM ============================================================
cd /d "%~dp0"
docker info >nul 2>&1 || (echo Please install and start Docker Desktop first: https://www.docker.com/products/docker-desktop/ & pause & exit /b 1)
call update.bat || (pause & exit /b 1)

echo.
echo Scheduling the automatic weekly map update (every Sunday 3:00 AM) ...
schtasks /create /tn "CARO map update" /tr "\"%~dp0update.bat\"" /sc weekly /d SUN /st 03:00 /f >nul && echo   Scheduled.

echo.
echo Setup finished. Test it in your browser:
echo   http://localhost:8080/health
echo Next: run remote-access.bat so your phone can reach this PC from anywhere.
pause
