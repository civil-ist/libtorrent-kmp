/*
 * libtorrent-kmp -- a pure C ABI over libtorrent's C++ API.
 *
 * Kotlin/Native's cinterop can only parse C headers, so this shim is the single
 * source of truth for the binding: cinterop consumes it directly on Linux and
 * iOS, and the JNI bridge (libtorrent_jni.cpp) calls into it on JVM and Android.
 *
 * Conventions
 * -----------
 *  - All handle types are opaque. Every `lt_*_create`/`lt_*_from_*` result must
 *    be released with the matching `lt_*_destroy`.
 *  - Functions returning `char*` return a heap-allocated NUL-terminated string
 *    that the caller releases with lt_free_string(). NULL means "absent".
 *  - Functions returning `uint8_t*` write the length through `out_len` and are
 *    released with lt_free_buffer().
 *  - Fallible functions return NULL or a negative value and record the reason;
 *    read it with lt_last_error_code() / lt_last_error_message(). The error
 *    state is thread-local.
 *  - Enums declared here are stable and owned by this shim. They are mapped
 *    to and from libtorrent's own values so the Kotlin API does not depend on
 *    libtorrent's ABI.
 */
#ifndef LIBTORRENT_C_H
#define LIBTORRENT_C_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#if defined(_WIN32)
#  define LT_API __declspec(dllexport)
#else
#  define LT_API __attribute__((visibility("default")))
#endif

/* ------------------------------------------------------------------ */
/* Opaque handles                                                      */
/* ------------------------------------------------------------------ */

typedef struct lt_session          lt_session;
typedef struct lt_settings         lt_settings;
typedef struct lt_add_params       lt_add_params;
typedef struct lt_torrent          lt_torrent;       /* a torrent_handle copy */
typedef struct lt_torrent_info     lt_torrent_info;
typedef struct lt_status           lt_status;
typedef struct lt_alert_queue      lt_alert_queue;
typedef struct lt_alert            lt_alert;
typedef struct lt_torrent_list     lt_torrent_list;
typedef struct lt_peer_list        lt_peer_list;

/* ------------------------------------------------------------------ */
/* Library info, memory, errors                                        */
/* ------------------------------------------------------------------ */

LT_API const char* lt_version_string(void);
LT_API int         lt_version_num(void);
/* 1 when built with OpenSSL: HTTPS trackers and SSL torrents are available. */
LT_API int         lt_has_ssl(void);

LT_API void lt_free_string(char* s);
LT_API void lt_free_buffer(uint8_t* b);

/* Thread-local error state, set by the most recent failing call. */
LT_API int         lt_last_error_code(void);
LT_API const char* lt_last_error_message(void);
LT_API void        lt_clear_error(void);

/* ------------------------------------------------------------------ */
/* Stable enums                                                        */
/* ------------------------------------------------------------------ */

/* torrent_status::state_t, renumbered so the values are contiguous. */
typedef enum {
    LT_STATE_CHECKING_FILES      = 0,
    LT_STATE_DOWNLOADING_METADATA= 1,
    LT_STATE_DOWNLOADING         = 2,
    LT_STATE_FINISHED            = 3,
    LT_STATE_SEEDING             = 4,
    LT_STATE_CHECKING_RESUME_DATA= 5,
    LT_STATE_UNKNOWN             = 6
} lt_torrent_state;

typedef enum {
    LT_STORAGE_ALLOCATE = 0,
    LT_STORAGE_SPARSE   = 1
} lt_storage_mode;

/* download_priority_t: 0 = don't download, 1 = normal, 4 = high, 7 = maximum */
typedef enum {
    LT_PRIORITY_DONT_DOWNLOAD = 0,
    LT_PRIORITY_LOW           = 1,
    LT_PRIORITY_DEFAULT       = 4,
    LT_PRIORITY_TOP           = 7
} lt_priority;

