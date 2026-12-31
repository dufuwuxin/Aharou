#!/bin/sh
# Aharou 容器环境公共库：包管理器探测、包名映射、版本探测、镜像换源、场景定义与安装。
#
# 由容器环境脚本 provision.sh source——它的两个入口（首次进入终端的初始化菜单、`aicode` 命令
# 打开的环境安装菜单）共用本库。逻辑集中在此，改一处两个入口同时生效。若改动了包清单/安装逻辑
# 且需存量设备重跑初始化，另需同步 LinuxContainerEngine.PROVISION_VERSION。

# 公共库目录：用于定位 android-sdk.sh 与 scenarios/。由 provision.sh 在 source 前设置 SELF_DIR 后传入；
# 单独 source 时回退到 ~/.aicode/lib。
: "${AICODE_LIB_DIR:=${HOME:-/root}/.aicode/lib}"

# 多镜像候选（按优先级排序，换源时自动探测跳过不可用；阿里云对服务器访问全量 403 放最后，探测会跳过）
MIRRORS="mirrors.huaweicloud.com mirrors.tuna.tsinghua.edu.cn mirrors.ustc.edu.cn mirrors.cloud.tencent.com mirrors.aliyun.com"
# Void 仓库只有部分站点提供（其余候选对 /voidlinux 返回 404 或极慢），单独列候选。
VOID_MIRRORS="mirrors.tuna.tsinghua.edu.cn mirrors.bfsu.edu.cn mirror.nju.edu.cn"
RELEASE_HOSTS="github.com v6.gh-proxy.org release-assets.githubusercontent.com"
url_allowed() {
    case "$1" in
        http://*) url_authority=${1#http://} ;;
        https://*) url_authority=${1#https://} ;;
        *) return 1 ;;
    esac
    url_authority=${url_authority%%[/?#]*}
    case "$url_authority" in
        ""|*[!a-zA-Z0-9.-]*) return 1 ;;
    esac
    for allowed_host in $MIRRORS $VOID_MIRRORS $RELEASE_HOSTS; do
        [ "$url_authority" = "$allowed_host" ] && return 0
    done
    return 1
}

