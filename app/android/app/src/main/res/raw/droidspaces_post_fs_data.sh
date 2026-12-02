#!/system/bin/sh
DATA="@DATA@"
mkdir -p "$DATA"
chmod 0700 "$DATA"
[ -f "$DATA/config.json" ] && chmod 0600 "$DATA/config.json"