/* Mirrors lt::torrent_flags. Values match libtorrent's own bit positions. */
#define LT_TORRENT_FLAG_SEED_MODE           (1ULL << 0)
#define LT_TORRENT_FLAG_UPLOAD_MODE         (1ULL << 1)
#define LT_TORRENT_FLAG_SHARE_MODE          (1ULL << 2)
#define LT_TORRENT_FLAG_APPLY_IP_FILTER     (1ULL << 3)
#define LT_TORRENT_FLAG_PAUSED              (1ULL << 4)
#define LT_TORRENT_FLAG_AUTO_MANAGED        (1ULL << 5)
#define LT_TORRENT_FLAG_DUPLICATE_IS_ERROR  (1ULL << 6)
#define LT_TORRENT_FLAG_UPDATE_SUBSCRIBE    (1ULL << 7)
#define LT_TORRENT_FLAG_SUPER_SEEDING       (1ULL << 8)
#define LT_TORRENT_FLAG_SEQUENTIAL_DOWNLOAD (1ULL << 9)
#define LT_TORRENT_FLAG_STOP_WHEN_READY     (1ULL << 10)
#define LT_TORRENT_FLAG_OVERRIDE_TRACKERS   (1ULL << 11)
#define LT_TORRENT_FLAG_OVERRIDE_WEB_SEEDS  (1ULL << 12)
#define LT_TORRENT_FLAG_NEED_SAVE_RESUME    (1ULL << 13)
#define LT_TORRENT_FLAG_DISABLE_DHT         (1ULL << 19)
#define LT_TORRENT_FLAG_DISABLE_LSD         (1ULL << 20)
#define LT_TORRENT_FLAG_DISABLE_PEX         (1ULL << 21)
#define LT_TORRENT_FLAG_NO_VERIFY_FILES     (1ULL << 22)
#define LT_TORRENT_FLAG_DEFAULT_DONT_DOWNLOAD (1ULL << 23)

/* Mirrors lt::alert_category. */
#define LT_ALERT_CAT_ERROR               (1U << 0)
#define LT_ALERT_CAT_PEER                (1U << 1)
#define LT_ALERT_CAT_PORT_MAPPING        (1U << 2)
#define LT_ALERT_CAT_STORAGE             (1U << 3)
#define LT_ALERT_CAT_TRACKER             (1U << 4)
#define LT_ALERT_CAT_CONNECT             (1U << 5)
#define LT_ALERT_CAT_STATUS              (1U << 6)
#define LT_ALERT_CAT_IP_BLOCK            (1U << 8)
#define LT_ALERT_CAT_PERFORMANCE_WARNING (1U << 9)
#define LT_ALERT_CAT_DHT                 (1U << 10)
#define LT_ALERT_CAT_STATS               (1U << 11)
#define LT_ALERT_CAT_SESSION_LOG         (1U << 13)
#define LT_ALERT_CAT_TORRENT_LOG         (1U << 14)
#define LT_ALERT_CAT_PEER_LOG            (1U << 15)
#define LT_ALERT_CAT_INCOMING_REQUEST    (1U << 16)
#define LT_ALERT_CAT_DHT_LOG             (1U << 17)
#define LT_ALERT_CAT_DHT_OPERATION       (1U << 18)
#define LT_ALERT_CAT_PORT_MAPPING_LOG    (1U << 19)
#define LT_ALERT_CAT_PICKER_LOG          (1U << 20)
#define LT_ALERT_CAT_FILE_PROGRESS       (1U << 21)
#define LT_ALERT_CAT_PIECE_PROGRESS      (1U << 22)
#define LT_ALERT_CAT_UPLOAD              (1U << 23)
#define LT_ALERT_CAT_BLOCK_PROGRESS      (1U << 24)
#define LT_ALERT_CAT_ALL                 0xffffffffU

/* Setting value types, as returned by lt_setting_type(). */
typedef enum {
    LT_SETTING_TYPE_UNKNOWN = -1,
    LT_SETTING_TYPE_STRING  = 0,
    LT_SETTING_TYPE_INT     = 1,
    LT_SETTING_TYPE_BOOL    = 2
} lt_setting_value_type;

/* ------------------------------------------------------------------ */
/* Settings                                                            */
/* ------------------------------------------------------------------ */

/* Starts from libtorrent's default_settings(), so every name has a value. */
LT_API lt_settings* lt_settings_create(void);
LT_API void         lt_settings_destroy(lt_settings* s);

/* Settings are addressed by libtorrent's own name, e.g. "download_rate_limit".
 * lt_setting_by_name returns -1 for an unknown name. */
LT_API int         lt_setting_by_name(const char* name);
LT_API const char* lt_setting_name(int setting);
LT_API int         lt_setting_type(int setting);

LT_API void  lt_settings_set_int(lt_settings* s, int setting, int value);
LT_API void  lt_settings_set_bool(lt_settings* s, int setting, int value);
LT_API void  lt_settings_set_str(lt_settings* s, int setting, const char* value);
LT_API int   lt_settings_get_int(const lt_settings* s, int setting);
LT_API int   lt_settings_get_bool(const lt_settings* s, int setting);
LT_API char* lt_settings_get_str(const lt_settings* s, int setting);

