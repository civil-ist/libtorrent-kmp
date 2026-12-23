/*
 * libtorrent-kmp -- implementation of the C ABI declared in libtorrent_c.h.
 *
 * Two decisions shape this file:
 *
 *  1. Alerts are *copied* out of libtorrent at pop time. libtorrent only
 *     guarantees an alert stays alive until the next pop_alerts() call, which
 *     is an easy way for a garbage-collected caller to end up reading freed
 *     memory. Materialising each alert into an owned record removes that
 *     hazard entirely, at the cost of formatting message() eagerly.
 *
 *  2. Enums crossing the boundary are this shim's own, mapped by name rather
 *     than passed through numerically, so the Kotlin API stays stable when
 *     libtorrent renumbers something.
 */

#include "libtorrent_c.h"

#include <libtorrent/add_torrent_params.hpp>
#include <libtorrent/alert.hpp>
#include <libtorrent/alert_types.hpp>
#include <libtorrent/announce_entry.hpp>
#include <libtorrent/bdecode.hpp>
#include <libtorrent/bencode.hpp>
#include <libtorrent/error_code.hpp>
#include <libtorrent/load_torrent.hpp>
#include <libtorrent/magnet_uri.hpp>
#include <libtorrent/operations.hpp>
#include <libtorrent/peer_info.hpp>
#include <libtorrent/read_resume_data.hpp>
#include <libtorrent/session.hpp>
#include <libtorrent/session_params.hpp>
#include <libtorrent/session_stats.hpp>
#include <libtorrent/settings_pack.hpp>
#include <libtorrent/torrent_flags.hpp>
#include <libtorrent/torrent_handle.hpp>
#include <libtorrent/torrent_info.hpp>
#include <libtorrent/torrent_status.hpp>
#include <libtorrent/version.hpp>
#include <libtorrent/write_resume_data.hpp>

#include <algorithm>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <new>
#include <string>
#include <vector>

namespace lt = libtorrent;

/* ================================================================== */
/* Error plumbing                                                      */
/* ================================================================== */

namespace {

thread_local int g_error_code = 0;
thread_local std::string g_error_message;

void set_error(int code, std::string message)
{
    g_error_code = code;
    g_error_message = std::move(message);
}

void set_error(lt::error_code const& ec)
{
    set_error(ec.value(), ec.message());
}

void clear_error()
{
    g_error_code = 0;
    g_error_message.clear();
}

/* Every entry point is wrapped so a C++ exception can never unwind into C
 * (or into Kotlin/Native, where it would abort the process). */
template <typename F>
auto guard(F&& fn, decltype(fn()) fallback) -> decltype(fn())
{
    try {
        clear_error();
        return fn();
    } catch (lt::system_error const& e) {
        set_error(e.code().value(), e.what());
    } catch (std::exception const& e) {
        set_error(-1, e.what());
    } catch (...) {
        set_error(-1, "unknown error");
    }
    return fallback;
}

template <typename F>
void guard_void(F&& fn)
{
    try {
        clear_error();
        fn();
    } catch (lt::system_error const& e) {
        set_error(e.code().value(), e.what());
    } catch (std::exception const& e) {
        set_error(-1, e.what());
    } catch (...) {
        set_error(-1, "unknown error");
    }
}

char* dup_string(std::string const& s)
{
    auto* out = static_cast<char*>(std::malloc(s.size() + 1));
    if (out == nullptr) return nullptr;
    std::memcpy(out, s.data(), s.size());
    out[s.size()] = '\0';
    return out;
}

char* dup_string(char const* s)
{
    return dup_string(std::string(s == nullptr ? "" : s));
}

uint8_t* dup_buffer(void const* data, size_t len, size_t* out_len)
{
    if (out_len != nullptr) *out_len = len;
    // malloc(0) may legitimately return NULL, which the caller reads as failure.
    auto* out = static_cast<uint8_t*>(std::malloc(len == 0 ? 1 : len));
    if (out == nullptr) {
        if (out_len != nullptr) *out_len = 0;
        return nullptr;
    }
    if (len != 0) std::memcpy(out, data, len);
    return out;
}

template <typename Container>
uint8_t* dup_buffer(Container const& c, size_t* out_len)
{
    return dup_buffer(c.data(), c.size(), out_len);
}

std::string endpoint_to_string(lt::tcp::endpoint const& ep)
{
    auto const addr = ep.address().to_string();
    if (ep.address().is_v6()) return "[" + addr + "]:" + std::to_string(ep.port());
    return addr + ":" + std::to_string(ep.port());
}

std::string address_to_string(lt::address const& a)
{
    return a.to_string();
}

/*
 * add_torrent_params carries the info-hash in one of two places depending on
 * how it was built: parse_magnet_uri() fills in `info_hashes`, while loading a
 * .torrent file fills in `ti` and leaves `info_hashes` empty. Callers should
 * not have to care, so fall back to the metadata.
 */
lt::info_hash_t const& params_info_hashes(lt::add_torrent_params const& atp)
{
    if (atp.info_hashes.has_v1() || atp.info_hashes.has_v2()) return atp.info_hashes;
    if (atp.ti) return atp.ti->info_hashes();
    return atp.info_hashes;
}

} // namespace

/* ================================================================== */
/* Concrete definitions for the opaque handles                         */
/* ================================================================== */

struct lt_settings      { lt::settings_pack pack; };
struct lt_session       { std::unique_ptr<lt::session> ses; };
struct lt_add_params    { lt::add_torrent_params atp; };
struct lt_torrent       { lt::torrent_handle handle; };
/*
 * libtorrent 2.1 keeps a .torrent's metadata -- trackers, web seeds, comment,
 * creator, creation date -- in the add_torrent_params that load_torrent_*()
 * returns, not in torrent_info. `meta` carries them beside the info, filled
 * from wherever the info came from: a file or buffer has all of them, an
 * add_params what it holds, and a live torrent its current trackers and seeds.
 */
struct lt_torrent_info  { std::shared_ptr<const lt::torrent_info> ti; lt::add_torrent_params meta; };
struct lt_status        { lt::torrent_status status; };
struct lt_torrent_list  { std::vector<lt::torrent_handle> handles; };

struct lt_peer_list {
    std::vector<lt::peer_info> peers;
};

/* An alert flattened into memory we own. See the note at the top of the file. */
struct lt_alert {
    int64_t fields[LT_AL_NUM_FIELDS] = {};
    std::string message;
    std::string what;
    std::string error;
    std::string name;
    std::string path;
    std::string url;
    std::string endpoint;
    lt::torrent_handle handle;
    std::vector<char> blob;
    std::vector<lt::torrent_status> statuses;
    std::vector<int64_t> counters;
};

struct lt_alert_queue {
    std::vector<std::unique_ptr<lt_alert>> items;
};

/* ================================================================== */
/* Library info, memory, errors                                        */
/* ================================================================== */

