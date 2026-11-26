#!/data/data/com.termux/files/usr/bin/bash
# m — Termux Player 命令行控制器 (v0.2, playlist.json 持久化)
# 播放列表: ~/.config/termux-player/playlist.json
#   {files:[...], index, pos, shuffle, repeat} — 可直接 vim 编辑, 改完 m reload 生效
BASE="http://127.0.0.1:8430"
MUSIC_DIR="${MUSIC_DIR:-$HOME/Music}"
PLIST="$HOME/.config/termux-player/playlist.json"
SVC="com.termux.player/com.termux.player.PlayerService"
EDITOR="${EDITOR:-vi}"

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

running() { curl -sf --max-time 2 "$BASE/state" >/dev/null 2>&1; }

files_find() {
  find "$1" -type f \( -iname '*.mp3' -o -iname '*.flac' -o -iname '*.ogg' -o -iname '*.oga' \
    -o -iname '*.opus' -o -iname '*.m4a' -o -iname '*.aac' -o -iname '*.wav' -o -iname '*.wv' \
    -o -iname '*.ape' -o -iname '*.mpc' -o -iname '*.aiff' -o -iname '*.aif' \) 2>/dev/null | sort -u
}

# 重新扫描 MUSIC_DIR 生成/合并 playlist.json:
#   保留原顺序中仍存在的文件(即 vim 手动排序不丢), 新发现的文件追加到末尾,
#   并尽量保持当前播放位置(按当前文件在新列表中的位置重定位 index)。
gen_playlist() {
  local scan
  scan=$(files_find "$MUSIC_DIR" | jq -Rsc 'split("\n") | map(select(length>0))')
  [ "$scan" = "[]" ] && { echo "✗ $MUSIC_DIR 下没有音频文件" >&2; return 1; }
  mkdir -p "$(dirname "$PLIST")"
  if [ -f "$PLIST" ] && jq -e 'type == "object"' "$PLIST" >/dev/null 2>&1; then
    jq --argjson scan "$scan" '
      . as $doc |
      ($doc.files // []) as $old |
      ($scan) as $new |
      [ $old[] | select(. as $f | ($new | index($f)) != null) ] as $keep |
      [ $new[]  | select(. as $f | ($keep | index($f)) == null) ] as $add |
      {
        files:  ($keep + $add),
        index: ( if (($old | length) > 0) and ($doc.index >= 0) and ($doc.index < ($old | length))
                 then ($keep | index($old[$doc.index]) // 0) else 0 end ),
        pos:    ($doc.pos // 0),
        shuffle: ($doc.shuffle // false),
        repeat: ($doc.repeat // "off")
      }' "$PLIST" > "$PLIST.tmp" && mv -f "$PLIST.tmp" "$PLIST"
  else
    [ -f "$PLIST" ] && cp "$PLIST" "$PLIST.bak" 2>/dev/null
    jq -nc --argjson files "$scan" '{files:$files, index:0, pos:0, shuffle:false, repeat:"off"}' > "$PLIST"
  fi
}

queue_from_stdin() { # $1=index, $2=1则transient(临时不落盘)
  local files idx tr
  files=$(jq -Rsc 'split("\n") | map(select(length>0))')
  idx="${1:-0}"
  tr="${2:-0}"
  jq -nc --argjson files "$files" --argjson idx "$idx" --argjson tr "$tr" '{cmd:"queue",files:$files,index:$idx,transient:($tr==1)}'
}

show() {
  state | jq -r '
    (if .playing then "▶" else "⏸" end) as $ic |
    (if .title == "" then "(空闲)" else .title end) as $t |
    "\($ic) \($t)\(if .artist != "" then " — \(.artist)" else "" end)\(if .art then " 🖼" else "" end)",
    "  [\((.index+1))/\(.queue_n)] \(.pos/1000|floor)s/\(.dur/1000|floor)s  vol:\(.vol)  \(if .shuffle then "随机" else "顺序" end)/循环:\(.repeat)\(if .notif then "" else "  ⚠通知权限未授" end)"
  '
}

usage() {
  cat <<'EOF'
m — Termux Player 控制器 (播放列表: ~/.config/termux-player/playlist.json)
  m                 状态(曲库不存在时自动扫描生成)
  m sync            扫描 MUSIC_DIR, 合并进播放列表(保留手动排序, 新歌追加)
  m edit            vim 编辑播放列表(自动 暂停→编辑→reload)
  m reload          重读被外部编辑过的 playlist.json
  m ls              列出播放列表(▶=当前)
  m pick            fzf 选歌(从选中处播起)
  m play F          临时播放文件/目录(不落盘, 不动播放列表)
  m add F           追加文件到当前队列
  m t | pause | resume | n | p | stop
  m seek +30 | -30 | 90 | 50%
  m vol 0.7
  m sh [on|off]     随机模式开关
  m rp [off|all|one]  循环模式(无参=轮换)
  m now             一行式当前曲目
环境: MUSIC_DIR=~/Music, EDITOR=vi
EOF
}

case "$1" in
  ""|s|status)
    ensure || die "服务无法启动。打开 Termux Player 图标一次, 或: rish -c 'am start-foreground-service -n $SVC'"
    if [ ! -f "$PLIST" ]; then
      gen_playlist >/dev/null 2>&1 && cmd '{"cmd":"reload"}' >/dev/null
    fi
    if [ "$1" = "status" ]; then state | jq .; else show; fi
    ;;
  start)
    ensure || die "服务无法启动"
    [ -f "$PLIST" ] || { gen_playlist >/dev/null && cmd '{"cmd":"reload"}' >/dev/null; }
    show
    ;;
  sync)
    gen_playlist || die "生成失败"
    running && cmd '{"cmd":"reload"}' >/dev/null
    echo "✓ 已同步 $(jq '.files|length' "$PLIST") 首 → $PLIST"
    show 2>/dev/null || true
    ;;
  edit)
    [ -f "$PLIST" ] || gen_playlist || die "生成失败"
    running && cmd '{"cmd":"pause"}' >/dev/null
    "${EDITOR:-vi}" "$PLIST"
    if running; then cmd '{"cmd":"reload"}' >/dev/null; show; fi
    ;;
  reload)
    ensure || die "服务未运行"
    cmd '{"cmd":"reload"}' >/dev/null
    show
    ;;
  ls)
    [ -f "$PLIST" ] || die "播放列表不存在, 先 m sync"
    idx=$(state 2>/dev/null | jq -r '.index // -1' 2>/dev/null)
    if [ -z "$idx" ] || [ "$idx" = "null" ]; then idx=$(jq -r '.index // -1' "$PLIST"); fi
    jq -r --argjson cur "$idx" \
      '.files | to_entries[] | (if .key == $cur then "▶" else "  " end) + " \(.key+1).\(.value)"' "$PLIST"
    ;;
  pick|fzf)
    ensure || die "服务无法启动"
    [ -f "$PLIST" ] || gen_playlist >/dev/null
    files=$(jq -r '.files[]' "$PLIST")
    [ -n "$files" ] || die "播放列表为空"
    sel=$(printf '%s\n' "$files" | fzf --height=80% --reverse --prompt='♪ ' --cycle) || exit 0
    idx=$(printf '%s\n' "$files" | grep -nxF -- "$sel" | cut -d: -f1)
    [ -z "$idx" ] && idx=1
    cmd "$(printf '%s\n' "$files" | queue_from_stdin $((idx-1)))" >/dev/null
    show
    ;;
  all)
    ensure || die "服务无法启动"
    gen_playlist >/dev/null 2>&1
    files=$(jq -r '.files[]' "$PLIST")
    [ -n "$files" ] || die "播放列表为空"
    cmd "$(printf '%s\n' "$files" | queue_from_stdin 0)" >/dev/null
    show
    ;;
  play)
    f="${2:-}"
    [ -n "$f" ] || die "用法: m play <文件|目录>"
    ensure || die "服务无法启动"
    if [ -d "$f" ]; then
      cmd "$(files_find "$f" | queue_from_stdin 0 1)" >/dev/null
    elif [ -f "$f" ]; then
      cmd "$(jq -nc --arg f "$(realpath "$f")" '{cmd:"play",file:$f,transient:true}')" >/dev/null
    else
      die "文件不存在: $f"
    fi
    show
    ;;
  add)
    f="${2:-}"
    [ -f "$f" ] || die "用法: m add <文件>"
    ensure || die "服务未运行"
    cmd "$(jq -nc --arg f "$(realpath "$f")" '{cmd:"enqueue",file:$f}')"
    ;;
  t|toggle) ensure || die "服务未运行"; cmd '{"cmd":"toggle"}' >/dev/null; show ;;
  pause)    ensure || die "服务未运行"; cmd '{"cmd":"pause"}' >/dev/null; show ;;
  resume)   ensure || die "服务未运行"; cmd '{"cmd":"resume"}' >/dev/null; show ;;
  n|next)   ensure || die "服务未运行"; cmd '{"cmd":"next"}' >/dev/null; show ;;
  p|prev)   ensure || die "服务未运行"; cmd '{"cmd":"prev"}' >/dev/null; show ;;
  stop)
    cmd '{"cmd":"stop"}' >/dev/null 2>&1
    echo "✓ 已停止(进度已存入播放列表, 下次 m t 继续)"
    ;;
  sh|shuffle)
    ensure || die "服务未运行"
    case "$2" in
      on)  body='{"cmd":"shuffle","on":true}' ;;
      off) body='{"cmd":"shuffle","on":false}' ;;
      *)   body='{"cmd":"shuffle"}' ;;
    esac
    cmd "$body" | jq -r '"随机: \(if .shuffle then "开" else "关" end)"'
    ;;
  rp|repeat)
    ensure || die "服务未运行"
    if [ -n "$2" ]; then
      case "$2" in off|all|one) body="{\"cmd\":\"repeat\",\"mode\":\"$2\"}" ;; *) die "repeat 可选: off|all|one" ;; esac
    else
      body='{"cmd":"repeat"}'
    fi
    cmd "$body" | jq -r '"循环: \(.repeat)"'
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
