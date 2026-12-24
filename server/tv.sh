#!/usr/bin/env bash
# Start/stop the TV remote in the background.
#   ./tv.sh start        run it, reachable from this device only  (http://localhost:8765)
#   ./tv.sh start --lan  also reachable from other devices on your Wi-Fi
#   ./tv.sh stop | restart | status | pair
cd "$(dirname "$0")" || exit 1
PIDFILE=server.pid
PORT="${TVREMOTE_PORT:-8765}"

running() { [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; }

case "${1:-start}" in
  start)
    if running; then echo "already running (pid $(cat $PIDFILE)) - http://localhost:$PORT"; exit 0; fi
    shift
    command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock   # keep it alive with the screen off
    nohup python3 -I tvremote.py --quiet "$@" > server.log 2>&1 &
    echo $! > "$PIDFILE"
    sleep 1
    if running; then head -n 4 server.log 2>/dev/null; echo "started (pid $(cat $PIDFILE)) - open http://localhost:$PORT"
    else echo "failed to start:"; cat server.log; exit 1; fi ;;
  stop)
    if running; then kill "$(cat "$PIDFILE")"; rm -f "$PIDFILE"; echo stopped; else echo "not running"; fi ;;
  restart) "$0" stop; sleep 1; shift; "$0" start "$@" ;;
  status)
    if running; then echo "running (pid $(cat $PIDFILE))"; curl -s -m 5 "http://127.0.0.1:$PORT/api/status"; echo
    else echo "not running"; fi ;;
  pair) exec python3 -I tvremote.py pair ;;
  *) echo "usage: $0 {start [--lan]|stop|restart|status|pair}"; exit 2 ;;
esac
