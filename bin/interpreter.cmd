@echo off

REM Licensed to the Apache Software Foundation (ASF) under one or more
REM contributor license agreements.  See the NOTICE file distributed with
REM this work for additional information regarding copyright ownership.
REM The ASF licenses this file to You under the Apache License, Version 2.0
REM (the "License"); you may not use this file except in compliance with
REM the License.  You may obtain a copy of the License at
REM
REM    http://www.apache.org/licenses/LICENSE-2.0
REM
REM Unless required by applicable law or agreed to in writing, software
REM distributed under the License is distributed on an "AS IS" BASIS,
REM WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
REM See the License for the specific language governing permissions and
REM limitations under the License.

setlocal enableextensions enabledelayedexpansion

set bin=%~dp0

:loop
if "%~1"=="" goto cont
if /I "%~1"=="-h" goto usage
if /I "%~1"=="-d" (
    set INTERPRETER_DIR=%~2
    set INTERPRETER_ID=%~n2
)
if /I "%~1"=="-p" set PORT=%~2
if /I "%~1"=="-c" set CALLBACK_HOST=%~2
if /I "%~1"=="-r" set INTP_PORT=%~2
if /I "%~1"=="-i" set INTP_GROUP_ID=%~2
if /I "%~1"=="-l" set LOCAL_INTERPRETER_REPO=%~2
if /I "%~1"=="-g" set INTERPRETER_SETTING_NAME=%~2
shift
goto loop
:cont

if "%PORT%"=="" goto usage
if "%INTERPRETER_DIR%"=="" goto usage
if "%INTP_GROUP_ID%"=="" goto usage

setlocal DisableDelayedExpansion
if defined ZEPPELIN_INTERPRETER_EVENT_TOKEN goto credential_error
if defined ZEPPELIN_INTERPRETER_COMMAND_TOKEN goto credential_error
if not defined ZEPPELIN_INTERPRETER_CREDENTIAL_FILE goto credential_error
if not exist "%ZEPPELIN_INTERPRETER_CREDENTIAL_FILE%" goto credential_error
set "BOOTSTRAP_CALLBACK_TOKEN="
set "BOOTSTRAP_COMMAND_TOKEN="
set /p BOOTSTRAP_CALLBACK_TOKEN=<"%ZEPPELIN_INTERPRETER_CREDENTIAL_FILE%"
for /F "usebackq skip=1 delims=" %%v in ("%ZEPPELIN_INTERPRETER_CREDENTIAL_FILE%") do if not defined BOOTSTRAP_COMMAND_TOKEN set "BOOTSTRAP_COMMAND_TOKEN=%%v"
del /f /q "%ZEPPELIN_INTERPRETER_CREDENTIAL_FILE%" >nul 2>&1
if exist "%ZEPPELIN_INTERPRETER_CREDENTIAL_FILE%" goto credential_error
set "ZEPPELIN_INTERPRETER_CREDENTIAL_FILE="
call "%bin%\common.cmd"
for /F "delims==" %%v in ('set ZEPPELIN_INTERPRETER_EVENT_TOKEN_GROUP_ 2^>nul') do set "%%v="
for /F "delims==" %%v in ('set ZEPPELIN_INTERPRETER_COMMAND_TOKEN_GROUP_ 2^>nul') do set "%%v="
set "ZEPPELIN_INTERPRETER_EVENT_TOKEN="
set "ZEPPELIN_INTERPRETER_COMMAND_TOKEN="
set "ZEPPELIN_INTERPRETER_CREDENTIAL_FILE="
setlocal EnableDelayedExpansion

if exist "%ZEPPELIN_HOME%\zeppelin-interpreter\target\classes" (
    set ZEPPELIN_CLASSPATH=%ZEPPELIN_CLASSPATH%;"%ZEPPELIN_HOME%\zeppelin-interpreter\target\classes"
)

REM add test classes for unittest
if exist "%ZEPPELIN_HOME%\zeppelin-interpreter\target\test-classes" (
    set ZEPPELIN_CLASSPATH=%ZEPPELIN_CLASSPATH%;"%ZEPPELIN_HOME%\zeppelin-interpreter\target\test-classes"
)
if exist "%ZEPPELIN_HOME%\zeppelin-server\target\test-classes" (
    set ZEPPELIN_CLASSPATH=%ZEPPELIN_CLASSPATH%;"%ZEPPELIN_HOME%\zeppelin-server\target\test-classes"
)

