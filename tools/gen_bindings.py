#!/usr/bin/env python3
"""
Generates the low-level binding layer from a single specification.

The same ~150 C entry points have to be described three times -- as Kotlin
`expect` declarations, as JNI functions for JVM/Android, and as cinterop calls
for Kotlin/Native. Hand-writing all three is where a binding rots: one side
gains a parameter, the others silently disagree, and the failure shows up as a
crash at runtime rather than a compile error. Generating them from the spec
below keeps them provably in step.

Run from the repository root after changing SPEC or libtorrent_c.h:

    python3 tools/gen_bindings.py

Outputs (all committed to the repository):
    native/c/src/libtorrent_jni.cpp
    library/src/commonMain/kotlin/ac/cinema/libtorrent/internal/Native.kt
    library/src/jvmMain/kotlin/ac/cinema/libtorrent/internal/Native.jvm.kt
    library/src/androidMain/kotlin/ac/cinema/libtorrent/internal/Native.android.kt
    library/src/nativeMain/kotlin/ac/cinema/libtorrent/internal/Native.native.kt
"""

import os
import re

# --- type model -------------------------------------------------------------
#
# Each parameter/return type maps onto four representations: Kotlin, JNI's C
# type, the C shim's type, and the glue needed to convert between them.
#
#   ptr        opaque handle          Kotlin Long   <-> void*
#   int/long   scalars                Kotlin Int/Long
#   bool       0/1                    Kotlin Boolean
#   str        NUL-terminated in      Kotlin String?
#   strOut     owned char*, freed     Kotlin String?
#   bytes      buffer in              Kotlin ByteArray?
#   bytesOut   owned uint8_t*, freed  Kotlin ByteArray?
#   u64        uint64_t               Kotlin Long (converted at the boundary)
#   i64Array   fills int64_t[]        Kotlin LongArray   (needs `count`)
#   u8Array    fills uint8_t[]        Kotlin ByteArray   (needs `count`)
#   hash20/32  fixed-size hash out    Kotlin ByteArray?  (null when absent)

PKG = "ac.cinema.libtorrent.internal"
JNI_PREFIX = "Java_ac_cinema_libtorrent_internal_Native_"