download_https() (
    download_url=$1
    download_target=$2
    download_headers=$(mktemp "${TMPDIR:-/tmp}/aharou-lsp-headers.XXXXXX") || return 1
    trap 'rm -f -- "$download_headers"' 0
    download_redirects=0
    while :; do
        case "$download_url" in *[[:space:]]*|*\\*) return 1 ;; esac
        case "$download_url" in https://*) ;; *) return 1 ;; esac
        url_allowed "$download_url" || return 1
        # Ignore curlrc so it cannot enable automatic redirects past the allowlist.
        download_status=$(curl -q --proto '=https' -sS --max-redirs 0 \
            -D "$download_headers" -o "$download_target" -w '%{http_code}' \
            -- "$download_url" 2>/dev/null) || return 1
        case "$download_status" in
            200) return 0 ;;
            301|302|303|307|308) [ "$download_redirects" -lt 5 ] || return 1 ;;
            *) return 1 ;;
        esac
        download_location=
        while IFS= read -r download_header || [ -n "$download_header" ]; do
            download_header=${download_header%"$(printf '\r')"}
            case "$download_header" in
                HTTP/*) download_location= ;;
                [Ll][Oo][Cc][Aa][Tt][Ii][Oo][Nn]:*)
                    download_location=${download_header#*:}
                    download_location=${download_location#"${download_location%%[![:space:]]*}"}
                    download_location=${download_location%"${download_location##*[![:space:]]}"}
                    ;;
            esac
        done < "$download_headers"
        case "$download_location" in
            https://*) download_url=$download_location ;;
            //*) return 1 ;;
            /*)
                download_authority=${download_url#https://}
                download_url="https://${download_authority%%[/?#]*}${download_location}"
                ;;
            *) return 1 ;;
        esac
        download_redirects=$((download_redirects + 1))
    done
)

safe_path_under() {
    safe_base=$1
    safe_target=$2
    case "$safe_base" in /*) ;; *) return 1 ;; esac
    [ "$safe_target" != "$safe_base/" ] || return 1
    case "$safe_target" in "$safe_base"/*) ;; *) return 1 ;; esac
    [ "$safe_base" != "/" ] || return 1
    case "$safe_base" in *//*|*/./*|*/../*|*/.|*/..) return 1 ;; esac
    case "$safe_target" in *//*|*/./*|*/../*|*/.|*/..) return 1 ;; esac
    safe_ancestor=$safe_base
    while [ "$safe_ancestor" != "/" ]; do
        [ ! -L "$safe_ancestor" ] || return 1
        safe_ancestor=${safe_ancestor%/*}
        [ -n "$safe_ancestor" ] || safe_ancestor=/
    done
    safe_parent=${safe_target%/*}
    while [ "$safe_parent" != "$safe_base" ]; do
        [ ! -L "$safe_parent" ] || return 1
        safe_parent=${safe_parent%/*}
    done
}

safe_rm_tree_under() {
    safe_path_under "$1" "$2" || return 1
    rm -rf -- "$2"
}
mirror_candidates() {
    if [ "$PMGR" = xbps ]; then echo "$VOID_MIRRORS"; else echo "$MIRRORS"; fi
}
MIRROR=""
# 基础工具（不参与自定义勾选，始终安装）：git/ripgrep 是 AI 工作流与版本管理基础，bash/curl 是通用依赖；
# wget/jq/rsync/net-tools/netcat-openbsd/less/file 是排查与脚本里最常现装的几个，捎进基础包省得每次干活再装。
# 注意：这里只能放各发行版**同名**的包。dig 的包名三家不同（apk=bind-tools / apt=dnsutils / dnf|yum=bind-utils），
# 所以由 base_pkgs() 按包管理器补——写错会让整条 install 失败（2026-09-27 真实踩过：apt 容器里装 bind-tools 直接报错）。
BASE_PKGS="bash curl wget jq rsync git ripgrep net-tools netcat-openbsd less file"

# ── 基础工具检测表：包名:可执行名（有的包名与命令名不同，如 net-tools→netstat、ripgrep→rg）。
# 用于每次进终端时检测哪些基础工具缺失、缺了才补装。──
BASE_TOOL_BINS="bash:bash curl:curl wget:wget jq:jq rsync:rsync git:git ripgrep:rg less:less file:file net-tools:netstat netcat-openbsd:nc"

# 按当前包管理器返回完整基础包清单（含发行版专有包名的那些）。
base_pkgs() {
    case "$PMGR" in
        xbps)    echo "bash curl wget jq rsync git ripgrep net-tools netcat less file bind-utils" ;;
        apt)     echo "$BASE_PKGS dnsutils" ;;
        dnf|yum) echo "$BASE_PKGS bind-utils" ;;
        # Arch/Manjaro：netcat 包叫 openbsd-netcat（无 netcat-openbsd），dig 所在的包叫 bind（无 bind-tools）
        pacman)  echo "bash curl wget jq rsync git ripgrep net-tools openbsd-netcat less file bind" ;;
        *)       echo "$BASE_PKGS bind-tools" ;;
    esac
}

# 基础工具包名按发行版修正：检测缺失后按货名补装时用。
tool_pkg() {
    case "$PMGR:$1" in
        xbps:netcat-openbsd) echo netcat ;;
        pacman:netcat-openbsd) echo openbsd-netcat ;;
        *) echo "$1" ;;
    esac
}

# ── 诊断日志：写入宿主可见的 $HOME/.aicode/provision.log（容器内 /root/.aicode 绑定到 App 私有目录）。
# 终端 PTY 起不来或卡住时，App 侧「容器诊断」会把本文件尾部一并打进日志，用于判断脚本执行到了哪一步、
# 菜单有没有弹出来。超过 256KB 只保留尾部 64KB，避免每次进终端追加一行而无限增长。全部静默失败，不阻塞初始化。
LOG_FILE="$HOME/.aicode/provision.log"
plog() {
    [ -n "$HOME" ] || return 0
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null)" "$*" >> "$LOG_FILE" 2>/dev/null || return 0
    sz=$(wc -c < "$LOG_FILE" 2>/dev/null || echo 0)
    if [ "$sz" -gt 262144 ] 2>/dev/null; then
        tail -c 65536 "$LOG_FILE" > "$LOG_FILE.tmp" 2>/dev/null && mv "$LOG_FILE.tmp" "$LOG_FILE" 2>/dev/null
    fi
    return 0
}

# ── 终端菜单配色 ──
C_BOLD=$(printf '\033[1m')
C_CYAN=$(printf '\033[36m')
C_YELLOW=$(printf '\033[33m')
C_GREEN=$(printf '\033[32m')
C_RED=$(printf '\033[31m')
C_DIM=$(printf '\033[2m')
C_RESET=$(printf '\033[0m')

# ── 包管理器探测：菜单前执行一次，供安装/清单共用 ──
detect_pmgr() {
    if command -v xbps-install >/dev/null 2>&1; then
        PMGR=xbps
    elif command -v apk >/dev/null 2>&1; then
        PMGR=apk
    elif command -v apt-get >/dev/null 2>&1; then
        PMGR=apt
    elif command -v dnf >/dev/null 2>&1; then
        PMGR=dnf
    elif command -v yum >/dev/null 2>&1; then
        PMGR=yum
    elif command -v pacman >/dev/null 2>&1; then
        PMGR=pacman
    else
        PMGR=
    fi
}

# ── Void 滚动发行：本地 xbps 比仓库旧时装任何包都会被拒（退出码 16）。按官方手册先单独更新 xbps，
#    再升级已装包，最后装包；同一进程只做一次。退出码 17 表示目标已是最新/已安装。──
XBPS_UPGRADED=
xbps_upgrade_once() {
    [ -n "$XBPS_UPGRADED" ] && return 0
    xbps-install -Suy xbps; xbps_rc=$?
    [ "$xbps_rc" = 0 ] || [ "$xbps_rc" = 17 ] || return "$xbps_rc"
    xbps-install -uy; xbps_rc=$?
    [ "$xbps_rc" = 0 ] || [ "$xbps_rc" = 17 ] || return "$xbps_rc"
    XBPS_UPGRADED=1
}

xbps_add() {
    xbps_upgrade_once || return $?
    xbps-install -y "$@"; xbps_rc=$?
    [ "$xbps_rc" = 17 ] || return "$xbps_rc"
    for p in "$@"; do xbps-query "$p" >/dev/null 2>&1 || return 17; done
}

# ── 按包管理器安装一批包 ──
pkg_add() {
    case "$PMGR" in
        xbps) xbps_add "$@" ;;
        apk)
            apk_update
            timeout "$APK_TIMEOUT" apk add --no-cache "$@"
            ;;
        apt)
            export DEBIAN_FRONTEND=noninteractive
            # 手机网络 IPv6 半残（能配 v6 路由但出不去）是 apt 卡慢/探测假死的头号元凶，强制走 IPv4；
            # Languages=en 跳过 Translation 翻译文件下载（每次 apt update 省约 24MB）。
            # 只在文件不存在时写，用户自己改过的配置不被覆盖。
            local apt_conf=/etc/apt/apt.conf.d/99-aharou-network
            if [ ! -f "$apt_conf" ]; then
                {
                    echo 'Acquire::ForceIPv4 "true";'
                    echo 'Acquire::Languages "en";'
                    echo 'Acquire::Retries "3";'
                    echo 'Acquire::http::Timeout "60";'
                    echo 'Acquire::https::Timeout "60";'
                } > "$apt_conf" 2>/dev/null || true
            fi
            apt-get update -y
            apt-get install -y "$@"
            ;;
        dnf) dnf install -y "$@" ;;
        yum) yum install -y "$@" ;;
        pacman) pacman -Sy --noconfirm --needed "$@" ;;
        *)
            echo "未支持的包管理器（xbps/apk/apt-get/dnf/yum/pacman）" >&2
            return 1
            ;;
    esac
}

# ── apt 下探测可用的 openjdk 包名（trixie 只有 21/25 无 17，bookworm 默认 17；LTS 21 优先）──
apt_java_headless() {
    for p in openjdk-21-jdk-headless openjdk-17-jdk-headless; do
        if apt-cache policy "$p" 2>/dev/null | grep -q '^  Candidate: [0-9]'; then
            echo "$p"
            return 0
        fi
    done
    echo "openjdk-17-jdk-headless"
}

# ── 运行时 → 当前包管理器下的包名映射（自定义安装清单与安装共用）──
runtime_pkgs() {
    case "$PMGR:$1" in
        xbps:node)   echo "nodejs" ;;
        xbps:python) echo "python3 python3-pip python3-devel base-devel pkg-config" ;;
        xbps:java)   echo "openjdk17" ;;
        xbps:go)     echo "go" ;;
        xbps:rust)   echo "rust cargo base-devel pkg-config" ;;
        xbps:php)    echo "php" ;;
        apk:node)    echo "nodejs npm" ;;
        apk:python)  echo "python3 py3-pip" ;;
        apk:java)    echo "openjdk17-jdk" ;;
        apk:go)      echo "go" ;;
        apt:node)    echo "nodejs npm" ;;
        apt:python)  echo "python3 python3-pip python3-venv" ;;
        apt:java)    echo "$(apt_java_headless)" ;;
        apt:go)      echo "golang-go" ;;
        dnf:node|yum:node)     echo "nodejs npm" ;;
        dnf:python|yum:python) echo "python3 python3-pip" ;;
        dnf:java|yum:java)     echo "java-17-openjdk-headless" ;;
        dnf:go|yum:go)         echo "golang" ;;
        pacman:node)   echo "nodejs npm" ;;
        pacman:python) echo "python python-pip" ;;
        pacman:java)   echo "jdk17-openjdk" ;;
        pacman:go)     echo "go" ;;
        apk:rust)      echo "rust cargo" ;;
        apk:php)       echo "php83 composer" ;;
        apt:rust)      echo "rustc cargo" ;;
        apt:php)       echo "php-cli composer" ;;
        dnf:rust|yum:rust) echo "rust cargo" ;;
        dnf:php)           echo "php-cli composer" ;;
        yum:php)           echo "php-cli" ;;
        pacman:rust)   echo "rust" ;;
        pacman:php)    echo "php composer" ;;
    esac
}

# ── 列出某包在仓库中的可用版本（每行一个，最新在前；保留完整版本串供安装固定；失败返回空）──
pkg_versions() {
    pkg="$1"
    case "$PMGR" in
        # apk search -v 输出为「包名-版本 - 描述…」且 -e 会命中 provides 相似包（如 nodejs-current），
        # 用「包名-数字」过滤只取真实包行，再取第一列版本；多源/多仓库行按版本序（最新在前）去重
        apk) apk search -e -v "$pkg" 2>/dev/null | grep -E "^$pkg-[0-9]" | sed -n "s/^$pkg-//p" | awk '{print $1}' | sort -Vu -r ;;
        # madison 无表头，首行即数据；多个源/仓库会有多行，按版本序（最新在前）去重
        apt) apt-cache madison "$pkg" 2>/dev/null | awk -F'|' '{gsub(/^ +| +$/, "", $2); print $2}' | sort -Vu -r ;;
        dnf) dnf list available --showduplicates "$pkg" 2>/dev/null | awk 'NR>2 {print $2}' | sort -Vu -r ;;
        yum) yum list available "$pkg" 2>/dev/null | awk 'NR>2 {print $2}' | sort -Vu -r ;;
        pacman) pacman -Si "$pkg" 2>/dev/null | sed -n 's/^Version *: //p' ;;
        xbps) xbps-query -R -p pkgver "$pkg" 2>/dev/null | sed "s/^$pkg-//" ;;
    esac
}

# ── 候选主版本包探测：java/php 不锁死单一版本，列出仓库真实可用的主版本包（最新在前）；其余运行时单包 ──
runtime_candidates() {
    case "$PMGR:$1" in
        # apk search 输出「包名-版本」，不能直接用；改为已知候选列表 + 精确存在性验证，输出纯包名
        xbps:java)
            for p in openjdk21 openjdk17; do
                [ -n "$(pkg_versions "$p" | head -1)" ] && echo "$p"
            done
            ;;
        xbps:rust) echo rust ;;
        apk:java)
            for p in openjdk25-jdk openjdk21-jdk openjdk17-jdk openjdk11-jdk openjdk8-jdk; do
                [ -n "$(pkg_versions "$p" | head -1)" ] && echo "$p"
            done
            ;;
        apt:java)  apt-cache search '^openjdk-[0-9]*-jdk-headless$' 2>/dev/null | awk '{print $1}' | sort -V -r ;;
        dnf:java|yum:java)
            for p in java-25-openjdk-headless java-21-openjdk-headless java-17-openjdk-headless; do
                [ -n "$(pkg_versions "$p" | head -1)" ] && echo "$p"
            done
            ;;
        pacman:java)
            for p in jdk21-openjdk jdk17-openjdk jdk-openjdk; do
                [ -n "$(pkg_versions "$p" | head -1)" ] && echo "$p"
            done
            ;;
        apk:php)
            for p in php85 php84 php83 php82; do
                [ -n "$(pkg_versions "$p" | head -1)" ] && echo "$p"
            done
            ;;
        apt:php)
            for p in php8.5-cli php8.4-cli php8.3-cli php8.2-cli; do
                [ -n "$(pkg_versions "$p" | head -1)" ] && echo "$p"
            done
            ;;
        *)
            echo "$(runtime_pkgs "$1" | awk '{print $1}')"
            ;;
    esac
}

# ── 运行时主包版本号（显示用，取默认候选，去掉 apk 的 -rN 后缀）──
runtime_ver() {
    pkg_versions "$(runtime_candidates "$1" | head -1)" | head -1 | sed 's/-r[0-9]*$//'
}

# ── apk 数据库锁：安装中被中断会留下陈旧锁，之后每个 apk 操作都报 ──
# "Unable to lock database: temporary error (try again later)"。以前这会误报成网络问题。
# 清锁前必须确认没有 apk 在跑（否则会拆掉真正在用的锁，把数据库搞坏）。
apk_process_running() {
    _self_root=$(readlink /proc/$$/root 2>/dev/null)
    for p in /proc/[0-9]*; do
        [ -r "$p/comm" ] || continue
        [ "$(cat "$p/comm" 2>/dev/null)" = "apk" ] && {
            # PRoot 把宿主的 /proc 绑进了容器，宿主上其它 Aharou 实例（另一个包、另一个 rootfs）
            # 里的 apk 也会出现在这里。把它们当成「自己正在装」会导致永远不敢清锁、
            # 每次重试都报 Unable to lock database。只认和自己同一个 rootfs 的 apk；
            # 读不到 root 链接时退回旧行为（宁可不清锁，也不拆真在用的）。
            if [ -n "$_self_root" ]; then
                [ "$(readlink "$p/root" 2>/dev/null)" = "$_self_root" ] && return 0
            else
                return 0
            fi
        }
    done
    return 1
}

apk_clear_stale_lock() {
    [ -e /lib/apk/db/lock ] || return 1
    apk_process_running && return 1
    rm -f /lib/apk/db/lock
    echo "  ${C_YELLOW}检测到陈旧的 apk 锁（上次安装被中断留下），已清理。${C_RESET}"
    return 0
}

# apk 操作的超时：只防「PRoot 卡住永不返回」（无 socket、状态 S），不能当下载限时用——
# 国内走官方源的包本来就慢，限得太紧会在下载到一半时把安装砍掉（表现为 Terminated +
# 下次重装又从头来），反而永远装不完。
APK_TIMEOUT="${APK_TIMEOUT:-900}"

# apk update 的封装：先清陈旧锁（无锁或有活进程时不动），失败后再试一次清锁重试。
apk_update() {
    apk_clear_stale_lock
    if timeout "$APK_TIMEOUT" apk update; then
        return 0
    fi
    if apk_clear_stale_lock; then
        timeout "$APK_TIMEOUT" apk update
        return $?
    fi
    return 1
}

# ── 更新软件包索引（版本探测与安装的前置步骤）──
pkg_update() {
    case "$PMGR" in
        xbps) xbps-install -Sy ;;
        apk) apk_update ;;
        apt) apt-get update -y ;;
        dnf) dnf makecache -y ;;
        yum) yum makecache -y ;;
        pacman) pacman -Sy --noconfirm ;;
    esac
}

# ── 候选主版本选择：列出可用主版本包（纯包名），单选一个序号（回车/非法输入回退第 1 个）；结果写 $PICKED_PKG ──
pick_candidate() {
    PICKED_PKG=""
    cands=$(runtime_candidates "$1")
    [ -z "$cands" ] && return 1
    n=1
    for c in $cands; do
        echo "    $n) $c"
        n=$((n + 1))
    done
    printf "选择主版本（序号）: "
    read ans
    case "$ans" in
        ""|*[!0-9]*) PICKED_PKG=$(echo "$cands" | head -1) ;;
        *) PICKED_PKG=$(echo "$cands" | sed -n "${ans}p" | head -1) ;;
    esac
    [ -z "$PICKED_PKG" ] && PICKED_PKG=$(echo "$cands" | head -1)
}

# ── 运行时主包名（自定义安装优先用所选候选包，未选回退默认候选）──
pkg_for() {
    case "$1" in
        node)   [ -n "$node_pkg" ] && echo "$node_pkg" || runtime_candidates node | head -1 ;;
        python) [ -n "$python_pkg" ] && echo "$python_pkg" || runtime_candidates python | head -1 ;;
        java)   [ -n "$java_pkg" ] && echo "$java_pkg" || runtime_candidates java | head -1 ;;
        go)     [ -n "$go_pkg" ] && echo "$go_pkg" || runtime_candidates go | head -1 ;;
        rust)   [ -n "$rust_pkg" ] && echo "$rust_pkg" || runtime_candidates rust | head -1 ;;
        php)    [ -n "$php_pkg" ] && echo "$php_pkg" || runtime_candidates php | head -1 ;;
    esac
}

# ── 运行时已选主包版本号（显示用）──
ver_for() {
    pkg_versions "$(pkg_for "$1")" | head -1 | sed 's/-r[0-9]*$//'
}

# ── 运行时安装包列表（所选候选主包 + 附属包）──
runtime_install() {
    rest=$(runtime_pkgs "$1" | awk '{$1=""; sub(/^ /, ""); print}')
    if [ -n "$rest" ]; then
        echo "$(pkg_for "$1") $rest"
    else
        pkg_for "$1"
    fi
}

# ── 检测并补齐缺失的基础工具：缺哪个装哪个，全部在位时零动作（不联网、不升级已有版本）──
ensure_base_tools() {
    [ -z "$PMGR" ] && return 1
    ebt_missing=""
    for ebt_entry in $BASE_TOOL_BINS; do
        ebt_bin="${ebt_entry##*:}"
        command -v "$ebt_bin" >/dev/null 2>&1 || ebt_missing="$ebt_missing $(tool_pkg "${ebt_entry%%:*}")"
    done
    [ -z "$ebt_missing" ] && return 0
    echo "  · 检测到缺失的基础工具，正在补齐：$ebt_missing"
    pkg_update >/dev/null 2>&1
    pkg_add $ebt_missing
}

# ── 确保某个运行时在位：已有就跳过，缺了才装（静默补装，基础依赖兜底用）──
# 用法：ensure_runtime <运行时名> <可执行文件名>；返回 0=已在位或补装成功，1=补装失败。
ensure_runtime() {
    er_runtime="$1"
    er_bin="$2"
    command -v "$er_bin" >/dev/null 2>&1 && return 0
    [ -z "$PMGR" ] && return 1
    echo "  · 未检测到 $er_bin，正在补装（$(runtime_install "$er_runtime")）..."
    pkg_add "$(runtime_install "$er_runtime")" >/dev/null 2>&1
}

# ── 安装清单一行：名称 → 包列表（v版本，探测得到时；显示去掉 apk 的 -rN 后缀）──
plan_line() {
    line="    · $1 → $2"
    if [ -n "$3" ]; then
        disp=$(echo "$3" | sed 's/-r[0-9]*$//')
        line="$line（v$disp）"
    fi
    echo "$line"
}

# ── y/N 询问：$1 提示语，$2 默认值（y/n），$3 版本号（可选）；回答 y 返回 0，n 返回 1 ──
ask_yn() {
    def="$2"
    while :; do
        if [ "$def" = "y" ]; then
            printf "%s（默认安装）[Y/n]: " "$1"
        else
            printf "%s（默认跳过）[y/N]: " "$1"
        fi
        read ans
        [ -z "$ans" ] && ans="$def"
        case "$ans" in
            y|Y) return 0 ;;
            n|N) return 1 ;;
            *) echo "  请输入 y 或 n" ;;
        esac
    done
}

# ── 列出安装清单并确认：$1 为空格分隔的运行时列表（可为空）；输入 y 返回 0，其余返回 1 ──
show_plan() {
    echo ""
    echo "══════════════ 安装清单 ══════════════"
    echo "  基础工具: $(base_pkgs)"
    runtimes="$1"
    if [ -n "$runtimes" ]; then
        echo "  运行时:"
        for r in $runtimes; do
            case "$r" in
                node)   plan_line "Node.js" "$(runtime_install node)" "$(ver_for node)" ;;
                python) plan_line "Python 3" "$(runtime_install python)" "$(ver_for python)" ;;
                java)   plan_line "Java" "$(runtime_install java)" "$(ver_for java)" ;;
                go)     plan_line "Go" "$(runtime_install go)" "$(ver_for go)" ;;
                rust)   plan_line "Rust" "$(runtime_install rust)" "$(ver_for rust)" ;;
                php)    plan_line "PHP" "$(runtime_install php)" "$(ver_for php)" ;;
            esac
        done
    else
        echo "  运行时: （未选择，仅装基础工具）"
    fi
    [ "$PMGR" = xbps ] && echo "  系统: 先更新 xbps 并升级已装软件包（Void 为滚动发行，旧 xbps 会拒绝安装）"
    echo "══════════════════════════════════════"
    printf "  输入 y 开始安装，其它键返回菜单: "
    read ans
    [ "$ans" = "y" ] || [ "$ans" = "Y" ]
}

# ── 换源交互：列出镜像候选供单选（1=自动探测，中间=指定镜像，最后=不换源），选定后执行换源 ──
ask_mirror() {
    echo ""
    echo "选择镜像源："
    echo "    1) 自动探测（推荐）"
    n=2
    for m in $(mirror_candidates); do
        echo "    $n) $m"
        n=$((n + 1))
    done
    echo "    0) 不换源（保持默认）"
    printf "输入序号（回车默认 1）: "
    read ans
    case "$ans" in
        ""|*[!0-9]*|1)
            pick_mirror
            ;;
        0)
            echo "保持默认源，不换源。"
            return 0
            ;;
        *)
            MIRROR=$(mirror_candidates | awk -v i="$((ans - 1))" '{print $i}')
            [ -z "$MIRROR" ] && { echo "序号无效，使用自动探测。"; pick_mirror; }
            ;;
    esac
    setup_mirror
}

# ── 自定义安装：逐项勾选运行时，基础工具始终安装，清单确认后执行 ──
# 返回：0=完成 1=安装失败 2=用户取消（未确认清单）
install_custom() {
    echo ""
    echo "自定义安装将同时安装基础工具（$(base_pkgs)）与所选运行时。"
    echo ""
    ask_mirror
    echo "正在更新软件包列表..."
    pkg_update || { echo "${C_RED}更新软件包列表失败：可能是网络不通，或上次安装被中断留下的锁没清掉。请重试一次；仍失败可让 AI 读取终端内容诊断。${C_RESET}"; return 1; }
    echo ""
    echo "请选择需要安装的依赖"
    runtimes=""
    node_pkg=""; python_pkg=""; java_pkg=""; go_pkg=""; rust_pkg=""; php_pkg=""
    if ask_yn "是否安装 Node.js？" y; then
        echo "  Node.js 可用主版本："
        pick_candidate node
        node_pkg=$PICKED_PKG
        runtimes="$runtimes node"
    fi
    if ask_yn "是否安装 Python 3？" y; then
        echo "  Python 3 可用主版本："
        pick_candidate python
        python_pkg=$PICKED_PKG
        runtimes="$runtimes python"
    fi
    if ask_yn "是否安装 Java？" n; then
        echo "  Java 可用主版本："
        pick_candidate java
        java_pkg=$PICKED_PKG
        runtimes="$runtimes java"
    fi
    if ask_yn "是否安装 Go？" n; then
        echo "  Go 可用主版本："
        pick_candidate go
        go_pkg=$PICKED_PKG
        runtimes="$runtimes go"
    fi
    if ask_yn "是否安装 Rust？" n; then
        echo "  Rust 可用主版本："
        pick_candidate rust
        rust_pkg=$PICKED_PKG
        runtimes="$runtimes rust"
    fi
    if ask_yn "是否安装 PHP？" n; then
        echo "  PHP 可用主版本："
        pick_candidate php
        php_pkg=$PICKED_PKG
        runtimes="$runtimes php"
    fi
    if [ -z "$runtimes" ]; then
        echo "未选择任何运行时，将仅安装基础工具（$(base_pkgs)）。"
    fi
    show_plan "$runtimes" || return 2
    echo ""
    echo "开始安装所选依赖（可能需要几分钟，请耐心等待）..."
    pkgs="$(base_pkgs)"
    for r in $runtimes; do
        pkgs="$pkgs $(runtime_install "$r")"
    done
    pkg_add $pkgs || return 1
    install_optional_tools
    return 0
}

# ── 可选增强工具：语言服务器这类「有更好、没有也能用」的东西 ──
# 单独一步、失败只提示不中断：不同镜像的仓库里不一定有这些包（Debian/Ubuntu 就没有
# lua-language-server），混进基础清单会让整条安装失败（2026-09-27 装 bind-tools 踩过同类坑）。
install_optional_tools() {
    case "$PMGR" in
        apk)
            if apk add --no-cache lua-language-server >/dev/null 2>&1; then
                echo "  已安装 Lua 语言服务器（编辑器代码诊断用）"
            else
                echo "  ${C_YELLOW}Lua 语言服务器没装上；可在编辑器设置 → 语言扩展里重试${C_RESET}"
            fi
            # python3：编辑器对 .py 的轻量语法检查靠 `python3 -m py_compile`，AI 侧的技能/脚本
            # 也默认容器里有它；缺了就是「保存了但没反应」（检查器找不到，静默跳过）。
            if command -v python3 >/dev/null 2>&1; then
                :
            elif apk add --no-cache python3 >/dev/null 2>&1; then
                echo "  已安装 python3（编辑器 Python 诊断与脚本运行用）"
            else
                echo "  ${C_YELLOW}python3 没装上；编辑器对 .py 的诊断会跳过${C_RESET}"
            fi
            ;;
        *)
            # 其它镜像（Debian/Ubuntu/Fedora/Arch…）的仓库里没有 lua-language-server 包
            # （Debian 系实测确认没有），改下官方静态二进制：glibc 系通用，按架构选包。
            install_lua_ls_release
            # python3：编辑器对 .py 的轻量语法检查靠它；apt 系基础镜像一般自带，缺了就补。
            if ! command -v python3 >/dev/null 2>&1; then
                pkg_add python3 >/dev/null 2>&1 && echo "  已安装 python3（编辑器 Python 诊断与脚本运行用）"
            fi
            ;;
    esac
}

# ── 非 apk 系的 Lua 语言服务器：官方静态二进制（glibc 通用；musl 用不了，那类走 apk）──
# 版本与镜像前缀要和 App 侧 LanguageServerInstaller 保持一致，改一处得同步另一处。
LUA_LS_VERSION="3.19.1"
LUA_LS_MIRROR="https://v6.gh-proxy.org/"
install_lua_ls_release() {
    if command -v lua-language-server >/dev/null 2>&1; then
        echo "  Lua 语言服务器已存在，跳过"
        return 0
    fi
    case "$(uname -m)" in
        aarch64|arm64) asset_arch=linux-arm64 ;;
        x86_64|amd64)  asset_arch=linux-x64 ;;
        armv7l|armhf)  asset_arch=linux-armhf ;;
        *)
            echo "  ${C_YELLOW}容器架构 $(uname -m) 没有对应的 Lua 语言服务器，跳过${C_RESET}"
            return 1
            ;;
    esac
    asset="lua-language-server-${LUA_LS_VERSION}-${asset_arch}.tar.gz"
    origin="https://github.com/LuaLS/lua-language-server/releases/download/${LUA_LS_VERSION}/${asset}"
    echo "  正在下载 Lua 语言服务器（${asset}）..."
    mirror_url="${LUA_LS_MIRROR}${origin}"
    lsp_archive=$(mktemp "${TMPDIR:-/tmp}/aharou-lsp.XXXXXX") || return 1
    downloaded=0
    if download_https "$mirror_url" "$lsp_archive"; then
        downloaded=1
    elif download_https "$origin" "$lsp_archive"; then
        downloaded=1
    fi
    if [ "$downloaded" -eq 1 ]; then
        lsp_home=$HOME
        while [ "$lsp_home" != "/" ] && [ "${lsp_home%/}" != "$lsp_home" ]; do
            lsp_home=${lsp_home%/}
        done
        newline='
'
        case "$lsp_home" in
            /*) ;;
            *)
                rm -f -- "$lsp_archive"
                echo "  ${C_YELLOW}Lua 语言服务器 HOME 路径无效，跳过安装${C_RESET}"
                return 0
                ;;
        esac
        case "$lsp_home" in
            *"$newline"*)
                rm -f -- "$lsp_archive"
                echo "  ${C_YELLOW}Lua 语言服务器 HOME 路径含换行，跳过安装${C_RESET}"
                return 0
                ;;
        esac
        lsp_dir="$lsp_home/.aharou/lsp/lua-language-server"
        lsp_bin_dir="$lsp_home/.aharou/bin"
        lsp_wrapper="$lsp_bin_dir/lua-language-server"
        lsp_launcher="$lsp_dir/bin/lua-language-server"
        if ! safe_path_under "$lsp_home" "$lsp_dir" ||
            ! safe_path_under "$lsp_home" "$lsp_wrapper" ||
            [ -L "$lsp_wrapper" ] ||
            ! mkdir -p "$lsp_home/.aharou/lsp" ||
            ! safe_rm_tree_under "$lsp_home" "$lsp_dir" ||
            ! mkdir -p "$lsp_dir"; then
            rm -f -- "$lsp_archive"
            echo "  ${C_YELLOW}Lua 语言服务器安装路径不安全或不可写，跳过安装${C_RESET}"
            return 0
        fi
        if ! tar -xzf "$lsp_archive" -C "$lsp_dir" 2>/dev/null ||
            [ ! -x "$lsp_launcher" ]; then
            safe_rm_tree_under "$lsp_home" "$lsp_dir" || :
            rm -f -- "$lsp_archive"
            echo "  ${C_YELLOW}Lua 语言服务器包解压失败或缺少可执行文件，跳过安装${C_RESET}"
            return 0
        fi
        if ! safe_path_under "$lsp_home" "$lsp_wrapper" ||
            [ -L "$lsp_bin_dir" ] || ! mkdir -p "$lsp_bin_dir"; then
            safe_rm_tree_under "$lsp_home" "$lsp_dir" || :
            rm -f -- "$lsp_archive"
            echo "  ${C_YELLOW}Lua 语言服务器启动目录不安全或不可写，跳过安装${C_RESET}"
            return 0
        fi
        launcher_escaped=$(printf '%s' "$lsp_launcher" | sed "s/'/'\\\\''/g") || {
            safe_rm_tree_under "$lsp_home" "$lsp_dir" || :
            rm -f -- "$lsp_archive"
            echo "  ${C_YELLOW}Lua 语言服务器启动路径编码失败，跳过安装${C_RESET}"
            return 0
        }
        if ! printf '#!/bin/sh\nexec '\''%s'\'' "$@"\n' "$launcher_escaped" > "$lsp_wrapper"; then
            rm -f -- "$lsp_wrapper" "$lsp_archive"
            safe_rm_tree_under "$lsp_home" "$lsp_dir" || :
            echo "  ${C_YELLOW}Lua 语言服务器启动脚本写入失败，跳过安装${C_RESET}"
            return 0
        fi
        if ! chmod +x "$lsp_wrapper"; then
            rm -f -- "$lsp_wrapper" "$lsp_archive"
            safe_rm_tree_under "$lsp_home" "$lsp_dir" || :
            echo "  ${C_YELLOW}Lua 语言服务器启动脚本权限设置失败，跳过安装${C_RESET}"
            return 0
        fi
        rm -f -- "$lsp_archive"
        echo "  已安装 Lua 语言服务器 ${LUA_LS_VERSION}"
    else
        rm -f -- "$lsp_archive"
        echo "  ${C_YELLOW}Lua 语言服务器没装上；可在编辑器设置 → 语言扩展里重试${C_RESET}"
    fi
}

# ── 探测单个 URL 的 http 状态码（curl 优先，wget 兑底，无法探测返回 000）──
http_code() {
    if ! url_allowed "$1"; then
        echo "000"
        return 0
    fi
    if command -v curl >/dev/null 2>&1; then
        curl_code=$(curl -q -s -o /dev/null --max-time 8 -w '%{http_code}' "$1" 2>/dev/null) || curl_code=000
        printf '%s' "$curl_code"
    elif command -v wget >/dev/null 2>&1; then
        # GNU wget 对禁止跟随的重定向和 HTTP 错误均返回 8，不能仅凭退出码判定。
        wget_rc=0
        wget_headers=$(wget -q -S -T 8 --max-redirect=0 -O /dev/null "$1" 2>&1) || wget_rc=$?
        wget_code=000
        while read -r wget_proto wget_status _; do
            case "$wget_proto" in
                HTTP/1.[01]|HTTP/2|HTTP/2.0) wget_code=$wget_status ;;
            esac
        done <<EOF
$wget_headers
EOF
        case "$wget_rc:$wget_code" in
            0:2[0-9][0-9]|8:[345][0-9][0-9]) echo "$wget_code" ;;
            *) echo "000" ;;
        esac
    else
        echo "000"
    fi
}

# ── 探测镜像站 $1 对当前容器是否可用：按包管理器选真实内容路径；
#    apk 要求 http 直连 2xx（3xx 会跳 https，minirootfs 无 CA 证书不可用）；
#    apt 接受 2xx/3xx（apt 可跟随 https 重定向）；dnf/pacman 有响应即可用 ──
probe_mirror() {
    code=$(
        for probe_host in $(mirror_candidates); do
            [ "$probe_host" = "$1" ] || continue
            case "$PMGR" in
                apk) probe_url="http://$probe_host/alpine/v3.24/main/x86_64/APKINDEX.tar.gz" ;;
                apt)
                    . /etc/os-release 2>/dev/null
                    if [ "$ID" = "ubuntu" ]; then
                        probe_url="http://$probe_host/ubuntu/dists/jammy/Release"
                    else
                        probe_url="http://$probe_host/debian/dists/stable/Release"
                    fi
                    ;;
                xbps) probe_url="https://$probe_host/voidlinux/live/current/sha256sum.txt" ;;
                dnf|yum|pacman) probe_url="https://$probe_host/archlinux/core/os/x86_64/core.db" ;;
                *) exit 1 ;;
            esac
            http_code "$probe_url"
            break
        done
    ) || return 1
    case "$code" in
        [234][0-9][0-9]) ;;
        *) return 1 ;;
    esac
    case "$PMGR" in
        apk|xbps) [ "$code" -lt 300 ] ;;
        apt) [ "$code" -lt 400 ] ;;
        dnf|yum|pacman) return 0 ;;
        *) return 1 ;;
    esac
}

# ── 从候选里选当前可用镜像（全部不可用则兑底第一个）──
pick_mirror() {
    for m in $(mirror_candidates); do
        if probe_mirror "$m"; then
            MIRROR="$m"
            return 0
        fi
    done
    MIRROR=$(mirror_candidates | awk '{print $1}')
}

# ── 镜像源：按包管理器换国内镜像源（多候选自动探测），失败自动恢复原配置（不阻塞后续安装）──
setup_mirror() {
    [ -z "$MIRROR" ] && pick_mirror
    if command -v xbps-install >/dev/null 2>&1; then
        setup_xbps_mirror
    elif command -v apk >/dev/null 2>&1; then
        setup_apk_mirror
    elif command -v apt-get >/dev/null 2>&1; then
        setup_apt_mirror
    elif command -v dnf >/dev/null 2>&1; then
        setup_dnf_mirror
    elif command -v yum >/dev/null 2>&1; then
        echo "yum（RHEL/CentOS）暂不支持自动换源，使用默认源" >&2
        return 0
    elif command -v pacman >/dev/null 2>&1; then
        setup_pacman_mirror
    fi
}

setup_apk_mirror() {
    # 用 http 而非 https：minirootfs 无 ca-certificates，apk 对索引与包做独立签名校验，http 不影响完整性。
    mkdir -p /etc/apk
    # Alpine 大版本分支从镜像自身动态读取，兼容用户导入的不同版本 Alpine 镜像：
    # 1) 优先从现有 repositories 提取（官方源 / 已换过的源都含 `alpine/<分支>/`，edge 也能拿到）；
    # 2) 读不到再回退到 /etc/os-release 的 VERSION_ID（如 3.24.2 → v3.24）；
    # 3) 最后兜底 v3.24（与内置 Alpine 一致）。
    branch=""
    if [ -f /etc/apk/repositories ]; then
        branch=$(sed -n 's#.*alpine/\([^/]*\)/.*#\1#p' /etc/apk/repositories 2>/dev/null | head -1)
    fi
    if [ -z "$branch" ] && [ -f /etc/os-release ]; then
        . /etc/os-release 2>/dev/null
        if [ "$ID" = "alpine" ] && [ -n "$VERSION_ID" ]; then
            branch="v$(echo "$VERSION_ID" | cut -d. -f1-2)"
        fi
    fi
    [ -z "$branch" ] && branch="v3.24"
    cat > /etc/apk/repositories <<EOF
http://$MIRROR/alpine/$branch/main
http://$MIRROR/alpine/$branch/community
EOF
}

setup_apt_mirror() {
    . /etc/os-release 2>/dev/null
    codename="${VERSION_CODENAME:-}"
    [ -z "$codename" ] && { echo "无法识别 apt 版本代号，跳过换源" >&2; return 1; }
    # ARM 架构（手机常见）的 Ubuntu 包在 ubuntu-ports 仓库（对应 ports.ubuntu.com）；x86 走 ubuntu 主仓库。
    # Debian 主仓库本身含 arm64/armhf，无需 ports。
    arch=$(dpkg --print-architecture 2>/dev/null || uname -m)
    case "$ID" in
        ubuntu)
            case "$arch" in
                amd64|i386) repo="ubuntu" ;;
                *) repo="ubuntu-ports" ;;
            esac
            uri="http://$MIRROR/$repo/"
            suites="$codename $codename-updates $codename-backports $codename-security"
            components="main restricted universe multiverse"
            ;;
        debian)
            uri="http://$MIRROR/debian/"
            suites="$codename $codename-updates $codename-backports"
            components="main contrib non-free non-free-firmware"
            security_uri="http://$MIRROR/debian-security/"
            ;;
        *) echo "不支持的 apt 发行版：$ID，跳过换源" >&2; return 1 ;;
    esac
    # keyring 存在才写 Signed-By；缺 keyring 时 apt 回退 trusted.gpg.d
    signed_by=""
    [ -f /usr/share/keyrings/ubuntu-archive-keyring.gpg ] && signed_by="Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg"
    [ -f /usr/share/keyrings/debian-archive-keyring.gpg ] && signed_by="Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg"
    # 备份并清空旧源（sources.list 与 sources.list.d 两种格式一并处理）
    backup_dir=/etc/apt/mirror-backup
    rm -rf "$backup_dir" && mkdir -p "$backup_dir" || return 1
    if [ -f /etc/apt/sources.list ]; then
        cp /etc/apt/sources.list "$backup_dir/" 2>/dev/null || return 1
    fi
    if [ -d /etc/apt/sources.list.d ]; then
        cp -a /etc/apt/sources.list.d "$backup_dir/" 2>/dev/null || return 1
    fi
    rm -f /etc/apt/sources.list
    rm -rf /etc/apt/sources.list.d
    mkdir -p /etc/apt/sources.list.d
    {
        echo "Types: deb"
        echo "URIs: $uri"
        echo "Suites: $suites"
        echo "Components: $components"
        [ -n "$signed_by" ] && echo "$signed_by"
    } > /etc/apt/sources.list.d/aicode-mirror.sources
    if [ -n "$security_uri" ]; then
        {
            echo "Types: deb"
            echo "URIs: $security_uri"
            echo "Suites: $codename-security"
            echo "Components: $components"
            [ -n "$signed_by" ] && echo "$signed_by"
        } > /etc/apt/sources.list.d/aicode-mirror-security.sources
    fi
    # 验证：update 失败输出原因并恢复原配置
    if ! apt-get update -y; then
        echo "换源后 apt update 失败，已恢复原源配置" >&2
        rm -rf /etc/apt/sources.list.d
        [ -f "$backup_dir/sources.list" ] && cp "$backup_dir/sources.list" /etc/apt/sources.list
        [ -d "$backup_dir/sources.list.d" ] && mv "$backup_dir/sources.list.d" /etc/apt/sources.list.d
        rm -rf "$backup_dir"
        return 1
    fi
    rm -rf "$backup_dir"
    return 0
}

setup_dnf_mirror() {
    # Fedora：备份原 repo，写华为云 baseurl（国内 metalink 不可用，直接覆写 repo 文件）
    backup_dir=$(mktemp -d /etc/.dnf-mirror.XXXXXX) || return 1
    if ! mkdir -p /etc/yum.repos.d ||
        ! cp -a /etc/yum.repos.d/. "$backup_dir/" 2>/dev/null; then
        rm -rf "$backup_dir"
        return 1
    fi
    if rm -f /etc/yum.repos.d/*.repo &&
        cat > /etc/yum.repos.d/fedora.repo <<EOF &&
[fedora]
name=Fedora \$releasever - \$basearch
baseurl=https://$MIRROR/fedora/releases/\$releasever/Everything/\$basearch/os/
enabled=1
gpgcheck=1
EOF
        cat > /etc/yum.repos.d/fedora-updates.repo <<EOF &&
[updates]
name=Fedora \$releasever - \$basearch - Updates
baseurl=https://$MIRROR/fedora/updates/\$releasever/\$basearch/
enabled=1
gpgcheck=1
EOF
        dnf makecache -y >/dev/null 2>&1; then
        rm -rf "$backup_dir" || return 1
        return 0
    fi
    if ! rm -f /etc/yum.repos.d/fedora.repo /etc/yum.repos.d/fedora-updates.repo ||
        ! cp -a "$backup_dir/." /etc/yum.repos.d/ 2>/dev/null; then
        echo "换源与恢复均失败，备份保留在 $backup_dir" >&2
        return 1
    fi
    echo "换源失败，已恢复原 repo 配置" >&2
    rm -rf "$backup_dir"
    return 1
}

setup_pacman_mirror() {
    backup=/etc/pacman.d/mirrorlist
    [ -f "$backup" ] && cp "$backup" "$backup.backup"
    cat > "$backup" <<EOF
Server = https://$MIRROR/archlinux/\$repo/os/\$arch
EOF
    if ! pacman -Sy --noconfirm >/dev/null 2>&1; then
        echo "换源后 pacman -Sy 失败，已恢复原 mirrorlist" >&2
        [ -f "$backup.backup" ] && mv "$backup.backup" "$backup"
        return 1
    fi
    rm -f "$backup.backup"
    return 0
}

# ── Void：把官方仓库地址换成所选镜像（签名校验不变），写进 xbps.d 覆盖目录；
#    已自定义过的仓库文件不动，xbps-install -S 失败则恢复。──
AICODE_XBPS_CONF_DIR=${AICODE_XBPS_CONF_DIR:-/etc/xbps.d}
AICODE_XBPS_SHARE_DIR=${AICODE_XBPS_SHARE_DIR:-/usr/share/xbps.d}
XBPS_OFFICIAL='https?://repo-default\.voidlinux\.org'

restore_xbps_mirror() {
    xbps_restore_rc=0
    for f in "$xbps_txn/new/"*; do
        [ -f "$f" ] || continue
        rm -f "$AICODE_XBPS_CONF_DIR/${f##*/}" || xbps_restore_rc=1
    done
    for f in "$xbps_txn/saved/"*; do
        [ -f "$f" ] || continue
        mv "$f" "$AICODE_XBPS_CONF_DIR/${f##*/}" || xbps_restore_rc=1
    done
    return "$xbps_restore_rc"
}