extern "C" {

const char* lt_version_string(void) { return LIBTORRENT_VERSION; }
int lt_version_num(void) { return LIBTORRENT_VERSION_NUM; }

int lt_has_ssl(void)
{
#ifdef TORRENT_USE_OPENSSL
    return 1;
#else
    return 0;
#endif
}

void lt_free_string(char* s) { std::free(s); }
void lt_free_buffer(uint8_t* b) { std::free(b); }

int lt_last_error_code(void) { return g_error_code; }
const char* lt_last_error_message(void) { return g_error_message.c_str(); }
void lt_clear_error(void) { clear_error(); }

/* ================================================================== */
/* Settings                                                            */
/* ================================================================== */

lt_settings* lt_settings_create(void)
{
    return guard([&]() -> lt_settings* {
        auto* s = new lt_settings();
        s->pack = lt::default_settings();
        return s;
    }, nullptr);
}

void lt_settings_destroy(lt_settings* s) { delete s; }

int lt_setting_by_name(const char* name)
{
    if (name == nullptr) return -1;
    return guard([&] { return lt::setting_by_name(name); }, -1);
}

const char* lt_setting_name(int setting)
{
    return guard([&]() -> char const* { return lt::name_for_setting(setting); }, nullptr);
}

int lt_setting_type(int setting)
{
    int const masked = setting & lt::settings_pack::type_mask;
    switch (masked) {
        case lt::settings_pack::string_type_base: return LT_SETTING_TYPE_STRING;
        case lt::settings_pack::int_type_base:    return LT_SETTING_TYPE_INT;
        case lt::settings_pack::bool_type_base:   return LT_SETTING_TYPE_BOOL;
        default: return LT_SETTING_TYPE_UNKNOWN;
    }
}

void lt_settings_set_int(lt_settings* s, int setting, int value)
{
    if (s == nullptr) return;
    guard_void([&] { s->pack.set_int(setting, value); });
}

void lt_settings_set_bool(lt_settings* s, int setting, int value)
{
    if (s == nullptr) return;
    guard_void([&] { s->pack.set_bool(setting, value != 0); });
}

void lt_settings_set_str(lt_settings* s, int setting, const char* value)
{
    if (s == nullptr) return;
    guard_void([&] { s->pack.set_str(setting, value == nullptr ? "" : value); });
}

int lt_settings_get_int(const lt_settings* s, int setting)
{
    if (s == nullptr) return 0;
    return guard([&] { return s->pack.get_int(setting); }, 0);
}

int lt_settings_get_bool(const lt_settings* s, int setting)
{
    if (s == nullptr) return 0;
    return guard([&] { return s->pack.get_bool(setting) ? 1 : 0; }, 0);
}

char* lt_settings_get_str(const lt_settings* s, int setting)
{
    if (s == nullptr) return nullptr;
    return guard([&] { return dup_string(s->pack.get_str(setting)); }, nullptr);
}

/* ================================================================== */
/* Session                                                             */
/* ================================================================== */

lt_session* lt_session_create(const lt_settings* settings)
{
    return guard([&]() -> lt_session* {
        lt::session_params params = settings != nullptr
            ? lt::session_params(settings->pack)
            : lt::session_params();
        auto out = std::unique_ptr<lt_session>(new lt_session());
        out->ses = std::unique_ptr<lt::session>(new lt::session(std::move(params)));
        return out.release();
    }, nullptr);
}

lt_session* lt_session_create_from_state(const uint8_t* data, size_t len,
                                         const lt_settings* overrides)
{
    return guard([&]() -> lt_session* {
        if (data == nullptr) {
            set_error(-1, "session state buffer is null");
            return nullptr;
        }
        lt::span<char const> buf(reinterpret_cast<char const*>(data), static_cast<long>(len));
        lt::session_params params = lt::read_session_params(buf);
        if (overrides != nullptr) {
            // Caller-supplied values win over whatever was persisted.
            params.settings = overrides->pack;
        }
        auto out = std::unique_ptr<lt_session>(new lt_session());
        out->ses = std::unique_ptr<lt::session>(new lt::session(std::move(params)));
        return out.release();
    }, nullptr);
}

void lt_session_destroy(lt_session* s)
{
    if (s == nullptr) return;
    // ~session blocks while the io thread shuts down; that is the caller's
    // expectation for a synchronous close.
    guard_void([&] { delete s; });
}

void lt_session_pause(lt_session* s)
{
    if (s == nullptr) return;
    guard_void([&] { s->ses->pause(); });
}

void lt_session_resume(lt_session* s)
{
    if (s == nullptr) return;
    guard_void([&] { s->ses->resume(); });
}

int lt_session_is_paused(const lt_session* s)
{
    if (s == nullptr) return 0;
    return guard([&] { return s->ses->is_paused() ? 1 : 0; }, 0);
}

int lt_session_is_valid(const lt_session* s)
{
    if (s == nullptr || !s->ses) return 0;
    return guard([&] { return s->ses->is_valid() ? 1 : 0; }, 0);
}

void lt_session_apply_settings(lt_session* s, const lt_settings* settings)
{
    if (s == nullptr || settings == nullptr) return;
    guard_void([&] { s->ses->apply_settings(settings->pack); });
}

lt_settings* lt_session_get_settings(const lt_session* s)
{
    if (s == nullptr) return nullptr;
    return guard([&]() -> lt_settings* {
        auto* out = new lt_settings();
        out->pack = s->ses->get_settings();
        return out;
    }, nullptr);
}

int lt_session_listen_port(const lt_session* s)
{
    if (s == nullptr) return 0;
    return guard([&] { return s->ses->listen_port(); }, 0);
}

int lt_session_is_listening(const lt_session* s)
{
    if (s == nullptr) return 0;
    return guard([&] { return s->ses->is_listening() ? 1 : 0; }, 0);
}

int lt_session_ssl_listen_port(const lt_session* s)
{
    if (s == nullptr) return 0;
    return guard([&] { return s->ses->ssl_listen_port(); }, 0);
}

void lt_session_post_torrent_updates(lt_session* s)
{
    if (s == nullptr) return;
    guard_void([&] { s->ses->post_torrent_updates(); });
}

void lt_session_post_session_stats(lt_session* s)
{
    if (s == nullptr) return;
    guard_void([&] { s->ses->post_session_stats(); });
}

void lt_session_post_dht_stats(lt_session* s)
{
    if (s == nullptr) return;
    guard_void([&] { s->ses->post_dht_stats(); });
}

int lt_session_is_dht_running(const lt_session* s)
{
    if (s == nullptr) return 0;
    return guard([&] { return s->ses->is_dht_running() ? 1 : 0; }, 0);
}

void lt_session_add_dht_node(lt_session* s, const char* host, int port)
{
    if (s == nullptr || host == nullptr) return;
    guard_void([&] { s->ses->add_dht_node({host, port}); });
}

uint8_t* lt_session_save_state(const lt_session* s, size_t* out_len)
{
    if (out_len != nullptr) *out_len = 0;
    if (s == nullptr) return nullptr;
    return guard([&]() -> uint8_t* {
        auto params = s->ses->session_state();
        auto buf = lt::write_session_params_buf(params);
        return dup_buffer(buf, out_len);
    }, nullptr);
}

lt_torrent* lt_session_add_torrent(lt_session* s, const lt_add_params* p)
{
    if (s == nullptr || p == nullptr) return nullptr;
    return guard([&]() -> lt_torrent* {
        lt::error_code ec;
        lt::torrent_handle h = s->ses->add_torrent(p->atp, ec);
        if (ec) {
            set_error(ec);
            return nullptr;
        }
        auto* out = new lt_torrent();
        out->handle = std::move(h);
        return out;
    }, nullptr);
}

void lt_session_async_add_torrent(lt_session* s, const lt_add_params* p)
{
    if (s == nullptr || p == nullptr) return;
    guard_void([&] { s->ses->async_add_torrent(p->atp); });
}

void lt_session_remove_torrent(lt_session* s, const lt_torrent* t, int delete_files)
{
    if (s == nullptr || t == nullptr) return;
    guard_void([&] {
        s->ses->remove_torrent(t->handle,
            delete_files != 0 ? lt::session::delete_files : lt::remove_flags_t{});
    });
}

lt_torrent* lt_session_find_torrent(lt_session* s, const uint8_t* info_hash)
{
    if (s == nullptr || info_hash == nullptr) return nullptr;
    return guard([&]() -> lt_torrent* {
        lt::sha1_hash h(reinterpret_cast<char const*>(info_hash));
        lt::torrent_handle handle = s->ses->find_torrent(h);
        if (!handle.is_valid()) return nullptr;
        auto* out = new lt_torrent();
        out->handle = std::move(handle);
        return out;
    }, nullptr);
}

lt_torrent_list* lt_session_get_torrents(lt_session* s)
{
    if (s == nullptr) return nullptr;
    return guard([&]() -> lt_torrent_list* {
        auto* out = new lt_torrent_list();
        out->handles = s->ses->get_torrents();
        return out;
    }, nullptr);
}

int lt_torrent_list_size(const lt_torrent_list* l)
{
    return l == nullptr ? 0 : static_cast<int>(l->handles.size());
}

lt_torrent* lt_torrent_list_at(const lt_torrent_list* l, int index)
{
    if (l == nullptr || index < 0 || index >= static_cast<int>(l->handles.size())) return nullptr;
    return guard([&]() -> lt_torrent* {
        auto* out = new lt_torrent();
        out->handle = l->handles[static_cast<size_t>(index)];
        return out;
    }, nullptr);
}

void lt_torrent_list_destroy(lt_torrent_list* l) { delete l; }

/* ================================================================== */
/* add_torrent_params                                                  */
/* ================================================================== */

lt_add_params* lt_add_params_create(void)
{
    return guard([&]() -> lt_add_params* { return new lt_add_params(); }, nullptr);
}

lt_add_params* lt_add_params_from_magnet(const char* uri)
{
    if (uri == nullptr) return nullptr;
    return guard([&]() -> lt_add_params* {
        lt::error_code ec;
        lt::add_torrent_params atp = lt::parse_magnet_uri(uri, ec);
        if (ec) {
            set_error(ec);
            return nullptr;
        }
        auto* out = new lt_add_params();
        out->atp = std::move(atp);
        return out;
    }, nullptr);
}

lt_add_params* lt_add_params_from_torrent_file(const char* path)
{
    if (path == nullptr) return nullptr;
    return guard([&]() -> lt_add_params* {
        auto* out = new lt_add_params();
        out->atp = lt::load_torrent_file(std::string(path));
        return out;
    }, nullptr);
}

lt_add_params* lt_add_params_from_torrent_buffer(const uint8_t* data, size_t len)
{
    if (data == nullptr) return nullptr;
    return guard([&]() -> lt_add_params* {
        lt::span<char const> buf(reinterpret_cast<char const*>(data), static_cast<long>(len));
        auto* out = new lt_add_params();
        out->atp = lt::load_torrent_buffer(buf);
        return out;
    }, nullptr);
}

lt_add_params* lt_add_params_from_resume_data(const uint8_t* data, size_t len)
{
    if (data == nullptr) return nullptr;
    return guard([&]() -> lt_add_params* {
        lt::error_code ec;
        lt::span<char const> buf(reinterpret_cast<char const*>(data), static_cast<long>(len));
        lt::add_torrent_params atp = lt::read_resume_data(buf, ec);
        if (ec) {
            set_error(ec);
            return nullptr;
        }
        auto* out = new lt_add_params();
        out->atp = std::move(atp);
        return out;
    }, nullptr);
}

void lt_add_params_destroy(lt_add_params* p) { delete p; }

void lt_add_params_set_save_path(lt_add_params* p, const char* path)
{
    if (p == nullptr) return;
    guard_void([&] { p->atp.save_path = path == nullptr ? "" : path; });
}

char* lt_add_params_get_save_path(const lt_add_params* p)
{
    if (p == nullptr) return nullptr;
    return guard([&] { return dup_string(p->atp.save_path); }, nullptr);
}

void lt_add_params_set_name(lt_add_params* p, const char* name)
{
    if (p == nullptr) return;
    guard_void([&] { p->atp.name = name == nullptr ? "" : name; });
}

char* lt_add_params_get_name(const lt_add_params* p)
{
    if (p == nullptr) return nullptr;
    return guard([&] { return dup_string(p->atp.name); }, nullptr);
}

void lt_add_params_set_flags(lt_add_params* p, uint64_t flags)
{
    if (p == nullptr) return;
    guard_void([&] { p->atp.flags = lt::torrent_flags_t(flags); });
}

uint64_t lt_add_params_get_flags(const lt_add_params* p)
{
    if (p == nullptr) return 0;
    return guard([&] { return static_cast<uint64_t>(
        static_cast<lt::torrent_flags_t::underlying_type>(p->atp.flags)); }, uint64_t{0});
}

void lt_add_params_set_storage_mode(lt_add_params* p, int mode)
{
    if (p == nullptr) return;
    guard_void([&] {
        p->atp.storage_mode = mode == LT_STORAGE_ALLOCATE
            ? lt::storage_mode_allocate
            : lt::storage_mode_sparse;
    });
}

void lt_add_params_set_upload_limit(lt_add_params* p, int limit)
{
    if (p != nullptr) p->atp.upload_limit = limit;
}

int lt_add_params_get_upload_limit(const lt_add_params* p)
{
    return p == nullptr ? -1 : p->atp.upload_limit;
}

void lt_add_params_set_download_limit(lt_add_params* p, int limit)
{
    if (p != nullptr) p->atp.download_limit = limit;
}

int lt_add_params_get_download_limit(const lt_add_params* p)
{
    return p == nullptr ? -1 : p->atp.download_limit;
}

void lt_add_params_set_max_connections(lt_add_params* p, int n)
{
    if (p != nullptr) p->atp.max_connections = n;
}

int lt_add_params_get_max_connections(const lt_add_params* p)
{
    return p == nullptr ? -1 : p->atp.max_connections;
}

void lt_add_params_set_max_uploads(lt_add_params* p, int n)
{
    if (p != nullptr) p->atp.max_uploads = n;
}

int lt_add_params_get_max_uploads(const lt_add_params* p)
{
    return p == nullptr ? -1 : p->atp.max_uploads;
}

void lt_add_params_set_trackerid(lt_add_params* p, const char* id)
{
    if (p == nullptr) return;
    guard_void([&] { p->atp.trackerid = id == nullptr ? "" : id; });
}

char* lt_add_params_get_trackerid(const lt_add_params* p)
{
    if (p == nullptr) return nullptr;
    return guard([&] { return dup_string(p->atp.trackerid); }, nullptr);
}

int lt_add_params_get_storage_mode(const lt_add_params* p)
{
    if (p == nullptr) return LT_STORAGE_SPARSE;
    return p->atp.storage_mode == lt::storage_mode_allocate
        ? LT_STORAGE_ALLOCATE : LT_STORAGE_SPARSE;
}

void lt_add_params_add_tracker(lt_add_params* p, const char* url, int tier)
{
    if (p == nullptr || url == nullptr) return;
    guard_void([&] {
        p->atp.trackers.emplace_back(url);
        p->atp.tracker_tiers.push_back(tier);
    });
}

void lt_add_params_add_url_seed(lt_add_params* p, const char* url)
{
    if (p == nullptr || url == nullptr) return;
    guard_void([&] { p->atp.url_seeds.emplace_back(url); });
}

void lt_add_params_add_dht_node(lt_add_params* p, const char* host, int port)
{
    if (p == nullptr || host == nullptr) return;
    guard_void([&] { p->atp.dht_nodes.emplace_back(host, port); });
}

void lt_add_params_set_file_priority(lt_add_params* p, int file_index, int priority)
{
    if (p == nullptr || file_index < 0) return;
    guard_void([&] {
        auto& prios = p->atp.file_priorities;
        if (static_cast<size_t>(file_index) >= prios.size())
            prios.resize(static_cast<size_t>(file_index) + 1, lt::default_priority);
        prios[static_cast<size_t>(file_index)] = lt::download_priority_t(
            static_cast<uint8_t>(priority));
    });
}

void lt_add_params_set_torrent_info(lt_add_params* p, const lt_torrent_info* ti)
{
    if (p == nullptr) return;
    guard_void([&] { p->atp.ti = ti == nullptr ? nullptr : ti->ti; });
}

lt_torrent_info* lt_add_params_get_torrent_info(const lt_add_params* p)
{
    if (p == nullptr || !p->atp.ti) return nullptr;
    return guard([&]() -> lt_torrent_info* {
        // Shares ownership of the same torrent_info; destroying the returned
        // handle does not disturb `p`.
        auto* out = new lt_torrent_info();
        out->ti = p->atp.ti;
        out->meta.trackers = p->atp.trackers;
        out->meta.tracker_tiers = p->atp.tracker_tiers;
        out->meta.url_seeds = p->atp.url_seeds;
        out->meta.comment = p->atp.comment;
        out->meta.created_by = p->atp.created_by;
        out->meta.creation_date = p->atp.creation_date;
        return out;
    }, nullptr);
}

int lt_add_params_info_hash_v1(const lt_add_params* p, uint8_t* out)
{
    if (p == nullptr || out == nullptr) return 0;
    return guard([&] {
        auto const& ih = params_info_hashes(p->atp);
        if (!ih.has_v1()) return 0;
        std::memcpy(out, ih.v1.data(), 20);
        return 1;
    }, 0);
}

int lt_add_params_info_hash_v2(const lt_add_params* p, uint8_t* out)
{
    if (p == nullptr || out == nullptr) return 0;
    return guard([&] {
        auto const& ih = params_info_hashes(p->atp);
        if (!ih.has_v2()) return 0;
        std::memcpy(out, ih.v2.data(), 32);
        return 1;
    }, 0);
}

char* lt_add_params_make_magnet(const lt_add_params* p)
{
    if (p == nullptr) return nullptr;
    return guard([&] { return dup_string(lt::make_magnet_uri(p->atp)); }, nullptr);
}

uint8_t* lt_add_params_write_resume_data(const lt_add_params* p, size_t* out_len)
{
    if (out_len != nullptr) *out_len = 0;
    if (p == nullptr) return nullptr;
    return guard([&]() -> uint8_t* {
        auto buf = lt::write_resume_data_buf(p->atp);
        return dup_buffer(buf, out_len);
    }, nullptr);
}

uint8_t* lt_add_params_write_torrent_file(const lt_add_params* p, size_t* out_len)
{
    if (out_len != nullptr) *out_len = 0;
    if (p == nullptr) return nullptr;
    return guard([&]() -> uint8_t* {
        auto buf = lt::write_torrent_file_buf(p->atp, {});
        return dup_buffer(buf, out_len);
    }, nullptr);
}

/* ================================================================== */
/* torrent_info                                                        */
/* ================================================================== */

lt_torrent_info* lt_torrent_info_from_file(const char* path)
{
    if (path == nullptr) return nullptr;
    return guard([&]() -> lt_torrent_info* {
        auto* out = new lt_torrent_info();
        out->meta = lt::load_torrent_file(std::string(path));
        out->ti = out->meta.ti;
        return out;
    }, nullptr);
}

lt_torrent_info* lt_torrent_info_from_buffer(const uint8_t* data, size_t len)
{
    if (data == nullptr) return nullptr;
    return guard([&]() -> lt_torrent_info* {
        lt::span<char const> buf(reinterpret_cast<char const*>(data), static_cast<long>(len));
        auto* out = new lt_torrent_info();
        out->meta = lt::load_torrent_buffer(buf);
        out->ti = out->meta.ti;
        return out;
    }, nullptr);
}

void lt_torrent_info_destroy(lt_torrent_info* ti) { delete ti; }

#define LT_TI_GUARD(ti, expr, fallback) \
    (((ti) == nullptr || !(ti)->ti) ? (fallback) : guard([&] { return (expr); }, fallback))

char* lt_torrent_info_name(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, dup_string(ti->ti->name()), nullptr);
}

