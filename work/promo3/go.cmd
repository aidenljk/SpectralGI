@echo off
rem Promo 3: a 60 s smoke test (cherry only, packs included), then the full run (5 x 30 min + shader packs) if the smoke test wrote both pack images.
cd /d "%~dp0"
echo %date% %time% smoke start> go.log
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0smoke\run-all.ps1" -Seconds 60 -Only cherry
if not exist "%~dp0smoke\final\cherry-grove-bsl.png" (echo %date% %time% smoke FAILED: no BSL image>> go.log & exit /b 1)
if not exist "%~dp0smoke\final\cherry-grove-complementary.png" (echo %date% %time% smoke FAILED: no Complementary image>> go.log & exit /b 1)
echo %date% %time% smoke ok, full run start>> go.log
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0run-all.ps1"
echo %date% %time% full run finished>> go.log