/* ------------------------------------------------------------------ */
/* Session                                                             */
/* ------------------------------------------------------------------ */

/* `settings` may be NULL for libtorrent's defaults. */
LT_API lt_session* lt_session_create(const lt_settings* settings);
/* Restores a session from lt_session_save_state() output. `overrides` may be
 * NULL; when given, its settings pack *replaces* the persisted one wholesale
 * (a settings pack carries no record of which values were explicitly set, so
 * a partial overlay is not possible). */
LT_API lt_session* lt_session_create_from_state(const uint8_t* data, size_t len,
                                                const lt_settings* overrides);
LT_API void        lt_session_destroy(lt_session* s);

LT_API void lt_session_pause(lt_session* s);
LT_API void lt_session_resume(lt_session* s);
LT_API int  lt_session_is_paused(const lt_session* s);
LT_API int  lt_session_is_valid(const lt_session* s);

LT_API void         lt_session_apply_settings(lt_session* s, const lt_settings* settings);
LT_API lt_settings* lt_session_get_settings(const lt_session* s);

LT_API int lt_session_listen_port(const lt_session* s);
LT_API int lt_session_is_listening(const lt_session* s);
LT_API int lt_session_ssl_listen_port(const lt_session* s);

/* Ask libtorrent to post a state_update_alert / session_stats_alert / etc. */
LT_API void lt_session_post_torrent_updates(lt_session* s);
LT_API void lt_session_post_session_stats(lt_session* s);
LT_API void lt_session_post_dht_stats(lt_session* s);

LT_API int  lt_session_is_dht_running(const lt_session* s);
LT_API void lt_session_add_dht_node(lt_session* s, const char* host, int port);

/* Bencoded session_params, suitable for lt_session_create_from_state(). */
LT_API uint8_t* lt_session_save_state(const lt_session* s, size_t* out_len);

/* Adds synchronously and returns a handle (NULL on failure). */
LT_API lt_torrent* lt_session_add_torrent(lt_session* s, const lt_add_params* p);
/* Adds without blocking; completion arrives as LT_ALERT_ADD_TORRENT. */
LT_API void        lt_session_async_add_torrent(lt_session* s, const lt_add_params* p);
LT_API void        lt_session_remove_torrent(lt_session* s, const lt_torrent* t, int delete_files);
/* `info_hash` is 20 bytes (v1). Returns NULL when not found. */
LT_API lt_torrent* lt_session_find_torrent(lt_session* s, const uint8_t* info_hash);

LT_API lt_torrent_list* lt_session_get_torrents(lt_session* s);
LT_API int              lt_torrent_list_size(const lt_torrent_list* l);
/* Returns a new handle the caller owns. */
LT_API lt_torrent*      lt_torrent_list_at(const lt_torrent_list* l, int index);
LT_API void             lt_torrent_list_destroy(lt_torrent_list* l);

/* ------------------------------------------------------------------ */
/* add_torrent_params                                                  */
/* ------------------------------------------------------------------ */

LT_API lt_add_params* lt_add_params_create(void);
LT_API lt_add_params* lt_add_params_from_magnet(const char* uri);
LT_API lt_add_params* lt_add_params_from_torrent_file(const char* path);
LT_API lt_add_params* lt_add_params_from_torrent_buffer(const uint8_t* data, size_t len);
/* Reads the bencoded blob delivered by LT_ALERT_SAVE_RESUME_DATA. */
LT_API lt_add_params* lt_add_params_from_resume_data(const uint8_t* data, size_t len);
LT_API void           lt_add_params_destroy(lt_add_params* p);