char* lt_torrent_info_comment(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, dup_string(ti->meta.comment), nullptr);
}

char* lt_torrent_info_creator(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, dup_string(ti->meta.created_by), nullptr);
}

int64_t lt_torrent_info_creation_date(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, static_cast<int64_t>(ti->meta.creation_date), int64_t{0});
}

int64_t lt_torrent_info_total_size(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, static_cast<int64_t>(ti->ti->total_size()), int64_t{0});
}

int lt_torrent_info_piece_length(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, ti->ti->piece_length(), 0);
}

int lt_torrent_info_num_pieces(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, ti->ti->num_pieces(), 0);
}

int lt_torrent_info_piece_size(const lt_torrent_info* ti, int piece)
{
    return LT_TI_GUARD(ti, ti->ti->piece_size(lt::piece_index_t{piece}), 0);
}

int lt_torrent_info_is_private(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, ti->ti->priv() ? 1 : 0, 0);
}

int lt_torrent_info_info_hash_v1(const lt_torrent_info* ti, uint8_t* out)
{
    if (out == nullptr) return 0;
    return LT_TI_GUARD(ti, [&] {
        if (!ti->ti->info_hashes().has_v1()) return 0;
        std::memcpy(out, ti->ti->info_hashes().v1.data(), 20);
        return 1;
    }(), 0);
}

int lt_torrent_info_info_hash_v2(const lt_torrent_info* ti, uint8_t* out)
{
    if (out == nullptr) return 0;
    return LT_TI_GUARD(ti, [&] {
        if (!ti->ti->info_hashes().has_v2()) return 0;
        std::memcpy(out, ti->ti->info_hashes().v2.data(), 32);
        return 1;
    }(), 0);
}

int lt_torrent_info_num_files(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, ti->ti->layout().num_files(), 0);
}

char* lt_torrent_info_file_path(const lt_torrent_info* ti, int index)
{
    return LT_TI_GUARD(ti, dup_string(ti->ti->layout().file_path(lt::file_index_t{index})), nullptr);
}

char* lt_torrent_info_file_name(const lt_torrent_info* ti, int index)
{
    return LT_TI_GUARD(ti,
        dup_string(std::string(ti->ti->layout().file_name(lt::file_index_t{index}))), nullptr);
}

int64_t lt_torrent_info_file_size(const lt_torrent_info* ti, int index)
{
    return LT_TI_GUARD(ti,
        static_cast<int64_t>(ti->ti->layout().file_size(lt::file_index_t{index})), int64_t{0});
}

