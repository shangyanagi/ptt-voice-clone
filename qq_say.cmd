@echo off
chcp 65001 >nul
cd /d "%~dp0"
python demo.py --provider minimax --play --say %*