# (kotlinName, cName, ret, params)
# params: list of (name, type). `bytes` contributes one Kotlin param but two C
# arguments (pointer + length).
SPEC = [
    # ---- library info / errors ----
    ("versionString",        "lt_version_string",        "constStr", []),
    ("versionNum",           "lt_version_num",           "int",      []),
    ("hasSsl",               "lt_has_ssl",               "bool",     []),
    ("lastErrorCode",        "lt_last_error_code",       "int",      []),
    ("lastErrorMessage",     "lt_last_error_message",    "constStr", []),
    ("clearError",           "lt_clear_error",           "void",     []),

    # ---- settings ----
    ("settingsCreate",       "lt_settings_create",       "ptr",      []),
    ("settingsDestroy",      "lt_settings_destroy",      "void",     [("s", "ptr")]),
    ("settingByName",        "lt_setting_by_name",       "int",      [("name", "str")]),
    ("settingName",          "lt_setting_name",          "constStr", [("setting", "int")]),
    ("settingType",          "lt_setting_type",          "int",      [("setting", "int")]),
    ("settingsSetInt",       "lt_settings_set_int",      "void",     [("s", "ptr"), ("setting", "int"), ("value", "int")]),
    ("settingsSetBool",      "lt_settings_set_bool",     "void",     [("s", "ptr"), ("setting", "int"), ("value", "bool")]),
    ("settingsSetStr",       "lt_settings_set_str",      "void",     [("s", "ptr"), ("setting", "int"), ("value", "str")]),
    ("settingsGetInt",       "lt_settings_get_int",      "int",      [("s", "ptr"), ("setting", "int")]),
    ("settingsGetBool",      "lt_settings_get_bool",     "bool",     [("s", "ptr"), ("setting", "int")]),
    ("settingsGetStr",       "lt_settings_get_str",      "strOut",   [("s", "ptr"), ("setting", "int")]),

    # ---- session ----
    ("sessionCreate",        "lt_session_create",        "ptr",      [("settings", "ptr")]),
    ("sessionCreateFromState", "lt_session_create_from_state", "ptr", [("state", "bytes"), ("overrides", "ptr")]),
    ("sessionDestroy",       "lt_session_destroy",       "void",     [("s", "ptr")]),
    ("sessionPause",         "lt_session_pause",         "void",     [("s", "ptr")]),
    ("sessionResume",        "lt_session_resume",        "void",     [("s", "ptr")]),
    ("sessionIsPaused",      "lt_session_is_paused",     "bool",     [("s", "ptr")]),
    ("sessionIsValid",       "lt_session_is_valid",      "bool",     [("s", "ptr")]),
    ("sessionApplySettings", "lt_session_apply_settings", "void",    [("s", "ptr"), ("settings", "ptr")]),
    ("sessionGetSettings",   "lt_session_get_settings",  "ptr",      [("s", "ptr")]),
    ("sessionListenPort",    "lt_session_listen_port",   "int",      [("s", "ptr")]),
    ("sessionIsListening",   "lt_session_is_listening",  "bool",     [("s", "ptr")]),
    ("sessionSslListenPort", "lt_session_ssl_listen_port", "int",    [("s", "ptr")]),
    ("sessionPostTorrentUpdates", "lt_session_post_torrent_updates", "void", [("s", "ptr")]),
    ("sessionPostSessionStats",   "lt_session_post_session_stats",   "void", [("s", "ptr")]),
    ("sessionPostDhtStats",       "lt_session_post_dht_stats",       "void", [("s", "ptr")]),
    ("sessionIsDhtRunning",  "lt_session_is_dht_running", "bool",    [("s", "ptr")]),
    ("sessionAddDhtNode",    "lt_session_add_dht_node",  "void",     [("s", "ptr"), ("host", "str"), ("port", "int")]),
    ("sessionSaveState",     "lt_session_save_state",    "bytesOut", [("s", "ptr")]),
    ("sessionAddTorrent",    "lt_session_add_torrent",   "ptr",      [("s", "ptr"), ("params", "ptr")]),
    ("sessionAsyncAddTorrent", "lt_session_async_add_torrent", "void", [("s", "ptr"), ("params", "ptr")]),
    ("sessionRemoveTorrent", "lt_session_remove_torrent", "void",    [("s", "ptr"), ("t", "ptr"), ("deleteFiles", "bool")]),
    ("sessionFindTorrent",   "lt_session_find_torrent",  "ptr",      [("s", "ptr"), ("infoHash", "bytes_noLen")]),
    ("sessionGetTorrents",   "lt_session_get_torrents",  "ptr",      [("s", "ptr")]),
    ("torrentListSize",      "lt_torrent_list_size",     "int",      [("l", "ptr")]),
    ("torrentListAt",        "lt_torrent_list_at",       "ptr",      [("l", "ptr"), ("index", "int")]),
    ("torrentListDestroy",   "lt_torrent_list_destroy",  "void",     [("l", "ptr")]),
    ("sessionWaitForAlert",  "lt_session_wait_for_alert", "void",    [("s", "ptr"), ("timeoutMs", "int")]),

    # ---- add_torrent_params ----
    ("addParamsCreate",      "lt_add_params_create",     "ptr",      []),
    ("addParamsFromMagnet",  "lt_add_params_from_magnet", "ptr",     [("uri", "str")]),
    ("addParamsFromTorrentFile", "lt_add_params_from_torrent_file", "ptr", [("path", "str")]),
    ("addParamsFromTorrentBuffer", "lt_add_params_from_torrent_buffer", "ptr", [("data", "bytes")]),
    ("addParamsFromResumeData", "lt_add_params_from_resume_data", "ptr", [("data", "bytes")]),
    ("addParamsDestroy",     "lt_add_params_destroy",    "void",     [("p", "ptr")]),
    ("addParamsSetSavePath", "lt_add_params_set_save_path", "void",  [("p", "ptr"), ("path", "str")]),
    ("addParamsGetSavePath", "lt_add_params_get_save_path", "strOut", [("p", "ptr")]),
    ("addParamsSetName",     "lt_add_params_set_name",   "void",     [("p", "ptr"), ("name", "str")]),
    ("addParamsGetName",     "lt_add_params_get_name",   "strOut",   [("p", "ptr")]),
    ("addParamsSetFlags",    "lt_add_params_set_flags",  "void",     [("p", "ptr"), ("flags", "u64")]),
    ("addParamsGetFlags",    "lt_add_params_get_flags",  "u64",      [("p", "ptr")]),
    
    ("addParamsSetStorageMode", "lt_add_params_set_storage_mode", "void", [("p", "ptr"), ("mode", "int")]),
    ("addParamsGetStorageMode", "lt_add_params_get_storage_mode", "int", [("p", "ptr")]),
    ("addParamsSetUploadLimit", "lt_add_params_set_upload_limit", "void", [("p", "ptr"), ("limit", "int")]),
    ("addParamsGetUploadLimit", "lt_add_params_get_upload_limit", "int", [("p", "ptr")]),
    ("addParamsSetDownloadLimit", "lt_add_params_set_download_limit", "void", [("p", "ptr"), ("limit", "int")]),
    ("addParamsGetDownloadLimit", "lt_add_params_get_download_limit", "int", [("p", "ptr")]),
    ("addParamsSetMaxConnections", "lt_add_params_set_max_connections", "void", [("p", "ptr"), ("n", "int")]),
    ("addParamsGetMaxConnections", "lt_add_params_get_max_connections", "int", [("p", "ptr")]),
    ("addParamsSetMaxUploads", "lt_add_params_set_max_uploads", "void", [("p", "ptr"), ("n", "int")]),
    ("addParamsGetMaxUploads", "lt_add_params_get_max_uploads", "int", [("p", "ptr")]),
    ("addParamsSetTrackerId", "lt_add_params_set_trackerid", "void", [("p", "ptr"), ("id", "str")]),
    ("addParamsGetTrackerId", "lt_add_params_get_trackerid", "strOut", [("p", "ptr")]),
    ("addParamsAddTracker",  "lt_add_params_add_tracker", "void",    [("p", "ptr"), ("url", "str"), ("tier", "int")]),
    ("addParamsAddUrlSeed",  "lt_add_params_add_url_seed", "void",   [("p", "ptr"), ("url", "str")]),
    ("addParamsAddDhtNode",  "lt_add_params_add_dht_node", "void",   [("p", "ptr"), ("host", "str"), ("port", "int")]),
    ("addParamsSetFilePriority", "lt_add_params_set_file_priority", "void", [("p", "ptr"), ("fileIndex", "int"), ("priority", "int")]),
    ("addParamsSetTorrentInfo", "lt_add_params_set_torrent_info", "void", [("p", "ptr"), ("ti", "ptr")]),
    ("addParamsGetTorrentInfo", "lt_add_params_get_torrent_info", "ptr", [("p", "ptr")]),
    ("addParamsInfoHashV1",  "lt_add_params_info_hash_v1", "hash20", [("p", "ptr")]),
    ("addParamsInfoHashV2",  "lt_add_params_info_hash_v2", "hash32", [("p", "ptr")]),
    ("addParamsMakeMagnet",  "lt_add_params_make_magnet", "strOut",  [("p", "ptr")]),
    ("addParamsWriteResumeData", "lt_add_params_write_resume_data", "bytesOut", [("p", "ptr")]),
    ("addParamsWriteTorrentFile", "lt_add_params_write_torrent_file", "bytesOut", [("p", "ptr")]),

    # ---- torrent_info ----
    ("torrentInfoFromFile",  "lt_torrent_info_from_file", "ptr",     [("path", "str")]),
    ("torrentInfoFromBuffer", "lt_torrent_info_from_buffer", "ptr",  [("data", "bytes")]),
    ("torrentInfoDestroy",   "lt_torrent_info_destroy",  "void",     [("ti", "ptr")]),
    ("torrentInfoName",      "lt_torrent_info_name",     "strOut",   [("ti", "ptr")]),
    ("torrentInfoComment",   "lt_torrent_info_comment",  "strOut",   [("ti", "ptr")]),
    ("torrentInfoCreator",   "lt_torrent_info_creator",  "strOut",   [("ti", "ptr")]),
    ("torrentInfoCreationDate", "lt_torrent_info_creation_date", "long", [("ti", "ptr")]),
    ("torrentInfoTotalSize", "lt_torrent_info_total_size", "long",   [("ti", "ptr")]),
    ("torrentInfoPieceLength", "lt_torrent_info_piece_length", "int", [("ti", "ptr")]),
    ("torrentInfoNumPieces", "lt_torrent_info_num_pieces", "int",    [("ti", "ptr")]),
    ("torrentInfoPieceSize", "lt_torrent_info_piece_size", "int",    [("ti", "ptr"), ("piece", "int")]),
    ("torrentInfoIsPrivate", "lt_torrent_info_is_private", "bool",   [("ti", "ptr")]),
    ("torrentInfoInfoHashV1", "lt_torrent_info_info_hash_v1", "hash20", [("ti", "ptr")]),
    ("torrentInfoInfoHashV2", "lt_torrent_info_info_hash_v2", "hash32", [("ti", "ptr")]),
    ("torrentInfoNumFiles",  "lt_torrent_info_num_files", "int",     [("ti", "ptr")]),
    ("torrentInfoFilePath",  "lt_torrent_info_file_path", "strOut",  [("ti", "ptr"), ("index", "int")]),
    ("torrentInfoFileName",  "lt_torrent_info_file_name", "strOut",  [("ti", "ptr"), ("index", "int")]),
    ("torrentInfoFileSize",  "lt_torrent_info_file_size", "long",    [("ti", "ptr"), ("index", "int")]),
    ("torrentInfoFileOffset", "lt_torrent_info_file_offset", "long", [("ti", "ptr"), ("index", "int")]),
    ("torrentInfoNumTrackers", "lt_torrent_info_num_trackers", "int", [("ti", "ptr")]),
    ("torrentInfoTrackerUrl", "lt_torrent_info_tracker_url", "strOut", [("ti", "ptr"), ("index", "int")]),
    ("torrentInfoTrackerTier", "lt_torrent_info_tracker_tier", "int", [("ti", "ptr"), ("index", "int")]),
    ("torrentInfoNumWebSeeds", "lt_torrent_info_num_web_seeds", "int", [("ti", "ptr")]),
    ("torrentInfoWebSeedUrl", "lt_torrent_info_web_seed_url", "strOut", [("ti", "ptr"), ("index", "int")]),
    ("torrentInfoMakeMagnet", "lt_torrent_info_make_magnet", "strOut", [("ti", "ptr")]),

    # ---- torrent_handle ----
    ("torrentDestroy",       "lt_torrent_destroy",       "void",     [("t", "ptr")]),
    ("torrentIsValid",       "lt_torrent_is_valid",      "bool",     [("t", "ptr")]),
    ("torrentInfoHashV1",    "lt_torrent_info_hash_v1",  "hash20",   [("t", "ptr")]),
    ("torrentInfoHashV2",    "lt_torrent_info_hash_v2",  "hash32",   [("t", "ptr")]),
    ("torrentGetTorrentInfo", "lt_torrent_get_torrent_info", "ptr",  [("t", "ptr")]),
    ("torrentMakeMagnet",    "lt_torrent_make_magnet",   "strOut",   [("t", "ptr")]),
    ("torrentPause",         "lt_torrent_pause",         "void",     [("t", "ptr")]),
    ("torrentResume",        "lt_torrent_resume",        "void",     [("t", "ptr")]),
    ("torrentSetFlags",      "lt_torrent_set_flags",     "void",     [("t", "ptr"), ("flags", "u64"), ("mask", "u64")]),
    ("torrentGetFlags",      "lt_torrent_get_flags",     "u64",      [("t", "ptr")]),
    ("torrentUnsetFlags",    "lt_torrent_unset_flags",   "void",     [("t", "ptr"), ("flags", "u64")]),
    
    ("torrentForceRecheck",  "lt_torrent_force_recheck", "void",     [("t", "ptr")]),
    ("torrentForceReannounce", "lt_torrent_force_reannounce", "void", [("t", "ptr")]),
    ("torrentForceDhtAnnounce", "lt_torrent_force_dht_announce", "void", [("t", "ptr")]),
    ("torrentClearError",    "lt_torrent_clear_error",   "void",     [("t", "ptr")]),
    ("torrentFlushCache",    "lt_torrent_flush_cache",   "void",     [("t", "ptr")]),
    ("torrentSaveResumeData", "lt_torrent_save_resume_data", "void", [("t", "ptr"), ("flags", "int")]),
    ("torrentNeedSaveResumeData", "lt_torrent_need_save_resume_data", "bool", [("t", "ptr")]),
    ("torrentMoveStorage",   "lt_torrent_move_storage",  "void",     [("t", "ptr"), ("path", "str"), ("flags", "int")]),
    ("torrentRenameFile",    "lt_torrent_rename_file",   "void",     [("t", "ptr"), ("index", "int"), ("name", "str")]),
    ("torrentSetUploadLimit", "lt_torrent_set_upload_limit", "void", [("t", "ptr"), ("limit", "int")]),
    ("torrentGetUploadLimit", "lt_torrent_get_upload_limit", "int",  [("t", "ptr")]),
    ("torrentSetDownloadLimit", "lt_torrent_set_download_limit", "void", [("t", "ptr"), ("limit", "int")]),
    ("torrentGetDownloadLimit", "lt_torrent_get_download_limit", "int", [("t", "ptr")]),
    ("torrentSetMaxConnections", "lt_torrent_set_max_connections", "void", [("t", "ptr"), ("n", "int")]),
    ("torrentGetMaxConnections", "lt_torrent_get_max_connections", "int", [("t", "ptr")]),
    ("torrentSetMaxUploads", "lt_torrent_set_max_uploads", "void",   [("t", "ptr"), ("n", "int")]),
    ("torrentGetMaxUploads", "lt_torrent_get_max_uploads", "int",    [("t", "ptr")]),
    ("torrentQueuePosition", "lt_torrent_queue_position", "int",     [("t", "ptr")]),
    ("torrentQueuePositionUp", "lt_torrent_queue_position_up", "void", [("t", "ptr")]),
    ("torrentQueuePositionDown", "lt_torrent_queue_position_down", "void", [("t", "ptr")]),
    ("torrentQueuePositionTop", "lt_torrent_queue_position_top", "void", [("t", "ptr")]),
    ("torrentQueuePositionBottom", "lt_torrent_queue_position_bottom", "void", [("t", "ptr")]),
    ("torrentQueuePositionSet", "lt_torrent_queue_position_set", "void", [("t", "ptr"), ("position", "int")]),
    ("torrentSetPieceDeadline", "lt_torrent_set_piece_deadline", "void", [("t", "ptr"), ("piece", "int"), ("deadlineMs", "int"), ("alertWhenAvailable", "bool")]),
    ("torrentResetPieceDeadline", "lt_torrent_reset_piece_deadline", "void", [("t", "ptr"), ("piece", "int")]),
    ("torrentClearPieceDeadlines", "lt_torrent_clear_piece_deadlines", "void", [("t", "ptr")]),
    ("torrentHavePiece",     "lt_torrent_have_piece",    "bool",     [("t", "ptr"), ("piece", "int")]),
    ("torrentReadPiece",     "lt_torrent_read_piece",    "void",     [("t", "ptr"), ("piece", "int")]),
    ("torrentSetFilePriority", "lt_torrent_set_file_priority", "void", [("t", "ptr"), ("index", "int"), ("priority", "int")]),
    ("torrentGetFilePriority", "lt_torrent_get_file_priority", "int", [("t", "ptr"), ("index", "int")]),
    ("torrentPrioritizeFiles", "lt_torrent_prioritize_files", "void", [("t", "ptr"), ("priorities", "u8ArrayIn")]),
    ("torrentGetFilePriorities", "lt_torrent_get_file_priorities", "u8Array", [("t", "ptr")]),
    ("torrentSetPiecePriority", "lt_torrent_set_piece_priority", "void", [("t", "ptr"), ("piece", "int"), ("priority", "int")]),
    ("torrentGetPiecePriority", "lt_torrent_get_piece_priority", "int", [("t", "ptr"), ("piece", "int")]),
    ("torrentGetFileProgress", "lt_torrent_get_file_progress", "i64Array", [("t", "ptr")]),
    ("torrentGetPieces",     "lt_torrent_get_pieces",    "u8Array",  [("t", "ptr")]),
    ("torrentAddTracker",    "lt_torrent_add_tracker",   "void",     [("t", "ptr"), ("url", "str"), ("tier", "int")]),
    ("torrentAddUrlSeed",    "lt_torrent_add_url_seed",  "void",     [("t", "ptr"), ("url", "str")]),
    ("torrentRemoveUrlSeed", "lt_torrent_remove_url_seed", "void",   [("t", "ptr"), ("url", "str")]),

    # ---- torrent_status ----
    ("torrentGetStatus",     "lt_torrent_get_status",    "ptr",      [("t", "ptr")]),
    ("statusDestroy",        "lt_status_destroy",        "void",     [("st", "ptr")]),
    ("statusGetFields",      "lt_status_get_fields",     "i64ArrayFixed:LT_ST_NUM_FIELDS", [("st", "ptr")]),
    ("statusGetString",      "lt_status_get_string",     "strOut",   [("st", "ptr"), ("which", "int")]),
    ("statusInfoHashV1",     "lt_status_info_hash_v1",   "hash20",   [("st", "ptr")]),
    ("statusInfoHashV2",     "lt_status_info_hash_v2",   "hash32",   [("st", "ptr")]),
    ("statusGetTorrent",     "lt_status_get_torrent",    "ptr",      [("st", "ptr")]),

    # ---- peers ----
    ("torrentGetPeers",      "lt_torrent_get_peers",     "ptr",      [("t", "ptr")]),
    ("peerListSize",         "lt_peer_list_size",        "int",      [("l", "ptr")]),
    ("peerListGetFields",    "lt_peer_list_get_fields",  "i64ArrayFixedIdx:LT_PEER_NUM_FIELDS", [("l", "ptr"), ("index", "int")]),
    ("peerListAddress",      "lt_peer_list_address",     "strOut",   [("l", "ptr"), ("index", "int")]),
    ("peerListClient",       "lt_peer_list_client",      "strOut",   [("l", "ptr"), ("index", "int")]),
    ("peerListDestroy",      "lt_peer_list_destroy",     "void",     [("l", "ptr")]),

    # ---- alerts ----
    ("sessionPopAlerts",     "lt_session_pop_alerts",    "ptr",      [("s", "ptr")]),
    ("alertQueueSize",       "lt_alert_queue_size",      "int",      [("q", "ptr")]),
    ("alertQueueAt",         "lt_alert_queue_at",        "ptr",      [("q", "ptr"), ("index", "int")]),
    ("alertQueueDestroy",    "lt_alert_queue_destroy",   "void",     [("q", "ptr")]),
    ("alertGetFields",       "lt_alert_get_fields",      "i64ArrayFixed:LT_AL_NUM_FIELDS", [("a", "ptr")]),
    ("alertGetString",       "lt_alert_get_string",      "strOut",   [("a", "ptr"), ("which", "int")]),
    ("alertGetTorrent",      "lt_alert_get_torrent",     "ptr",      [("a", "ptr")]),
    ("alertResumeData",      "lt_alert_resume_data",     "bytesOut", [("a", "ptr")]),
    ("alertPieceData",       "lt_alert_piece_data",      "bytesOut", [("a", "ptr")]),
    ("alertNumStatuses",     "lt_alert_num_statuses",    "int",      [("a", "ptr")]),
    ("alertStatusAt",        "lt_alert_status_at",       "ptr",      [("a", "ptr"), ("index", "int")]),
    ("alertStatsCounters",   "lt_alert_stats_counters",  "i64Array", [("a", "ptr")]),
    ("sessionStatsCount",    "lt_session_stats_count",   "int",      []),
    ("sessionStatsName",     "lt_session_stats_name",    "constStr", [("index", "int")]),
    ("sessionStatsIndexByName", "lt_session_stats_index_by_name", "int", [("name", "str")]),
]

