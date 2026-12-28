#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

CONF_FILE="${HOME}/.cydhsalarm_qwen.conf"
APP_DIR="${APP_DIR:-$HOME/CydhsAlarm}"
PID_FILE="${HOME}/.cydhsalarm_qwen.pid"
APP_PID_FILE="${HOME}/.cydhsalarm_app.pid"
LOG_FILE="${HOME}/.cydhsalarm_qwen.log"
APP_LOG_FILE="${HOME}/.cydhsalarm_app.log"
TMUX_SESSION="cydhsalarm_qwen"

load_conf() {
  if [ -f "$CONF_FILE" ]; then
    # shellcheck disable=SC1090
    source "$CONF_FILE"
  fi
  LLAMA_BIN="${LLAMA_BIN:-$(command -v llama-server || echo "$HOME/llama.cpp/build/bin/llama-server")}"
  MODEL_PATH="${MODEL_PATH:-$HOME/models/qwen.gguf}"
  HOST="${HOST:-127.0.0.1}"
  PORT="${PORT:-8080}"
  APP_PORT="${APP_PORT:-8765}"
  CTX="${CTX:-2048}"
  THREADS="${THREADS:-4}"
  PARALLEL="${PARALLEL:-1}"
  SLEEP_IDLE="${SLEEP_IDLE:-300}"
  CORS_ORIGIN="${CORS_ORIGIN:-http://127.0.0.1:18765,http://127.0.0.1:8765}"
}

init_config() {
  if [ -f "$CONF_FILE" ]; then
    echo "Config sudah ada di $CONF_FILE"
    cat "$CONF_FILE"
    exit 0
  fi
  cat > "$CONF_FILE" <<'CONF'
# Konfigurasi Qwen llama-server lokal untuk CydhsAlarm
LLAMA_BIN="$HOME/llama.cpp/build/bin/llama-server"
MODEL_PATH="$HOME/models/qwen3.5-4b-q4_k_m.gguf"
HOST="127.0.0.1"
PORT="8080"
APP_PORT="8765"
CTX="2048"
THREADS="4"
PARALLEL="1"
SLEEP_IDLE="300"
# Izinkan loopback APK (18765) dan Termux web server (8765)
CORS_ORIGIN="http://127.0.0.1:18765,http://127.0.0.1:8765"
CONF
  echo "Config dibuat di $CONF_FILE — silakan edit MODEL_PATH sesuai lokasi file .gguf kamu."
}

is_running() {
  if [ -f "$PID_FILE" ]; then
    local pid
    pid=$(cat "$PID_FILE" 2>/dev/null || true)
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      return 0
    fi
  fi
  if command -v tmux >/dev/null 2>&1 && tmux has-session -t "$TMUX_SESSION" 2>/dev/null; then
    return 0
  fi
  return 1
}

build_llama_args() {
  LLAMA_ARGS=(-m "$MODEL_PATH" --host "$HOST" --port "$PORT" -c "$CTX" -t "$THREADS" -np "$PARALLEL")
  local help_txt
  help_txt="$("$LLAMA_BIN" --help 2>&1 || true)"
  if echo "$help_txt" | grep -q -- "--sleep-idle-seconds"; then
    LLAMA_ARGS+=(--sleep-idle-seconds "$SLEEP_IDLE")
  fi
  if echo "$help_txt" | grep -q -- "--no-webui"; then
    LLAMA_ARGS+=(--no-webui)
  fi
  if [ -n "${CORS_ORIGIN:-}" ] && echo "$help_txt" | grep -q -- "--cors"; then
    LLAMA_ARGS+=(--cors "$CORS_ORIGIN")
  fi
}

