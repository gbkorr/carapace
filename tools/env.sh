# The build environment (from Ratbox, the project Carapace was forked from). Source it, don't run it:
#   source tools/env.sh
# Every variable can be pre-set to override the default location. Needs JDK 17, the Android SDK
# (platform 34, build-tools 36.0.0) and the NDK below: README.md → Building from source.

: "${RATBOX_NDK_VERSION:=29.0.14206865}"   # native/build.sh builds proot with it

: "${JAVA_HOME:=$HOME/.local/share/jdk-17}"
: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
: "${ANDROID_SDK_ROOT:=$ANDROID_HOME}"
: "${ANDROID_NDK_HOME:=$ANDROID_HOME/ndk/$RATBOX_NDK_VERSION}"
: "${ANDROID_NDK_ROOT:=$ANDROID_NDK_HOME}"
export JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT ANDROID_NDK_HOME ANDROID_NDK_ROOT RATBOX_NDK_VERSION

# NDK toolchain dir. Deliberately NOT on PATH: it has its own `clang`, `ld.lld`,
# `llvm-*` that would shadow host tools. Use "$ANDROID_NDK_BIN/aarch64-linux-android24-clang".
: "${ANDROID_NDK_BIN:=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin}"
export ANDROID_NDK_BIN

# Add a directory to PATH once (re-sourcing doesn't grow PATH). JDK goes first so
# its `java` wins; SDK tools go last so they never shadow host tools (build-tools
# ships e.g. `lld`).
_ratbox_path_add() {
    case ":$PATH:" in
        *":$2:"*) ;;
        *) [ -d "$2" ] || return 0
           if [ "$1" = front ]; then PATH="$2:$PATH"; else PATH="$PATH:$2"; fi ;;
    esac
}
_ratbox_path_add front "$JAVA_HOME/bin"
_ratbox_path_add back  "$ANDROID_HOME/cmdline-tools/latest/bin"
_ratbox_path_add back  "$ANDROID_HOME/build-tools/36.0.0"
unset -f _ratbox_path_add
export PATH

for _ratbox_d in "$JAVA_HOME" "$ANDROID_HOME" "$ANDROID_NDK_HOME"; do
    [ -d "$_ratbox_d" ] || echo "tools/env.sh: warning: $_ratbox_d not found (README.md → Building from source)" >&2
done
unset _ratbox_d
