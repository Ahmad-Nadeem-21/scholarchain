#!/usr/bin/env bash
# notify.sh -- ScholarChain Notification hook.
#
# Shows a Windows tray notification when Claude Code needs approval or has
# been waiting for input, so long phase runs do not need watching.
# Set SCHOLARCHAIN_NO_NOTIFY=1 to turn it off. Never blocks: always exits 0.

set -u
INPUT=$(cat 2>/dev/null || true)
[ "${SCHOLARCHAIN_NO_NOTIFY:-0}" = "1" ] && exit 0
command -v powershell.exe >/dev/null 2>&1 || exit 0

MSG=""
for c in python3 python; do
  if command -v "$c" >/dev/null 2>&1; then
    MSG=$(printf '%s' "$INPUT" | "$c" -c '
import json, sys
try:
    d = json.loads(sys.stdin.buffer.read().decode("utf-8", "replace"))
    sys.stdout.write(str(d.get("message") or ""))
except Exception:
    pass
' 2>/dev/null | tr -d '\r')
    break
  fi
done
[ -z "$MSG" ] && MSG="Claude Code needs your attention"
# Keep only safe characters for the PowerShell string literal.
MSG=$(printf '%s' "$MSG" | tr -cd 'A-Za-z0-9 .,:;()_/-' | cut -c1-200)

nohup powershell.exe -NoProfile -NonInteractive -WindowStyle Hidden -Command "
Add-Type -AssemblyName System.Windows.Forms, System.Drawing
\$n = New-Object System.Windows.Forms.NotifyIcon
\$n.Icon = [System.Drawing.SystemIcons]::Information
\$n.Visible = \$true
\$n.ShowBalloonTip(8000, 'ScholarChain - Claude Code', '$MSG', 'Info')
Start-Sleep -Seconds 9
\$n.Dispose()
" >/dev/null 2>&1 </dev/null &
disown 2>/dev/null || true
exit 0
