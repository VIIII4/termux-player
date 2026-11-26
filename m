#!/data/data/com.termux/files/usr/bin/bash
# m — Termux Player 命令行控制器
# 服务: com.termux.player (127.0.0.1:8430)
BASE="http://127.0.0.1:8430"
MUSIC_DIR="${MUSIC_DIR:-$HOME/Music}"
SVC="com.termux.player/com.termux.player.PlayerService"

die() { echo "✗ $*" >&2; exit 1; }

ensure() {
  curl -sf --max-time 2 "$BASE/state" >/dev/null 2>&1 && return 0
  local started=""
  if command -v rish >/dev/null 2>&1; then
    rish -c "am start-foreground-service -n $SVC" >/dev/null 2>&1 && started=1
  fi
  if [ -z "$started" ]; then
    termux-am startforegroundservice -n "$SVC" >/dev/null 2>&1 && started=1
  fi
  for _ in $(seq 1 25); do
    curl -sf --max-time 1 "$BASE/state" >/dev/null 2>&1 && return 0
    sleep 0.25
  done
  return 1
}

cmd() { curl -s --max-time 5 -H 'Expect:' -H 'Content-Type: application/json' -X POST -d "$1" "$BASE/cmd"; }
state() { curl -s --max-time 3 "$BASE/state"; }

files_find() {
  find "$1" -type f \( -iname '*.mp3' -o -iname '*.flac' -o -iname '*.ogg' -o -iname '*.oga' \
    -o -iname '*.opus' -o -iname '*.m4a' -o -iname '*.aac' -o -iname '*.wav' -o -iname '*.wv' \
    -o -iname '*.ape' -o -iname '*.mpc' -o -iname '*.aiff' -o -iname '*.aif' \) 2>/dev/null | sort -u
}

queue_from_stdin() { # $1 = index
  local files idx
  files=$(jq -Rsc 'split("\n") | map(select(length>0))')
  idx="${1:-0}"
  jq -nc --argjson files "$files" --argjson idx "$idx" '{cmd:"queue",files:$files,index:$idx}'
}

show() {
  state | jq -r '
    (if .playing then "▶" else "⏸" end) as $ic |
    (if .title == "" then "(空闲)" else .title end) as $t |
    "\($ic) \($t)\(if .artist != "" then " — \(.artist)" else "" end)",
    "  [\((.index+1))/\(.queue_n)] \(.pos/1000|floor)s/\(.dur/1000|floor)s  vol:\(.vol)\(if .notif then "" else "  ⚠通知权限未授" end)"
  '
}

usage() {
  cat <<'EOF'
m — Termux Player 控制器
  m            状态(简)
  m status     状态(详细 JSON)
  m pick       fzf 选歌(整个曲库入队, 从选中开始)
  m play F     播放文件/目录(目录=整个目录入队)
  m all        整个 $MUSIC_DIR 入队播放
  m add F      追加到队列
  m t|toggle   播放/暂停
  m pause / resume
  m n / p      下一首 / 上一首
  m stop       停止服务
  m seek +30 / -30 / 90 / 50%
  m vol 0.7    音量(0~1)
  m now        一行式当前曲目
环境: MUSIC_DIR=~/Music (默认), 自动拉起服务
EOF
}

case "$1" in
  ""|s|status)
    ensure || die "服务无法启动。打开 Termux Player 图标一次, 或: rish -c 'am start-foreground-service -n $SVC'"
    if [ "$1" = "status" ]; then state | jq .; else show; fi
    ;;
  start)
    ensure && echo "✓ 服务已就绪"
    ;;
  pick|fzf)
    ensure || die "服务无法启动"
    files=$(files_find "$MUSIC_DIR")
    [ -n "$files" ] || die "$MUSIC_DIR 下没有音频文件"
    sel=$(printf '%s\n' "$files" | fzf --height=80% --reverse --prompt='♪ ' --cycle) || exit 0
    idx=$(printf '%s\n' "$files" | grep -nxF -- "$sel" | cut -d: -f1)
    [ -z "$idx" ] && idx=1
    cmd "$(printf '%s\n' "$files" | queue_from_stdin $((idx-1)))" >/dev/null
    show
    ;;
  play)
    f="${2:-}"
    [ -n "$f" ] || die "用法: m play <文件|目录>"
    ensure || die "服务无法启动"
    if [ -d "$f" ]; then
      cmd "$(files_find "$f" | queue_from_stdin 0)" >/dev/null
    elif [ -f "$f" ]; then
      cmd "$(jq -nc --arg f "$(realpath "$f")" '{cmd:"play",file:$f}')" >/dev/null
    else
      die "文件不存在: $f"
    fi
    show
    ;;
  all)
    ensure || die "服务无法启动"
    cmd "$(files_find "$MUSIC_DIR" | queue_from_stdin 0)" >/dev/null
    show
    ;;
  add)
    f="${2:-}"
    [ -f "$f" ] || die "用法: m add <文件>"
    ensure || die "服务无法启动"
    cmd "$(jq -nc --arg f "$(realpath "$f")" '{cmd:"enqueue",file:$f}')"
    ;;
  t|toggle) ensure || die "服务未运行"; cmd '{"cmd":"toggle"}' >/dev/null; show ;;
  pause)    ensure || die "服务未运行"; cmd '{"cmd":"pause"}' >/dev/null; show ;;
  resume)   ensure || die "服务未运行"; cmd '{"cmd":"resume"}' >/dev/null; show ;;
  n|next)   ensure || die "服务未运行"; cmd '{"cmd":"next"}' >/dev/null; show ;;
  p|prev)   ensure || die "服务未运行"; cmd '{"cmd":"prev"}' >/dev/null; show ;;
  stop)
    cmd '{"cmd":"stop"}' >/dev/null 2>&1
    echo "✓ 已停止"
    ;;
  vol)
    ensure || die "服务未运行"
    cmd "$(jq -nc --argjson v "${2:-1}" '{cmd:"vol",vol:$v}')" >/dev/null
    echo "vol=${2:-1}"
    ;;
  seek)
    ensure || die "服务未运行"
    s=$(state)
    pos=$(echo "$s" | jq -r '.pos'); dur=$(echo "$s" | jq -r '.dur')
    a="${2:-+10}"
    case "$a" in
      *%) target=$(( dur * ${a%\%} / 100 )) ;;
      +*) target=$(( pos + ${a#+} * 1000 )) ;;
      -*) target=$(( pos - ${a#-} * 1000 )) ;;
      *)  target=$(( a * 1000 )) ;;
    esac
    [ "$target" -lt 0 ] 2>/dev/null && target=0
    cmd "$(jq -nc --argjson p "$target" '{cmd:"seek",pos:$p}')" >/dev/null
    show
    ;;
  now)
    state | jq -r '"\(.title)  \(.pos/1000|floor)s/\(.dur/1000|floor)s"'
    ;;
  help|-h|--help) usage ;;
  *) usage; die "未知命令: $1" ;;
esac
