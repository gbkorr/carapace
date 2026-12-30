#!/usr/bin/env bash
# Write the public tree of this repository into a fresh git repository with one commit, or (with
# --update) as one new commit on top of a clone of the public repository.
#
#   tools/public-tree.sh [options] OUTDIR
#     --ref REF              the commit to export (default HEAD)
#     --update               OUTDIR is a clone of the public repository (clean, on its branch): its
#                            files are replaced by the export and committed on top of its HEAD
#     --tag NAME             also make an annotated tag NAME (e.g. v0.1.0) at the new commit
#     --author-name NAME     the commit's author and committer (default gbkorr,
#                            or $PUBLIC_AUTHOR_NAME)
#     --author-email EMAIL   (default 258260414+gbkorr@users.noreply.github.com, or $PUBLIC_AUTHOR_EMAIL)
#     --message TEXT         the commit message
#
# OUTDIR must not exist or be empty (but with --update). The tree is `git archive REF` of the tracked files, minus
# the private paths named in tools/public-tree.private (a file of the private repository, itself
# left out), plus each submodule as a gitlink at the commit REF pins (.gitmodules comes with the
# tree), so `git clone --recurse-submodules` of the result works. The commit is made with git's
# global and system config ignored: never the local user.email.
#
# Then it checks the result and exits non-zero if any check fails (OUTDIR is kept to look at):
# the private paths absent; no private references (the `link` patterns of the private list);
# every relative Markdown link resolving inside the tree; no /home/<user> paths but the guest's;
# none of the private list's `forbid` strings, the local git email or the history's author
# emails (but GitHub noreply ones); no sk-ant-/sk-or- strings longer than the tests' fakes;
# the author email not a gmail.com one; one commit (--update: one new commit on the old HEAD), the
# submodules at their pinned commits.
#
# tools/public-tree.private, one entry a line ('#' comments):
#   exclude PATH       a path (file or directory) left out of the public tree
#   link REGEX         an extended regex no public file may match (references to private files)
#   forbid STRING      a fixed string no public file may contain
#
# Nothing is pushed.
set -euo pipefail

ref=HEAD
name=${PUBLIC_AUTHOR_NAME:-gbkorr}
email=${PUBLIC_AUTHOR_EMAIL:-258260414+gbkorr@users.noreply.github.com}
message="Carapace and OpenCarapace"
out= update= tag=
while [ $# -gt 0 ]; do
    case $1 in
        --ref) ref=$2; shift ;;
        --author-name) name=$2; shift ;;
        --author-email) email=$2; shift ;;
        --message) message=$2; shift ;;
        --update) update=1 ;;
        --tag) tag=$2; shift ;;
        -h|--help) sed -n '2,34p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        -*) echo "public-tree.sh: unknown option $1" >&2; exit 2 ;;
        *) [ -z "$out" ] || { echo "public-tree.sh: one OUTDIR" >&2; exit 2; }; out=$1 ;;
    esac
    shift
done
[ -n "$out" ] || { echo "usage: tools/public-tree.sh [options] OUTDIR" >&2; exit 2; }

repo=$(git rev-parse --show-toplevel)
commit=$(git -C "$repo" rev-parse --verify "$ref^{commit}")
g() { GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 git -C "$out" "$@"; }
if [ -n "$update" ]; then
    [ -d "$out/.git" ] || { echo "public-tree.sh: --update: $out isn't a clone (no .git)" >&2; exit 1; }
    out=$(cd "$out" && pwd)
    base=$(g rev-parse --verify HEAD) || { echo "public-tree.sh: --update: $out has no commit" >&2; exit 1; }
    [ -z "$(g status --porcelain)" ] || { echo "public-tree.sh: --update: $out has changes" >&2; exit 1; }
else
    if [ -e "$out" ] && [ -n "$(ls -A "$out")" ]; then
        echo "public-tree.sh: $out exists and isn't empty" >&2; exit 1
    fi
    mkdir -p "$out"
    out=$(cd "$out" && pwd)
fi

