@echo off
REM Gives this PC a fixed, private-to-you https address using Tailscale Funnel (free).
REM Install Tailscale first: https://tailscale.com/download  and sign in.
where tailscale >nul 2>&1 || (echo Please install Tailscale first: https://tailscale.com/download & pause & exit /b 1)
tailscale funnel --bg 8080 || (echo Funnel failed. Open https://login.tailscale.com/admin and allow HTTPS + Funnel, then run this again. & pause & exit /b 1)
echo.
tailscale funnel status
echo.
echo Copy the https://....ts.net address above. In CARO, go to Settings - Servers and enter:
echo   Backup routing server:  https://YOUR-PC.ts.net/osrm
echo   Backup place search:    https://YOUR-PC.ts.net/photon
pause