call "%bin%\functions.cmd" ADDJARINDIR "%ZEPPELIN_HOME%\zeppelin-interpreter\target\lib"
call "%bin%\functions.cmd" ADDJARINDIR "%ZEPPELIN_HOME%\lib\interpreter"
call "%bin%\functions.cmd" ADDJARINDIR "%INTERPRETER_DIR%"

set HOSTNAME=%COMPUTERNAME%
set ZEPPELIN_SERVER=org.apache.zeppelin.interpreter.remote.RemoteInterpreterServer

set ZEPPELIN_LOGFILE=%ZEPPELIN_LOG_DIR%\zeppelin-interpreter-%INTERPRETER_ID%-%ZEPPELIN_IDENT_STRING%-%HOSTNAME%.log

if not exist "%ZEPPELIN_LOG_DIR%" (
    echo Log dir doesn't exist, create %ZEPPELIN_LOG_DIR%
    mkdir "%ZEPPELIN_LOG_DIR%"
)

if /I "%INTERPRETER_ID%"=="spark" (
    if defined SPARK_HOME (
        set SPARK_SUBMIT=%SPARK_HOME%\bin\spark-submit.cmd
        for %%d in ("%ZEPPELIN_HOME%\interpreter\spark\zeppelin-spark*.jar") do (
            set SPARK_APP_JAR=%%d
        )
        set ZEPPELIN_CLASSPATH="!SPARK_APP_JAR!"
        
        for %%d in ("%SPARK_HOME%\python\lib\py4j-*-src.zip") do (
            set py4j=%%d
        )
        
        if not defined PYTHONPATH (
            set PYTHONPATH=!py4j!;%SPARK_HOME%\python
        ) else (
            set PYTHONPATH=!py4j!;%SPARK_HOME%\python;%PYTHONPATH%
        )
    ) else (
        if defined HADOOP_HOME if exist "%HADOOP_HOME%\bin\hadoop.cmd" (
            for /f "tokens=*" %%d in ('"%HADOOP_HOME%\bin\hadoop.cmd" classpath') do (
                set LOCAL_HADOOP_CLASSPATH=%%d
            )
            set ZEPPELIN_CLASSPATH=!LOCAL_HADOOP_CLASSPATH!;%ZEPPELIN_CLASSPATH%
        )
        
        call "%bin%\functions.cmd" ADDJARINDIR "%INTERPRETER_DIR%\dep"
        
        for %%d in ("%ZEPPELIN_HOME%\interpreter\spark\pyspark\py4j-*-src.zip") do (
            set py4j=%%d
        )
        
        set PYSPARKPATH=%ZEPPELIN_HOME%\interpreter\spark\pyspark\pyspark.zip;!py4j!
        
        if not defined PYTHONPATH (
            set PYTHONPATH=!PYSPARKPATH!
        ) else (
            set PYTHONPATH=%PYTHONPATH%;!PYSPARKPATH!
        )
        
        set PYSPARKPATH=
        
        if defined HADOOP_HOME if not defined HADOOP_CONF_DIR (
            if exist "%HADOOP_HOME%\etc\hadoop" (
                set HADOOP_CONF_DIR=%HADOOP_HOME%\etc\hadoop
            )
        )
        
        if exist "%HADOOP_CONF_DIR%" (
            set ZEPPELIN_CLASSPATH=%ZEPPELIN_CLASSPATH%;"%HADOOP_CONF_DIR%"
        )        
    )
)

call "%bin%\functions.cmd" ADDJARINDIR "%LOCAL_INTERPRETER_REPO%"

if not defined ZEPPELIN_CLASSPATH_OVERRIDES (
    set CLASSPATH=%ZEPPELIN_CLASSPATH%
) else (
    set CLASSPATH=%ZEPPELIN_CLASSPATH_OVERRIDES%;%ZEPPELIN_CLASSPATH%
)

set "ZEPPELIN_SPARK_CLUSTER_MODE="
if defined SPARK_SUBMIT (
    set "SPARK_CLUSTER_CHECK=!SPARK_SUBMIT_OPTIONS:--deploy-mode cluster=!"
    if not "!SPARK_CLUSTER_CHECK!"=="!SPARK_SUBMIT_OPTIONS!" (
        set "ZEPPELIN_SPARK_CLUSTER_MODE=1"
    )
    set "SPARK_CLUSTER_CHECK=!SPARK_SUBMIT_OPTIONS:--deploy-mode=cluster=!"
    if not "!SPARK_CLUSTER_CHECK!"=="!SPARK_SUBMIT_OPTIONS!" (
        set "ZEPPELIN_SPARK_CLUSTER_MODE=1"
    )
)