int64_t lt_torrent_info_file_offset(const lt_torrent_info* ti, int index)
{
    return LT_TI_GUARD(ti,
        static_cast<int64_t>(ti->ti->layout().file_offset(lt::file_index_t{index})), int64_t{0});
}

int lt_torrent_info_num_trackers(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, static_cast<int>(ti->meta.trackers.size()), 0);
}

char* lt_torrent_info_tracker_url(const lt_torrent_info* ti, int index)
{
    if (ti == nullptr || !ti->ti) return nullptr;
    return guard([&]() -> char* {
        auto const& t = ti->meta.trackers;
        if (index < 0 || index >= static_cast<int>(t.size())) return nullptr;
        return dup_string(t[static_cast<size_t>(index)]);
    }, nullptr);
}

int lt_torrent_info_tracker_tier(const lt_torrent_info* ti, int index)
{
    if (ti == nullptr || !ti->ti) return 0;
    return guard([&] {
        auto const& tiers = ti->meta.tracker_tiers;
        if (index < 0 || index >= static_cast<int>(ti->meta.trackers.size())) return 0;
        return index < static_cast<int>(tiers.size()) ? tiers[static_cast<size_t>(index)] : 0;
    }, 0);
}

int lt_torrent_info_num_web_seeds(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, static_cast<int>(ti->meta.url_seeds.size()), 0);
}

char* lt_torrent_info_web_seed_url(const lt_torrent_info* ti, int index)
{
    if (ti == nullptr || !ti->ti) return nullptr;
    return guard([&]() -> char* {
        auto const& w = ti->meta.url_seeds;
        if (index < 0 || index >= static_cast<int>(w.size())) return nullptr;
        return dup_string(w[static_cast<size_t>(index)]);
    }, nullptr);
}

char* lt_torrent_info_make_magnet(const lt_torrent_info* ti)
{
    return LT_TI_GUARD(ti, [&] {
        lt::add_torrent_params p = ti->meta;
        p.ti = ti->ti;
        return dup_string(lt::make_magnet_uri(p));
    }(), nullptr);
}

#undef LT_TI_GUARD

/* ================================================================== */
/* torrent_handle                                                      */
/* ================================================================== */

void lt_torrent_destroy(lt_torrent* t) { delete t; }

int lt_torrent_is_valid(const lt_torrent* t)
{
    if (t == nullptr) return 0;
    return guard([&] { return t->handle.is_valid() ? 1 : 0; }, 0);
}

int lt_torrent_info_hash_v1(const lt_torrent* t, uint8_t* out)
{
    if (t == nullptr || out == nullptr) return 0;
    return guard([&] {
        auto ih = t->handle.info_hashes();
        if (!ih.has_v1()) return 0;
        std::memcpy(out, ih.v1.data(), 20);
        return 1;
    }, 0);
}

int lt_torrent_info_hash_v2(const lt_torrent* t, uint8_t* out)
{
    if (t == nullptr || out == nullptr) return 0;
    return guard([&] {
        auto ih = t->handle.info_hashes();
        if (!ih.has_v2()) return 0;
        std::memcpy(out, ih.v2.data(), 32);
        return 1;
    }, 0);
}

lt_torrent_info* lt_torrent_get_torrent_info(const lt_torrent* t)
{
    if (t == nullptr) return nullptr;
    return guard([&]() -> lt_torrent_info* {
        auto ti = t->handle.torrent_file();
        if (!ti) return nullptr;
        auto* out = new lt_torrent_info();
        out->ti = std::move(ti);
        for (auto const& entry : t->handle.trackers()) {
            out->meta.trackers.push_back(entry.url);
            out->meta.tracker_tiers.push_back(entry.tier);
        }
        for (auto const& url : t->handle.url_seeds()) out->meta.url_seeds.push_back(url);
        return out;
    }, nullptr);
}

char* lt_torrent_make_magnet(const lt_torrent* t)
{
    if (t == nullptr) return nullptr;
    return guard([&]() -> char* {
        // libtorrent 2.1 makes a magnet only from add_torrent_params.
        lt::add_torrent_params p;
        p.info_hashes = t->handle.info_hashes();
        p.name = t->handle.status(lt::torrent_handle::query_name).name;
        for (auto const& entry : t->handle.trackers()) {
            p.trackers.push_back(entry.url);
            p.tracker_tiers.push_back(entry.tier);
        }
        for (auto const& url : t->handle.url_seeds()) p.url_seeds.push_back(url);
        return dup_string(lt::make_magnet_uri(p));
    }, nullptr);
}

void lt_torrent_pause(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.pause(); });
}

void lt_torrent_resume(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.resume(); });
}

void lt_torrent_set_flags(lt_torrent* t, uint64_t flags, uint64_t mask)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.set_flags(lt::torrent_flags_t(flags), lt::torrent_flags_t(mask)); });
}

void lt_torrent_unset_flags(lt_torrent* t, uint64_t flags)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.unset_flags(lt::torrent_flags_t(flags)); });
}

uint64_t lt_torrent_get_flags(const lt_torrent* t)
{
    if (t == nullptr) return 0;
    return guard([&] { return static_cast<uint64_t>(
        static_cast<lt::torrent_flags_t::underlying_type>(t->handle.flags())); }, uint64_t{0});
}

void lt_torrent_force_recheck(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.force_recheck(); });
}

void lt_torrent_force_reannounce(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.force_reannounce(); });
}

void lt_torrent_force_dht_announce(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.force_dht_announce(); });
}

void lt_torrent_clear_error(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.clear_error(); });
}

void lt_torrent_flush_cache(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.flush_cache(); });
}

void lt_torrent_save_resume_data(lt_torrent* t, int flags)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.save_resume_data(lt::resume_data_flags_t(
        static_cast<lt::resume_data_flags_t::underlying_type>(flags))); });
}

int lt_torrent_need_save_resume_data(const lt_torrent* t)
{
    if (t == nullptr) return 0;
    return guard([&] { return t->handle.need_save_resume_data() ? 1 : 0; }, 0);
}

void lt_torrent_move_storage(lt_torrent* t, const char* path, int flags)
{
    if (t == nullptr || path == nullptr) return;
    guard_void([&] {
        t->handle.move_storage(path, static_cast<lt::move_flags_t>(flags));
    });
}

void lt_torrent_rename_file(lt_torrent* t, int index, const char* name)
{
    if (t == nullptr || name == nullptr) return;
    guard_void([&] { t->handle.rename_file(lt::file_index_t{index}, name); });
}

void lt_torrent_set_upload_limit(lt_torrent* t, int limit)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.set_upload_limit(limit); });
}

int lt_torrent_get_upload_limit(const lt_torrent* t)
{
    if (t == nullptr) return 0;
    return guard([&] { return t->handle.upload_limit(); }, 0);
}

void lt_torrent_set_download_limit(lt_torrent* t, int limit)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.set_download_limit(limit); });
}

int lt_torrent_get_download_limit(const lt_torrent* t)
{
    if (t == nullptr) return 0;
    return guard([&] { return t->handle.download_limit(); }, 0);
}

void lt_torrent_set_max_connections(lt_torrent* t, int n)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.set_max_connections(n); });
}

int lt_torrent_get_max_connections(const lt_torrent* t)
{
    if (t == nullptr) return 0;
    return guard([&] { return t->handle.max_connections(); }, 0);
}

void lt_torrent_set_max_uploads(lt_torrent* t, int n)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.set_max_uploads(n); });
}

int lt_torrent_get_max_uploads(const lt_torrent* t)
{
    if (t == nullptr) return 0;
    return guard([&] { return t->handle.max_uploads(); }, 0);
}

int lt_torrent_queue_position(const lt_torrent* t)
{
    if (t == nullptr) return -1;
    return guard([&] { return static_cast<int>(t->handle.queue_position()); }, -1);
}

void lt_torrent_queue_position_up(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.queue_position_up(); });
}

void lt_torrent_queue_position_down(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.queue_position_down(); });
}

void lt_torrent_queue_position_top(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.queue_position_top(); });
}

void lt_torrent_queue_position_bottom(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.queue_position_bottom(); });
}

void lt_torrent_queue_position_set(lt_torrent* t, int position)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.queue_position_set(lt::queue_position_t{position}); });
}

void lt_torrent_set_piece_deadline(lt_torrent* t, int piece, int deadline_ms, int alert_when_available)
{
    if (t == nullptr) return;
    guard_void([&] {
        t->handle.set_piece_deadline(lt::piece_index_t{piece}, deadline_ms,
            alert_when_available != 0 ? lt::torrent_handle::alert_when_available
                                      : lt::deadline_flags_t{});
    });
}

void lt_torrent_reset_piece_deadline(lt_torrent* t, int piece)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.reset_piece_deadline(lt::piece_index_t{piece}); });
}

void lt_torrent_clear_piece_deadlines(lt_torrent* t)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.clear_piece_deadlines(); });
}

int lt_torrent_have_piece(const lt_torrent* t, int piece)
{
    if (t == nullptr) return 0;
    return guard([&] { return t->handle.have_piece(lt::piece_index_t{piece}) ? 1 : 0; }, 0);
}

void lt_torrent_read_piece(lt_torrent* t, int piece)
{
    if (t == nullptr) return;
    guard_void([&] { t->handle.read_piece(lt::piece_index_t{piece}); });
}

void lt_torrent_set_file_priority(lt_torrent* t, int index, int priority)
{
    if (t == nullptr) return;
    guard_void([&] {
        t->handle.file_priority(lt::file_index_t{index},
            lt::download_priority_t(static_cast<uint8_t>(priority)));
    });
}

int lt_torrent_get_file_priority(const lt_torrent* t, int index)
{
    if (t == nullptr) return 0;
    return guard([&] {
        return static_cast<int>(static_cast<uint8_t>(
            t->handle.file_priority(lt::file_index_t{index})));
    }, 0);
}

