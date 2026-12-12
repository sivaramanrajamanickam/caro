@echo off
REM ============================================================
REM  CARO server: download the latest Malaysia map and (re)build
REM  routing (OSRM) + search (Photon). Safe to run any time:
REM  the old data keeps serving until the new build has finished.
REM ============================================================
setlocal
cd /d "%~dp0"
docker info >nul 2>&1 || (echo Docker Desktop is not running. Start it and try again. & goto fail)

echo.
echo [1/4] Downloading the latest Malaysia / Singapore / Brunei map ...
if exist data\osrm\new rmdir /s /q data\osrm\new
mkdir data\osrm\new
docker run --rm -v "%cd%\data\osrm:/data" curlimages/curl -fL --retry 3 -o /data/new/map.osm.pbf https://download.geofabrik.de/asia/malaysia-singapore-brunei-latest.osm.pbf || goto fail

echo.
echo [2/4] Building routing data (15-30 minutes) ...
docker run --rm -v "%cd%\data\osrm:/data" ghcr.io/project-osrm/osrm-backend:v6.0.0 osrm-extract -p /opt/car.lua /data/new/map.osm.pbf || goto fail
docker run --rm -v "%cd%\data\osrm:/data" ghcr.io/project-osrm/osrm-backend:v6.0.0 osrm-partition /data/new/map.osrm || goto fail
docker run --rm -v "%cd%\data\osrm:/data" ghcr.io/project-osrm/osrm-backend:v6.0.0 osrm-customize /data/new/map.osrm || goto fail
del /q data\osrm\new\map.osm.pbf

echo.
echo [3/4] Building search data (can take an hour or more) ...
docker compose --profile tools build builder || goto fail
docker compose --profile tools run --rm builder || goto fail

echo.
echo [4/4] Switching to the new data ...
docker compose stop osrm photon
if exist data\osrm\old rmdir /s /q data\osrm\old
if exist data\osrm\current move data\osrm\current data\osrm\old >nul
move data\osrm\new data\osrm\current >nul
if exist data\photon\old rmdir /s /q data\photon\old
if exist data\photon\current move data\photon\current data\photon\old >nul
move data\photon\new data\photon\current >nul
if exist data\photon\photon.jar.next move /y data\photon\photon.jar.next data\photon\photon.jar >nul
docker compose up -d || goto fail
if exist data\osrm\old rmdir /s /q data\osrm\old
if exist data\photon\old rmdir /s /q data\photon\old

echo.
echo Done. CARO server is running on http://localhost:8080  (routing: /osrm   search: /photon)
echo %date% %time% update OK>> update-log.txt
exit /b 0

:fail
echo.
echo *** Update FAILED. The previous map (if any) is still being used. See the messages above. ***
echo %date% %time% update FAILED>> update-log.txt
docker compose up -d >nul 2>&1
exit /b 1
