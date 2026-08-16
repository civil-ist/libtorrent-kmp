cmake_minimum_required(VERSION 3.16.0)

# Superbuild for libtorrent-kmp.
#
# Builds three things:
#   1. libtorrent itself (from the `libtorrent/` submodule) as a static library
#   2. `libtorrent_c`  -- the C ABI shim that both cinterop and JNI consume
#   3. `libtorrent_kmp_jni` -- the JNI bridge (only when LTKMP_BUILD_JNI=ON)
#
# The shim is compiled as C++ but exposes a pure C ABI, because Kotlin/Native's
# cinterop cannot parse C++ headers.

project(libtorrent_kmp CXX)

option(LTKMP_BUILD_JNI "Build the JNI bridge shared library" OFF)
option(LTKMP_USE_TLS "Link against BoringSSL (enables HTTPS trackers and SSL torrents)" ON)

# Where build-boringssl.sh left the static BoringSSL for this target.
set(LTKMP_TLS_ROOT "" CACHE PATH "Prefix of the BoringSSL built for this target")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# One section per function throughout, so --gc-sections at link time can drop
# everything unreachable. Worth it because statically linking a TLS stack and
# libtorrent pulls in far more than the shim actually calls. BoringSSL is built
# with the same flags (see build-boringssl.sh).
if(NOT MSVC)
	add_compile_options(-ffunction-sections -fdata-sections)
endif()

if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
	set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
endif()

# ---------------------------------------------------------------------------
# Boost (header-only for libtorrent >= 1.69)
# ---------------------------------------------------------------------------
# BOOST_ROOT is supplied by the build scripts (see fetch-boost.sh). We only need
# headers, so the same tree works for every target including cross-compiles.
if(DEFINED ENV{BOOST_ROOT} AND NOT DEFINED BOOST_ROOT)
	set(BOOST_ROOT $ENV{BOOST_ROOT})
endif()
if(BOOST_ROOT)
	set(Boost_NO_SYSTEM_PATHS ON)
	set(BOOST_INCLUDEDIR "${BOOST_ROOT}")
	# Cross-compiling toolchains (the NDK's, Apple's, and the Kotlin/Native one
	# in cmake/) confine header lookups to their sysroot, which would hide a
	# Boost tree living outside it. Boost is header-only and its location is
	# explicit, so it is safe to make this one exception.
	list(APPEND CMAKE_FIND_ROOT_PATH "${BOOST_ROOT}")
endif()

# ---------------------------------------------------------------------------
# libtorrent
# ---------------------------------------------------------------------------
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(build_tests OFF CACHE BOOL "" FORCE)
set(build_examples OFF CACHE BOOL "" FORCE)
set(build_tools OFF CACHE BOOL "" FORCE)
set(python-bindings OFF CACHE BOOL "" FORCE)
set(dht ON CACHE BOOL "" FORCE)
set(encryption ON CACHE BOOL "" FORCE)
set(exceptions ON CACHE BOOL "" FORCE)
set(deprecated-functions OFF CACHE BOOL "" FORCE)

# ---------------------------------------------------------------------------
# TLS (BoringSSL)
# ---------------------------------------------------------------------------
# Built from source per target by build-boringssl.sh, never taken from the
# host: Android and iOS have no linkable system TLS library, and using one
# where it happens to exist would leave HTTPS trackers working on desktop and
# silently failing on mobile.
#
# BoringSSL installs an OpenSSL-shaped prefix, so libtorrent's own
# find_package(OpenSSL) resolves it unmodified.
if(LTKMP_USE_TLS)
	if(NOT LTKMP_TLS_ROOT AND DEFINED ENV{LTKMP_TLS_ROOT})
		set(LTKMP_TLS_ROOT $ENV{LTKMP_TLS_ROOT})
	endif()

	if(NOT LTKMP_TLS_ROOT)
		message(FATAL_ERROR
			"LTKMP_USE_TLS is ON but LTKMP_TLS_ROOT is not set. "
			"Run native/build-boringssl.sh for this target first, or configure "
			"with -DLTKMP_USE_TLS=OFF to build without TLS.")
	endif()
	if(NOT EXISTS "${LTKMP_TLS_ROOT}/lib/libssl.a")
		message(FATAL_ERROR
			"No static BoringSSL at ${LTKMP_TLS_ROOT}/lib/libssl.a. "
			"Run native/build-boringssl.sh for this target.")
	endif()

	# Written to the cache so FindOpenSSL's find_library/find_path calls are
	# no-ops. Left as plain variables it still consults pkg-config and can
	# resolve the *host* OpenSSL on a desktop build -- which would silently mix
	# two different TLS stacks.
	set(OPENSSL_ROOT_DIR "${LTKMP_TLS_ROOT}" CACHE PATH "" FORCE)
	set(OPENSSL_USE_STATIC_LIBS ON CACHE BOOL "" FORCE)
	set(OPENSSL_INCLUDE_DIR "${LTKMP_TLS_ROOT}/include" CACHE PATH "" FORCE)
	set(OPENSSL_CRYPTO_LIBRARY "${LTKMP_TLS_ROOT}/lib/libcrypto.a" CACHE FILEPATH "" FORCE)
	set(OPENSSL_SSL_LIBRARY "${LTKMP_TLS_ROOT}/lib/libssl.a" CACHE FILEPATH "" FORCE)
	list(APPEND CMAKE_FIND_ROOT_PATH "${LTKMP_TLS_ROOT}")

	set(CMAKE_DISABLE_FIND_PACKAGE_GnuTLS ON CACHE BOOL "" FORCE)
	set(CMAKE_DISABLE_FIND_PACKAGE_LibGcrypt ON CACHE BOOL "" FORCE)
	message(STATUS "libtorrent-kmp: BoringSSL from ${LTKMP_TLS_ROOT}")