# --- Kotlin type mapping ----------------------------------------------------

KOTLIN_RET = {
    "void": "Unit", "int": "Int", "long": "Long", "bool": "Boolean",
    "ptr": "Long", "str": "String?", "strOut": "String?", "constStr": "String?",
    "bytesOut": "ByteArray?", "hash20": "ByteArray?", "hash32": "ByteArray?", "u64": "Long",
    "i64Array": "LongArray", "u8Array": "ByteArray",
}
KOTLIN_PARAM = {
    "ptr": "Long", "int": "Int", "long": "Long", "u64": "Long", "bool": "Boolean",
    "str": "String?", "bytes": "ByteArray?", "bytes_noLen": "ByteArray",
    "u8ArrayIn": "ByteArray",
}
JNI_RET = {
    "void": "void", "int": "jint", "long": "jlong", "bool": "jboolean",
    "ptr": "jlong", "strOut": "jstring", "constStr": "jstring",
    "bytesOut": "jbyteArray", "hash20": "jbyteArray", "hash32": "jbyteArray", "u64": "jlong",
    "i64Array": "jlongArray", "u8Array": "jbyteArray",
}
JNI_PARAM = {
    "ptr": "jlong", "int": "jint", "long": "jlong", "u64": "jlong", "bool": "jboolean",
    "str": "jstring", "bytes": "jbyteArray", "bytes_noLen": "jbyteArray",
    "u8ArrayIn": "jbyteArray",
}