LT_API void  lt_add_params_set_save_path(lt_add_params* p, const char* path);
LT_API char* lt_add_params_get_save_path(const lt_add_params* p);
LT_API void  lt_add_params_set_name(lt_add_params* p, const char* name);
LT_API char* lt_add_params_get_name(const lt_add_params* p);
LT_API void  lt_add_params_set_flags(lt_add_params* p, uint64_t flags);
LT_API uint64_t lt_add_params_get_flags(const lt_add_params* p);
LT_API void  lt_add_params_set_storage_mode(lt_add_params* p, int mode);
LT_API int   lt_add_params_get_storage_mode(const lt_add_params* p);
LT_API void  lt_add_params_set_upload_limit(lt_add_params* p, int limit);
LT_API int   lt_add_params_get_upload_limit(const lt_add_params* p);
LT_API void  lt_add_params_set_download_limit(lt_add_params* p, int limit);
LT_API int   lt_add_params_get_download_limit(const lt_add_params* p);
LT_API void  lt_add_params_set_max_connections(lt_add_params* p, int n);
LT_API int   lt_add_params_get_max_connections(const lt_add_params* p);
LT_API void  lt_add_params_set_max_uploads(lt_add_params* p, int n);
LT_API int   lt_add_params_get_max_uploads(const lt_add_params* p);
LT_API void  lt_add_params_set_trackerid(lt_add_params* p, const char* id);
LT_API char* lt_add_params_get_trackerid(const lt_add_params* p);
LT_API void  lt_add_params_add_tracker(lt_add_params* p, const char* url, int tier);
LT_API void  lt_add_params_add_url_seed(lt_add_params* p, const char* url);
LT_API void  lt_add_params_add_dht_node(lt_add_params* p, const char* host, int port);
/* Priorities are indexed by file. Extends the vector as needed. */
LT_API void  lt_add_params_set_file_priority(lt_add_params* p, int file_index, int priority);
/* Attaches parsed metadata; the torrent_info is shared, not copied. */
LT_API void  lt_add_params_set_torrent_info(lt_add_params* p, const lt_torrent_info* ti);
/* A new handle sharing the same metadata, or NULL when there is none.
 * Release it with lt_torrent_info_destroy(). */
LT_API lt_torrent_info* lt_add_params_get_torrent_info(const lt_add_params* p);

/* Write 20/32 bytes into `out`. Returns 1 when the hash is present. */
LT_API int lt_add_params_info_hash_v1(const lt_add_params* p, uint8_t* out);
LT_API int lt_add_params_info_hash_v2(const lt_add_params* p, uint8_t* out);

LT_API char*    lt_add_params_make_magnet(const lt_add_params* p);
LT_API uint8_t* lt_add_params_write_resume_data(const lt_add_params* p, size_t* out_len);
/* Serialises a complete .torrent file; requires metadata to be present. */
LT_API uint8_t* lt_add_params_write_torrent_file(const lt_add_params* p, size_t* out_len);

/* ------------------------------------------------------------------ */
/* torrent_info                                                        */
/* ------------------------------------------------------------------ */

LT_API lt_torrent_info* lt_torrent_info_from_file(const char* path);
LT_API lt_torrent_info* lt_torrent_info_from_buffer(const uint8_t* data, size_t len);
LT_API void             lt_torrent_info_destroy(lt_torrent_info* ti);

LT_API char*    lt_torrent_info_name(const lt_torrent_info* ti);
LT_API char*    lt_torrent_info_comment(const lt_torrent_info* ti);
LT_API char*    lt_torrent_info_creator(const lt_torrent_info* ti);
LT_API int64_t  lt_torrent_info_creation_date(const lt_torrent_info* ti);
LT_API int64_t  lt_torrent_info_total_size(const lt_torrent_info* ti);
LT_API int      lt_torrent_info_piece_length(const lt_torrent_info* ti);
LT_API int      lt_torrent_info_num_pieces(const lt_torrent_info* ti);
LT_API int      lt_torrent_info_piece_size(const lt_torrent_info* ti, int piece);
LT_API int      lt_torrent_info_is_private(const lt_torrent_info* ti);
LT_API int      lt_torrent_info_info_hash_v1(const lt_torrent_info* ti, uint8_t* out);
LT_API int      lt_torrent_info_info_hash_v2(const lt_torrent_info* ti, uint8_t* out);

LT_API int      lt_torrent_info_num_files(const lt_torrent_info* ti);
LT_API char*    lt_torrent_info_file_path(const lt_torrent_info* ti, int index);
LT_API char*    lt_torrent_info_file_name(const lt_torrent_info* ti, int index);
LT_API int64_t  lt_torrent_info_file_size(const lt_torrent_info* ti, int index);
LT_API int64_t  lt_torrent_info_file_offset(const lt_torrent_info* ti, int index);

LT_API int      lt_torrent_info_num_trackers(const lt_torrent_info* ti);
LT_API char*    lt_torrent_info_tracker_url(const lt_torrent_info* ti, int index);
LT_API int      lt_torrent_info_tracker_tier(const lt_torrent_info* ti, int index);

LT_API int      lt_torrent_info_num_web_seeds(const lt_torrent_info* ti);
LT_API char*    lt_torrent_info_web_seed_url(const lt_torrent_info* ti, int index);