void lt_torrent_prioritize_files(lt_torrent* t, const uint8_t* priorities, int count)
{
    if (t == nullptr || priorities == nullptr || count < 0) return;
    guard_void([&] {
        std::vector<lt::download_priority_t> prios;
        prios.reserve(static_cast<size_t>(count));
        for (int i = 0; i < count; ++i)
            prios.push_back(lt::download_priority_t(priorities[i]));
        t->handle.prioritize_files(prios);
    });
}

int lt_torrent_get_file_priorities(const lt_torrent* t, uint8_t* out, int cap)
{
    if (t == nullptr) return 0;
    return guard([&] {
        auto prios = t->handle.get_file_priorities();
        int const n = static_cast<int>(prios.size());
        if (out != nullptr) {
            int const limit = std::min(n, cap);
            for (int i = 0; i < limit; ++i)
                out[i] = static_cast<uint8_t>(prios[static_cast<size_t>(i)]);
        }
        return n;
    }, 0);
}

void lt_torrent_set_piece_priority(lt_torrent* t, int piece, int priority)
{
    if (t == nullptr) return;
    guard_void([&] {
        t->handle.piece_priority(lt::piece_index_t{piece},
            lt::download_priority_t(static_cast<uint8_t>(priority)));
    });
}

int lt_torrent_get_piece_priority(const lt_torrent* t, int piece)
{
    if (t == nullptr) return 0;
    return guard([&] {
        return static_cast<int>(static_cast<uint8_t>(
            t->handle.piece_priority(lt::piece_index_t{piece})));
    }, 0);
}

int lt_torrent_get_file_progress(const lt_torrent* t, int64_t* out, int cap)
{
    if (t == nullptr) return 0;
    return guard([&] {
        std::vector<int64_t> progress;
        t->handle.file_progress(progress);
        int const n = static_cast<int>(progress.size());
        if (out != nullptr) {
            int const limit = std::min(n, cap);
            for (int i = 0; i < limit; ++i) out[i] = progress[static_cast<size_t>(i)];
        }
        return n;
    }, 0);
}

int lt_torrent_get_pieces(const lt_torrent* t, uint8_t* out, int cap)
{
    if (t == nullptr) return 0;
    return guard([&] {
        auto st = t->handle.status(lt::torrent_handle::query_pieces);
        int const n = st.pieces.size();
        if (out != nullptr) {
            int const limit = std::min(n, cap);
            for (int i = 0; i < limit; ++i)
                out[i] = st.pieces[lt::piece_index_t{i}] ? 1 : 0;
        }
        return n;
    }, 0);
}

void lt_torrent_add_tracker(lt_torrent* t, const char* url, int tier)
{
    if (t == nullptr || url == nullptr) return;
    guard_void([&] {
        lt::announce_entry ae(url);
        ae.tier = static_cast<uint8_t>(tier);
        t->handle.add_tracker(ae);
    });
}

void lt_torrent_add_url_seed(lt_torrent* t, const char* url)
{
    if (t == nullptr || url == nullptr) return;
    guard_void([&] { t->handle.add_url_seed(url); });
}

void lt_torrent_remove_url_seed(lt_torrent* t, const char* url)
{
    if (t == nullptr || url == nullptr) return;
    guard_void([&] { t->handle.remove_url_seed(url); });
}

/* ================================================================== */
/* torrent_status                                                      */
/* ================================================================== */

} // extern "C"

namespace {

int map_state(lt::torrent_status::state_t s)
{
    switch (s) {
        case lt::torrent_status::checking_files:        return LT_STATE_CHECKING_FILES;
        case lt::torrent_status::downloading_metadata:  return LT_STATE_DOWNLOADING_METADATA;
        case lt::torrent_status::downloading:           return LT_STATE_DOWNLOADING;
        case lt::torrent_status::finished:              return LT_STATE_FINISHED;
        case lt::torrent_status::seeding:               return LT_STATE_SEEDING;
        case lt::torrent_status::checking_resume_data:  return LT_STATE_CHECKING_RESUME_DATA;
        default:                                        return LT_STATE_UNKNOWN;
    }
}

void fill_status_fields(lt::torrent_status const& s, int64_t* f)
{
    f[LT_ST_STATE]                   = map_state(s.state);
    f[LT_ST_PROGRESS_PPM]            = s.progress_ppm;
    f[LT_ST_DOWNLOAD_RATE]           = s.download_rate;
    f[LT_ST_UPLOAD_RATE]             = s.upload_rate;
    f[LT_ST_DOWNLOAD_PAYLOAD_RATE]   = s.download_payload_rate;
    f[LT_ST_UPLOAD_PAYLOAD_RATE]     = s.upload_payload_rate;
    f[LT_ST_TOTAL_DOWNLOAD]          = s.total_download;
    f[LT_ST_TOTAL_UPLOAD]            = s.total_upload;
    f[LT_ST_TOTAL_PAYLOAD_DOWNLOAD]  = s.total_payload_download;
    f[LT_ST_TOTAL_PAYLOAD_UPLOAD]    = s.total_payload_upload;
    f[LT_ST_TOTAL_DONE]              = s.total_done;
    f[LT_ST_TOTAL]                   = s.total;
    f[LT_ST_TOTAL_WANTED_DONE]       = s.total_wanted_done;
    f[LT_ST_TOTAL_WANTED]            = s.total_wanted;
    f[LT_ST_ALL_TIME_UPLOAD]         = s.all_time_upload;
    f[LT_ST_ALL_TIME_DOWNLOAD]       = s.all_time_download;
    f[LT_ST_TOTAL_FAILED_BYTES]      = s.total_failed_bytes;
    f[LT_ST_TOTAL_REDUNDANT_BYTES]   = s.total_redundant_bytes;
    f[LT_ST_NUM_PEERS]               = s.num_peers;
    f[LT_ST_NUM_SEEDS]               = s.num_seeds;
    f[LT_ST_NUM_COMPLETE]            = s.num_complete;
    f[LT_ST_NUM_INCOMPLETE]          = s.num_incomplete;
    f[LT_ST_LIST_SEEDS]              = s.list_seeds;
    f[LT_ST_LIST_PEERS]              = s.list_peers;
    f[LT_ST_CONNECT_CANDIDATES]      = s.connect_candidates;
    f[LT_ST_NUM_PIECES]              = s.num_pieces;
    f[LT_ST_NUM_UPLOADS]             = s.num_uploads;
    f[LT_ST_NUM_CONNECTIONS]         = s.num_connections;
    f[LT_ST_UPLOADS_LIMIT]           = s.uploads_limit;
    f[LT_ST_CONNECTIONS_LIMIT]       = s.connections_limit;
    f[LT_ST_BLOCK_SIZE]              = s.block_size;
    f[LT_ST_QUEUE_POSITION]          = static_cast<int>(s.queue_position);
    f[LT_ST_ADDED_TIME]              = static_cast<int64_t>(s.added_time);
    f[LT_ST_COMPLETED_TIME]          = static_cast<int64_t>(s.completed_time);
    f[LT_ST_LAST_SEEN_COMPLETE]      = static_cast<int64_t>(s.last_seen_complete);
    f[LT_ST_ACTIVE_DURATION]         = s.active_duration.count();
    f[LT_ST_FINISHED_DURATION]       = s.finished_duration.count();
    f[LT_ST_SEEDING_DURATION]        = s.seeding_duration.count();
    f[LT_ST_STORAGE_MODE]            = s.storage_mode == lt::storage_mode_allocate
                                         ? LT_STORAGE_ALLOCATE : LT_STORAGE_SPARSE;
    f[LT_ST_DISTRIBUTED_COPIES_PPM]  = static_cast<int64_t>(
                                         s.distributed_copies < 0.f ? -1.f
                                           : s.distributed_copies * 1000000.f);
    f[LT_ST_FLAGS]                   = static_cast<int64_t>(
                                         static_cast<lt::torrent_flags_t::underlying_type>(s.flags));
    f[LT_ST_ERROR_CODE]              = s.errc ? s.errc.value() : 0;
    f[LT_ST_ERROR_FILE_INDEX]        = static_cast<int>(s.error_file);
    f[LT_ST_IS_SEEDING]              = s.is_seeding ? 1 : 0;
    f[LT_ST_IS_FINISHED]             = s.is_finished ? 1 : 0;
    f[LT_ST_HAS_METADATA]            = s.has_metadata ? 1 : 0;
    f[LT_ST_HAS_INCOMING]            = s.has_incoming ? 1 : 0;
    f[LT_ST_MOVING_STORAGE]          = s.moving_storage ? 1 : 0;
    f[LT_ST_NEED_SAVE_RESUME]        = s.need_save_resume_data ? 1 : 0;
    f[LT_ST_ANNOUNCING_TO_TRACKERS]  = s.announcing_to_trackers ? 1 : 0;
    f[LT_ST_ANNOUNCING_TO_LSD]       = s.announcing_to_lsd ? 1 : 0;
    f[LT_ST_ANNOUNCING_TO_DHT]       = s.announcing_to_dht ? 1 : 0;
}

char* status_string(lt::torrent_status const& s, int which)
{
    switch (which) {
        case LT_ST_STR_NAME:            return dup_string(s.name);
        case LT_ST_STR_SAVE_PATH:       return dup_string(s.save_path);
        case LT_ST_STR_CURRENT_TRACKER: return dup_string(s.current_tracker);
        case LT_ST_STR_ERROR:           return dup_string(s.errc ? s.errc.message() : std::string{});
        default:                        return nullptr;
    }
}

} // namespace