def ret_kind(ret):
    """Splits 'i64ArrayFixed:CONST' into ('i64ArrayFixed', 'CONST')."""
    if ":" in ret:
        base, arg = ret.split(":", 1)
        return base, arg
    return ret, None


def kotlin_ret(ret):
    base, _ = ret_kind(ret)
    if base in ("i64ArrayFixed", "i64ArrayFixedIdx"):
        return "LongArray"
    return KOTLIN_RET[base]


def jni_ret(ret):
    base, _ = ret_kind(ret)
    if base in ("i64ArrayFixed", "i64ArrayFixedIdx"):
        return "jlongArray"
    return JNI_RET[base]


HEADER = "// Generated by tools/gen_bindings.py. Do not edit by hand.\n"


# --- Kotlin: common expect --------------------------------------------------

def gen_common():
    out = [HEADER, f"package {PKG}", "", '''/**
 * The low-level binding to the libtorrent C shim.
 *
 * Every value crossing this boundary is a primitive, a `String` or a
 * `ByteArray`; handles are raw pointers carried as `Long`. This is an
 * implementation detail of the library and offers no memory safety -- use the
 * `ac.cinema.libtorrent` API instead.
 */''', "@LibtorrentInternalApi", "public expect object Native {"]
    for name, _c, ret, params in SPEC:
        ps = ", ".join(f"{p}: {KOTLIN_PARAM[t]}" for p, t in params)
        out.append(f"    public fun {name}({ps}): {kotlin_ret(ret)}")
    out.append("}")
    return "\n".join(out) + "\n"