LT_API char*    lt_torrent_info_make_magnet(const lt_torrent_info* ti);

/* ------------------------------------------------------------------ */
/* torrent_handle                                                      */
/* ------------------------------------------------------------------ */

/* Releases this handle only; the torrent stays in the session. */
LT_API void lt_torrent_destroy(lt_torrent* t);
LT_API int  lt_torrent_is_valid(const lt_torrent* t);
LT_API int  lt_torrent_info_hash_v1(const lt_torrent* t, uint8_t* out);
LT_API int  lt_torrent_info_hash_v2(const lt_torrent* t, uint8_t* out);
/* Metadata, or NULL while it is still being downloaded. Caller owns it. */
LT_API lt_torrent_info* lt_torrent_get_torrent_info(const lt_torrent* t);
LT_API char* lt_torrent_make_magnet(const lt_torrent* t);

LT_API void lt_torrent_pause(lt_torrent* t);
LT_API void lt_torrent_resume(lt_torrent* t);
LT_API void lt_torrent_set_flags(lt_torrent* t, uint64_t flags, uint64_t mask);
LT_API void lt_torrent_unset_flags(lt_torrent* t, uint64_t flags);
LT_API uint64_t lt_torrent_get_flags(const lt_torrent* t);

LT_API void lt_torrent_force_recheck(lt_torrent* t);
LT_API void lt_torrent_force_reannounce(lt_torrent* t);
LT_API void lt_torrent_force_dht_announce(lt_torrent* t);
LT_API void lt_torrent_clear_error(lt_torrent* t);
LT_API void lt_torrent_flush_cache(lt_torrent* t);

/* Result arrives as LT_ALERT_SAVE_RESUME_DATA (or SAVE_RESUME_DATA_FAILED). */
LT_API void lt_torrent_save_resume_data(lt_torrent* t, int flags);
LT_API int  lt_torrent_need_save_resume_data(const lt_torrent* t);

LT_API void lt_torrent_move_storage(lt_torrent* t, const char* path, int flags);
LT_API void lt_torrent_rename_file(lt_torrent* t, int index, const char* name);

LT_API void lt_torrent_set_upload_limit(lt_torrent* t, int limit);
LT_API int  lt_torrent_get_upload_limit(const lt_torrent* t);
LT_API void lt_torrent_set_download_limit(lt_torrent* t, int limit);
LT_API int  lt_torrent_get_download_limit(const lt_torrent* t);
LT_API void lt_torrent_set_max_connections(lt_torrent* t, int n);
LT_API int  lt_torrent_get_max_connections(const lt_torrent* t);
LT_API void lt_torrent_set_max_uploads(lt_torrent* t, int n);
LT_API int  lt_torrent_get_max_uploads(const lt_torrent* t);

LT_API int  lt_torrent_queue_position(const lt_torrent* t);
LT_API void lt_torrent_queue_position_up(lt_torrent* t);
LT_API void lt_torrent_queue_position_down(lt_torrent* t);
LT_API void lt_torrent_queue_position_top(lt_torrent* t);
LT_API void lt_torrent_queue_position_bottom(lt_torrent* t);
LT_API void lt_torrent_queue_position_set(lt_torrent* t, int position);

/* Streaming: ask for `piece` within `deadline_ms`. */
LT_API void lt_torrent_set_piece_deadline(lt_torrent* t, int piece, int deadline_ms, int alert_when_available);
LT_API void lt_torrent_reset_piece_deadline(lt_torrent* t, int piece);
LT_API void lt_torrent_clear_piece_deadlines(lt_torrent* t);
LT_API int  lt_torrent_have_piece(const lt_torrent* t, int piece);
/* Delivered as LT_ALERT_READ_PIECE. */
LT_API void lt_torrent_read_piece(lt_torrent* t, int piece);

LT_API void lt_torrent_set_file_priority(lt_torrent* t, int index, int priority);
LT_API int  lt_torrent_get_file_priority(const lt_torrent* t, int index);
/* `priorities` holds one byte per file. */
LT_API void lt_torrent_prioritize_files(lt_torrent* t, const uint8_t* priorities, int count);
/* Writes up to `cap` entries into `out`; returns the true file count. */
LT_API int  lt_torrent_get_file_priorities(const lt_torrent* t, uint8_t* out, int cap);
LT_API void lt_torrent_set_piece_priority(lt_torrent* t, int piece, int priority);
LT_API int  lt_torrent_get_piece_priority(const lt_torrent* t, int piece);