setup_xbps_mirror() (
    mkdir -p "$AICODE_XBPS_CONF_DIR" || return 1
    xbps_txn=$(mktemp -d "$AICODE_XBPS_CONF_DIR/.aicode-mirror.XXXXXX") || return 1
    mkdir "$xbps_txn/new" "$xbps_txn/saved" || return 1
    xbps_changed=0
    xbps_result=0
    for src in "$AICODE_XBPS_SHARE_DIR"/*.conf; do
        [ -f "$src" ] && grep -Eq "^repository=$XBPS_OFFICIAL/" "$src" || continue
        name=${src##*/}
        dst="$AICODE_XBPS_CONF_DIR/$name"
        if [ -e "$dst" ]; then
            if grep -qx '# aicode-managed-void-mirror' "$dst"; then
                :
            elif grep -Eq "^repository=$XBPS_OFFICIAL/" "$dst"; then
                src="$dst"
            else
                continue
            fi
            cp -p "$dst" "$xbps_txn/saved/$name" || { xbps_result=1; break; }
        else
            : > "$xbps_txn/new/$name" || { xbps_result=1; break; }
        fi
        if ! { printf '%s\n' '# aicode-managed-void-mirror';
            sed -E "s#^repository=$XBPS_OFFICIAL/#repository=https://$MIRROR/voidlinux/#" "$src";
        } > "$xbps_txn/staged" || ! mv "$xbps_txn/staged" "$dst"; then
            xbps_result=1
            break
        fi
        xbps_changed=1
    done
    # XBPS 的仓库拉取错误可能仅写 ERROR 而仍返回零。
    if [ "$xbps_result" = 0 ] && [ "$xbps_changed" = 1 ]; then
        if ! xbps_out=$(xbps-install -S 2>&1) || printf '%s\n' "$xbps_out" | grep -q '^ERROR:'; then
            xbps_result=1
        fi
    fi
    if [ "$xbps_result" != 0 ]; then
        if restore_xbps_mirror; then
            echo "Void 换源失败，已恢复原仓库配置" >&2
        else
            echo "Void 换源与恢复均失败，备份保留在 $xbps_txn" >&2
            return 1
        fi
    fi
    rm -f "$xbps_txn/new/"* "$xbps_txn/saved/"* "$xbps_txn/staged"
    rmdir "$xbps_txn/new" "$xbps_txn/saved" "$xbps_txn" || return 1
    [ "$xbps_result" = 0 ] || return 1
    if [ "$xbps_changed" = 1 ]; then
        echo "Void 已切换到镜像 $MIRROR（仍校验官方签名）。"
    else
        echo "未找到可替换的 Void 官方仓库配置（可能已自定义），保持现状。"
    fi
)