# --- Kotlin: JVM / Android actual -------------------------------------------

def gen_jvm(is_android):
    loader = "LibtorrentLoader.load()"
    out = [HEADER, f"package {PKG}", "", "@LibtorrentInternalApi",
           "public actual object Native {", "    init {", f"        {loader}", "    }", ""]
    for name, _c, ret, params in SPEC:
        ps = ", ".join(f"{p}: {KOTLIN_PARAM[t]}" for p, t in params)
        out.append(f"    @JvmStatic public actual external fun {name}({ps}): {kotlin_ret(ret)}")
    out.append("}")
    return "\n".join(out) + "\n"


# --- Kotlin/Native actual ---------------------------------------------------

def gen_native():
    out = [HEADER, "@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)", "",
           f"package {PKG}", "",
           "import kotlinx.cinterop.*", "import libtorrent.*", "import platform.posix.size_tVar", "",
           "@LibtorrentInternalApi",
           "public actual object Native {"]

    # Shared helpers for owned strings and buffers.
    out.append('''
    private fun CPointer<ByteVar>?.consumeString(): String? {
        if (this == null) return null
        val s = this.toKString()
        lt_free_string(this)
        return s
    }

    private fun consumeBuffer(p: CPointer<UByteVar>?, len: Long): ByteArray? {
        if (p == null) return null
        val out = ByteArray(len.toInt()) { p[it].toByte() }
        lt_free_buffer(p)
        return out
    }
''')
    for name, cname, ret, params in SPEC:
        base, arg = ret_kind(ret)
        ps = ", ".join(f"{p}: {KOTLIN_PARAM[t]}" for p, t in params)
        sig = f"    public actual fun {name}({ps}): {kotlin_ret(ret)}"

        # Build the C argument list, allocating scoped temporaries as needed.
        pre, args, needs_scope = [], [], False
        for p, t in params:
            if t == "ptr":
                args.append(f"{p}.toCPointer()")
            elif t == "int":
                args.append(p)
            elif t == "long":
                args.append(p)
            elif t == "u64":
                args.append(f"{p}.toULong()")
            elif t == "bool":
                args.append(f"if ({p}) 1 else 0")
            elif t == "str":
                args.append(p)
            elif t == "bytes":
                needs_scope = True
                pre.append(f"val {p}Pin = {p}?.asUByteArray()?.pin()")
                args.append(f"{p}Pin?.addressOf(0)")
                args.append(f"({p}?.size ?: 0).convert()")
            elif t == "bytes_noLen":
                needs_scope = True
                pre.append(f"val {p}Pin = {p}.asUByteArray().pin()")
                args.append(f"{p}Pin.addressOf(0)")
            elif t == "u8ArrayIn":
                needs_scope = True
                pre.append(f"val {p}Pin = {p}.asUByteArray().pin()")
                args.append(f"{p}Pin.addressOf(0)")
                args.append(f"{p}.size")
            else:
                raise AssertionError(t)

        pins = [p for p, t in params if t in ("bytes", "bytes_noLen", "u8ArrayIn")]
        call = f"{cname}({', '.join(args)})"

        body = []
        if base == "void":
            body.append(call)
        elif base == "int":
            body.append(call)
        elif base == "long":
            body.append(call)
        elif base == "u64":
            body.append(f"{call}.toLong()")
        elif base == "bool":
            body.append(f"{call} != 0")
        elif base == "ptr":
            body.append(f"{call}.rawValue.toLong()")
        elif base == "strOut":
            body.append(f"{call}.consumeString()")
        elif base == "constStr":
            body.append(f"{call}?.toKString()")
        elif base == "bytesOut":
            needs_scope = True
            body.append("memScoped {")
            body.append("    val len = alloc<size_tVar>()")
            body.append(f"    val p = {cname}({', '.join(args + ['len.ptr'])})")
            body.append("    consumeBuffer(p, len.value.toLong())")
            body.append("}")
        elif base in ("hash20", "hash32"):
            n = 20 if base == "hash20" else 32
            needs_scope = True
            body.append("memScoped {")
            body.append(f"    val buf = allocArray<UByteVar>({n})")
            body.append(f"    if ({cname}({', '.join(args + ['buf'])}) == 0) null")
            body.append(f"    else ByteArray({n}) {{ buf[it].toByte() }}")
            body.append("}")
        elif base in ("i64ArrayFixed", "i64ArrayFixedIdx"):
            needs_scope = True
            body.append("memScoped {")
            body.append(f"    val buf = allocArray<LongVar>({arg}.toInt())")
            body.append(f"    val n = {cname}({', '.join(args + [ 'buf', f'{arg}.toInt()' ])})")
            body.append("    LongArray(n) { buf[it] }")
            body.append("}")
        elif base == "i64Array":
            needs_scope = True
            body.append("memScoped {")
            body.append(f"    val n = {cname}({', '.join(args + ['null', '0'])})")
            body.append("    if (n <= 0) LongArray(0) else {")
            body.append("        val buf = allocArray<LongVar>(n)")
            body.append(f"        val got = {cname}({', '.join(args + ['buf', 'n'])})")
            body.append("        LongArray(minOf(got, n)) { buf[it] }")
            body.append("    }")
            body.append("}")
        elif base == "u8Array":
            needs_scope = True
            body.append("memScoped {")
            body.append(f"    val n = {cname}({', '.join(args + ['null', '0'])})")
            body.append("    if (n <= 0) ByteArray(0) else {")
            body.append("        val buf = allocArray<UByteVar>(n)")
            body.append(f"        val got = {cname}({', '.join(args + ['buf', 'n'])})")
            body.append("        ByteArray(minOf(got, n)) { buf[it].toByte() }")
            body.append("    }")
            body.append("}")
        else:
            raise AssertionError(base)

        out.append(sig + " {")
        for line in pre:
            out.append("        " + line)
        indent = "        "
        if pins:
            out.append("        try {")
            indent = "            "
        out.append(indent + "return " + body[0])
        for line in body[1:]:
            out.append(indent + line)
        if pins:
            out.append("        } finally {")
            for p in pins:
                suffix = "?" if any(t == "bytes" for q, t in params if q == p) else ""
                out.append(f"            {p}Pin{suffix}.unpin()")
            out.append("        }")
        out.append("    }")
    out.append("}")
    return "\n".join(out) + "\n"


