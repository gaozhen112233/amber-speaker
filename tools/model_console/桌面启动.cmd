@echo off
rem 大肥鱼音箱调参台 —— 桌面启动器（双击运行）
rem 作用：带上正确的设备地址，调起 tools\model_console\start_console.cmd，
rem       它会杀掉 8790 上的旧进程、最小化启动服务、再打开浏览器。
rem 设备换了地址（IP 变了）只改下面这一行。
setlocal
set "AMBER_DEVICE=192.168.31.43:8788"
call "C:\android\amber\tools\model_console\start_console.cmd" "%AMBER_DEVICE%" 8790
endlocal