git_config() {
    # git 未安装（手动安装/退出路径）时跳过凭据配置
    command -v git >/dev/null 2>&1 || return 0
    # 凭据注入最小化：只对工作区根目录（$HOME/workspace/）下的仓库生效——
    # credential.helper 写进 gitconfig.credential，经 includeIf 按目录条件加载，
    # 容器内其它目录的 git 仓库不会被注入（aicode 自定义 helper 解码凭据文件命中秒过，未命中时经文件 IPC 弹窗回填）。
    # 用 $HOME 而非写死 /root：容器 home 由环境决定，保持一致（App 侧 GIT_CONFIG_GLOBAL 同指向 $HOME/.aicode/.gitconfig）。
    AICODE_DIR="$HOME/.aicode"
    mkdir -p "$AICODE_DIR"
    cat > "$AICODE_DIR/gitconfig.credential" <<EOF
[credential]
    helper = $AICODE_DIR/git-credential-aicode
EOF
    # 先清旧的 includeIf 段（幂等），再写限定工作区根的 includeIf。
    # 段名必须带 subsection：真实段是 [includeIf "gitdir:…"]，只写 `--remove-section includeIf`
    # 匹配不到它、报 fatal 后被 2>/dev/null 吞掉，于是每跑一次初始化就 --add 累加一条重复 path。
    git config --global --remove-section "includeIf.gitdir:$HOME/workspace/" 2>/dev/null || true
    git config --global --add includeIf."gitdir:$HOME/workspace/".path "$AICODE_DIR/gitconfig.credential"
    # 记忆仓库（设置页「同步到自己的仓库」）也走同一份凭据：它立在 $HOME/.aharou/memory，
    # 不在工作区之下，不加这条就拿不到 helper、推不上去。作用域同样限定到该目录，不放大到全局。
    git config --global --remove-section "includeIf.gitdir:$HOME/.aharou/memory/" 2>/dev/null || true
    git config --global --add includeIf."gitdir:$HOME/.aharou/memory/".path "$AICODE_DIR/gitconfig.credential"
    # 清掉全局顶层 [credential] 段：helper 只应经上面的 includeIf 按目录加载，
    # 写在顶层会对容器内所有仓库生效，破坏「只注入工作区根下」的最小化设计。
    git config --global --remove-section credential 2>/dev/null || true
    # 默认新仓库初始分支统一为 main（现代平台如 GitHub / GitLab 标准，避免 master 导致的错位）
    git config --global init.defaultBranch main
}

