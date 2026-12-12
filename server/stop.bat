@echo off
cd /d "%~dp0"
docker compose stop && echo CARO server stopped. The app will use the free public servers meanwhile.
pause