cmd_start() {
  load_conf
  if is_running; then
    echo "Qwen llama-server sudah aktif di http://${HOST}:${PORT}"
    exit 0
  fi
  if [ ! -x "$LLAMA_BIN" ]; then
    echo "ERROR: llama-server tidak ditemukan di: $LLAMA_BIN"
    echo "Jalankan: bash $0 init-config lalu sesuaikan LLAMA_BIN"
    exit 1
  fi
  if [ ! -f "$MODEL_PATH" ]; then
    echo "ERROR: File model GGUF tidak ditemukan di: $MODEL_PATH"
    exit 1
  fi
  build_llama_args
  command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock || true
  if command -v tmux >/dev/null 2>&1; then
    tmux new-session -d -s "$TMUX_SESSION" "$LLAMA_BIN ${LLAMA_ARGS[*]} >> '$LOG_FILE' 2>&1"
    sleep 1
    echo "Qwen dijalankan via tmux ($TMUX_SESSION) di http://${HOST}:${PORT}"
  else
    nohup "$LLAMA_BIN" "${LLAMA_ARGS[@]}" >> "$LOG_FILE" 2>&1 &
    echo $! > "$PID_FILE"
    echo "Qwen dijalankan (PID $(cat "$PID_FILE")) di http://${HOST}:${PORT}"
  fi
  echo "Log: $LOG_FILE"
}

cmd_stop() {
  load_conf
  if command -v tmux >/dev/null 2>&1 && tmux has-session -t "$TMUX_SESSION" 2>/dev/null; then
    tmux kill-session -t "$TMUX_SESSION" || true
  fi
  if [ -f "$PID_FILE" ]; then
    local pid
    pid=$(cat "$PID_FILE" 2>/dev/null || true)
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      sleep 1
      kill -9 "$pid" 2>/dev/null || true
    fi
    rm -f "$PID_FILE"
  fi
  pkill -f "llama-server.*--port ${PORT}" 2>/dev/null || true
  command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock || true
  echo "Qwen llama-server dihentikan."
}

cmd_status() {
  load_conf
  if is_running; then
    echo "STATUS: RUNNING (http://${HOST}:${PORT})"
    if command -v curl >/dev/null 2>&1; then
      curl -fsS --max-time 2 "http://${HOST}:${PORT}/health" && echo "" || echo "(Model masih loading...)"
    fi
  else
    echo "STATUS: STOPPED"
  fi
}

cmd_app_start() {
  load_conf
  if [ -f "$APP_PID_FILE" ] && kill -0 "$(cat "$APP_PID_FILE" 2>/dev/null)" 2>/dev/null; then
    echo "Web server CydhsAlarm sudah aktif di http://127.0.0.1:${APP_PORT}/sentinel_alarm.html"
    exit 0
  fi
  cd "$APP_DIR"
  nohup python3 -m http.server "$APP_PORT" --bind 127.0.0.1 >> "$APP_LOG_FILE" 2>&1 &
  echo $! > "$APP_PID_FILE"
  echo "Web server aktif: http://127.0.0.1:${APP_PORT}/sentinel_alarm.html"
}

cmd_app_stop() {
  if [ -f "$APP_PID_FILE" ]; then
    kill "$(cat "$APP_PID_FILE" 2>/dev/null)" 2>/dev/null || true
    rm -f "$APP_PID_FILE"
  fi
  echo "Web server CydhsAlarm dihentikan."
}

case "${1:-status}" in
  init-config) init_config ;;
  start) cmd_start ;;
  stop) cmd_stop ;;
  restart) cmd_stop; sleep 1; cmd_start ;;
  status) cmd_status ;;
  logs) tail -n 60 "$LOG_FILE" 2>/dev/null || echo "Belum ada log." ;;
  attach)
    command -v tmux >/dev/null 2>&1 && tmux attach -t "$TMUX_SESSION" || echo "tmux tidak terpasang; pakai: bash $0 logs"
    ;;
  app-start) cmd_app_start ;;
  app-stop) cmd_app_stop ;;
  *)
    echo "Pemakaian: bash $0 {init-config|start|stop|restart|status|logs|attach|app-start|app-stop}"
    exit 1
    ;;
esac