# The private list, read from REF so the export matches the commit (else the working tree's).
listfile=tools/public-tree.private
excludes=("$listfile") links=() forbids=()
if list=$(git -C "$repo" show "$commit:$listfile" 2>/dev/null || cat "$repo/$listfile" 2>/dev/null); then
    while IFS= read -r line; do
        line=${line%%#*}; line=${line%"${line##*[![:space:]]}"}
        [ -n "$line" ] || continue
        kind=${line%% *}; value=${line#* }
        case $kind in
            exclude) excludes+=("$value") ;;
            link) links+=("$value") ;;
            forbid) forbids+=("$value") ;;
            *) echo "public-tree.sh: $listfile: unknown entry '$line'" >&2; exit 1 ;;
        esac
    done <<< "$list"
else
    echo "public-tree.sh: warning: no $listfile in $ref: exporting every tracked file" >&2
fi

# The tree.
pathspec=(.)
for p in "${excludes[@]}"; do pathspec+=(":(exclude,top)$p"); done
if [ -n "$update" ]; then
    # Everything but .git goes (deleted files stay deleted), then the export takes its place.
    g rm -r -q --cached --ignore-unmatch -- . >/dev/null
    find "$out" -mindepth 1 -maxdepth 1 ! -name .git -exec rm -rf {} +
fi
git -C "$repo" archive --format=tar "$commit" -- "${pathspec[@]}" | tar -x -C "$out"

# The commit, isolated from this machine's git config (identity, hooks, signing): a fresh
# repository, or the clone's next commit.
[ -n "$update" ] || g init -q --template= -b main
g add -A
gitlinks=$(git -C "$repo" ls-tree -r "$commit" | awk '$2 == "commit" { print $3 " " $4 }')
while read -r sha path; do
    [ -n "$sha" ] || continue
    g update-index --add --cacheinfo "160000,$sha,$path"
done <<< "$gitlinks"
GIT_AUTHOR_NAME=$name GIT_AUTHOR_EMAIL=$email GIT_COMMITTER_NAME=$name GIT_COMMITTER_EMAIL=$email \
    g -c user.name="$name" -c user.email="$email" -c commit.gpgsign=false commit -q -m "$message"
if [ -n "$tag" ]; then
    GIT_COMMITTER_NAME=$name GIT_COMMITTER_EMAIL=$email \
        g -c user.name="$name" -c user.email="$email" -c tag.gpgsign=false tag -a -m "$tag" "$tag"
fi
echo "public-tree.sh: wrote $out ($(g ls-files | wc -l) files, commit $(g rev-parse --short HEAD))"

# Checks.
fail=0
bad() { echo "FAIL: $*" >&2; fail=1; }

for p in "${excludes[@]}"; do
    [ ! -e "$out/$p" ] || bad "private path $p is in the tree"
    [ -z "$(g ls-files -- "$p")" ] || bad "private path $p is in the commit"
done
for re in "${links[@]}"; do
    hits=$(g grep -n -E -e "$re" HEAD -- . || true)
    [ -z "$hits" ] || bad "references matching /$re/:"$'\n'"$hits"
done
for s in "${forbids[@]}"; do
    hits=$(g grep -n -F -l -e "$s" HEAD -- . || true)
    [ -z "$hits" ] || bad "a private string (forbid entry) in:"$'\n'"$hits"
done

# /home/<name> paths: only the guest's (/home/claude, /home/u in tests, files right in /home).
hits=$(g grep -n -o -E '/home/[A-Za-z0-9_.-]+' HEAD -- . \
    | grep -v -E ':/home/(claude|u|rat|CLAUDE\.md|\.l2s)$' || true)
[ -z "$hits" ] || bad "/home/ paths:"$'\n'"$hits"
for s in "$HOME" "$repo"; do
    [ -z "$(g grep -l -F -e "$s" HEAD -- . || true)" ] || bad "a local path ($s) in the tree"
done

