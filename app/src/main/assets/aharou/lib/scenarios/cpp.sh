#!/bin/sh
# C/C++ development on the supported ARM64 Ubuntu 24.04 rootfs.
CPP_MINGW_VERSION="20261117"
CPP_MINGW_SHA256="6d9442ead9ace3b3e4c3389bfef69f93f873305e0705e6cc60978ac895320872"
CPP_MINGW_URL="https://github.com/mstorsjo/llvm-mingw/releases/download/${CPP_MINGW_VERSION}/llvm-mingw-${CPP_MINGW_VERSION}-ucrt-ubuntu-22.04-aarch64.tar.xz"
CPP_MINGW_ROOT="$HOME/.local/share/aharou/toolchains/llvm-mingw"
CPP_MINGW_DEST="$CPP_MINGW_ROOT/$CPP_MINGW_VERSION"

scenario_name_cpp() { echo "C / C++ 工具链（GCC、Clang、musl、MinGW）"; }

activate_cpp_llvm_mingw() {
    current="$CPP_MINGW_ROOT/current"
    temp_link="$CPP_MINGW_ROOT/.current.$$"
    [ ! -e "$current" ] || [ -L "$current" ] || return 1
    ln -s "$CPP_MINGW_VERSION" "$temp_link" || return 1
    mv -fT "$temp_link" "$current" || { rm -f "$temp_link"; return 1; }
}

install_cpp_llvm_mingw() (
    if [ -d "$CPP_MINGW_DEST" ]; then
        grep -Fx "$CPP_MINGW_SHA256" "$CPP_MINGW_DEST/.aharou-sha256" >/dev/null 2>&1 || {
            echo "已有 LLVM-MinGW 目录未通过版本校验，未覆盖：$CPP_MINGW_DEST" >&2
            return 1
        }
        for target_arch in i686 x86_64 armv7 aarch64; do
            [ -x "$CPP_MINGW_DEST/bin/${target_arch}-w64-mingw32-clang" ] || return 1
            [ -x "$CPP_MINGW_DEST/bin/${target_arch}-w64-mingw32-clang++" ] || return 1
        done
        activate_cpp_llvm_mingw || return 1
        return 0
    fi
    mkdir -p "$CPP_MINGW_ROOT" || return 1
    stage=$(mktemp -d "$CPP_MINGW_ROOT/.install.XXXXXX") || return 1
    trap 'rm -rf "$stage"' EXIT HUP INT TERM
    archive="$stage/archive.tar.xz"
    expected="$CPP_MINGW_SHA256  $archive"
    mkdir -p "$stage/root" || return 1
    curl -fL --proto '=https' --tlsv1.2 --connect-timeout 20 --max-time 1800 \
        --retry 2 -o "$archive" "$CPP_MINGW_URL" || return 1
    printf '%s\n' "$expected" | sha256sum -c - || return 1
    tar -xJf "$archive" --strip-components=1 -C "$stage/root" || return 1
    for target_arch in i686 x86_64 armv7 aarch64; do
        [ -x "$stage/root/bin/${target_arch}-w64-mingw32-clang" ] || return 1
        [ -x "$stage/root/bin/${target_arch}-w64-mingw32-clang++" ] || return 1
    done
    printf '%s\n' "$CPP_MINGW_SHA256" > "$stage/root/.aharou-sha256" || return 1
    mv "$stage/root" "$CPP_MINGW_DEST" || return 1
    activate_cpp_llvm_mingw || return 1
)

install_scenario_cpp() (
    [ "$PMGR" = apt ] || { echo "C/C++ 完整工具链场景目前要求 Ubuntu 24.04 ARM64（apt）。" >&2; return 1; }
    [ "$(uname -m)" = aarch64 ] || { echo "C/C++ 工具链仅提供 ARM64 主机包。" >&2; return 1; }
    [ "$(id -u)" = 0 ] || { echo "C/C++ 工具链安装需要容器 root 权限。" >&2; return 1; }
    . /etc/os-release
    [ "$ID" = ubuntu ] && [ "$VERSION_ID" = 24.04 ] || {
        echo "C/C++ 完整工具链场景目前要求 Ubuntu 24.04 ARM64。" >&2
        return 1
    }
    packages="build-essential cmake ninja-build pkg-config gdb clang clangd llvm lld musl-tools gcc-mingw-w64-x86-64-posix g++-mingw-w64-x86-64-posix gcc-mingw-w64-i686-posix g++-mingw-w64-i686-posix ca-certificates xz-utils"
    echo "将安装 ARM64 glibc / musl、Clang/LLVM/LLD、GNU MinGW，并下载校验 LLVM-MinGW UCRT 工具链。"
    echo "LLVM-MinGW ${CPP_MINGW_VERSION}（约 75 MB 压缩包），只从官方 GitHub Release 下载并核对 SHA-256。"
    echo "软件包：$packages"
    printf '输入 y 确认安装，其它键返回菜单: '
    read answer || return 2
    case "$answer" in y|Y) ;; *) return 2 ;; esac
    ask_mirror
    pkg_update || { echo "软件包索引更新失败，未开始安装。" >&2; return 1; }
    pkg_add $packages || { echo "C/C++ 依赖安装失败。" >&2; return 1; }
    install_cpp_llvm_mingw || { echo "LLVM-MinGW 下载、校验或安装失败；系统软件包保留，可重试。" >&2; return 1; }
    for tool in gcc g++ clang clang++ clangd musl-gcc x86_64-w64-mingw32-gcc-posix x86_64-w64-mingw32-g++-posix i686-w64-mingw32-gcc-posix i686-w64-mingw32-g++-posix; do
        command -v "$tool" >/dev/null 2>&1 || { echo "工具链安装后仍缺少命令：$tool" >&2; return 1; }
    done
    for target_arch in i686 x86_64 armv7 aarch64; do
        [ -x "$CPP_MINGW_DEST/bin/${target_arch}-w64-mingw32-clang" ] || return 1
        [ -x "$CPP_MINGW_DEST/bin/${target_arch}-w64-mingw32-clang++" ] || return 1
    done
    echo "C/C++ 工具链已就绪：原生 glibc GCC/Clang、musl-gcc、GNU MinGW POSIX x86/i686 与 LLVM-MinGW i686/x86_64/ARMv7/AArch64。"
)
