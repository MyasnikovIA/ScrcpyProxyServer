@echo off
REM Скрипт проверки совместимости устройств
set ADB_PATH="C:\scrcpy_v3.3.4\scrcpy-win64-v3.3.4\scrcpy-win64-v3.3.4\adb.exe"
set SOURCE=192.168.15.9:5555
set TARGET=192.168.15.8:5555

echo Проверка совместимости устройств...
echo ====================================

echo 1. Архитектура процессора:
echo - Исходное устройство (%SOURCE%):
%ADB_PATH% -s %SOURCE% shell "getprop ro.product.cpu.abi"
echo - Целевое устройство (%TARGET%):
%ADB_PATH% -s %TARGET% shell "getprop ro.product.cpu.abi"

echo.
echo 2. Версия Android:
echo - Исходное устройство:
%ADB_PATH% -s %SOURCE% shell "getprop ro.build.version.release"
echo - Целевое устройство:
%ADB_PATH% -s %TARGET% shell "getprop ro.build.version.release"

echo.
echo 3. Размер Termux на исходном устройстве:
%ADB_PATH% -s %SOURCE% shell "du -sh /data/data/com.termux 2>/dev/null || echo 'Termux не найден'"

echo.
echo 4. Свободное место на целевом устройстве:
%ADB_PATH% -s %TARGET% shell "df -h /data /sdcard"

echo.
echo ====================================
echo РЕКОМЕНДАЦИИ:
echo 1. Архитектура процессора должна совпадать
echo 2. На целевом устройстве должно быть достаточно места
echo 3. Рекомендуется одинаковая или более новая версия Android
echo ====================================
pause