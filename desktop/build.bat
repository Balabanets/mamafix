@echo off
setlocal
echo ==============================================
echo   Сборка MamaFix Desktop для Windows (.exe)
echo ==============================================

set CSC_PATH=C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe

if not exist "%CSC_PATH%" (
    echo [!] Ошибка: Не найден компилятор csc.exe по пути: %CSC_PATH%
    pause
    exit /b 1
)

echo [*] Компиляция src\Program.cs -> MamaFixDesktop.exe ...
"%CSC_PATH%" /nologo /target:winexe /out:"MamaFixDesktop.exe" /optimize+ /r:System.dll,System.Core.dll,System.Windows.Forms.dll,System.Drawing.dll,System.Web.Extensions.dll,System.Security.dll "src\Program.cs"

if %ERRORLEVEL% EQU 0 (
    echo [OK] Сборка успешно завершена! Файл: MamaFixDesktop.exe
) else (
    echo [ERR] Ошибка при компиляции! Код: %ERRORLEVEL%
)

endlocal
