#!/usr/bin/env python3
"""Apply narrowly scoped, idempotent fixes to the pinned Termux/PRoot source."""

from __future__ import annotations

import re
import sys
from pathlib import Path


class PatchError(RuntimeError):
    pass


def replace_exact(text: str, old: str, new: str, count: int, label: str) -> str:
    actual = text.count(old)
    if actual != count:
        raise PatchError(f"{label}: expected {count} source occurrence(s), found {actual}")
    return text.replace(old, new)


def write_if_changed(path: Path, original: str, updated: str) -> bool:
    if updated == original:
        return False
    temp = path.with_suffix(path.suffix + ".patch-tmp")
    temp.write_text(updated, encoding="utf-8")
    temp.replace(path)
    return True


def patch_port_switch(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    marker = "#define SOCKETCALL_ARG_COUNT 6"

    if marker in original:
        expected = {
            "socketcall buffer size": ("SOCKETCALL_ARG_COUNT * sizeof(*socketcall_arg2)", 4),
            "IPv4 sockaddr size": ("sizeof(*in)", 4),
            "IPv6 sockaddr size": ("sizeof(*in6)", 4),
            "IPv6 non-socketcall UDP branch": ("else if(!is_socketcall && is_udp)", 1),
        }
        for label, (needle, count) in expected.items():
            actual = original.count(needle)
            if actual != count:
                raise PatchError(f"{path}: already-patched {label}: expected {count}, found {actual}")
        if any(x in original for x in ("sizeof(socketcall_arg2)", "sizeof(in)", "sizeof(in6)")):
            raise PatchError(f"{path}: stale pointer-size expression remains after patch")
        return False

    updated = replace_exact(
        original,
        "#define PORT_THRESHOLD  1024\n",
        "#define PORT_THRESHOLD  1024\n#define SOCKETCALL_ARG_COUNT 6\n",
        1,
        "port-switch constant anchor",
    )
    updated = replace_exact(
        updated, "sizeof(socketcall_arg2)", "SOCKETCALL_ARG_COUNT * sizeof(*socketcall_arg2)", 4,
        "socketcall argument buffer size",
    )
    updated = replace_exact(updated, "sizeof(in)", "sizeof(*in)", 4, "IPv4 sockaddr size")
    updated = replace_exact(updated, "sizeof(in6)", "sizeof(*in6)", 4, "IPv6 sockaddr size")
    updated = replace_exact(
        updated, "else if(is_socketcall && is_udp)", "else if(!is_socketcall && is_udp)", 1,
        "IPv6 non-socketcall UDP branch",
    )

    if any(x in updated for x in ("sizeof(socketcall_arg2)", "sizeof(in)", "sizeof(in6)")):
        raise PatchError(f"{path}: pointer-size expression remains after patch")
    return write_if_changed(path, original, updated)


def patch_sysvipc_shm(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    if "mkdtemp(socket_dir)" in original:
        if "mktemp(path)" in original or "char *socket_dir;" not in original:
            raise PatchError(f"{path}: partial/invalid temp-path patch detected")
        if original.count("rmdir(socket_dir)") < 4:
            raise PatchError(f"{path}: patched temp directory cleanup is incomplete")
        return False

    updated = original
    updated = replace_exact(
        updated,
        '#include <string.h> /* memset */\n',
        '#include <string.h> /* memset */\n#include <stdlib.h> /* mkdtemp */\n',
        1,
        "mkdtemp declaration include",
    )
    declaration_pattern = re.compile(
        r"(?m)^([ \t]*)char \*path;\n\1int socket_server_fd = socket"
    )
    updated, declaration_count = declaration_pattern.subn(
        lambda m: (
            f"{m.group(1)}char *path;\n"
            f"{m.group(1)}char *socket_dir;\n"
            f"{m.group(1)}int socket_server_fd = socket"
        ),
        updated,
    )
    if declaration_count != 1:
        raise PatchError(f"{path}: expected one shared-memory helper declaration, found {declaration_count}")

    old_start = 'path = create_temp_name(NULL, "prootshm");'
    new_start = 'socket_dir = create_temp_name(NULL, "prootshm");'
    start = updated.find(old_start)
    if start < 0 or updated.find(old_start, start + 1) >= 0:
        raise PatchError(f"{path}: expected one PRoot shared-memory temp path anchor")

    line_start = updated.rfind("\n", 0, start) + 1
    indent = updated[line_start:start]
    if indent.strip():
        raise PatchError(f"{path}: unexpected indentation before temp path anchor")
    inner = indent + "\t"
    inner2 = inner + "\t"
    end_marker = (
        'if (bind(socket_server_fd, (struct sockaddr *) &addr, sizeof(addr)) == 0) {\n'
        + inner + "break;\n"
        + indent + "}"
    )
    end = updated.find(end_marker, start)
    if end < 0 or updated.find(end_marker, end + 1) >= 0:
        raise PatchError(f"{path}: expected one shared-memory bind success block")
    end += len(end_marker)

    new_block = (
        f'{indent}socket_dir = create_temp_name(NULL, "prootshm");\n'
        f'{indent}if (socket_dir == NULL || mkdtemp(socket_dir) == NULL) {{\n'
        f'{inner}perror("proot-shm-helper: mkdtemp");\n'
        f'{inner}TALLOC_FREE(socket_dir);\n'
        f'{inner}if (i >= 64) {{\n'
        f'{inner2}close(socket_server_fd);\n'
        f'{inner2}_exit(1);\n'
        f'{inner}}}\n'
        f'{inner}continue;\n'
        f'{indent}}}\n'
        f'{indent}path = talloc_asprintf(NULL, "%s/s", socket_dir);\n'
        f'{indent}if (path == NULL) {{\n'
        f'{inner}rmdir(socket_dir);\n'
        f'{inner}TALLOC_FREE(socket_dir);\n'
        f'{inner}close(socket_server_fd);\n'
        f'{inner}_exit(1);\n'
        f'{indent}}}\n'
        f'{indent}if (strlen(path) > SYSVIPC_SHMHELPER_SOCKET_LEN) {{\n'
        f'{inner}TALLOC_FREE(path);\n'
        f'{inner}rmdir(socket_dir);\n'
        f'{inner}TALLOC_FREE(socket_dir);\n'
        f'{inner}close(socket_server_fd);\n'
        f'{inner}fprintf(stderr, "proot-shm-helper: Temporary path too long\\n");\n'
        f'{inner}_exit(1);\n'
        f'{indent}}}\n'
        f'{indent}memset(addr.sun_path, 0 , sizeof(addr.sun_path));\n'
        f'{indent}strncpy(addr.sun_path, path, sizeof(addr.sun_path));\n'
        f'{indent}if (bind(socket_server_fd, (struct sockaddr *) &addr, sizeof(addr)) == 0) {{\n'
        f'{inner}break;\n'
        f'{indent}}}'
    )
    updated = updated[:start] + new_block + updated[end:]

    old_retry = (
        f'{indent}if (i >= 64) {{\n'
        f'{inner}perror("proot-shm-helper: bind");\n'
        f'{inner}TALLOC_FREE(path);\n'
        f'{inner}close(socket_server_fd);\n'
        f'{inner}_exit(1);\n'
        f'{indent}}}\n'
        f'{indent}TALLOC_FREE(path);'
    )
    new_retry = (
        f'{indent}TALLOC_FREE(path);\n'
        f'{indent}rmdir(socket_dir);\n'
        f'{indent}TALLOC_FREE(socket_dir);\n'
        f'{indent}if (i >= 64) {{\n'
        f'{inner}perror("proot-shm-helper: bind");\n'
        f'{inner}close(socket_server_fd);\n'
        f'{inner}_exit(1);\n'
        f'{indent}}}'
    )
    updated = replace_exact(updated, old_retry, new_retry, 1, "shared-memory bind retry cleanup")

    cleanup_pattern = re.compile(r"(?m)^([ \t]*)unlink\(path\);\n\1_exit\(0\);")
    updated, cleanup_count = cleanup_pattern.subn(
        lambda m: (
            f"{m.group(1)}unlink(path);\n"
            f"{m.group(1)}rmdir(socket_dir);\n"
            f"{m.group(1)}TALLOC_FREE(path);\n"
            f"{m.group(1)}TALLOC_FREE(socket_dir);\n"
            f"{m.group(1)}_exit(0);"
        ),
        updated,
    )
    if cleanup_count != 2:
        raise PatchError(f"{path}: expected 2 helper exit cleanup sites, found {cleanup_count}")

    if "mktemp(path)" in updated or updated.count("mkdtemp(socket_dir)") != 1:
        raise PatchError(f"{path}: mktemp warning/security issue remains after patch")
    return write_if_changed(path, original, updated)


def patch_socket_unix_path(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    if 'create_temp_directory(tracee->ctx, "proot")' in original:
        if "mktemp(shorter_host_path)" in original:
            raise PatchError(f"{path}: unsafe mktemp() remains after socket path patch")
        if "talloc_reparent(tracee->ctx, binding, (char *) shorter_host_dir);" not in original:
            raise PatchError(f"{path}: private socket directory is not owned by the binding")
        return False

    updated = replace_exact(
        original,
        "\t\tchar *shorter_host_path;\n\t\tBinding *binding;",
        "\t\tchar *shorter_host_path;\n\t\tconst char *shorter_host_dir;\n\t\tBinding *binding;",
        1,
        "Unix socket path declarations",
    )
    old = (
        "\t\t/* The translated path is too long to fit the sun_path\n"
        "\t\t * array, so let's bind it to a shorter path.  */\n"
        "\t\tshorter_host_path = create_temp_name(tracee->ctx, \"proot\");\n"
        "\t\tif (shorter_host_path == NULL || strlen(shorter_host_path) > sizeof_path)\n"
        "\t\t\treturn -EINVAL;\n"
        "\n"
        "\t\t(void) mktemp(shorter_host_path);\n"
        "\n"
        "\t\tif (strlen(shorter_host_path) > sizeof_path)\n"
        "\t\t\treturn -EINVAL;"
    )
    new = (
        "\t\t/* The translated path is too long to fit the sun_path array.\n"
        "\t\t * Place the replacement socket inside a private temporary directory\n"
        "\t\t * so the pathname is unique without the unsafe mktemp() race.  */\n"
        "\t\tshorter_host_dir = create_temp_directory(tracee->ctx, \"proot\");\n"
        "\t\tif (shorter_host_dir == NULL || strlen(shorter_host_dir) + 2 > sizeof_path)\n"
        "\t\t\treturn -EINVAL;\n"
        "\t\tshorter_host_path = talloc_asprintf(tracee->ctx, \"%s/s\", shorter_host_dir);\n"
        "\t\tif (shorter_host_path == NULL)\n"
        "\t\t\treturn -ENOMEM;"
    )
    updated = replace_exact(updated, old, new, 1, "Unix socket temporary pathname creation")
    updated = replace_exact(
        updated,
        "\t\ttalloc_reparent(tracee->ctx, binding, shorter_host_path);",
        "\t\ttalloc_reparent(tracee->ctx, binding, shorter_host_path);\n"
        "\t\ttalloc_reparent(tracee->ctx, binding, (char *) shorter_host_dir);",
        1,
        "Unix socket private directory lifetime",
    )
    if "mktemp(shorter_host_path)" in updated:
        raise PatchError(f"{path}: unsafe mktemp() remains after patch")
    return write_if_changed(path, original, updated)


def patch_seccomp_resgid(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    old = "\t\telse if (sysnum == PR_setresgid)\n\t\t\tret = getresgid(&rxid_, &exid_, &sxid_);"
    new = "\t\telse\n\t\t\tret = getresgid(&rxid_, &exid_, &sxid_);"
    updated = original
    if old in updated:
        updated = replace_exact(updated, old, new, 1, "seccomp credential return assignment")
    elif new not in updated:
        raise PatchError(f"{path}: expected PR_setresuid/PR_setresgid case block not found")

    for name in ("rxid", "exid", "sxid"):
        signed = f"{name} != -1"
        unsigned = f"{name} != (gid_t) -1"
        if signed in updated:
            updated = replace_exact(updated, signed, unsigned, 1, f"{name} unsigned sentinel comparison")
        elif unsigned not in updated:
            raise PatchError(f"{path}: expected {name} sentinel comparison not found")
    return write_if_changed(path, original, updated)


def patch_seccomp_statfs(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    if "if (statfs64(path, &my_statfs64) < 0)" in original:
        if "status = statfs64(path, &my_statfs64)" in original or "\t\tint status;" in original:
            raise PatchError(f"{path}: partially applied statfs return-value patch")
        return False

    updated = replace_exact(
        original,
        "\t\tint size;\n\t\tint status;\n\t\tchar path[PATH_MAX];",
        "\t\tint size;\n\t\tchar path[PATH_MAX];",
        1,
        "statfs status declaration",
    )
    old = (
        "\t\terrno = 0;\n"
        "\t\tstatus = statfs64(path, &my_statfs64); \n"
        "\t\tif (errno != 0) {\n"
        "\t\t\tset_result_after_seccomp(tracee, -errno);\n"
        "\t\t\tbreak;\n"
        "\t\t}"
    )
    new = (
        "\t\tif (statfs64(path, &my_statfs64) < 0) {\n"
        "\t\t\tset_result_after_seccomp(tracee, -errno);\n"
        "\t\t\tbreak;\n"
        "\t\t}"
    )
    updated = replace_exact(updated, old, new, 1, "statfs64 return-value handling")
    return write_if_changed(path, original, updated)


def patch_fake_id0_permissions(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    old = (
        "\tif(uses_real) {\n"
        "\t\temulated_uid = config->ruid;\n"
        "\t\temulated_gid = config->rgid;\n"
        "\t}\n"
        "\telse\n"
        "\t\temulated_uid = config->euid;\n"
        "\t\temulated_gid = config->egid;"
    )
    new = (
        "\tif (uses_real) {\n"
        "\t\temulated_uid = config->ruid;\n"
        "\t\temulated_gid = config->rgid;\n"
        "\t} else {\n"
        "\t\temulated_uid = config->euid;\n"
        "\t\temulated_gid = config->egid;\n"
        "\t}"
    )
    if old not in original:
        if new in original:
            return False
        raise PatchError(f"{path}: expected fake_id0 real/effective identity selection block not found")
    return write_if_changed(path, original, replace_exact(original, old, new, 1, "fake_id0 identity selection braces"))


def patch_chroot_realpath(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    old = "\trealpath(path, path_host_absolute);"
    new = "\tif (realpath(path, path_host_absolute) == NULL)\n\t\treturn -errno;"
    if old not in original:
        if new in original:
            return False
        raise PatchError(f"{path}: expected chroot realpath call not found")
    return write_if_changed(path, original, replace_exact(original, old, new, 1, "chroot realpath error handling"))


def patch_ashmem_unused_parameter(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    old = (
        "int ashmem_memfd_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2)\n"
        "{\n\tswitch (event)"
    )
    new = (
        "int ashmem_memfd_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2)\n"
        "{\n\t(void) data2;\n\tswitch (event)"
    )
    if old not in original:
        if "(void) data2;" in original:
            return False
        raise PatchError(f"{path}: expected ashmem callback signature not found")
    return write_if_changed(path, original, replace_exact(original, old, new, 1, "ashmem unused callback parameter"))


def patch_cli_instrumentation(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    old = (
        "\tvoid *const pointers[] = { this_function, call_site };\n"
        "\tchar **symbols = NULL;\n"
        "\n"
        "#ifdef __GLIBC__\n"
        "\tsymbols = backtrace_symbols(pointers, 2);\n"
        "#endif"
    )
    new = (
        "\tchar **symbols = NULL;\n"
        "\n"
        "#ifndef __GLIBC__\n"
        "\t(void) this_function;\n"
        "\t(void) call_site;\n"
        "#endif\n"
        "\n"
        "#ifdef __GLIBC__\n"
        "\tvoid *const pointers[] = { this_function, call_site };\n"
        "\tsymbols = backtrace_symbols(pointers, 2);\n"
        "#endif"
    )
    if old not in original:
        if new in original:
            return False
        raise PatchError(f"{path}: expected CLI instrumentation pointer declaration not found")
    return write_if_changed(path, original, replace_exact(original, old, new, 1, "glibc-only backtrace pointer array"))


def patch_ldso_known_flag(path: Path) -> bool:
    original = path.read_text(encoding="utf-8")
    if "bool is_known = false;" not in original:
        if "#define PASSTHRU(name)" in original and "PASSTHRU(is_known," not in original:
            return False
        raise PatchError(f"{path}: expected LD_* passthrough macro and unused flag not found")

    updated = replace_exact(original, "\t\tbool is_known = false;\n", "", 1, "unused LD_* known flag")
    updated = replace_exact(
        updated,
        "#define PASSTHRU(check, name)",
        "#define PASSTHRU(name)",
        1,
        "LD_* passthrough macro signature",
    )
    updated = replace_exact(
        updated,
        "\t\t\tcheck |= true;",
        '\t\t\tif (strcmp(name, "LD_LIBRARY_PATH") == 0) has_seen_library_path = true;',
        1,
        "LD_LIBRARY_PATH tracking",
    )
    updated = replace_exact(updated, 'PASSTHRU(has_seen_library_path, "LD_LIBRARY_PATH")', 'PASSTHRU("LD_LIBRARY_PATH")', 1, "LD_LIBRARY_PATH passthrough call")
    updated, count = re.subn(r'PASSTHRU\(is_known, ("LD_[A-Z_]+")\);', r'PASSTHRU(\1);', updated)
    if count == 0:
        raise PatchError(f"{path}: no unused LD_* passthrough calls were updated")
    return write_if_changed(path, original, updated)

def main() -> int:
    if len(sys.argv) != 2:
        print(f"Usage: {Path(sys.argv[0]).name} <proot-source-root>", file=sys.stderr)
        return 64

    root = Path(sys.argv[1])
    port_switch = root / "src/extension/port_switch/port_switch.c"
    sysvipc_shm = root / "src/extension/sysvipc/sysvipc_shm.c"
    socket_unix = root / "src/syscall/socket.c"
    seccomp = root / "src/tracee/seccomp.c"
    helper_functions = root / "src/extension/fake_id0/helper_functions.c"
    chroot = root / "src/extension/fake_id0/chroot.c"
    ashmem = root / "src/extension/ashmem_memfd/ashmem_memfd.c"
    cli = root / "src/cli/cli.c"
    ldso = root / "src/execve/ldso.c"
    for source in (port_switch, sysvipc_shm, socket_unix, seccomp, helper_functions, chroot, ashmem, cli, ldso):
        if not source.is_file():
            raise PatchError(f"expected pinned PRoot source file is missing: {source}")

    changed_port = patch_port_switch(port_switch)
    changed_shm = patch_sysvipc_shm(sysvipc_shm)
    changed_socket = patch_socket_unix_path(socket_unix)
    changed_seccomp = patch_seccomp_resgid(seccomp)
    changed_statfs = patch_seccomp_statfs(seccomp)
    changed_permissions = patch_fake_id0_permissions(helper_functions)
    changed_chroot = patch_chroot_realpath(chroot)
    changed_ashmem = patch_ashmem_unused_parameter(ashmem)
    changed_cli = patch_cli_instrumentation(cli)
    changed_ldso = patch_ldso_known_flag(ldso)
    print(
        "PRoot source patches: "
        f"port_switch={'updated' if changed_port else 'already clean'}, "
        f"sysvipc_shm={'updated' if changed_shm else 'already clean'}, "
        f"socket_unix={'updated' if changed_socket else 'already clean'}, "
        f"seccomp={'updated' if changed_seccomp else 'already clean'}, "
        f"statfs={'updated' if changed_statfs else 'already clean'}, "
        f"fake_id0_permissions={'updated' if changed_permissions else 'already clean'}, "
        f"chroot_realpath={'updated' if changed_chroot else 'already clean'}, "
        f"ashmem_unused_param={'updated' if changed_ashmem else 'already clean'}, "
        f"cli_instrumentation={'updated' if changed_cli else 'already clean'}, "
        f"ldso_flag={'updated' if changed_ldso else 'already clean'}"
    )
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except PatchError as exc:
        print(f"PRoot patch failed: {exc}", file=sys.stderr)
        raise SystemExit(1)
