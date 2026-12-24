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
option(LTKMP_USE_OPENSSL "Link against OpenSSL (enables HTTPS trackers and SSL torrents)" ON)

# Where build-openssl.sh left the static OpenSSL for this target.
set(LTKMP_OPENSSL_ROOT "" CACHE PATH "Prefix of the OpenSSL built for this target")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# One section per function throughout, so --gc-sections at link time can drop
# everything unreachable. Worth it because statically linking OpenSSL and
# libtorrent pulls in far more than the shim actually calls.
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
# WebTorrent (libtorrent >= 2.1): BitTorrent over WebRTC data channels, built on
# libdatachannel, which libtorrent adds as its own subdirectory. Its WebRTC peers
# are signalled through WebSocket trackers. libtorrent defaults it on; it is set
# here so the choice is visible, and so a consumer can see what it is linking.
set(webtorrent ON CACHE BOOL "" FORCE)

# ---------------------------------------------------------------------------
# OpenSSL
# ---------------------------------------------------------------------------
# Built from source per target by build-openssl.sh, never taken from the host:
# Android and iOS have no linkable system OpenSSL, and using one where it
# happens to exist would leave HTTPS trackers working on desktop and silently
# failing on mobile.
if(LTKMP_USE_OPENSSL)
	if(NOT LTKMP_OPENSSL_ROOT AND DEFINED ENV{LTKMP_OPENSSL_ROOT})
		set(LTKMP_OPENSSL_ROOT $ENV{LTKMP_OPENSSL_ROOT})
	endif()

	if(NOT LTKMP_OPENSSL_ROOT)
		message(FATAL_ERROR
			"LTKMP_USE_OPENSSL is ON but LTKMP_OPENSSL_ROOT is not set. "
			"Run native/build-openssl.sh for this target first, or configure "
			"with -DLTKMP_USE_OPENSSL=OFF to build without TLS.")
	endif()
	if(NOT EXISTS "${LTKMP_OPENSSL_ROOT}/lib/libssl.a")
		message(FATAL_ERROR
			"No static OpenSSL at ${LTKMP_OPENSSL_ROOT}/lib/libssl.a. "
			"Run native/build-openssl.sh for this target.")
	endif()

	# Written to the cache so FindOpenSSL's find_library/find_path calls are
	# no-ops. Left as plain variables it still consults pkg-config and can
	# resolve the *host* OpenSSL on a desktop build -- which happens to work on
	# Linux and would quietly produce a mismatched binary anywhere else.
	set(OPENSSL_ROOT_DIR "${LTKMP_OPENSSL_ROOT}" CACHE PATH "" FORCE)
	set(OPENSSL_USE_STATIC_LIBS ON CACHE BOOL "" FORCE)
	set(OPENSSL_INCLUDE_DIR "${LTKMP_OPENSSL_ROOT}/include" CACHE PATH "" FORCE)
	set(OPENSSL_CRYPTO_LIBRARY "${LTKMP_OPENSSL_ROOT}/lib/libcrypto.a" CACHE FILEPATH "" FORCE)
	set(OPENSSL_SSL_LIBRARY "${LTKMP_OPENSSL_ROOT}/lib/libssl.a" CACHE FILEPATH "" FORCE)
	list(APPEND CMAKE_FIND_ROOT_PATH "${LTKMP_OPENSSL_ROOT}")

	# FindOpenSSL still runs pkg_check_modules(openssl) even with the paths above,
	# and for static libraries it links whatever the .pc file's Libs.private lists.
	# Left to the host's pkg-config, that is the *host* OpenSSL's dependencies --
	# Ubuntu's names -l:libjitterentropy.a and -lzstd -- which an Android or iOS
	# link cannot find. Only the .pc files of the OpenSSL built for this target
	# are visible from here on.
	set(ENV{PKG_CONFIG_LIBDIR} "${LTKMP_OPENSSL_ROOT}/lib/pkgconfig")
	set(ENV{PKG_CONFIG_PATH} "")
	set(ENV{PKG_CONFIG_SYSROOT_DIR} "")

	set(CMAKE_DISABLE_FIND_PACKAGE_GnuTLS ON CACHE BOOL "" FORCE)
	set(CMAKE_DISABLE_FIND_PACKAGE_LibGcrypt ON CACHE BOOL "" FORCE)
	message(STATUS "libtorrent-kmp: OpenSSL from ${LTKMP_OPENSSL_ROOT}")
else()
	# libtorrent falls back to its built-in SHA-1; peer encryption still works
	# (pe_crypto.cpp carries its own RC4), but HTTPS trackers, HTTPS web seeds
	# and SSL torrents are unavailable.
	set(CMAKE_DISABLE_FIND_PACKAGE_OpenSSL ON CACHE BOOL "" FORCE)
	set(CMAKE_DISABLE_FIND_PACKAGE_GnuTLS ON CACHE BOOL "" FORCE)
	set(CMAKE_DISABLE_FIND_PACKAGE_LibGcrypt ON CACHE BOOL "" FORCE)
	message(STATUS "libtorrent-kmp: building without TLS (LTKMP_USE_OPENSSL=OFF)")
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

# WebTorrent's libraries are EXCLUDE_FROM_ALL and reach libtorrent_c only through
# torrent-rasterbar's private link, which builds them for the JNI library's link
# but not for a static-only build. Kotlin/Native merges their archives into
# libtorrent_kmp.a (build.sh, build-ios.sh), so build them either way.
foreach(rtc_target datachannel-static juice-static usrsctp)
	if(TARGET ${rtc_target})
		add_dependencies(libtorrent_c ${rtc_target})
	endif()
endforeach()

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
	# against a few MB stripped, and all four ship in the same AAR.
	if(ANDROID AND CMAKE_BUILD_TYPE STREQUAL "Release")
		target_link_options(libtorrent_kmp_jni PRIVATE "-s")

		# Statically linking OpenSSL pulls in far more of libcrypto than
		# libtorrent calls. Emitting one section per function and letting the
		# linker drop the unreachable ones claws most of that back. Safe here
		# because the only entry points that must survive are the JNIEXPORT
		# ones, which are referenced from the dynamic symbol table.
		target_compile_options(libtorrent_kmp_jni PRIVATE -ffunction-sections -fdata-sections)
		target_link_options(libtorrent_kmp_jni PRIVATE "-Wl,--gc-sections")
	endif()
endif()