extern "C" {

lt_status* lt_torrent_get_status(const lt_torrent* t)
{
    if (t == nullptr) return nullptr;
    return guard([&]() -> lt_status* {
        auto* out = new lt_status();
        out->status = t->handle.status();
        return out;
    }, nullptr);
}

void lt_status_destroy(lt_status* st) { delete st; }

int lt_status_get_fields(const lt_status* st, int64_t* out, int cap)
{
    if (st == nullptr || out == nullptr) return 0;
    return guard([&] {
        int64_t all[LT_ST_NUM_FIELDS] = {};
        fill_status_fields(st->status, all);
        int const n = std::min(cap, static_cast<int>(LT_ST_NUM_FIELDS));
        for (int i = 0; i < n; ++i) out[i] = all[i];
        return n;
    }, 0);
}

char* lt_status_get_string(const lt_status* st, int which)
{
    if (st == nullptr) return nullptr;
    return guard([&] { return status_string(st->status, which); }, nullptr);
}

int lt_status_info_hash_v1(const lt_status* st, uint8_t* out)
{
    if (st == nullptr || out == nullptr) return 0;
    return guard([&] {
        if (!st->status.info_hashes.has_v1()) return 0;
        std::memcpy(out, st->status.info_hashes.v1.data(), 20);
        return 1;
    }, 0);
}

int lt_status_info_hash_v2(const lt_status* st, uint8_t* out)
{
    if (st == nullptr || out == nullptr) return 0;
    return guard([&] {
        if (!st->status.info_hashes.has_v2()) return 0;
        std::memcpy(out, st->status.info_hashes.v2.data(), 32);
        return 1;
    }, 0);
}

lt_torrent* lt_status_get_torrent(const lt_status* st)
{
    if (st == nullptr) return nullptr;
    return guard([&]() -> lt_torrent* {
        if (!st->status.handle.is_valid()) return nullptr;
        auto* out = new lt_torrent();
        out->handle = st->status.handle;
        return out;
    }, nullptr);
}

/* ================================================================== */
/* peer_info                                                           */
/* ================================================================== */

lt_peer_list* lt_torrent_get_peers(const lt_torrent* t)
{
    if (t == nullptr) return nullptr;
    return guard([&]() -> lt_peer_list* {
        auto* out = new lt_peer_list();
        t->handle.get_peer_info(out->peers);
        return out;
    }, nullptr);
}

int lt_peer_list_size(const lt_peer_list* l)
{
    return l == nullptr ? 0 : static_cast<int>(l->peers.size());
}

int lt_peer_list_get_fields(const lt_peer_list* l, int index, int64_t* out, int cap)
{
    if (l == nullptr || out == nullptr) return 0;
    if (index < 0 || index >= static_cast<int>(l->peers.size())) return 0;
    return guard([&] {
        auto const& p = l->peers[static_cast<size_t>(index)];
        int64_t all[LT_PEER_NUM_FIELDS] = {};
        all[LT_PEER_DOWNLOAD_RATE]          = p.down_speed;
        all[LT_PEER_UPLOAD_RATE]            = p.up_speed;
        all[LT_PEER_PAYLOAD_DOWNLOAD_RATE]  = p.payload_down_speed;
        all[LT_PEER_PAYLOAD_UPLOAD_RATE]    = p.payload_up_speed;
        all[LT_PEER_TOTAL_DOWNLOAD]         = p.total_download;
        all[LT_PEER_TOTAL_UPLOAD]           = p.total_upload;
        all[LT_PEER_PROGRESS_PPM]           = p.progress_ppm;
        all[LT_PEER_FLAGS]                  = static_cast<int64_t>(
            static_cast<lt::peer_flags_t::underlying_type>(p.flags));
        all[LT_PEER_SOURCE]                 = static_cast<int64_t>(
            static_cast<lt::peer_source_flags_t::underlying_type>(p.source));
        all[LT_PEER_CONNECTION_TYPE]        = static_cast<int64_t>(
            static_cast<lt::connection_type_t::underlying_type>(p.connection_type));
        all[LT_PEER_RTT]                    = p.rtt;
        all[LT_PEER_NUM_PIECES]             = p.num_pieces;
        all[LT_PEER_DOWNLOAD_QUEUE_LENGTH]  = p.download_queue_length;
        all[LT_PEER_UPLOAD_QUEUE_LENGTH]    = p.upload_queue_length;
        all[LT_PEER_PORT]                   = p.remote_endpoint().port();

        int const n = std::min(cap, static_cast<int>(LT_PEER_NUM_FIELDS));
        for (int i = 0; i < n; ++i) out[i] = all[i];
        return n;
    }, 0);
}

char* lt_peer_list_address(const lt_peer_list* l, int index)
{
    if (l == nullptr || index < 0 || index >= static_cast<int>(l->peers.size())) return nullptr;
    return guard([&] {
        return dup_string(address_to_string(l->peers[static_cast<size_t>(index)].remote_endpoint().address()));
    }, nullptr);
}

char* lt_peer_list_client(const lt_peer_list* l, int index)
{
    if (l == nullptr || index < 0 || index >= static_cast<int>(l->peers.size())) return nullptr;
    return guard([&] { return dup_string(l->peers[static_cast<size_t>(index)].client); }, nullptr);
}

void lt_peer_list_destroy(lt_peer_list* l) { delete l; }

/* ================================================================== */
/* Alerts                                                              */
/* ================================================================== */

} // extern "C"

