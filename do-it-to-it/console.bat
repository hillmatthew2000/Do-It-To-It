@echo off
rem Starts the interactive console. Extra arguments are passed on, e.g. console.bat --todo.data-dir=D:\tasks
setlocal
rem The console is short-lived and light, so it starts faster with the quick C1 compiler alone than
rem with the default two-stage compilation, at no cost a person at the prompt would notice.
set "DO_IT_TO_IT_JVM_OPTS=-XX:TieredStopAtLevel=1"
call "%~dp0launch.cmd" %*
set "RC=%ERRORLEVEL%"
rem Keep the window open on failure so the message can be read when started by double-click.
if not "%RC%"=="0" pause
exit /b %RC%
