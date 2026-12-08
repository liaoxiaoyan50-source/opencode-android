#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PATCHER="${ROOT}/native/patch-proot-sources.py"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

PROOT="${TMP}/proot"
mkdir -p "${PROOT}/src/extension/port_switch" "${PROOT}/src/extension/sysvipc" "${PROOT}/src/extension/fake_id0" "${PROOT}/src/extension/ashmem_memfd" "${PROOT}/src/syscall" "${PROOT}/src/tracee" "${PROOT}/src/execve" "${PROOT}/src/cli"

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
    if(is_socketcall && is_udp) { }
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

cat > "${PROOT}/src/syscall/socket.c" <<'FIXTURE'
int translate_socketcall_enter(Tracee *tracee, word_t *address, int size)
{
	if (strlen(host_path) > sizeof_path) {
		char *shorter_host_path;
		Binding *binding;

		/* The translated path is too long to fit the sun_path
		 * array, so let's bind it to a shorter path.  */
		shorter_host_path = create_temp_name(tracee->ctx, "proot");
		if (shorter_host_path == NULL || strlen(shorter_host_path) > sizeof_path)
			return -EINVAL;

		(void) mktemp(shorter_host_path);

		if (strlen(shorter_host_path) > sizeof_path)
			return -EINVAL;

		strcpy(user_path, host_path);
		status = detranslate_path(tracee, user_path, NULL);
		if (status < 0)
			return -EINVAL;

		binding = insort_binding3(tracee, tracee->ctx, shorter_host_path, user_path);
		if (binding == NULL)
			return -EINVAL;

		talloc_reparent(tracee->ctx, binding, shorter_host_path);
		strcpy(host_path, shorter_host_path);
	}
}
FIXTURE

cat > "${PROOT}/src/tracee/seccomp.c" <<'FIXTURE'
case PR_statfs: {
		int size;
		int status;
		char path[PATH_MAX];
		struct statfs64 my_statfs64;
		errno = 0;
		status = statfs64(path, &my_statfs64); 
		if (errno != 0) {
			set_result_after_seccomp(tracee, -errno);
			break;
		}
}
		if (sysnum == PR_setresuid)
			ret = getresuid(&rxid_, &exid_, &sxid_);
		else if (sysnum == PR_setresgid)
			ret = getresgid(&rxid_, &exid_, &sxid_);
		if (ret) {
			return -EPERM;
		}
		if (rxid != rxid_ && rxid != -1)
			ret = -EPERM;
		if (exid != exid_ && exid != -1)
			ret = -EPERM;
		if (sxid != sxid_ && sxid != -1)
			ret = -EPERM;
}
FIXTURE

cat > "${PROOT}/src/extension/fake_id0/helper_functions.c" <<'FIXTURE'
int get_permissions(char *meta_path, Config *config, bool uses_real)
{
	uid_t owner, emulated_uid;
	gid_t group, emulated_gid;
	if(uses_real) {
		emulated_uid = config->ruid;
		emulated_gid = config->rgid;
	}
	else
		emulated_uid = config->euid;
		emulated_gid = config->egid;
	return emulated_gid == group;
}
FIXTURE

cat > "${PROOT}/src/extension/fake_id0/chroot.c" <<'FIXTURE'
#include <errno.h>
int handle_chroot_exit_end(void) {
	realpath(path, path_host_absolute);
	return 0;
}
FIXTURE

cat > "${PROOT}/src/extension/ashmem_memfd/ashmem_memfd.c" <<'FIXTURE'
int ashmem_memfd_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2)
{
	switch (event) {
	case INITIALIZATION:
		return 0;
	}
}
FIXTURE

cat > "${PROOT}/src/cli/cli.c" <<'FIXTURE'
void __cyg_profile_func_enter(void *this_function, void *call_site)
{
	void *const pointers[] = { this_function, call_site };
	char **symbols = NULL;

#ifdef __GLIBC__
	symbols = backtrace_symbols(pointers, 2);
#endif
}
FIXTURE

cat > "${PROOT}/src/execve/ldso.c" <<'FIXTURE'
int ldso_env_passthru(void) {
	bool has_seen_library_path = false;
	for (int i = 0; i < 1; i++) {
		bool is_known = false;
#define PASSTHRU(check, name) \
if (is_env_name(env, name)) { \
			check |= true; \
			status = resize_array_of_xpointers(argv, offset, 2); \
			write_xpointee(envp, i, ""); \
			continue; \
}
		PASSTHRU(has_seen_library_path, "LD_LIBRARY_PATH");
		PASSTHRU(is_known, "LD_PRELOAD");
		PASSTHRU(is_known, "LD_BIND_NOW");
	}
}
FIXTURE