namespace {

/* Maps a libtorrent alert to this shim's stable kind. Alerts absent from the
 * switch are reported as LT_ALERT_OTHER; their message() still comes through. */
/*
 * Session-stats metric names, indexed by value_index.
 *
 * session_stats_metrics() is not ordered by value_index, and find_metric_idx()
 * returns a value_index -- which is also the offset into the counters array in
 * session_stats_alert. Indexing the raw vector with one of those gives the
 * wrong metric, so build a table keyed the way callers actually index.
 */
std::vector<char const*> const& metric_names_by_value_index()
{
    static std::vector<char const*> const table = [] {
        auto const metrics = lt::session_stats_metrics();
        std::size_t max_index = 0;
        for (auto const& m : metrics)
            max_index = std::max(max_index, static_cast<std::size_t>(m.value_index));
        std::vector<char const*> t(max_index + 1, nullptr);
        for (auto const& m : metrics)
            t[static_cast<std::size_t>(m.value_index)] = m.name;
        return t;
    }();
    return table;
}

int map_alert_kind(lt::alert const* a)
{
    switch (a->type()) {
        case lt::torrent_removed_alert::alert_type:          return LT_ALERT_TORRENT_REMOVED;
        case lt::torrent_finished_alert::alert_type:         return LT_ALERT_TORRENT_FINISHED;
        case lt::torrent_paused_alert::alert_type:           return LT_ALERT_TORRENT_PAUSED;
        case lt::torrent_resumed_alert::alert_type:          return LT_ALERT_TORRENT_RESUMED;
        case lt::torrent_checked_alert::alert_type:          return LT_ALERT_TORRENT_CHECKED;
        case lt::torrent_error_alert::alert_type:            return LT_ALERT_TORRENT_ERROR;
        case lt::torrent_deleted_alert::alert_type:          return LT_ALERT_TORRENT_DELETED;
        case lt::torrent_delete_failed_alert::alert_type:    return LT_ALERT_TORRENT_DELETE_FAILED;
        case lt::torrent_need_cert_alert::alert_type:        return LT_ALERT_TORRENT_NEED_CERT;
        case lt::add_torrent_alert::alert_type:              return LT_ALERT_ADD_TORRENT;
        case lt::state_changed_alert::alert_type:            return LT_ALERT_STATE_CHANGED;
        case lt::state_update_alert::alert_type:             return LT_ALERT_STATE_UPDATE;
        case lt::metadata_received_alert::alert_type:        return LT_ALERT_METADATA_RECEIVED;
        case lt::metadata_failed_alert::alert_type:          return LT_ALERT_METADATA_FAILED;
        case lt::save_resume_data_alert::alert_type:         return LT_ALERT_SAVE_RESUME_DATA;
        case lt::save_resume_data_failed_alert::alert_type:  return LT_ALERT_SAVE_RESUME_DATA_FAILED;
        case lt::fastresume_rejected_alert::alert_type:      return LT_ALERT_FASTRESUME_REJECTED;
        case lt::storage_moved_alert::alert_type:            return LT_ALERT_STORAGE_MOVED;
        case lt::storage_moved_failed_alert::alert_type:     return LT_ALERT_STORAGE_MOVED_FAILED;
        case lt::file_renamed_alert::alert_type:             return LT_ALERT_FILE_RENAMED;
        case lt::file_rename_failed_alert::alert_type:       return LT_ALERT_FILE_RENAME_FAILED;
        case lt::file_completed_alert::alert_type:           return LT_ALERT_FILE_COMPLETED;
        case lt::file_error_alert::alert_type:               return LT_ALERT_FILE_ERROR;
        case lt::piece_finished_alert::alert_type:           return LT_ALERT_PIECE_FINISHED;
        case lt::read_piece_alert::alert_type:               return LT_ALERT_READ_PIECE;
        case lt::hash_failed_alert::alert_type:              return LT_ALERT_HASH_FAILED;
        case lt::block_finished_alert::alert_type:           return LT_ALERT_BLOCK_FINISHED;
        case lt::block_downloading_alert::alert_type:        return LT_ALERT_BLOCK_DOWNLOADING;
        case lt::peer_connect_alert::alert_type:             return LT_ALERT_PEER_CONNECT;
        case lt::peer_disconnected_alert::alert_type:        return LT_ALERT_PEER_DISCONNECTED;
        case lt::peer_blocked_alert::alert_type:             return LT_ALERT_PEER_BLOCKED;
        case lt::peer_ban_alert::alert_type:                 return LT_ALERT_PEER_BAN;
        case lt::peer_error_alert::alert_type:               return LT_ALERT_PEER_ERROR;
        case lt::invalid_request_alert::alert_type:          return LT_ALERT_INVALID_REQUEST;
        case lt::tracker_announce_alert::alert_type:         return LT_ALERT_TRACKER_ANNOUNCE;
        case lt::tracker_reply_alert::alert_type:            return LT_ALERT_TRACKER_REPLY;
        case lt::tracker_warning_alert::alert_type:          return LT_ALERT_TRACKER_WARNING;
        case lt::tracker_error_alert::alert_type:            return LT_ALERT_TRACKER_ERROR;
        case lt::scrape_reply_alert::alert_type:             return LT_ALERT_SCRAPE_REPLY;
        case lt::scrape_failed_alert::alert_type:            return LT_ALERT_SCRAPE_FAILED;
        case lt::dht_reply_alert::alert_type:                return LT_ALERT_DHT_REPLY;
        case lt::dht_bootstrap_alert::alert_type:            return LT_ALERT_DHT_BOOTSTRAP;
        case lt::dht_error_alert::alert_type:                return LT_ALERT_DHT_ERROR;
        case lt::dht_stats_alert::alert_type:                return LT_ALERT_DHT_STATS;
        case lt::external_ip_alert::alert_type:              return LT_ALERT_EXTERNAL_IP;
        case lt::listen_succeeded_alert::alert_type:         return LT_ALERT_LISTEN_SUCCEEDED;
        case lt::listen_failed_alert::alert_type:            return LT_ALERT_LISTEN_FAILED;
        case lt::portmap_alert::alert_type:                  return LT_ALERT_PORTMAP;
        case lt::portmap_error_alert::alert_type:            return LT_ALERT_PORTMAP_ERROR;
        case lt::session_stats_alert::alert_type:            return LT_ALERT_SESSION_STATS;
        case lt::session_error_alert::alert_type:            return LT_ALERT_SESSION_ERROR;
        case lt::performance_alert::alert_type:              return LT_ALERT_PERFORMANCE_WARNING;
        case lt::log_alert::alert_type:                      return LT_ALERT_LOG;
        case lt::torrent_log_alert::alert_type:              return LT_ALERT_TORRENT_LOG;
        case lt::peer_log_alert::alert_type:                 return LT_ALERT_PEER_LOG;
        case lt::url_seed_alert::alert_type:                 return LT_ALERT_URL_SEED_ERROR;
        case lt::trackerid_alert::alert_type:                return LT_ALERT_TRACKERID;
        case lt::cache_flushed_alert::alert_type:            return LT_ALERT_CACHE_FLUSHED;
        default:                                             return LT_ALERT_OTHER;
    }
}

void record_error(lt_alert& rec, lt::error_code const& ec)
{
    rec.fields[LT_AL_ERROR_CODE] = ec.value();
    if (ec) rec.error = ec.message();
}

/* Copies an alert into an owned record. Everything the Kotlin layer can ask for
 * must be captured here -- the source alert is invalidated by the next pop. */
std::unique_ptr<lt_alert> capture(lt::alert const* a)
{
    auto rec = std::unique_ptr<lt_alert>(new lt_alert());

    rec->fields[LT_AL_KIND]         = map_alert_kind(a);
    rec->fields[LT_AL_NATIVE_TYPE]  = a->type();
    rec->fields[LT_AL_CATEGORY]     = static_cast<int64_t>(
        static_cast<lt::alert_category_t::underlying_type>(a->category()));
    rec->fields[LT_AL_TIMESTAMP_US] = std::chrono::duration_cast<std::chrono::microseconds>(
        a->timestamp().time_since_epoch()).count();
    rec->fields[LT_AL_PIECE_INDEX]  = -1;
    rec->fields[LT_AL_FILE_INDEX]   = -1;

    rec->what    = a->what();
    rec->message = a->message();

    if (auto const* ta = dynamic_cast<lt::torrent_alert const*>(a)) {
        rec->handle = ta->handle;
        rec->fields[LT_AL_HAS_TORRENT] = ta->handle.is_valid() ? 1 : 0;
        // libtorrent 2.1 dropped torrent_alert::torrent_name(); the name is
        // the torrent's, read from its handle while it is still valid.
        if (ta->handle.is_valid())
            rec->name = ta->handle.status(lt::torrent_handle::query_name).name;
    }
    if (auto const* pa = dynamic_cast<lt::peer_alert const*>(a)) {
        if (auto const* ep = std::get_if<lt::aux::noexcept_movable<lt::tcp::endpoint>>(&pa->ep))
            rec->endpoint = endpoint_to_string(*ep);
    }
    if (auto const* tra = dynamic_cast<lt::tracker_alert const*>(a)) {
        rec->url = tra->tracker_url();
    }

    switch (rec->fields[LT_AL_KIND]) {
        case LT_ALERT_ADD_TORRENT: {
            auto const* x = lt::alert_cast<lt::add_torrent_alert>(a);
            record_error(*rec, x->error);
            break;
        }
        case LT_ALERT_TORRENT_ERROR: {
            auto const* x = lt::alert_cast<lt::torrent_error_alert>(a);
            record_error(*rec, x->error);
            rec->path = x->filename();
            break;
        }
        case LT_ALERT_TORRENT_DELETE_FAILED: {
            auto const* x = lt::alert_cast<lt::torrent_delete_failed_alert>(a);
            record_error(*rec, x->error);
            break;
        }
        case LT_ALERT_STATE_CHANGED: {
            auto const* x = lt::alert_cast<lt::state_changed_alert>(a);
            rec->fields[LT_AL_INT1] = map_state(x->state);
            rec->fields[LT_AL_INT2] = map_state(x->prev_state);
            break;
        }
        case LT_ALERT_STATE_UPDATE: {
            auto const* x = lt::alert_cast<lt::state_update_alert>(a);
            rec->statuses = x->status;
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(rec->statuses.size());
            break;
        }
        case LT_ALERT_METADATA_FAILED: {
            auto const* x = lt::alert_cast<lt::metadata_failed_alert>(a);
            record_error(*rec, x->error);
            break;
        }
        case LT_ALERT_SAVE_RESUME_DATA: {
            auto const* x = lt::alert_cast<lt::save_resume_data_alert>(a);
            auto buf = lt::write_resume_data_buf(x->params);
            rec->blob.assign(buf.begin(), buf.end());
            rec->fields[LT_AL_LONG1] = static_cast<int64_t>(rec->blob.size());
            break;
        }
        case LT_ALERT_SAVE_RESUME_DATA_FAILED: {
            auto const* x = lt::alert_cast<lt::save_resume_data_failed_alert>(a);
            record_error(*rec, x->error);
            break;
        }
        case LT_ALERT_FASTRESUME_REJECTED: {
            auto const* x = lt::alert_cast<lt::fastresume_rejected_alert>(a);
            record_error(*rec, x->error);
            rec->path = x->file_path();
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(x->op);
            break;
        }
        case LT_ALERT_STORAGE_MOVED: {
            auto const* x = lt::alert_cast<lt::storage_moved_alert>(a);
            rec->path = x->storage_path();
            break;
        }
        case LT_ALERT_STORAGE_MOVED_FAILED: {
            auto const* x = lt::alert_cast<lt::storage_moved_failed_alert>(a);
            record_error(*rec, x->error);
            rec->path = x->file_path();
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(x->op);
            break;
        }
        case LT_ALERT_FILE_RENAMED: {
            auto const* x = lt::alert_cast<lt::file_renamed_alert>(a);
            rec->fields[LT_AL_FILE_INDEX] = static_cast<int>(x->index);
            rec->path = x->new_name();
            break;
        }
        case LT_ALERT_FILE_RENAME_FAILED: {
            auto const* x = lt::alert_cast<lt::file_rename_failed_alert>(a);
            rec->fields[LT_AL_FILE_INDEX] = static_cast<int>(x->index);
            record_error(*rec, x->error);
            break;
        }
        case LT_ALERT_FILE_COMPLETED: {
            auto const* x = lt::alert_cast<lt::file_completed_alert>(a);
            rec->fields[LT_AL_FILE_INDEX] = static_cast<int>(x->index);
            break;
        }
        case LT_ALERT_FILE_ERROR: {
            auto const* x = lt::alert_cast<lt::file_error_alert>(a);
            record_error(*rec, x->error);
            rec->path = x->filename();
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(x->op);
            break;
        }
        case LT_ALERT_PIECE_FINISHED: {
            auto const* x = lt::alert_cast<lt::piece_finished_alert>(a);
            rec->fields[LT_AL_PIECE_INDEX] = static_cast<int>(x->piece_index);
            break;
        }
        case LT_ALERT_READ_PIECE: {
            auto const* x = lt::alert_cast<lt::read_piece_alert>(a);
            record_error(*rec, x->error);
            rec->fields[LT_AL_PIECE_INDEX] = static_cast<int>(x->piece);
            rec->fields[LT_AL_INT1] = x->size;
            if (!x->error && x->buffer && x->size > 0)
                rec->blob.assign(x->buffer.get(), x->buffer.get() + x->size);
            break;
        }
        case LT_ALERT_HASH_FAILED: {
            auto const* x = lt::alert_cast<lt::hash_failed_alert>(a);
            rec->fields[LT_AL_PIECE_INDEX] = static_cast<int>(x->piece_index);
            break;
        }
        case LT_ALERT_BLOCK_FINISHED: {
            auto const* x = lt::alert_cast<lt::block_finished_alert>(a);
            rec->fields[LT_AL_PIECE_INDEX] = static_cast<int>(x->piece_index);
            rec->fields[LT_AL_INT1] = x->block_index;
            break;
        }
        case LT_ALERT_BLOCK_DOWNLOADING: {
            auto const* x = lt::alert_cast<lt::block_downloading_alert>(a);
            rec->fields[LT_AL_PIECE_INDEX] = static_cast<int>(x->piece_index);
            rec->fields[LT_AL_INT1] = x->block_index;
            break;
        }
        case LT_ALERT_PEER_DISCONNECTED: {
            auto const* x = lt::alert_cast<lt::peer_disconnected_alert>(a);
            record_error(*rec, x->error);
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(x->op);
            rec->fields[LT_AL_INT2] = static_cast<int64_t>(x->reason);
            break;
        }
        case LT_ALERT_PEER_BLOCKED: {
            auto const* x = lt::alert_cast<lt::peer_blocked_alert>(a);
            rec->fields[LT_AL_INT1] = x->reason;
            break;
        }
        case LT_ALERT_PEER_ERROR: {
            auto const* x = lt::alert_cast<lt::peer_error_alert>(a);
            record_error(*rec, x->error);
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(x->op);
            break;
        }
        case LT_ALERT_TRACKER_REPLY: {
            auto const* x = lt::alert_cast<lt::tracker_reply_alert>(a);
            rec->fields[LT_AL_INT1] = x->num_peers;
            break;
        }
        case LT_ALERT_TRACKER_WARNING: {
            auto const* x = lt::alert_cast<lt::tracker_warning_alert>(a);
            rec->error = x->warning_message();
            break;
        }
        case LT_ALERT_TRACKER_ERROR: {
            auto const* x = lt::alert_cast<lt::tracker_error_alert>(a);
            record_error(*rec, x->error);
            if (rec->error.empty()) rec->error = x->failure_reason();
            rec->fields[LT_AL_INT1] = x->times_in_row;
            rec->fields[LT_AL_INT2] = static_cast<int64_t>(x->op);
            break;
        }
        case LT_ALERT_SCRAPE_REPLY: {
            auto const* x = lt::alert_cast<lt::scrape_reply_alert>(a);
            rec->fields[LT_AL_INT1] = x->complete;
            rec->fields[LT_AL_INT2] = x->incomplete;
            break;
        }
        case LT_ALERT_SCRAPE_FAILED: {
            auto const* x = lt::alert_cast<lt::scrape_failed_alert>(a);
            record_error(*rec, x->error);
            if (rec->error.empty()) rec->error = x->error_message();
            break;
        }
        case LT_ALERT_DHT_REPLY: {
            auto const* x = lt::alert_cast<lt::dht_reply_alert>(a);
            rec->fields[LT_AL_INT1] = x->num_peers;
            break;
        }
        case LT_ALERT_DHT_ERROR: {
            auto const* x = lt::alert_cast<lt::dht_error_alert>(a);
            record_error(*rec, x->error);
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(x->op);
            break;
        }
        case LT_ALERT_EXTERNAL_IP: {
            auto const* x = lt::alert_cast<lt::external_ip_alert>(a);
            rec->endpoint = address_to_string(x->external_address);
            break;
        }
        case LT_ALERT_LISTEN_SUCCEEDED: {
            auto const* x = lt::alert_cast<lt::listen_succeeded_alert>(a);
            rec->fields[LT_AL_INT1] = x->port;
            rec->fields[LT_AL_INT2] = static_cast<int64_t>(x->socket_type);
            rec->endpoint = address_to_string(x->address);
            break;
        }
        case LT_ALERT_LISTEN_FAILED: {
            auto const* x = lt::alert_cast<lt::listen_failed_alert>(a);
            record_error(*rec, x->error);
            rec->fields[LT_AL_INT1] = x->port;
            rec->fields[LT_AL_INT2] = static_cast<int64_t>(x->socket_type);
            rec->fields[LT_AL_INT3] = static_cast<int64_t>(x->op);
            rec->endpoint = address_to_string(x->address);
            rec->name = x->listen_interface();
            break;
        }
        case LT_ALERT_PORTMAP: {
            auto const* x = lt::alert_cast<lt::portmap_alert>(a);
            rec->fields[LT_AL_INT1] = x->external_port;
            break;
        }
        case LT_ALERT_PORTMAP_ERROR: {
            auto const* x = lt::alert_cast<lt::portmap_error_alert>(a);
            record_error(*rec, x->error);
            break;
        }
        case LT_ALERT_SESSION_STATS: {
            auto const* x = lt::alert_cast<lt::session_stats_alert>(a);
            auto counters = x->counters();
            rec->counters.assign(counters.begin(), counters.end());
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(rec->counters.size());
            break;
        }
        case LT_ALERT_SESSION_ERROR: {
            auto const* x = lt::alert_cast<lt::session_error_alert>(a);
            record_error(*rec, x->error);
            break;
        }
        case LT_ALERT_PERFORMANCE_WARNING: {
            auto const* x = lt::alert_cast<lt::performance_alert>(a);
            rec->fields[LT_AL_INT1] = static_cast<int64_t>(x->warning_code);
            break;
        }
        case LT_ALERT_URL_SEED_ERROR: {
            auto const* x = lt::alert_cast<lt::url_seed_alert>(a);
            record_error(*rec, x->error);
            if (rec->error.empty()) rec->error = x->error_message();
            rec->url = x->server_url();
            break;
        }
        case LT_ALERT_TRACKERID: {
            auto const* x = lt::alert_cast<lt::trackerid_alert>(a);
            // Not `name`: the torrent_alert base already put the torrent's name
            // there, and overwriting it would misreport Alert.torrentName.
            rec->path = x->tracker_id();
            break;
        }
        default:
            break;
    }

    return rec;
}

} // namespace

