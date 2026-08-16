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
option(LTKMP_USE_OPENSSL "Link against OpenSSL (enables HTTPS trackers and SSL torrents)" OFF)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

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

if(NOT LTKMP_USE_OPENSSL)
	# Stop libtorrent's CMake from picking up a host OpenSSL that we cannot
	# guarantee on Android/iOS. libtorrent falls back to its built-in SHA-1 and
	# RC4 implementations; HTTPS trackers and SSL torrents are unavailable.
	set(CMAKE_DISABLE_FIND_PACKAGE_OpenSSL ON CACHE BOOL "" FORCE)
	set(CMAKE_DISABLE_FIND_PACKAGE_GnuTLS ON CACHE BOOL "" FORCE)
	set(CMAKE_DISABLE_FIND_PACKAGE_LibGcrypt ON CACHE BOOL "" FORCE)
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

	# Release builds keep no debug info: unstripped, each Android ABI is ~86MB
	# against ~5MB stripped, and all four ship in the same AAR.
	if(ANDROID AND CMAKE_BUILD_TYPE STREQUAL "Release")
		target_link_options(libtorrent_kmp_jni PRIVATE "-s")
	endif()
endif()
