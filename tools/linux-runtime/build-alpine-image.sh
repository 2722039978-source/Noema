#!/usr/bin/env bash
set -euo pipefail

runtime_tools=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
exec "${NOEMA_PYTHON:-python3}" -B "$runtime_tools/build-alpine.py" "$@"