/* Bytes downloaded per file. Returns the true file count. */
LT_API int  lt_torrent_get_file_progress(const lt_torrent* t, int64_t* out, int cap);
/* One byte (0 or 1) per piece. Returns the true piece count. */
LT_API int  lt_torrent_get_pieces(const lt_torrent* t, uint8_t* out, int cap);

LT_API void lt_torrent_add_tracker(lt_torrent* t, const char* url, int tier);
LT_API void lt_torrent_add_url_seed(lt_torrent* t, const char* url);
LT_API void lt_torrent_remove_url_seed(lt_torrent* t, const char* url);

/* ------------------------------------------------------------------ */
/* torrent_status                                                      */
/* ------------------------------------------------------------------ */

/* Numeric status fields, transferred in one call as an int64 array.
 * Keep in sync with TorrentStatus.kt. */
typedef enum {
    LT_ST_STATE = 0,
    LT_ST_PROGRESS_PPM,          /* 0..1000000 */
    LT_ST_DOWNLOAD_RATE,
    LT_ST_UPLOAD_RATE,
    LT_ST_DOWNLOAD_PAYLOAD_RATE,
    LT_ST_UPLOAD_PAYLOAD_RATE,
    LT_ST_TOTAL_DOWNLOAD,
    LT_ST_TOTAL_UPLOAD,
    LT_ST_TOTAL_PAYLOAD_DOWNLOAD,
    LT_ST_TOTAL_PAYLOAD_UPLOAD,
    LT_ST_TOTAL_DONE,
    LT_ST_TOTAL,
    LT_ST_TOTAL_WANTED_DONE,
    LT_ST_TOTAL_WANTED,
    LT_ST_ALL_TIME_UPLOAD,
    LT_ST_ALL_TIME_DOWNLOAD,
    LT_ST_TOTAL_FAILED_BYTES,
    LT_ST_TOTAL_REDUNDANT_BYTES,
    LT_ST_NUM_PEERS,
    LT_ST_NUM_SEEDS,
    LT_ST_NUM_COMPLETE,
    LT_ST_NUM_INCOMPLETE,
    LT_ST_LIST_SEEDS,
    LT_ST_LIST_PEERS,
    LT_ST_CONNECT_CANDIDATES,
    LT_ST_NUM_PIECES,
    LT_ST_NUM_UPLOADS,
    LT_ST_NUM_CONNECTIONS,
    LT_ST_UPLOADS_LIMIT,
    LT_ST_CONNECTIONS_LIMIT,
    LT_ST_BLOCK_SIZE,
    LT_ST_QUEUE_POSITION,
    LT_ST_ADDED_TIME,            /* unix seconds */
    LT_ST_COMPLETED_TIME,
    LT_ST_LAST_SEEN_COMPLETE,
    LT_ST_ACTIVE_DURATION,       /* seconds */
    LT_ST_FINISHED_DURATION,
    LT_ST_SEEDING_DURATION,
    LT_ST_STORAGE_MODE,
    LT_ST_DISTRIBUTED_COPIES_PPM,
    LT_ST_FLAGS,                 /* LT_TORRENT_FLAG_* */
    LT_ST_ERROR_CODE,
    LT_ST_ERROR_FILE_INDEX,
    LT_ST_IS_SEEDING,
    LT_ST_IS_FINISHED,
    LT_ST_HAS_METADATA,
    LT_ST_HAS_INCOMING,
    LT_ST_MOVING_STORAGE,
    LT_ST_NEED_SAVE_RESUME,
    LT_ST_ANNOUNCING_TO_TRACKERS,
    LT_ST_ANNOUNCING_TO_LSD,
    LT_ST_ANNOUNCING_TO_DHT,
    LT_ST_NUM_FIELDS
} lt_status_field;

/* String fields, selected by lt_status_get_string(). */
typedef enum {
    LT_ST_STR_NAME = 0,
    LT_ST_STR_SAVE_PATH,
    LT_ST_STR_CURRENT_TRACKER,
    LT_ST_STR_ERROR
} lt_status_string;