# ── 场景框架 ──
# 每个开发环境一个脚本，放在 lib/scenarios/ 下，定义 scenario_name_<id> 与 install_scenario_<id>；
# SCENARIO_IDS 决定菜单顺序。android / flutter 较重，逻辑在各自文件里（共用 lib/android-sdk.sh）。
SCENARIO_IDS="common python node android flutter java go rust php cpp base security_audit"

# 载入共享工具与各场景脚本（android-sdk.sh 供 android / flutter 场景共用）
[ -f "$AICODE_LIB_DIR/android-sdk.sh" ] && . "$AICODE_LIB_DIR/android-sdk.sh"
for f in "$AICODE_LIB_DIR/scenarios/"*.sh; do
    [ -f "$f" ] && . "$f"
done

# 场景名（未定义则回退 id）
scenario_name() {
    fn="scenario_name_$1"
    if command -v "$fn" >/dev/null 2>&1; then "$fn"; else echo "$1"; fi
}

# 场景安装分发
install_scenario() {
    fn="install_scenario_$1"
    if command -v "$fn" >/dev/null 2>&1; then "$fn"; else echo "${C_RED}未知场景：$1${C_RESET}"; return 1; fi
}

# ── 轻场景安装器（供轻量场景调用）：换源 → 更新索引 → 列出清单确认 → 装包。
#    取运行时默认最新主版本；需指定主版本请走「自定义安装」。
#    返回：0=完成 1=安装失败 2=用户取消（未确认清单）
install_light_runtimes() {
    runtimes="$1"
    # Node.js 是沙箱基础依赖（AI 引擎与 MCP 工具链要用）：无论哪个场景都装上，
    # 场景清单里已经写了就不重复加。
    case " $runtimes " in
        *" node "*) ;;
        *) runtimes="$runtimes node" ;;
    esac
    ask_mirror
    echo ""
    echo "正在更新软件包列表..."
    pkg_update || { echo "${C_RED}更新软件包列表失败：可能是网络不通，或上次安装被中断留下的锁没清掉。请重试一次；仍失败可让 AI 读取终端内容诊断。${C_RESET}"; return 1; }
    echo ""
    show_plan "$runtimes" || return 2
    echo ""
    echo "开始安装（可能需要几分钟，请耐心等待）..."
    pkgs="$(base_pkgs)"
    for r in $runtimes; do
        pkgs="$pkgs $(runtime_install "$r")"
    done
    pkg_add $pkgs || return 1
    install_optional_tools
    return 0
}
