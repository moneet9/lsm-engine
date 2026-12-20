@echo off
setlocal
set "LSM_DATA_DIR=%~dp0data"
mvn -f "%~dp0pom.xml" package
if errorlevel 1 exit /b %errorlevel%
java -jar "%~dp0target\lsm-engine.jar"
endlocal