LT_API lt_status* lt_torrent_get_status(const lt_torrent* t);
LT_API void       lt_status_destroy(lt_status* st);
/* Writes min(cap, LT_ST_NUM_FIELDS) values; returns how many were written. */
LT_API int        lt_status_get_fields(const lt_status* st, int64_t* out, int cap);
LT_API char*      lt_status_get_string(const lt_status* st, int which);
LT_API int        lt_status_info_hash_v1(const lt_status* st, uint8_t* out);
LT_API int        lt_status_info_hash_v2(const lt_status* st, uint8_t* out);
/* A fresh handle for the torrent this status describes. */
LT_API lt_torrent* lt_status_get_torrent(const lt_status* st);

/* ------------------------------------------------------------------ */
/* peer_info                                                           */
/* ------------------------------------------------------------------ */

typedef enum {
    LT_PEER_DOWNLOAD_RATE = 0,
    LT_PEER_UPLOAD_RATE,
    LT_PEER_PAYLOAD_DOWNLOAD_RATE,
    LT_PEER_PAYLOAD_UPLOAD_RATE,
    LT_PEER_TOTAL_DOWNLOAD,
    LT_PEER_TOTAL_UPLOAD,
    LT_PEER_PROGRESS_PPM,
    LT_PEER_FLAGS,
    LT_PEER_SOURCE,
    LT_PEER_CONNECTION_TYPE,
    LT_PEER_RTT,
    LT_PEER_NUM_PIECES,
    LT_PEER_DOWNLOAD_QUEUE_LENGTH,
    LT_PEER_UPLOAD_QUEUE_LENGTH,
    LT_PEER_PORT,
    LT_PEER_NUM_FIELDS
} lt_peer_field;

LT_API lt_peer_list* lt_torrent_get_peers(const lt_torrent* t);
LT_API int           lt_peer_list_size(const lt_peer_list* l);
LT_API int           lt_peer_list_get_fields(const lt_peer_list* l, int index, int64_t* out, int cap);
LT_API char*         lt_peer_list_address(const lt_peer_list* l, int index);
LT_API char*         lt_peer_list_client(const lt_peer_list* l, int index);
LT_API void          lt_peer_list_destroy(lt_peer_list* l);

/* ------------------------------------------------------------------ */
/* Alerts                                                              */
/* ------------------------------------------------------------------ */

/* Stable alert kinds. Alerts outside this list still arrive, tagged
 * LT_ALERT_OTHER, with their libtorrent type in LT_AL_NATIVE_TYPE and a
 * human-readable description available from lt_alert_get_string(). */
typedef enum {
    LT_ALERT_OTHER = 0,
    LT_ALERT_TORRENT_REMOVED,
    LT_ALERT_TORRENT_FINISHED,
    LT_ALERT_TORRENT_PAUSED,
    LT_ALERT_TORRENT_RESUMED,
    LT_ALERT_TORRENT_CHECKED,
    LT_ALERT_TORRENT_ERROR,
    LT_ALERT_TORRENT_DELETED,
    LT_ALERT_TORRENT_DELETE_FAILED,
    LT_ALERT_TORRENT_NEED_CERT,
    LT_ALERT_ADD_TORRENT,
    LT_ALERT_STATE_CHANGED,
    LT_ALERT_STATE_UPDATE,
    LT_ALERT_METADATA_RECEIVED,
    LT_ALERT_METADATA_FAILED,
    LT_ALERT_SAVE_RESUME_DATA,
    LT_ALERT_SAVE_RESUME_DATA_FAILED,
    LT_ALERT_FASTRESUME_REJECTED,
    LT_ALERT_STORAGE_MOVED,
    LT_ALERT_STORAGE_MOVED_FAILED,
    LT_ALERT_FILE_RENAMED,
    LT_ALERT_FILE_RENAME_FAILED,
    LT_ALERT_FILE_COMPLETED,
    LT_ALERT_FILE_ERROR,
    LT_ALERT_PIECE_FINISHED,
    LT_ALERT_READ_PIECE,
    LT_ALERT_HASH_FAILED,
    LT_ALERT_BLOCK_FINISHED,
    LT_ALERT_BLOCK_DOWNLOADING,
    LT_ALERT_PEER_CONNECT,
    LT_ALERT_PEER_DISCONNECTED,
    LT_ALERT_PEER_BLOCKED,
    LT_ALERT_PEER_BAN,
    LT_ALERT_PEER_ERROR,
    LT_ALERT_INVALID_REQUEST,
    LT_ALERT_TRACKER_ANNOUNCE,
    LT_ALERT_TRACKER_REPLY,
    LT_ALERT_TRACKER_WARNING,
    LT_ALERT_TRACKER_ERROR,
    LT_ALERT_SCRAPE_REPLY,
    LT_ALERT_SCRAPE_FAILED,
    LT_ALERT_DHT_REPLY,
    LT_ALERT_DHT_BOOTSTRAP,
    LT_ALERT_DHT_ERROR,
    LT_ALERT_DHT_STATS,
    LT_ALERT_EXTERNAL_IP,
    LT_ALERT_LISTEN_SUCCEEDED,
    LT_ALERT_LISTEN_FAILED,
    LT_ALERT_PORTMAP,
    LT_ALERT_PORTMAP_ERROR,
    LT_ALERT_SESSION_STATS,
    LT_ALERT_SESSION_ERROR,
    LT_ALERT_PERFORMANCE_WARNING,
    LT_ALERT_LOG,
    LT_ALERT_TORRENT_LOG,
    LT_ALERT_PEER_LOG,
    LT_ALERT_URL_SEED_ERROR,
    LT_ALERT_TRACKERID,
    LT_ALERT_CACHE_FLUSHED,
    LT_ALERT_KIND_COUNT
} lt_alert_kind;