# --- JNI --------------------------------------------------------------------

C_HEADER = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
    "native", "c", "include", "libtorrent_c.h")


def parse_header():
    """Maps each shim function to its declared C parameter types.

    The JNI layer receives every handle as a jlong and has to cast it back to
    the exact opaque type the shim expects (C++ will not convert void* on its
    own). Reading the types out of the header rather than restating them here
    means a signature change in the shim cannot silently desynchronise.
    """
    text = open(C_HEADER).read()
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    sigs = {}
    for m in re.finditer(r"LT_API\s+([A-Za-z_][\w \*]*?)\s+(\w+)\s*\(([^)]*)\)\s*;", text):
        ret, name, raw = m.group(1).strip(), m.group(2), m.group(3).strip()
        params = []
        if raw and raw != "void":
            for part in raw.split(","):
                part = part.strip()
                pm = re.match(r"^(.*?[\w\*])\s*(\w+)$", part)
                if pm:
                    params.append((pm.group(1).strip(), pm.group(2)))
        sigs[name] = (ret, params)
    return sigs


def c_handle_type(ctype):
    """'const lt_session*' -> 'lt_session'; used to build as_ptr<T>()."""
    t = ctype.replace("const", "").replace("*", "").strip()
    return t


JNI_PREAMBLE = '''/*
 * JNI entry points for JVM and Android.
 *
 * Generated by tools/gen_bindings.py -- do not edit by hand.
 *
 * Every function is a thin adapter onto the C shim in libtorrent_c.h. No
 * libtorrent or C++ standard library type crosses this boundary, so the file
 * stays valid for as long as the shim's ABI does.
 */
#include <jni.h>

#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "libtorrent_c.h"

namespace {

/* The shim hands us arbitrary byte strings from the network (torrent names,
 * paths, tracker messages, ...), which are not guaranteed to be valid UTF-8,
 * while NewStringUTF requires valid *modified* UTF-8 and treats its input as
 * NUL-terminated. Feeding it anything else is undefined behavior (ART aborts
 * under CheckJNI), and an embedded NUL would silently truncate the string.
 * Re-encode into valid modified UTF-8: invalid sequences become U+FFFD and
 * astral code points become surrogate pairs. (Embedded NULs cannot occur in
 * the input -- it is NUL-terminated.) */
std::string to_modified_utf8(const char* s)
{
    std::string out;
    const unsigned char* p = reinterpret_cast<const unsigned char*>(s);
    while (*p != 0) {
        unsigned char b0 = p[0];
        uint32_t cp = 0;
        int len = 0;
        if (b0 < 0x80) { cp = b0; len = 1; }
        else if (b0 >= 0xC2 && b0 <= 0xDF && (p[1] & 0xC0) == 0x80) {
            cp = ((b0 & 0x1F) << 6) | (p[1] & 0x3F); len = 2;
        }
        else if (b0 >= 0xE0 && b0 <= 0xEF) {
            unsigned char lo = (b0 == 0xE0) ? 0xA0 : 0x80;
            unsigned char hi = (b0 == 0xED) ? 0x9F : 0xBF; /* reject surrogates */
            if (p[1] >= lo && p[1] <= hi && (p[2] & 0xC0) == 0x80) {
                cp = ((b0 & 0x0F) << 12) | ((p[1] & 0x3F) << 6) | (p[2] & 0x3F);
                len = 3;
            }
        }
        else if (b0 >= 0xF0 && b0 <= 0xF4) {
            unsigned char lo = (b0 == 0xF0) ? 0x90 : 0x80;
            unsigned char hi = (b0 == 0xF4) ? 0x8F : 0xBF; /* cap at U+10FFFF */
            if (p[1] >= lo && p[1] <= hi && (p[2] & 0xC0) == 0x80
                && (p[3] & 0xC0) == 0x80) {
                cp = ((b0 & 0x07) << 18) | ((p[1] & 0x3F) << 12)
                   | ((p[2] & 0x3F) << 6) | (p[3] & 0x3F);
                len = 4;
            }
        }
        if (len == 0) {
            /* Invalid UTF-8: emit U+FFFD and resync one byte ahead. */
            out += "\\xEF\\xBF\\xBD";
            ++p;
            continue;
        }
        if (cp < 0x10000) {
            /* BMP: valid UTF-8 is valid modified UTF-8 (NUL excluded above). */
            out.append(reinterpret_cast<const char*>(p), len);
        }
        else {
            /* Astral: modified UTF-8 wants a CESU-8 surrogate pair. */
            cp -= 0x10000;
            uint16_t hi_s = 0xD800 + (cp >> 10);
            uint16_t lo_s = 0xDC00 + (cp & 0x3FF);
            char enc[6] = {
                static_cast<char>(0xE0 | (hi_s >> 12)),
                static_cast<char>(0x80 | ((hi_s >> 6) & 0x3F)),
                static_cast<char>(0x80 | (hi_s & 0x3F)),
                static_cast<char>(0xE0 | (lo_s >> 12)),
                static_cast<char>(0x80 | ((lo_s >> 6) & 0x3F)),
                static_cast<char>(0x80 | (lo_s & 0x3F)),
            };
            out.append(enc, 6);
        }
        p += len;
    }
    return out;
}

/* Wraps an owned char* from the shim as a jstring and releases it. */
jstring take_string(JNIEnv* env, char* s)
{
    if (s == nullptr) return nullptr;
    jstring out = env->NewStringUTF(to_modified_utf8(s).c_str());
    lt_free_string(s);
    return out;
}

jstring borrow_string(JNIEnv* env, const char* s)
{
    return s == nullptr ? nullptr : env->NewStringUTF(to_modified_utf8(s).c_str());
}

/* Wraps an owned uint8_t* from the shim as a jbyteArray and releases it. */
jbyteArray take_buffer(JNIEnv* env, uint8_t* data, size_t len)
{
    if (data == nullptr) return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(len));
    if (out != nullptr && len > 0)
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(len),
                                reinterpret_cast<jbyte const*>(data));
    lt_free_buffer(data);
    return out;
}

jbyteArray to_byte_array(JNIEnv* env, const uint8_t* data, int len)
{
    jbyteArray out = env->NewByteArray(len);
    if (out != nullptr && len > 0)
        env->SetByteArrayRegion(out, 0, len, reinterpret_cast<jbyte const*>(data));
    return out;
}

jlongArray to_long_array(JNIEnv* env, const int64_t* data, int len)
{
    jlongArray out = env->NewLongArray(len);
    if (out != nullptr && len > 0)
        env->SetLongArrayRegion(out, 0, len, reinterpret_cast<jlong const*>(data));
    return out;
}

/* Borrows a Java string as UTF-8 for the duration of one call.
 *
 * GetStringUTFChars would give *modified* UTF-8 (CESU-8): astral characters
 * as surrogate pairs and NUL as 0xC0 0x80, which libtorrent would store
 * verbatim as paths/URLs. Decode the UTF-16 chars ourselves instead, so what
 * reaches the shim is real UTF-8. Unpaired surrogates become U+FFFD. */
class ScopedUtf {
public:
    ScopedUtf(JNIEnv* env, jstring s) : m_valid(false)
    {
        if (s != nullptr) {
            const jchar* u16 = env->GetStringChars(s, nullptr);
            if (u16 != nullptr) {
                const jsize n = env->GetStringLength(s);
                for (jsize i = 0; i < n; ++i) {
                    uint32_t cp = u16[i];
                    if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n
                        && u16[i + 1] >= 0xDC00 && u16[i + 1] <= 0xDFFF) {
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (u16[++i] - 0xDC00);
                    }
                    else if (cp >= 0xD800 && cp <= 0xDFFF) {
                        cp = 0xFFFD; /* unpaired surrogate */
                    }
                    if (cp < 0x80) {
                        m_utf8.push_back(static_cast<char>(cp));
                    }
                    else if (cp < 0x800) {
                        m_utf8.push_back(static_cast<char>(0xC0 | (cp >> 6)));
                        m_utf8.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                    }
                    else if (cp < 0x10000) {
                        m_utf8.push_back(static_cast<char>(0xE0 | (cp >> 12)));
                        m_utf8.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                        m_utf8.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                    }
                    else {
                        m_utf8.push_back(static_cast<char>(0xF0 | (cp >> 18)));
                        m_utf8.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
                        m_utf8.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                        m_utf8.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                    }
                }
                env->ReleaseStringChars(s, u16);
                m_utf8.push_back('\\0');
                m_valid = true;
            }
        }
    }
    ScopedUtf(ScopedUtf const&) = delete;
    ScopedUtf& operator=(ScopedUtf const&) = delete;
    const char* get() const { return m_valid ? m_utf8.data() : nullptr; }
private:
    std::vector<char> m_utf8;
    bool m_valid;
};

/* Borrows a Java byte[] for the duration of one call. */
class ScopedBytes {
public:
    ScopedBytes(JNIEnv* env, jbyteArray a) : m_env(env), m_arr(a), m_ptr(nullptr), m_len(0)
    {
        if (a != nullptr) {
            m_ptr = env->GetByteArrayElements(a, nullptr);
            m_len = static_cast<size_t>(env->GetArrayLength(a));
        }
    }
    ~ScopedBytes() { if (m_ptr != nullptr) m_env->ReleaseByteArrayElements(m_arr, m_ptr, JNI_ABORT); }
    ScopedBytes(ScopedBytes const&) = delete;
    ScopedBytes& operator=(ScopedBytes const&) = delete;
    const uint8_t* get() const { return reinterpret_cast<const uint8_t*>(m_ptr); }
    size_t size() const { return m_len; }
    int isize() const { return static_cast<int>(m_len); }
private:
    JNIEnv* m_env;
    jbyteArray m_arr;
    jbyte* m_ptr;
    size_t m_len;
};

template <typename T>
T* as_ptr(jlong h) { return reinterpret_cast<T*>(static_cast<intptr_t>(h)); }

jlong from_ptr(const void* p) { return static_cast<jlong>(reinterpret_cast<intptr_t>(p)); }

} // namespace

extern "C" {
'''


