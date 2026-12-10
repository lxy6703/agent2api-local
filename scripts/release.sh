#!/bin/sh
# 一键发版：构建 → 验签 → 同步源码到开源 repo → commit/tag/push → 建 GitHub Release 传 APK。
#
# 用法：
#   scripts/release.sh <version_name> <version_code>
#   例：scripts/release.sh 1.0.27 27
#
# 依赖（都在容器里，一般不用动）：
#   ANDROID_JAR=/tmp/plat30/android-11/android.jar
#   ANDROID_SDK=/opt/android-sdk
#   开源 repo 默认在 ../magpie-android-repo（可用 REPO_DIR 覆盖）
#
# 说明：
#   - 不导出到手机 /sdcard/Download：容器里没有 /sdcard，那步由 App 内的 Root 工具做。
#   - GitHub 凭据走 ~/.aimini/git-credential-aimini（git credential fill 动态取，不落盘到脚本）。
#   - keystore / 内核二进制 / aapt2 不会进 repo（.gitignore 已排除）。
set -euo pipefail

VERSION_NAME="${1:-}"
VERSION_CODE="${2:-}"

if [ -z "$VERSION_NAME" ] || [ -z "$VERSION_CODE" ]; then
    echo "用法：$0 <version_name> <version_code>" >&2
    exit 2
fi

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

export ANDROID_JAR="${ANDROID_JAR:-$HOME/.aimini/android-sdk/android-11/android.jar}"
export ANDROID_SDK="${ANDROID_SDK:-/opt/android-sdk}"

REPO_DIR="${REPO_DIR:-$ROOT/../magpie-android-repo}"
APK="$ROOT/dist/magpie-android-$VERSION_NAME.apk"
TAG="v$VERSION_NAME"