if not defined BOOTSTRAP_CALLBACK_TOKEN (
    echo Interpreter callback credential is unavailable
    exit /b 1
)
if not defined BOOTSTRAP_COMMAND_TOKEN (
    echo Interpreter command credential is unavailable
    exit /b 1
)
set "ZEPPELIN_LOCAL_CREDENTIAL_FILE=%TEMP%\zeppelin-interpreter-credential-!RANDOM!-!RANDOM!.txt"
> "!ZEPPELIN_LOCAL_CREDENTIAL_FILE!" (
    echo(!BOOTSTRAP_CALLBACK_TOKEN!
    echo(!BOOTSTRAP_COMMAND_TOKEN!
)
icacls "!ZEPPELIN_LOCAL_CREDENTIAL_FILE!" /inheritance:r /grant:r "%USERDOMAIN%\%USERNAME%:(R,W)" >nul
if errorlevel 1 (
    del /f /q "!ZEPPELIN_LOCAL_CREDENTIAL_FILE!" >nul 2>&1
    echo Unable to protect interpreter credential file
    exit /b 1
)
set "BOOTSTRAP_CALLBACK_TOKEN="
set "BOOTSTRAP_COMMAND_TOKEN="
set "ZEPPELIN_INTERPRETER_CREDENTIAL_FILE=!ZEPPELIN_LOCAL_CREDENTIAL_FILE!"

if defined SPARK_SUBMIT (
    set JAVA_INTP_OPTS=%JAVA_INTP_OPTS% -Dzeppelin.log.file='%ZEPPELIN_LOGFILE%'

    if defined ZEPPELIN_SPARK_CLUSTER_MODE (
        set "ZEPPELIN_INTERPRETER_CREDENTIAL_FILE=zeppelin-interpreter-credential"
        "%SPARK_SUBMIT%" --class %ZEPPELIN_SERVER% --files "!ZEPPELIN_LOCAL_CREDENTIAL_FILE!#zeppelin-interpreter-credential" --jars %CLASSPATH% --driver-java-options "!JAVA_INTP_OPTS!" %SPARK_SUBMIT_OPTIONS% "%SPARK_APP_JAR%" "%CALLBACK_HOST%" %PORT% "%INTP_GROUP_ID%" "%INTP_PORT%"
    ) else (
        "%SPARK_SUBMIT%" --class %ZEPPELIN_SERVER% --jars %CLASSPATH% --driver-java-options "!JAVA_INTP_OPTS!" %SPARK_SUBMIT_OPTIONS% "%SPARK_APP_JAR%" "%CALLBACK_HOST%" %PORT% "%INTP_GROUP_ID%" "%INTP_PORT%"
    )
) else (
    set JAVA_INTP_OPTS=%JAVA_INTP_OPTS% -Dzeppelin.log.file="%ZEPPELIN_LOGFILE%"

    "%ZEPPELIN_RUNNER%" !JAVA_INTP_OPTS! %ZEPPELIN_INTP_MEM% -cp '%ZEPPELIN_CLASSPATH_OVERRIDES%;%CLASSPATH%' %ZEPPELIN_SERVER% "%CALLBACK_HOST%" %PORT% "%INTP_GROUP_ID%" "%INTP_PORT%"
)

if exist "!ZEPPELIN_LOCAL_CREDENTIAL_FILE!" (
    del /f /q "!ZEPPELIN_LOCAL_CREDENTIAL_FILE!" >nul 2>&1
)
set "ZEPPELIN_INTERPRETER_CREDENTIAL_FILE="
set "ZEPPELIN_LOCAL_CREDENTIAL_FILE="

exit /b

:credential_error
echo Interpreter bootstrap credential file is unavailable or invalid
exit /b 1

:usage
echo Usage: %~n0 -c ^<callback host^> -p ^<callback port^> -i ^<interpreter group id^> -r ^<interpreter port range^> -d ^<interpreter dir to load^> -l ^<local interpreter repo dir to load^> -g ^<interpreter group name^>