/* Numeric alert fields, transferred in one call. Fields that do not apply to a
 * given alert are 0, or -1 for index-like fields. Keep in sync with Alert.kt. */
typedef enum {
    LT_AL_KIND = 0,              /* lt_alert_kind */
    LT_AL_NATIVE_TYPE,           /* libtorrent's own alert type id */
    LT_AL_CATEGORY,              /* LT_ALERT_CAT_* */
    LT_AL_TIMESTAMP_US,          /* microseconds since the session started */
    LT_AL_HAS_TORRENT,
    LT_AL_ERROR_CODE,
    LT_AL_PIECE_INDEX,
    LT_AL_FILE_INDEX,
    LT_AL_INT1,
    LT_AL_INT2,
    LT_AL_INT3,
    LT_AL_LONG1,
    LT_AL_LONG2,
    LT_AL_NUM_FIELDS
} lt_alert_field;

/* String payloads, selected by lt_alert_get_string(). */
typedef enum {
    LT_AL_STR_MESSAGE = 0,       /* alert::message(), always available */
    LT_AL_STR_WHAT,              /* alert::what(), the libtorrent type name */
    LT_AL_STR_ERROR,
    LT_AL_STR_NAME,
    LT_AL_STR_PATH,
    LT_AL_STR_URL,
    LT_AL_STR_ENDPOINT
} lt_alert_string;

/* Pops everything queued. The queue owns the alerts; destroy it when done, and
 * do not use any lt_alert from it afterwards. Never returns NULL. */
LT_API lt_alert_queue* lt_session_pop_alerts(lt_session* s);
LT_API int             lt_alert_queue_size(const lt_alert_queue* q);
LT_API const lt_alert* lt_alert_queue_at(const lt_alert_queue* q, int index);
LT_API void            lt_alert_queue_destroy(lt_alert_queue* q);

/* Blocks up to `timeout_ms` for at least one alert, then returns. */
LT_API void lt_session_wait_for_alert(lt_session* s, int timeout_ms);

LT_API int   lt_alert_get_fields(const lt_alert* a, int64_t* out, int cap);
LT_API char* lt_alert_get_string(const lt_alert* a, int which);
/* A new handle for the alert's torrent, or NULL. */
LT_API lt_torrent* lt_alert_get_torrent(const lt_alert* a);

/* LT_ALERT_SAVE_RESUME_DATA: the bencoded blob to persist. */
LT_API uint8_t* lt_alert_resume_data(const lt_alert* a, size_t* out_len);
/* LT_ALERT_READ_PIECE: the piece contents. */
LT_API uint8_t* lt_alert_piece_data(const lt_alert* a, size_t* out_len);

/* LT_ALERT_STATE_UPDATE: per-torrent statuses. */
LT_API int        lt_alert_num_statuses(const lt_alert* a);
/* Caller owns the result. */
LT_API lt_status* lt_alert_status_at(const lt_alert* a, int index);

/* LT_ALERT_SESSION_STATS: the counter array. Returns the true counter count. */
LT_API int         lt_alert_stats_counters(const lt_alert* a, int64_t* out, int cap);
/* Names for the session-stats counters, in the same order. */
LT_API int         lt_session_stats_count(void);
LT_API const char* lt_session_stats_name(int index);
LT_API int         lt_session_stats_index_by_name(const char* name);

#ifdef __cplusplus
} /* extern "C" */
#endif

#endif /* LIBTORRENT_C_H */
