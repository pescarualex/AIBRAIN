#!/usr/bin/env sh
# Install the `dual-cli` command for the current user: a symlink in ~/.local/bin to
# chat/aibrain-chat in the MAIN checkout of this repository (never a temporary
# worktree), so it keeps using that checkout's build after merges and rebuilds.
#
#   chat/install.sh [--bin-dir DIR] [--checkout DIR] [--name NAME] [--build]
#
#   --bin-dir   where to put the command (default: ~/.local/bin)
#   --checkout  repository checkout to use (default: the main checkout)
#   --name      command name (default: dual-cli)
#   --build     run `mvn -q package` in <checkout>/chat first
set -eu

here="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
bin_dir="$HOME/.local/bin"
name="dual-cli"
checkout=""
build=0
while [ $# -gt 0 ]; do
    case "$1" in
        --bin-dir) bin_dir="$2"; shift 2 ;;
        --checkout) checkout="$2"; shift 2 ;;
        --name) name="$2"; shift 2 ;;
        --build) build=1; shift ;;
        -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
        *) echo "install.sh: argument necunoscut: $1" >&2; exit 2 ;;
    esac
done

if [ -z "$checkout" ]; then
    # The common git dir belongs to the main checkout, also when run from a worktree.
    common="$(git -C "$here" rev-parse --path-format=absolute --git-common-dir)"
    checkout="$(dirname "$common")"
fi
checkout="$(cd "$checkout" && pwd)"
target="$checkout/chat/aibrain-chat"
if [ ! -f "$target" ]; then
    echo "install.sh: $target nu există (checkout-ul nu conține încă modulul chat; fă merge întâi)." >&2
    exit 1
fi
if [ "$build" = 1 ]; then
    (cd "$checkout/chat" && mvn -q package)
fi

mkdir -p "$bin_dir"
ln -sfn "$target" "$bin_dir/$name"
echo "Instalat: $bin_dir/$name -> $target"
if [ ! -f "$checkout/chat/target/aibrain-chat.jar" ]; then
    echo "Atenție: construiește jar-ul: (cd \"$checkout/chat\" && mvn -q package)  sau rulează cu --build"
fi
case ":$PATH:" in
    *":$bin_dir:"*) ;;
    *) echo "Atenție: $bin_dir nu e în PATH." ;;
esac