# 用哪个 build-tools 里的 apksigner/d8（挑第一个带 lib/apksigner.jar 的）
bt_dir() {
    for d in "$ANDROID_SDK"/build-tools/* "$ANDROID_SDK"/android-*; do
        [ -d "$d" ] || continue
        [ -f "$d/lib/apksigner.jar" ] && echo "$d" && return 0
    done
    return 1
}
BT="$(bt_dir || true)"

echo "==> 构建 $VERSION_NAME (code $VERSION_CODE)"
# 发布务必显式注入真实发布 keystore 与口令；未设时会回退调试默认值（build 脚本会再警告）。
if [ -z "${KS_PASS:-}" ] || [ -z "${KEYSTORE:-}" ]; then
    echo "警告：未设置 KS_PASS/KEYSTORE，将回退到调试签名（不可用于正式发布）。" >&2
    echo "      正式发布请：KEYSTORE=/path/release.jks KS_PASS=*** KEY_ALIAS=*** scripts/release.sh ..." >&2
fi
VERSION_NAME="$VERSION_NAME" VERSION_CODE="$VERSION_CODE" sh scripts/build-apk-local.sh

echo "==> 验签"
if [ -n "$BT" ]; then
    java -jar "$BT/lib/apksigner.jar" verify "$APK"
else
    echo "警告：没找到 apksigner，跳过验签" >&2
fi

echo "==> SHA-256"
sha256sum "$APK"

echo "==> 同步源码到 $REPO_DIR"
[ -d "$REPO_DIR/.git" ] || { echo "找不到开源 repo：$REPO_DIR" >&2; exit 1; }
rm -rf "$REPO_DIR/app/src/main"
cp -r app/src/main "$REPO_DIR/app/src/main"
rm -rf "$REPO_DIR/app/src/main/assets/bin"
cp -f scripts/build-apk-local.sh scripts/build-magpie.sh scripts/sync-binary.sh \
    "$REPO_DIR/scripts/" 2>/dev/null || true

# README / 开发文档也一起同步，别让发布页说反了
if [ -f README.github.md ]; then cp -f README.github.md "$REPO_DIR/README.md"; fi
if [ -f README.md ]; then cp -f README.md "$REPO_DIR/README.dev.md"; fi

cd "$REPO_DIR"

echo "==> commit + tag + push"
git add -A
if ! git diff --cached --quiet; then
    git commit -q -m "发布 $VERSION_NAME"
fi
if git rev-parse "$TAG" >/dev/null 2>&1; then
    echo "tag $TAG 已存在；如要重发请先 git tag -d $TAG && git push origin :refs/tags/$TAG" >&2
    exit 1
fi
git tag "$TAG"
git push -q origin main
git push -q origin "$TAG"

echo "==> 取 GitHub 凭据"
TOKEN="$(printf "protocol=https\nhost=github.com\n\n" | git credential fill | sed -n 's/^password=//p')"
if [ -z "$TOKEN" ]; then
    echo "拿不到 GitHub 凭据（credential helper 没返回 token）" >&2
    exit 1
fi
OWNER="$(git remote get-url origin | sed -E 's#.*github.com[/:]([^/]+)/.*#\1#')"
REPO="$(git remote get-url origin | sed -E 's#.*github.com[/:][^/]+/([^/]+?)(\.git)?$#\1#')"
[ -n "$OWNER" ] && [ -n "$REPO" ] || { echo "解析 owner/repo 失败" >&2; exit 1; }

# Release 正文从外部文件读，不再写死在脚本里。
# 优先用 RELEASE-<版本>.md（本版专属），其次 RELEASE.md（累计版），都没有就用兜底一句。
BODY_FILE=""
for f in "$ROOT/RELEASE-$VERSION_NAME.md" "$ROOT/RELEASE.md"; do
    if [ -f "$f" ]; then BODY_FILE="$f"; break; fi
done
if [ -n "$BODY_FILE" ]; then
    BODY="$(cat "$BODY_FILE")"
    echo "==> Release 正文：$BODY_FILE（$(wc -c < "$BODY_FILE") 字节）"
else
    BODY="Magpie 的 Android 壳（非官方移植）。

本版：$VERSION_NAME

下载本 Release 的 APK 直接安装。升级须用同一签名的 APK 覆盖安装；不要先卸载，否则本地配置、账号和数据会被清除。"
    echo "警告：没找到 RELEASE-<版本>.md 或 RELEASE.md，用兜底正文" >&2
fi

echo "==> 创建 Release"
# JSON 必须先落文件再用 @ 传给 curl。
# 直接 -d "$JSON" 会让 shell/echo 层吃掉反斜杠转义，GitHub 回 400 Problems parsing JSON。
REL_JSON_FILE="$(mktemp)"
trap 'rm -f "$REL_JSON_FILE" "$REL_JSON_FILE.out"' EXIT
python3 - "$REL_JSON_FILE" "$TAG" "$VERSION_NAME" "$BODY" <<'PY'
import json, sys
path, tag, ver, body = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
with open(path, 'w', encoding='utf-8') as f:
    json.dump({"tag_name": tag, "name": "Magpie for Android " + ver,
               "body": body, "draft": False, "prerelease": False},
              f, ensure_ascii=False)
PY

# 用 Python 直接发请求并解析，不再依赖 curl -w 重定向出的 .code 文件
# （那个临时文件在 curl 失败时会缺失，导致解析脚本 Traceback）。
RELEASE_ID="$(python3 - "$REL_JSON_FILE" "$TOKEN" "$OWNER" "$REPO" <<'PY'
import json, sys, urllib.request, urllib.error
path, token, owner, repo = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
payload = open(path, 'rb').read()
req = urllib.request.Request(
    f"https://api.github.com/repos/{owner}/{repo}/releases",
    data=payload, method="POST",
    headers={"Authorization": "token " + token,
             "Accept": "application/vnd.github+json",
             "Content-Type": "application/json"})
try:
    d = json.load(urllib.request.urlopen(req))
except urllib.error.HTTPError as e:
    sys.stderr.write("创建 Release HTTP %s: %s\n" % (e.code, e.read().decode()[:300]))
    print("")
    sys.exit(0)
print(d.get("id", ""))
PY
)"

[ -n "$RELEASE_ID" ] || { echo "创建 Release 失败" >&2; exit 1; }
echo "    release id = $RELEASE_ID"

echo "==> 上传 APK（约 75MB，耐心等）"
ASSET_NAME="$(basename "$APK")"
python3 - "$TOKEN" "$OWNER" "$REPO" "$RELEASE_ID" "$APK" "$ASSET_NAME" <<'PY'
import json, sys, http.client

_, token, owner, repo, rid, apk, name = sys.argv
data = open(apk, 'rb').read()
conn = http.client.HTTPSConnection("uploads.github.com", timeout=1800)
conn.request(
    "POST",
    f"/repos/{owner}/{repo}/releases/{rid}/assets?name={name}",
    body=data,
    headers={"Authorization": "token " + token,
             "Content-Type": "application/vnd.android.package-archive",
             "Content-Length": str(len(data))})
resp = conn.getresponse()
out = resp.read().decode()
d = json.loads(out) if out.strip().startswith('{') else {}
print("    HTTP %s" % resp.status)
print("    asset: %s %s bytes" % (d.get("name"), d.get("size", "")))
if d.get("message"):
    print("    error: %s" % d.get("message"))
PY

echo
echo "完成："
echo "  源码:   https://github.com/$OWNER/$REPO"
echo "  Release: https://github.com/$OWNER/$REPO/releases/tag/$TAG"
echo "  APK:    $APK"
echo "  SHA-256: $(sha256sum "$APK" | cut -d' ' -f1)"
echo
echo "下一步：在 App 内用 Root 工具把 APK 导出到 /sdcard/Download（容器里没有 /sdcard）。"
