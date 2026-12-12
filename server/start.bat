@echo off
cd /d "%~dp0"
docker compose up -d && echo CARO server started on http://localhost:8080
pause
