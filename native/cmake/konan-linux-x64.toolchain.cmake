# Builds against Kotlin/Native's own Linux toolchain.
#
# Kotlin/Native does not link linuxX64 binaries against the host's glibc. It
# ships a self-contained sysroot (GCC 8.3 / glibc 2.19) and links with its own
# lld. A libtorrent built by the host compiler therefore fails to link with
# undefined symbols like __isoc23_strtol, pthread_cond_clockwait or
# std::__throw_bad_array_new_length -- all things that exist in a modern glibc
# and libstdc++ but not in Konan's.
#
# Building the static archive with the same compiler, sysroot and standard
# library that Konan links against removes the mismatch at the source.
#
# The build script passes KONAN_LLVM_HOME and KONAN_GCC_TOOLCHAIN.

set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR x86_64)

if(NOT DEFINED KONAN_LLVM_HOME)
	set(KONAN_LLVM_HOME $ENV{KONAN_LLVM_HOME})
endif()
if(NOT DEFINED KONAN_GCC_TOOLCHAIN)
	set(KONAN_GCC_TOOLCHAIN $ENV{KONAN_GCC_TOOLCHAIN})
endif()

if(NOT KONAN_LLVM_HOME OR NOT KONAN_GCC_TOOLCHAIN)
	message(FATAL_ERROR
		"KONAN_LLVM_HOME and KONAN_GCC_TOOLCHAIN must be set. "
		"native/build.sh discovers them under ~/.konan/dependencies.")
endif()

set(KONAN_SYSROOT "${KONAN_GCC_TOOLCHAIN}/x86_64-unknown-linux-gnu/sysroot")

set(CMAKE_C_COMPILER   "${KONAN_LLVM_HOME}/bin/clang")
set(CMAKE_CXX_COMPILER "${KONAN_LLVM_HOME}/bin/clang++")

# CMake would otherwise pick llvm-ar and llvm-ranlib from next to the compiler,
# but Konan's LLVM bundle ships llvm-ar without llvm-ranlib, so the archive step
# fails with "no such file or directory". Without LTO clang emits ordinary ELF
# objects, so the host binutils handle them correctly -- pin them explicitly so
# the auto-detection does not run.
find_program(LTKMP_HOST_AR NAMES ar REQUIRED)
find_program(LTKMP_HOST_RANLIB NAMES ranlib REQUIRED)
set(CMAKE_AR     "${LTKMP_HOST_AR}"     CACHE FILEPATH "archiver" FORCE)
set(CMAKE_RANLIB "${LTKMP_HOST_RANLIB}" CACHE FILEPATH "ranlib" FORCE)

set(KONAN_TARGET_FLAGS
	"--target=x86_64-unknown-linux-gnu --sysroot=${KONAN_SYSROOT} --gcc-toolchain=${KONAN_GCC_TOOLCHAIN}")

set(CMAKE_C_FLAGS_INIT   "${KONAN_TARGET_FLAGS}")
set(CMAKE_CXX_FLAGS_INIT "${KONAN_TARGET_FLAGS}")

# Only a static archive is produced here, so nothing is linked; the try-compile
# CMake runs during configuration would need a full link, which is why the test
# is switched to compiling a static library instead.
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)

# Headers and libraries are looked up inside the sysroot, never on the host --
# picking up the host's glibc headers here is exactly the mistake this toolchain
# exists to prevent. CMakeLists.txt adds the Boost tree as the one exception.
set(CMAKE_FIND_ROOT_PATH "${KONAN_SYSROOT}")

set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE ONLY)