def gen_jni():
    sigs = parse_header()
    out = [JNI_PREAMBLE]

    for name, cname, ret, params in SPEC:
        if cname not in sigs:
            raise SystemExit(f"{cname} is not declared in libtorrent_c.h")
        _cret, cparams = sigs[cname]
        base, arg = ret_kind(ret)
        jret = jni_ret(ret)
        jparams = "".join(f", {JNI_PARAM[t]} {p}" for p, t in params)

        # Walk the spec params and the C params together so each handle is cast
        # to the type the shim actually declares.
        call_args, pre, ci = [], [], 0
        for p, t in params:
            if t == "ptr":
                ctype = c_handle_type(cparams[ci][0]); ci += 1
                call_args.append(f"as_ptr<{ctype}>({p})")
            elif t in ("int", "long"):
                ci += 1
                call_args.append(p)
            elif t == "u64":
                ci += 1
                call_args.append(f"static_cast<uint64_t>({p})")
            elif t == "bool":
                ci += 1
                call_args.append(f"({p} == JNI_TRUE ? 1 : 0)")
            elif t == "str":
                ci += 1
                pre.append(f"ScopedUtf {p}_utf(env, {p});")
                call_args.append(f"{p}_utf.get()")
            elif t == "bytes":
                ci += 2
                pre.append(f"ScopedBytes {p}_b(env, {p});")
                call_args.append(f"{p}_b.get()")
                call_args.append(f"{p}_b.size()")
            elif t == "bytes_noLen":
                ci += 1
                pre.append(f"ScopedBytes {p}_b(env, {p});")
                call_args.append(f"{p}_b.get()")
            elif t == "u8ArrayIn":
                ci += 2
                pre.append(f"ScopedBytes {p}_b(env, {p});")
                call_args.append(f"{p}_b.get()")
                call_args.append(f"{p}_b.isize()")
            else:
                raise AssertionError(t)

        out.append(f"JNIEXPORT {jret} JNICALL {JNI_PREFIX}{name}(JNIEnv* env, jclass{jparams})")
        out.append("{")
        for line in pre:
            out.append("    " + line)

        cargs = ", ".join(call_args)
        call = f"{cname}({cargs})"

        if base == "void":
            out.append(f"    {call};")
        elif base == "int":
            out.append(f"    return static_cast<jint>({call});")
        elif base in ("long", "u64"):
            out.append(f"    return static_cast<jlong>({call});")
        elif base == "bool":
            out.append(f"    return {call} != 0 ? JNI_TRUE : JNI_FALSE;")
        elif base == "ptr":
            out.append(f"    return from_ptr({call});")
        elif base == "strOut":
            out.append(f"    return take_string(env, {call});")
        elif base == "constStr":
            out.append(f"    return borrow_string(env, {call});")
        elif base == "bytesOut":
            out.append("    size_t len = 0;")
            out.append(f"    uint8_t* data = {cname}({', '.join(call_args + ['&len'])});")
            out.append("    return take_buffer(env, data, len);")
        elif base in ("hash20", "hash32"):
            n = 20 if base == "hash20" else 32
            out.append(f"    uint8_t buf[{n}];")
            out.append(f"    if ({cname}({', '.join(call_args + ['buf'])}) == 0) return nullptr;")
            out.append(f"    return to_byte_array(env, buf, {n});")
        elif base in ("i64ArrayFixed", "i64ArrayFixedIdx"):
            out.append(f"    int64_t buf[{arg}] = {{}};")
            out.append(f"    int const n = {cname}({', '.join(call_args + ['buf', arg])});")
            out.append("    return to_long_array(env, buf, n);")
        elif base == "i64Array":
            out.append(f"    int const n = {cname}({', '.join(call_args + ['nullptr', '0'])});")
            out.append("    if (n <= 0) return to_long_array(env, nullptr, 0);")
            out.append("    std::vector<int64_t> buf(static_cast<size_t>(n));")
            out.append(f"    int const got = {cname}({', '.join(call_args + ['buf.data()', 'n'])});")
            out.append("    return to_long_array(env, buf.data(), got < n ? got : n);")
        elif base == "u8Array":
            out.append(f"    int const n = {cname}({', '.join(call_args + ['nullptr', '0'])});")
            out.append("    if (n <= 0) return to_byte_array(env, nullptr, 0);")
            out.append("    std::vector<uint8_t> buf(static_cast<size_t>(n));")
            out.append(f"    int const got = {cname}({', '.join(call_args + ['buf.data()', 'n'])});")
            out.append("    return to_byte_array(env, buf.data(), got < n ? got : n);")
        else:
            raise AssertionError(base)

        out.append("}")
        out.append("")

    out.append('} // extern "C"')
    return "\n".join(out) + "\n"


def write(path, content):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(content)
    print(f"wrote {path} ({len(content.splitlines())} lines)")


def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    src = os.path.join(root, "library", "src")
    pkgdir = os.path.join("kotlin", "ac", "cinema", "libtorrent", "internal")

    write(os.path.join(root, "native", "c", "src", "libtorrent_jni.cpp"), gen_jni())
    write(os.path.join(src, "commonMain", pkgdir, "Native.kt"), gen_common())
    write(os.path.join(src, "jvmMain", pkgdir, "Native.jvm.kt"), gen_jvm(False))
    write(os.path.join(src, "androidMain", pkgdir, "Native.android.kt"), gen_jvm(True))
    write(os.path.join(src, "nativeMain", pkgdir, "Native.native.kt"), gen_native())
    print(f"\n{len(SPEC)} functions generated")


if __name__ == "__main__":
    main()