extern "C" {

lt_alert_queue* lt_session_pop_alerts(lt_session* s)
{
    auto* q = new (std::nothrow) lt_alert_queue();
    if (q == nullptr) return nullptr;
    if (s == nullptr) return q;

    guard_void([&] {
        std::vector<lt::alert*> alerts;
        s->ses->pop_alerts(&alerts);
        q->items.reserve(alerts.size());
        for (auto const* a : alerts) {
            // A single malformed alert must not sink the whole batch.
            try {
                q->items.push_back(capture(a));
            } catch (...) {
            }
        }
    });
    return q;
}

int lt_alert_queue_size(const lt_alert_queue* q)
{
    return q == nullptr ? 0 : static_cast<int>(q->items.size());
}

const lt_alert* lt_alert_queue_at(const lt_alert_queue* q, int index)
{
    if (q == nullptr || index < 0 || index >= static_cast<int>(q->items.size())) return nullptr;
    return q->items[static_cast<size_t>(index)].get();
}

void lt_alert_queue_destroy(lt_alert_queue* q) { delete q; }

void lt_session_wait_for_alert(lt_session* s, int timeout_ms)
{
    if (s == nullptr) return;
    guard_void([&] { s->ses->wait_for_alert(lt::milliseconds(timeout_ms)); });
}

int lt_alert_get_fields(const lt_alert* a, int64_t* out, int cap)
{
    if (a == nullptr || out == nullptr) return 0;
    int const n = std::min(cap, static_cast<int>(LT_AL_NUM_FIELDS));
    for (int i = 0; i < n; ++i) out[i] = a->fields[i];
    return n;
}

char* lt_alert_get_string(const lt_alert* a, int which)
{
    if (a == nullptr) return nullptr;
    switch (which) {
        case LT_AL_STR_MESSAGE:  return dup_string(a->message);
        case LT_AL_STR_WHAT:     return dup_string(a->what);
        case LT_AL_STR_ERROR:    return dup_string(a->error);
        case LT_AL_STR_NAME:     return dup_string(a->name);
        case LT_AL_STR_PATH:     return dup_string(a->path);
        case LT_AL_STR_URL:      return dup_string(a->url);
        case LT_AL_STR_ENDPOINT: return dup_string(a->endpoint);
        default:                 return nullptr;
    }
}

lt_torrent* lt_alert_get_torrent(const lt_alert* a)
{
    if (a == nullptr || !a->handle.is_valid()) return nullptr;
    return guard([&]() -> lt_torrent* {
        auto* out = new lt_torrent();
        out->handle = a->handle;
        return out;
    }, nullptr);
}

uint8_t* lt_alert_resume_data(const lt_alert* a, size_t* out_len)
{
    if (out_len != nullptr) *out_len = 0;
    if (a == nullptr || a->fields[LT_AL_KIND] != LT_ALERT_SAVE_RESUME_DATA) return nullptr;
    return dup_buffer(a->blob, out_len);
}

uint8_t* lt_alert_piece_data(const lt_alert* a, size_t* out_len)
{
    if (out_len != nullptr) *out_len = 0;
    if (a == nullptr || a->fields[LT_AL_KIND] != LT_ALERT_READ_PIECE) return nullptr;
    return dup_buffer(a->blob, out_len);
}

int lt_alert_num_statuses(const lt_alert* a)
{
    return a == nullptr ? 0 : static_cast<int>(a->statuses.size());
}

lt_status* lt_alert_status_at(const lt_alert* a, int index)
{
    if (a == nullptr || index < 0 || index >= static_cast<int>(a->statuses.size())) return nullptr;
    return guard([&]() -> lt_status* {
        auto* out = new lt_status();
        out->status = a->statuses[static_cast<size_t>(index)];
        return out;
    }, nullptr);
}

int lt_alert_stats_counters(const lt_alert* a, int64_t* out, int cap)
{
    if (a == nullptr) return 0;
    int const n = static_cast<int>(a->counters.size());
    if (out != nullptr) {
        int const limit = std::min(n, cap);
        for (int i = 0; i < limit; ++i) out[i] = a->counters[static_cast<size_t>(i)];
    }
    return n;
}

int lt_session_stats_count(void)
{
    return guard([&] { return static_cast<int>(metric_names_by_value_index().size()); }, 0);
}

const char* lt_session_stats_name(int index)
{
    return guard([&]() -> char const* {
        auto const& t = metric_names_by_value_index();
        if (index < 0 || index >= static_cast<int>(t.size())) return nullptr;
        return t[static_cast<size_t>(index)];
    }, nullptr);
}

int lt_session_stats_index_by_name(const char* name)
{
    if (name == nullptr) return -1;
    return guard([&] { return lt::find_metric_idx(name); }, -1);
}

} // extern "C"
