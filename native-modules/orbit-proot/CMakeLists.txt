# PRoot (termux/proot) with Orbit's network guard, for the terminal's Ubuntu.
# Built by build.ps1 with the Android NDK; PRoot is GPL-2.0-or-later (source: termux/proot at the
# commit pinned in build.ps1, with orbit-net.patch), talloc is LGPL-3.0-or-later.
cmake_minimum_required(VERSION 3.22)
project(orbit_proot C ASM)

set(PROOT_SRC "" CACHE PATH "termux/proot checkout with orbit-net.patch applied")
set(TALLOC_SRC "" CACHE PATH "talloc 2.4.3 source")
set(GEN_DIR "${CMAKE_BINARY_DIR}/gen")
file(MAKE_DIRECTORY "${GEN_DIR}")

# --- talloc, linked in statically -------------------------------------------------
add_library(talloc STATIC "${TALLOC_SRC}/talloc.c")
target_include_directories(talloc PUBLIC "${TALLOC_SRC}" "${CMAKE_CURRENT_SOURCE_DIR}/shim")
target_compile_definitions(talloc PRIVATE
    TALLOC_BUILD_VERSION_MAJOR=2 TALLOC_BUILD_VERSION_MINOR=4 TALLOC_BUILD_VERSION_RELEASE=3
    HAVE_CONSTRUCTOR_ATTRIBUTE=1 HAVE_GETAUXVAL=1 HAVE_SYS_AUXV_H=1 HAVE_INTPTR_T=1 HAVE_VA_COPY=1)
target_compile_options(talloc PRIVATE -O2 -w)

# --- the loader: freestanding, at a fixed address -------------------------------
add_executable(loader "${PROOT_SRC}/src/loader/loader.c" "${PROOT_SRC}/src/loader/assembly.S")
target_include_directories(loader PRIVATE "${PROOT_SRC}/src" "${GEN_DIR}")
target_compile_options(loader PRIVATE -fPIC -ffreestanding -O2)
target_link_options(loader PRIVATE -static -nostdlib
    -Wl,--no-gc-sections,--build-id=none,-Ttext=0x5400000000,--rosegment,-z,noexecstack,-z,max-page-size=16384)
set_target_properties(loader PROPERTIES OUTPUT_NAME "liboperit_loader.so")

# offset_to_pokedata_workaround, read from the built loader (loader-info.awk upstream).
add_custom_command(OUTPUT "${GEN_DIR}/loader-info.c"
    COMMAND python "${CMAKE_CURRENT_SOURCE_DIR}/loader_info.py" "${CMAKE_READELF}" $<TARGET_FILE:loader> "${GEN_DIR}/loader-info.c"
    DEPENDS loader "${CMAKE_CURRENT_SOURCE_DIR}/loader_info.py")

# --- proot ------------------------------------------------------------------------
set(P "${PROOT_SRC}/src")
set(PROOT_SOURCES
    cli/cli.c cli/proot.c cli/note.c
    execve/enter.c execve/exit.c execve/shebang.c execve/elf.c execve/ldso.c execve/auxv.c execve/aoxp.c
    path/binding.c path/glue.c path/canon.c path/f2fs-bug.c path/path.c path/proc.c path/temp.c
    syscall/seccomp.c syscall/syscall.c syscall/chain.c syscall/enter.c syscall/exit.c syscall/sysnum.c
    syscall/socket.c syscall/heap.c syscall/rlimit.c syscall/pipe_shadow.c syscall/netlink_fds.c
    tracee/tracee.c tracee/mem.c tracee/reg.c tracee/event.c tracee/seccomp.c tracee/statx.c
    ptrace/ptrace.c ptrace/user.c ptrace/wait.c
    extension/extension.c extension/ashmem_memfd/ashmem_memfd.c extension/kompat/kompat.c
    extension/fake_id0/chown.c extension/fake_id0/getsockopt.c extension/fake_id0/sendmsg.c
    extension/fake_id0/socket.c extension/fake_id0/open.c extension/fake_id0/unlink.c
    extension/fake_id0/rename.c extension/fake_id0/chmod.c extension/fake_id0/utimensat.c
    extension/fake_id0/access.c extension/fake_id0/exec.c extension/fake_id0/link.c
    extension/fake_id0/symlink.c extension/fake_id0/mk.c extension/fake_id0/stat.c
    extension/fake_id0/helper_functions.c extension/fake_id0/fake_id0.c
    extension/hidden_files/hidden_files.c extension/mountinfo/mountinfo.c
    extension/port_switch/port_switch.c
    extension/sysvipc/sysvipc.c extension/sysvipc/sysvipc_msg.c extension/sysvipc/sysvipc_sem.c
    extension/sysvipc/sysvipc_shm.c extension/link2symlink/link2symlink.c
    extension/fix_symlink_size/fix_symlink_size.c
    extension/orbit_net/orbit_net.c extension/orbit_net/relay.c extension/orbit_net/dns.c extension/orbit_net/lan.c)
list(TRANSFORM PROOT_SOURCES PREPEND "${P}/")

configure_file("${CMAKE_CURRENT_SOURCE_DIR}/build.h.in" "${GEN_DIR}/build.h")
add_executable(proot ${PROOT_SOURCES} "${GEN_DIR}/loader-info.c")
target_include_directories(proot PRIVATE "${P}" "${GEN_DIR}")
target_compile_definitions(proot PRIVATE _FILE_OFFSET_BITS=64 _GNU_SOURCE
    "PROOT_UNBUNDLE_LOADER=\"\"")
target_compile_options(proot PRIVATE -include string.h -O2 -Wall -Wextra -Wno-unused-parameter -Wno-sign-compare
    -Wno-missing-field-initializers -Wno-unused-function -Wno-implicit-fallthrough)
target_link_libraries(proot PRIVATE talloc)
target_link_options(proot PRIVATE -Wl,-z,noexecstack,-z,max-page-size=16384 -pthread)
set_target_properties(proot PROPERTIES OUTPUT_NAME "liboperit_proot.so")