else()
	# libtorrent falls back to its built-in SHA-1; peer encryption still works
	# (pe_crypto.cpp carries its own RC4), but HTTPS trackers, HTTPS web seeds
	# and SSL torrents are unavailable.
	set(CMAKE_DISABLE_FIND_PACKAGE_OpenSSL ON CACHE BOOL "" FORCE)
	set(CMAKE_DISABLE_FIND_PACKAGE_GnuTLS ON CACHE BOOL "" FORCE)
	set(CMAKE_DISABLE_FIND_PACKAGE_LibGcrypt ON CACHE BOOL "" FORCE)
	message(STATUS "libtorrent-kmp: building without TLS (LTKMP_USE_TLS=OFF)")
endif()

add_subdirectory(libtorrent EXCLUDE_FROM_ALL)

# libtorrent compiles with -Weverything/-Wall under Clang/GCC; those warnings are
# about libtorrent's own code and only add noise to our build logs.
if(TARGET torrent-rasterbar)
	target_compile_options(torrent-rasterbar PRIVATE -w)
endif()

# ---------------------------------------------------------------------------
# The C ABI shim
# ---------------------------------------------------------------------------
add_library(libtorrent_c STATIC
	${CMAKE_CURRENT_LIST_DIR}/c/src/libtorrent_c.cpp
)

target_include_directories(libtorrent_c PUBLIC
	${CMAKE_CURRENT_LIST_DIR}/c/include
)

target_link_libraries(libtorrent_c PUBLIC torrent-rasterbar)

set_target_properties(libtorrent_c PROPERTIES
	OUTPUT_NAME "libtorrent_c"
	PREFIX ""
	CXX_VISIBILITY_PRESET default
)

# ---------------------------------------------------------------------------
# The JNI bridge (JVM desktop + Android)
# ---------------------------------------------------------------------------
if(LTKMP_BUILD_JNI)
	add_library(libtorrent_kmp_jni SHARED
		${CMAKE_CURRENT_LIST_DIR}/c/src/libtorrent_jni.cpp
	)

	target_link_libraries(libtorrent_kmp_jni PRIVATE libtorrent_c)

	set_target_properties(libtorrent_kmp_jni PROPERTIES
		OUTPUT_NAME "torrent_kmp_jni"
		CXX_VISIBILITY_PRESET hidden
	)

	if(ANDROID)
		# The NDK ships its own JNI headers on the default include path.
		target_link_libraries(libtorrent_kmp_jni PRIVATE log)
	else()
		find_package(JNI REQUIRED)
		target_include_directories(libtorrent_kmp_jni PRIVATE ${JNI_INCLUDE_DIRS})
		if(APPLE)
			set_target_properties(libtorrent_kmp_jni PROPERTIES SUFFIX ".dylib")
		endif()
	endif()

	# Do not re-export libtorrent's symbols from the JNI object; only the
	# JNIEXPORT-annotated entry points need to be visible. This keeps the
	# dynamic symbol table small and avoids clashing with any other copy of
	# libtorrent an application might load.
	if(NOT APPLE AND NOT WIN32)
		target_link_options(libtorrent_kmp_jni PRIVATE
			"-Wl,--exclude-libs,ALL"
		)
	endif()

	# Release builds keep no debug info: unstripped each Android ABI runs to
	# tens of MB, and all four ship in the same AAR. --gc-sections then drops
	# the parts of BoringSSL and libtorrent that nothing reaches; safe because
	# the only entry points that must survive are the JNIEXPORT ones, which are
	# referenced from the dynamic symbol table.
	if(ANDROID AND CMAKE_BUILD_TYPE STREQUAL "Release")
		target_link_options(libtorrent_kmp_jni PRIVATE "-s" "-Wl,--gc-sections")
	endif()
endif()
