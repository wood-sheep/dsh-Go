#!/system/bin/sh
DATA="@DATA@"
BIN="@DAEMON@"
CONF="$DATA/config.json"
[ -x "$BIN" ] || exit 0
[ -f "$DATA/disabled" ] && exit 0

i=0
while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ] && [ "$i" -lt 15 ]; do
  sleep 2
  i=$((i + 1))
done

if [ -f "$DATA/broker.pid" ]; then
  old=$(cat "$DATA/broker.pid" 2>/dev/null || true)
  if [ -n "$old" ] && [ "$(readlink "/proc/$old/exe" 2>/dev/null || true)" = "$BIN" ]; then
    kill -TERM "$old" 2>/dev/null || true
    sleep 1
    kill -KILL "$old" 2>/dev/null || true
  fi
fi

if [ -f "$DATA/broker.log" ] && [ "$(stat -c %s "$DATA/broker.log" 2>/dev/null)" -gt 2097152 ] 2>/dev/null; then
  mv -f "$DATA/broker.log" "$DATA/broker.log.1"
fi

if command -v setsid >/dev/null 2>&1; then
  setsid "$BIN" -config "$CONF" >> "$DATA/broker.log" 2>&1 &
else
  "$BIN" -config "$CONF" >> "$DATA/broker.log" 2>&1 &
fi
printf '%s\n' "$!" > "$DATA/broker.pid"
