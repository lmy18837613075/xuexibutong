@echo off
chcp 65001 >nul
title 学习不通 · 学习通出口中继 (8094)
rem 本机常驻：让 VPS 上托管的代签页把「对学习通的请求」交回这台机器发出
rem 机房 IP 直连 mooc1.chaoxing.com 会 403，必须走家宽
cd /d "%~dp0"
set CXFETCH_PORT=8094
:loop
python "%~dp0fetch-worker.py"
%SystemRoot%\System32\ping.exe -n 9 127.0.0.1 >nul
goto loop