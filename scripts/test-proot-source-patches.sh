#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PATCHER="${ROOT}/native/patch-proot-sources.py"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

PROOT="${TMP}/proot"
mkdir -p "${PROOT}/src/extension/port_switch" "${PROOT}/src/extension/sysvipc"

cat > "${PROOT}/src/extension/port_switch/port_switch.c" <<'FIXTURE'
#define PORT_THRESHOLD  1024
void fixture(long socketcall_arg2[], struct sockaddr_in *in, struct sockaddr_in6 *in6) {
    write_data(tracee, socketcall_arg2, sizeof(socketcall_arg2));
    write_data(tracee, socketcall_arg2, sizeof(socketcall_arg2));
    write_data(tracee, socketcall_arg2, sizeof(socketcall_arg2));
    write_data(tracee, socketcall_arg2, sizeof(socketcall_arg2));
    write_data(tracee, in, sizeof(in));
    write_data(tracee, in, sizeof(in));
    write_data(tracee, in, sizeof(in));
    write_data(tracee, in, sizeof(in));
    write_data(tracee, in6, sizeof(in6));
    write_data(tracee, in6, sizeof(in6));
    write_data(tracee, in6, sizeof(in6));
    write_data(tracee, in6, sizeof(in6));
    else if(is_socketcall && is_udp)
        write_data(tracee, peek_reg(tracee, CURRENT, SYSARG_5), in6, sizeof(in6));
}
FIXTURE

cat > "${PROOT}/src/extension/sysvipc/sysvipc_shm.c" <<'FIXTURE'
#include <unistd.h>
#include <string.h> /* memset */

void sysvipc_shm_helper_main() {
    char *path;
    int socket_server_fd = socket(AF_UNIX, SOCK_SEQPACKET, 0);
    struct sockaddr_un addr = {
        .sun_family = AF_UNIX
    };
    for (int i = 0;; i++) {
        path = create_temp_name(NULL, "prootshm");
        (void) mktemp(path);

        if (strlen(path) > SYSVIPC_SHMHELPER_SOCKET_LEN) {
            close(socket_server_fd);
            fprintf(stderr, "proot-shm-helper: Temporary path too long\\n");
            _exit(1);
        }

        memset(addr.sun_path, 0 , sizeof(addr.sun_path));
        strncpy(addr.sun_path, path, sizeof(addr.sun_path));

        if (bind(socket_server_fd, (struct sockaddr *) &addr, sizeof(addr)) == 0) {
            break;
        }

        if (i >= 64) {
            perror("proot-shm-helper: bind");
            TALLOC_FREE(path);
            close(socket_server_fd);
            _exit(1);
        }
        TALLOC_FREE(path);
    }

    if (listen(socket_server_fd, 1) < 0) {
        perror("proot-shm-helper: listen");
        unlink(path);
        _exit(0);
    }

    write(1, addr.sun_path, SYSVIPC_SHMHELPER_SOCKET_LEN);
    unlink(path);
    _exit(0);
}
FIXTURE

python3 "${PATCHER}" "${PROOT}"

PORT_FILE="${PROOT}/src/extension/port_switch/port_switch.c"
SHM_FILE="${PROOT}/src/extension/sysvipc/sysvipc_shm.c"

python3 - "$PORT_FILE" "$SHM_FILE" <<'PY'
from pathlib import Path
import sys

port = Path(sys.argv[1]).read_text()
shm = Path(sys.argv[2]).read_text()

assert "#define SOCKETCALL_ARG_COUNT 6" in port
assert port.count("SOCKETCALL_ARG_COUNT * sizeof(*socketcall_arg2)") == 4
assert port.count("sizeof(*in)") == 4
assert port.count("sizeof(*in6)") == 4
assert "sizeof(socketcall_arg2)" not in port
assert "sizeof(in)" not in port
assert "sizeof(in6)" not in port
assert "else if(!is_socketcall && is_udp)" in port
assert "else if(is_socketcall && is_udp)\n        write_data(tracee, peek_reg(tracee, CURRENT, SYSARG_5)" not in port

assert '#include <stdlib.h> /* mkdtemp */' in shm
assert "mkdtemp(socket_dir)" in shm
assert "mktemp(path)" not in shm
assert "rmdir(socket_dir)" in shm
assert shm.count("unlink(path)") == 2
print("PASS: pinned PRoot warning/security patches")
PY

# The patcher must be idempotent for KEEP_BUILD=1 builds.
python3 "${PATCHER}" "${PROOT}"
echo "PASS: PRoot source patches are idempotent"