# Emails of this machine and of the private history (but GitHub's and Anthropic's noreply ones).
emails=$( { git -C "$repo" config user.email || true; git -C "$repo" log --format='%ae%n%ce' "$commit"; } \
    | sort -u | grep -v -E '(@users\.noreply\.github\.com|^noreply@anthropic\.com)$' || true)
while read -r e; do
    [ -n "$e" ] || continue
    [ -z "$(g grep -l -F -i -e "$e" HEAD -- . || true)" ] || bad "a private-history email in the tree"
    [ "$e" != "$email" ] || bad "the author email is one of the private history's"
done <<< "$emails"

# Keys: the tests' fakes are short (sk-ant-… up to 37 characters, sk-or-… up to 41); real ones aren't.
hits=$(g grep -n -o -E 'sk-(ant|or)-[A-Za-z0-9_-]{36,}' HEAD -- . || true)
[ -z "$hits" ] || bad "key-like strings:"$'\n'"$hits"

case $(g log -1 --format=%ae) in *@gmail.com) bad "the author email is a gmail.com address" ;; esac
case $(g log -1 --format=%ce) in *@gmail.com) bad "the committer email is a gmail.com address" ;; esac
if [ -n "$update" ]; then
    [ "$(g rev-parse HEAD^)" = "$base" ] && [ "$(g rev-list --count "$base..HEAD")" = 1 ] \
        || bad "not one new commit on $base"
    while read -r e; do
        case $e in *@gmail.com) bad "a gmail.com address in the public history" ;; esac
    done < <(g log --format='%ae%n%ce' HEAD | sort -u)
else
    [ "$(g rev-list --count HEAD)" = 1 ] || bad "more than one commit"
fi
[ -z "$tag" ] || [ "$(g rev-parse "$tag^{commit}")" = "$(g rev-parse HEAD)" ] || bad "tag $tag isn't at HEAD"
while read -r sha path; do
    [ -n "$sha" ] || continue
    [ "$(g ls-tree HEAD -- "$path" | awk '{ print $2 " " $3 }')" = "commit $sha" ] \
        || bad "submodule $path isn't a gitlink at $sha"
    g config -f .gitmodules --get-regexp '^submodule\..*\.path$' | grep -q " $path\$" \
        || bad "submodule $path not in .gitmodules"
done <<< "$gitlinks"

# Relative Markdown links resolve inside the tree (the file, and a #heading in a .md file).
if ! python3 - "$out" <<'EOF'
import os, re, subprocess, sys
root = sys.argv[1]
files = subprocess.run(['git', '-C', root, 'ls-files', '*.md'], capture_output=True, text=True, check=True).stdout.split()
def slug(h):
    h = re.sub(r'[`*]', '', h).strip().lower()
    return re.sub(r'[^\w\- ]', '', h).replace(' ', '-')
heads = {}
def anchors(p):
    if p not in heads:
        heads[p] = {slug(m.group(1)) for m in re.finditer(r'(?m)^#+\s+(.*)$', open(p, encoding='utf-8').read())}
    return heads[p]
bad = 0
for f in files:
    p = os.path.join(root, f)
    for m in re.finditer(r'\]\(([^)\s]+)\)', open(p, encoding='utf-8').read()):
        u = m.group(1)
        if re.match(r'[a-z][a-z0-9+.-]*:', u):
            continue
        path, _, frag = u.partition('#')
        t = os.path.normpath(os.path.join(os.path.dirname(p), path)) if path else p
        if not t.startswith(root + os.sep) or not os.path.exists(t):
            print(f'FAIL: {f}: link to {u}: no such file in the tree', file=sys.stderr); bad += 1
        elif frag and t.endswith('.md') and frag not in anchors(t):
            print(f'FAIL: {f}: link to {u}: no such heading', file=sys.stderr); bad += 1
sys.exit(1 if bad else 0)
EOF
then fail=1; fi

if [ $fail = 0 ]; then
    echo "public-tree.sh: checks passed (author $name <$email>)"
else
    echo "public-tree.sh: checks FAILED; the tree is in $out" >&2
fi
exit $fail
