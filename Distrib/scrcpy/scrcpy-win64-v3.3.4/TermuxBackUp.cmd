@echo off
REM Сохраните как: backup_termux.bat
REM Поместите в директорию со scrcpy/adb

echo ==========================================
echo  ПОЛНЫЙ БЭКАП TERMUX ЧЕРЕЗ ADB
echo ==========================================
set ADB_PATH=C:\scrcpy_v3.3.4\scrcpy-win64-v3.3.4\scrcpy-win64-v3.3.4\adb.exe
set BACKUP_DIR=C:\scrcpy_v3.3.4\scrcpy-win64-v3.3.4\scrcpy-win64-v3.3.4\termux_backup_%DATE:~-4%%DATE:~-7,2%%DATE:~-10,2%

echo Создаю директорию для бэкапа: %BACKUP_DIR%
mkdir %BACKUP_DIR% 2>nul

echo.
echo 1. Проверяю подключение ADB...
%ADB_PATH% devices

echo.
echo 2. Получаю информацию о системе...
%ADB_PATH% shell "getprop ro.product.model" > "%BACKUP_DIR%\device_info.txt"
%ADB_PATH% shell "getprop ro.build.version.release" >> "%BACKUP_DIR%\device_info.txt"
%ADB_PATH% shell "uname -a" >> "%BACKUP_DIR%\device_info.txt"

echo.
echo 3. Создаю архив Termux на телефоне...
echo    (Это может занять несколько минут)
%ADB_PATH% shell "su -c 'cd /data/data/com.termux && tar -czf /sdcard/termux_backup.tar.gz --exclude=\"*/cache/*\" files/'"

echo.
echo 4. Копирую архив на компьютер...
%ADB_PATH% pull /sdcard/termux_backup.tar.gz "%BACKUP_DIR%"

echo.
echo 5. Получаю список установленных пакетов...
%ADB_PATH% shell "su -c 'cd /data/data/com.termux/files && pkg list-installed'" > "%BACKUP_DIR%\installed_packages.txt"

echo.
echo 6. Создаю инструкцию по восстановлению...
echo ========================================== > "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo ИНСТРУКЦИЯ ПО ВОССТАНОВЛЕНИЮ TERMUX >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo ========================================== >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo. >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo Дата создания: %DATE% %TIME% >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo Устройство: >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
type "%BACKUP_DIR%\device_info.txt" >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo. >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo. >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo ШАГИ ВОССТАНОВЛЕНИЯ: >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo 1. Установите Termux на новом устройстве >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo 2. Скопируйте termux_backup.tar.gz в /sdcard/ >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo 3. Выполните в Termux: >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo    cd /data/data/com.termux/files >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo    tar -xzpf /sdcard/termux_backup.tar.gz >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"
echo 4. Перезапустите Termux >> "%BACKUP_DIR%\RESTORE_INSTRUCTIONS.txt"

echo.
echo 7. Очищаю временные файлы на телефоне...
%ADB_PATH% shell "rm -f /sdcard/termux_backup.tar.gz"

echo.
echo ==========================================
echo БЭКАП ЗАВЕРШЕН!
echo Расположение: %BACKUP_DIR%
echo.
echo Содержимое:
dir /b "%BACKUP_DIR%"
echo.
echo Размер архива: 
for /f %%i in ('dir /-c "%BACKUP_DIR%\termux_backup.tar.gz" ^| findstr "termux_backup.tar.gz"') do echo %%i байт
echo ==========================================
pause