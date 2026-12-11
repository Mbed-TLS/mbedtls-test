#!/usr/bin/env bash
# Copyright The Mbed TLS Contributors
# SPDX-License-Identifier: Apache-2.0 OR GPL-2.0-or-later

set -eu

usage() {
    cat <<'HELP'
Usage: run_coverity.sh [OPTIONS] MOUNT_DIR DOCKER_IMAGE_TAG
Run Coverity in Docker; capture only unless --upload is supplied.

  --email ADDRESS     Override mbed-tls-security@lists.trustedfirmware.org
  --upload            Submit the captured build to Coverity
  --interactive       Open a shell and print the command to run manually
  --python COMMAND    Python inside the image (default: python3)
  -h, --help          Show help

Export COVERITY_TOKEN before running. MOUNT_DIR is an Mbed TLS checkout.
It is mounted at /var/lib/ws, also used as the working directory and HOME.
Results are saved in MOUNT_DIR/coverity-results.
DOCKER and COVERITY_PYTHON can override the Docker and Python executables.
HELP
}

fail() { echo "Error: $*" >&2; exit 1; }

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
infra_dir=$(cd -- "$script_dir/../.." && pwd -P)
image=
python=${COVERITY_PYTHON:-python3}
docker=${DOCKER:-docker}
upload=false
interactive=false
email=mbed-tls-security@lists.trustedfirmware.org
source_dir=
while [ "$#" -gt 0 ]; do
    case "$1" in
        --python|--email)
            [ "$#" -ge 2 ] && [ -n "$2" ] || fail "$1 requires a value"
            case "$1" in
                --python) python=$2 ;;
                --email) email=$2 ;;
            esac
            shift 2 ;;
        --upload) upload=true; shift ;;
        --interactive) interactive=true; shift ;;
        -h|--help) usage; exit 0 ;;
        -*) fail "unknown option: $1" ;;
        *) if [ -z "$source_dir" ]; then source_dir=$1
           elif [ -z "$image" ]; then image=$1
           else fail 'expected MOUNT_DIR and DOCKER_IMAGE_TAG'
           fi
           shift ;;
    esac
done

[ -n "${COVERITY_TOKEN:-}" ] || fail 'export a nonempty COVERITY_TOKEN first'
[ -n "$source_dir" ] && [ -n "$image" ] || fail 'MOUNT_DIR and DOCKER_IMAGE_TAG are required'
source_dir=$(cd -- "$source_dir" && pwd -P)
[ -f "$infra_dir/coverity/push_coverity_scan.py" ] || fail 'submission script not found in this checkout'
[ -f "$source_dir/CMakeLists.txt" ] && [ -d "$source_dir/include/mbedtls" ] ||
    fail 'MOUNT_DIR must be an Mbed TLS source checkout'

# Allocate a terminal only for the interactive shell.
docker_args=(run --rm -i --user "$(id -u):$(id -g)"
    -e COVERITY_TOKEN -e HOME=/var/lib/ws
    -v "$source_dir:/var/lib/ws"
    -v "$infra_dir/coverity/push_coverity_scan.py:/tmp/push_coverity_scan.py:ro"
    -w /var/lib/ws --entrypoint /bin/bash)
if $interactive; then
    docker_args+=(-t)
fi

# Arguments are passed as separate argv entries, never interpolated into shell code.
container_script='
set -eu
python=$1
interactive=$2
shift 2
coverity_push=/tmp/push_coverity_scan.py
case "$(uname -s):$(uname -m)" in
    Linux:x86_64|Linux:amd64) coverity_os=linux64 ;;
    Linux:aarch64|Linux:arm64) coverity_os=linux-ARM64 ;;
    *) echo "Error: a Linux AMD64 or ARM64 container is required" >&2; exit 1 ;;
esac
echo "Coverity: preparing Python environment ($coverity_os)"
export PYTHONNOUSERSITE=1
venv_dir=$(mktemp -d)
"$python" -m venv --system-site-packages --without-pip "$venv_dir"
export PATH="$venv_dir/bin:$PATH"
python="$venv_dir/bin/python"
echo "Coverity: installing Mbed TLS Python requirements"
"$python" scripts/min_requirements.py
echo "Coverity: installing requests"
"$python" -m pip install requests
command=("$python" -u "$coverity_push" --verbose --backupdir /var/lib/ws/coverity-results "$@" --os "$coverity_os" /var/lib/ws)
if [ "$interactive" = true ]; then
    printf "Run this command when ready:\n"
    printf "%q " "${command[@]}"
    printf "\n"
    exec /bin/bash
fi
echo "Coverity: starting capture (upload only if requested)"
exec "${command[@]}"
'
submission_args=(--email "$email")
if ! $upload; then
    submission_args+=(--no-upload)
fi
exec "$docker" "${docker_args[@]}" "$image" -c "$container_script" \
    coverity-wrapper "$python" "$interactive" "${submission_args[@]}"
