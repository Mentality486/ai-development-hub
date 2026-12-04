@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion

REM ============================================================================
REM  AI 研发中枢 —— 局域网网关启动器（Windows 侧）
REM
REM  成员在浏览器里打开 http://<这台机器的局域网IP>:18800 即可，无需装任何东西。
REM
REM  为什么要在 Windows 侧起一个网关，而不是直接让成员连 WSL：
REM    WSL 跑在 mirrored 网络模式下，Hyper-V 防火墙默认只放行 ICMP/mDNS，
REM    TCP 入站全被挡住。开规则要管理员权限，本项目不假定运维能提权；
REM    而 Windows 自己的监听器不受这道限制，所以在这一层做转发。
REM
REM  这个脚本做四件事：
REM    1. 把 WSL 唤醒（不唤醒的话里面的 systemd 用户服务根本不会跑）
REM    2. 确保后端/前端服务是启动状态
REM    3. 解析前端构建产物在 Windows 下的路径
REM    4. 起网关进程（已在跑就不重复起）
REM ============================================================================

set "DISTRO=Ubuntu-24.04"
set "WSL_USER=wangchong"
set "REPO=/home/wangchong/projects/ai-development-hub"
set "PORT=18800"
set "LOGDIR=%LOCALAPPDATA%\AIHub"
if not exist "%LOGDIR%" mkdir "%LOGDIR%" >nul 2>&1
set "LOG=%LOGDIR%\gateway.log"

echo [%DATE% %TIME%] === 启动局域网网关 === >>"%LOG%"

REM ---------- 1 & 2. 唤醒 WSL 并确保服务在跑 ----------
REM systemd 用户服务需要 XDG_RUNTIME_DIR 才能被 systemctl --user 找到；
REM 用 login shell 让环境变量齐活，否则会报 "Failed to connect to bus"。
wsl.exe -d %DISTRO% -u %WSL_USER% -- bash -lc "export XDG_RUNTIME_DIR=/run/user/$(id -u); systemctl --user start aihub-hub aihub-frontend >/dev/null 2>&1; true" >>"%LOG%" 2>&1

REM ---------- 3. 解析 dist 的 Windows 路径 ----------
set "FE_DIST="
for /f "usebackq delims=" %%p in (`wsl.exe -d %DISTRO% -u %WSL_USER% -- wslpath -w %REPO%/frontend/dist 2^>nul`) do set "FE_DIST=%%p"
if not defined FE_DIST (
  echo [%DATE% %TIME%] 警告：解析前端 dist 路径失败，网关将无法提供页面 >>"%LOG%"
) else (
  echo [%DATE% %TIME%] dist = %FE_DIST% >>"%LOG%"
)

REM ---------- 4. 找 node ----------
set "NODE_EXE="
for /f "usebackq delims=" %%n in (`where node 2^>nul`) do if not defined NODE_EXE set "NODE_EXE=%%n"
if not defined NODE_EXE (
  if exist "D:\ProgramFiles\nvm\nodejs\node.exe" set "NODE_EXE=D:\ProgramFiles\nvm\nodejs\node.exe"
)
if not defined NODE_EXE (
  echo [%DATE% %TIME%] 失败：找不到 node.exe，网关无法启动 >>"%LOG%"
  exit /b 1
)
echo [%DATE% %TIME%] node = %NODE_EXE% >>"%LOG%"

REM ---------- 已在跑就不重复起 ----------
netstat -ano | findstr /r /c:":%PORT% .*LISTENING" >nul 2>&1
if not errorlevel 1 (
  echo [%DATE% %TIME%] 端口 %PORT% 已在监听，跳过启动 >>"%LOG%"
  exit /b 0
)

REM ---------- 5. 起网关 ----------
set "LAN_PORT=%PORT%"
set "LAN_BIND=0.0.0.0"
set "HUB_BACKEND_HOST=127.0.0.1"
set "HUB_BACKEND_PORT=18080"
if defined FE_DIST set "FE_DIST=%FE_DIST%"
set "LAN_LOG=%LOGDIR%\gateway-http.log"

start "" /b "%NODE_EXE%" "%~dp0lan-proxy.js"
echo [%DATE% %TIME%] 已拉起网关 pid 未知，端口 %PORT% >>"%LOG%"
exit /b 0
