set -eu
scope=$1
workspace=$2
run=$3
# The caller supplies these two identifiers. No command arguments or remote file
# names enter either the path or the recursive deletion expression.
case "$workspace" in w-*) ;; *) exit 1 ;; esac
case "$run" in run-*) ;; *) exit 1 ;; esac
case "${workspace#w-}${run#run-}" in *[!0123456789abcdef]*) exit 1 ;; esac
test "${#workspace}" -eq 34 && test "${#run}" -eq 20 || exit 1
cd -P "$HOME" || exit 1
home=$(pwd -P) || exit 1
test "$scope" = "${home%/}/.noema-workspace/$workspace" || exit 1
cd -P "$scope" || exit 1
test "$(pwd -P)" = "$scope" || exit 1
# find -xdev protects different filesystems. Reject same-device bind mounts as
# well, including mounts replacing the Noema anchor itself. SFTP home paths may
# contain spaces, represented by \040 in Linux mountinfo.
export NOEMA_CLEAN_SCOPE="$scope" NOEMA_CLEAN_RUN="$scope/$run"
awk '{
    path = $5
    gsub(/\\040/, " ", path)
    scope = ENVIRON["NOEMA_CLEAN_SCOPE"]
    parent = scope
    sub(/\/[^/]*$/, "", parent)
    run = ENVIRON["NOEMA_CLEAN_RUN"]
    if (path == parent || path == scope || path == run || index(path, run "/") == 1) exit 1
}' /proc/self/mountinfo || exit 1
# Default find traversal never follows symbolic links. Even a replaced run
# directory that is now a link is unlinked without visiting its target.
find "./$run" -xdev -depth -delete || exit 1
test ! -e "./$run" && test ! -L "./$run"