python3 "${PATCHER}" "${PROOT}"

PORT_FILE="${PROOT}/src/extension/port_switch/port_switch.c"
SHM_FILE="${PROOT}/src/extension/sysvipc/sysvipc_shm.c"
SOCKET_FILE="${PROOT}/src/syscall/socket.c"
SECCOMP_FILE="${PROOT}/src/tracee/seccomp.c"
HELPER_FILE="${PROOT}/src/extension/fake_id0/helper_functions.c"
CHROOT_FILE="${PROOT}/src/extension/fake_id0/chroot.c"
ASHMEM_FILE="${PROOT}/src/extension/ashmem_memfd/ashmem_memfd.c"
CLI_FILE="${PROOT}/src/cli/cli.c"
LDSO_FILE="${PROOT}/src/execve/ldso.c"

python3 - "$PORT_FILE" "$SHM_FILE" "$SOCKET_FILE" "$SECCOMP_FILE" "$HELPER_FILE" "$CHROOT_FILE" "$ASHMEM_FILE" "$CLI_FILE" "$LDSO_FILE" <<'PY'
from pathlib import Path
import sys

port = Path(sys.argv[1]).read_text()
shm = Path(sys.argv[2]).read_text()
socket = Path(sys.argv[3]).read_text()
seccomp = Path(sys.argv[4]).read_text()
helper = Path(sys.argv[5]).read_text()
chroot = Path(sys.argv[6]).read_text()
ashmem = Path(sys.argv[7]).read_text()
cli = Path(sys.argv[8]).read_text()
ldso = Path(sys.argv[9]).read_text()

assert "#define SOCKETCALL_ARG_COUNT 6" in port
assert port.count("SOCKETCALL_ARG_COUNT * sizeof(*socketcall_arg2)") == 4
assert port.count("sizeof(*in)") == 4
assert port.count("sizeof(*in6)") == 4
assert "sizeof(socketcall_arg2)" not in port
assert "sizeof(in)" not in port
assert "sizeof(in6)" not in port
assert "else if(!is_socketcall && is_udp)" in port
assert "else if(is_socketcall && is_udp)" not in port

assert '#include <stdlib.h> /* mkdtemp */' in shm
assert "mkdtemp(socket_dir)" in shm
assert "mktemp(path)" not in shm
assert shm.count("rmdir(socket_dir)") >= 4
assert shm.count("unlink(path)") == 2
assert shm.count("TALLOC_FREE(socket_dir)") >= 4

assert 'create_temp_directory(tracee->ctx, "proot")' in socket
assert "mktemp(shorter_host_path)" not in socket
assert 'talloc_asprintf(tracee->ctx, "%s/s", shorter_host_dir)' in socket
assert "talloc_reparent(tracee->ctx, binding, (char *) shorter_host_dir);" in socket

assert "else if (sysnum == PR_setresgid)" not in seccomp
assert "else\n\t\t\tret = getresgid" in seccomp
assert "rxid != (gid_t) -1" in seccomp
assert "exid != (gid_t) -1" in seccomp
assert "sxid != (gid_t) -1" in seccomp
assert "if (statfs64(path, &my_statfs64) < 0)" in seccomp
assert "status = statfs64(path, &my_statfs64)" not in seccomp
assert "int status;" not in seccomp

assert "if (uses_real) {\n\t\temulated_uid = config->ruid;\n\t\temulated_gid = config->rgid;\n\t} else {\n\t\temulated_uid = config->euid;\n\t\temulated_gid = config->egid;\n\t}" in helper
assert "realpath(path, path_host_absolute) == NULL" in chroot
assert "(void) data2;" in ashmem
assert cli.index("#ifndef __GLIBC__") < cli.index("(void) this_function;") < cli.index("#ifdef __GLIBC__") < cli.index("void *const pointers[]")
assert "(void) call_site;" in cli
assert "bool is_known = false;" not in ldso
assert "#define PASSTHRU(name)" in ldso
assert "PASSTHRU(is_known," not in ldso
assert 'if (strcmp(name, "LD_LIBRARY_PATH") == 0) has_seen_library_path = true;' in ldso
print("PASS: pinned PRoot correctness and warning patches")
PY

# Reapplying the source patch is a no-op and must not damage already patched files.
python3 "${PATCHER}" "${PROOT}"
echo "PASS: PRoot source patches are idempotent"
