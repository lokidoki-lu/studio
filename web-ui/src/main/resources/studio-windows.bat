@echo off
setlocal
:: Accented messages below: the console reads this file as UTF-8 from here on
chcp 65001 >nul

set "STUDIO_PATH=%~dp0"
set DOT_STUDIO="%UserProfile%\.studio"

:: STUdio needs Java 11 or later. An older one stops at once with "Improperly specified VM
:: option 'MaxRAMPercentage=50'", which says nothing of the cause: it is told here instead.
set "JAVA_EXE=java"
where java >nul 2>nul
if errorlevel 1 (
    echo.
    echo Java est introuvable. STUdio a besoin de Java 11 ou plus récent ^(Java 21 conseillé^).
    echo Installez-le, par exemple dans l'invite de commandes :
    echo     winget install EclipseAdoptium.Temurin.21.JRE
    echo ou depuis https://adoptium.net/fr/ , puis relancez STUdio.
    echo.
    pause
    exit /b 1
)
set "JAVA_VERSION="
for /f "tokens=3" %%v in ('java -version 2^>^&1 ^| findstr /i /c:" version "') do if not defined JAVA_VERSION set "JAVA_VERSION=%%~v"
set "JAVA_MAJOR=0"
:: "1.8.0_181" is Java 8, "17.0.9" or "21" are Java 17 and 21
if defined JAVA_VERSION for /f "tokens=1,2 delims=.-_+" %%a in ("%JAVA_VERSION%") do (
    if "%%a"=="1" (set "JAVA_MAJOR=%%b") else (set "JAVA_MAJOR=%%a")
)
:: Not a number (a version this script cannot read): 0, and STUdio is started anyway
set /a JAVA_MAJOR=JAVA_MAJOR 2>nul
if %JAVA_MAJOR% GTR 0 if %JAVA_MAJOR% LSS 11 (
    echo.
    echo Ce Java est trop ancien ^(version %JAVA_VERSION%^) : STUdio a besoin de Java 11 ou plus récent ^(Java 21 conseillé^).
    echo Installez-le, par exemple dans l'invite de commandes :
    echo     winget install EclipseAdoptium.Temurin.21.JRE
    echo ou depuis https://adoptium.net/fr/ , puis fermez cette fenêtre et relancez STUdio.
    echo Si Java 21 est déjà installé, c'est l'ancien Java qui est trouvé en premier dans le PATH :
    for /f "delims=" %%j in ('where java') do echo     %%j
    echo Désinstallez l'ancien Java ^(Paramètres ^> Applications^), ou placez le nouveau en tête du PATH.
    echo.
    pause
    exit /b 1
)

:: Make sure the .studio subdirectories exist
if not exist %DOT_STUDIO%\agent\* mkdir %DOT_STUDIO%\agent
if not exist %DOT_STUDIO%\db\* mkdir %DOT_STUDIO%\db
if not exist %DOT_STUDIO%\library\* mkdir %DOT_STUDIO%\library

:: Copy agent and metadata JARs
copy /y "%STUDIO_PATH%\agent\studio-agent-${project.version}-jar-with-dependencies.jar" %DOT_STUDIO%\agent\studio-agent.jar >nul
copy /y "%STUDIO_PATH%\agent\studio-metadata-${project.version}-jar-with-dependencies.jar" %DOT_STUDIO%\agent\studio-metadata.jar >nul

"%JAVA_EXE%" -XX:MaxRAMPercentage=50 %JAVA_OPTS% -Dvertx.disableDnsResolver=true -Djava.util.logging.manager=org.apache.logging.log4j.jul.LogManager -Dvertx.logger-delegate-factory-class-name=io.vertx.core.logging.Log4j2LogDelegateFactory -Dfile.encoding=UTF-8 -cp "%STUDIO_PATH%/${project.build.finalName}.jar";"%STUDIO_PATH%/lib/*";. io.vertx.core.Launcher run ${vertx.main.verticle}
