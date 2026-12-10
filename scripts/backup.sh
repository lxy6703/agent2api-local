#!/system/bin/sh
# magpie-android 备份 / 回滚
#
# 用法：
#   sh scripts/backup.sh save [说明]      打一个完整快照
#   sh scripts/backup.sh list             列出所有快照
#   sh scripts/backup.sh restore <编号>   回滚到某个快照（会先自动备份当前状态）
#   sh scripts/backup.sh git              把当前状态提交到本地 git（用于细粒度回滚）
#
# 快照存到 ../backups/magpie-android/，包含：
#   app/src/          全部源码与资源
#   scripts/          构建脚本
#   app/build.gradle  版本号
#   *.md              发布说明
#   release.keystore  签名（不含则无法出可覆盖安装的包）
#   dist/ 里最新的 APK（只留 1 个，省空间）
#
# 为什么用 tar 而不是只靠 git：这个目录不是仓库，而且内核 assets/bin
# 有 99MB、dist 里有整包 APK，git 存起来太慢。tar 一份完整快照最稳。

set -u
WORK="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$WORK/../backups/magpie-android"
KEEP=12          # 最多保留几个快照（超出删最旧的）

mkdir -p "$DEST" 2>/dev/null

stamp() { date '+%Y%m%d-%H%M%S'; }

do_save() {
  NOTE="${1:-}"
  TS="$(stamp)"
  VER="$(grep -m1 'versionName' "$WORK/app/build.gradle" 2>/dev/null | sed -E 's/.*"([^"]*)".*/\1/')"
  NAME="snap-$TS-v${VER:-0}${NOTE:+-$NOTE}.tar.gz"
  OUT="$DEST/$NAME"

  echo "→ 打包 $NAME"
  # 先写清单：回滚之后能知道这一份是什么状态
  MAN="$WORK/.backup-manifest.txt"
  {
    echo "time=$(date '+%Y-%m-%d %H:%M:%S')"
    echo "version=$VER"
    echo "note=$NOTE"
    echo "files:"
    echo "  app/src"
    echo "  scripts"
    echo "  app/build.gradle"
    echo "  release.keystore"
  } > "$MAN" 2>/dev/null || true

  cd "$WORK" || exit 1
  LIST=".backup-manifest.txt app/src scripts app/build.gradle"
  [ -f release.keystore ] && LIST="$LIST release.keystore"
  [ -f scripts/debug.keystore ] && LIST="$LIST scripts/debug.keystore"
  for f in RELEASE-*.md; do [ -f "$f" ] && LIST="$LIST $f"; done

  # 最新的两个 APK 一起存（出问题时能直接拿回可安装的包）
  APKS="$(ls -t dist/*.apk 2>/dev/null | head -2)"

  tar -czf "$OUT" $LIST $APKS 2>/dev/null
  RC=$?
  rm -f "$MAN"
  if [ $RC -ne 0 ] || [ ! -s "$OUT" ]; then
    echo "✗ 打包失败（rc=$RC）" >&2
    rm -f "$OUT"
    return 1
  fi
  echo "  完成：$OUT"
  echo "  大小：$(du -h "$OUT" 2>/dev/null | cut -f1)"

  # 轮转：只留最近 $KEEP 个
  N="$(ls -1 "$DEST"/snap-*.tar.gz 2>/dev/null | wc -l)"
  if [ "$N" -gt "$KEEP" ]; then
    ls -1t "$DEST"/snap-*.tar.gz 2>/dev/null | tail -n +$((KEEP + 1)) | while read -r old; do
      echo "  删除旧快照：$(basename "$old")"
      rm -f "$old"
    done
  fi
  echo "$OUT"
}

do_list() {
  echo "快照目录：$DEST"
  if [ ! -d "$DEST" ] || [ -z "$(ls -1 "$DEST"/snap-*.tar.gz 2>/dev/null)" ]; then
    echo "  （还没有任何快照）"
    return 0
  fi
  i=0
  ls -1t "$DEST"/snap-*.tar.gz 2>/dev/null | while read -r f; do
    i=$((i + 1))
    printf '  [%d] %-46s %s\n' "$i" "$(basename "$f")" "$(du -h "$f" 2>/dev/null | cut -f1)"
  done
}

do_restore() {
  IDX="${1:-}"
  if [ -z "$IDX" ]; then
    echo "用法：sh scripts/backup.sh restore <编号>" >&2
    do_list
    return 1
  fi
  TARGET="$(ls -1t "$DEST"/snap-*.tar.gz 2>/dev/null | sed -n "${IDX}p")"
  if [ -z "$TARGET" ] || [ ! -f "$TARGET" ]; then
    echo "✗ 找不到编号 $IDX 的快照" >&2
    do_list
    return 1
  fi
  echo "→ 先备份当前状态（回滚也能反悔）"
  do_save "before-restore" >/dev/null
  echo "→ 回滚到 $(basename "$TARGET")"
  cd "$WORK" || exit 1
  tar -xzf "$TARGET" -C "$WORK" 2>/dev/null
  if [ $? -ne 0 ]; then
    echo "✗ 解包失败" >&2
    return 1
  fi
  echo "✓ 已回滚。重新出包："
  echo "    ANDROID_SDK=/root/android-sdk ANDROID_JAR=/root/android-sdk/platforms/android-30/android.jar \\"
  echo "    SKIP_KERNEL=1 sh scripts/build-apk-local.sh"
}

case "${1:-}" in
  save)    shift; do_save "${1:-}" ;;
  list)    do_list ;;
  restore) shift; do_restore "${1:-}" ;;
  *)       echo "用法：sh scripts/backup.sh {save [说明]|list|restore <编号>}" ;;
esac
