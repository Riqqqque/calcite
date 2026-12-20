#ifdef _WIN32
# ifndef _WIN32_WINNT
#  define _WIN32_WINNT 0x0A00
# endif
# define _CRT_SECURE_NO_WARNINGS
#endif

/*
 * The embedded translator owns the outbound loopback socket and validates
 * the Xbox session before reserving a profile. A reservation lives only
 * until its first successful match, disconnect, expiry or plugin shutdown.
 */
#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif
#ifndef _WIN32
#define _POSIX_C_SOURCE 200809L
#endif
#include <calcite_v1.h>
#include <jni.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#ifdef __linux__
#include <errno.h>
#include <fcntl.h>
#include <linux/magic.h>
#include <stdio.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/vfs.h>
#include <unistd.h>
#endif

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
static SRWLOCK guard = SRWLOCK_INIT;
static void lock(void) { AcquireSRWLockExclusive(&guard); }
static void unlock(void) { ReleaseSRWLockExclusive(&guard); }
static uint64_t now_ms(void) { return GetTickCount64(); }
#else
#include <pthread.h>
#include <time.h>
static pthread_mutex_t guard = PTHREAD_MUTEX_INITIALIZER;
static void lock(void) { pthread_mutex_lock(&guard); }
static void unlock(void) { pthread_mutex_unlock(&guard); }
static uint64_t now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) return UINT64_MAX;
    return (uint64_t)ts.tv_sec * 1000 + (uint64_t)ts.tv_nsec / 1000000;
}
#endif

enum { DENIED = 2, MAX_PENDING = 256, LIFETIME_MS = 10000, ID_LEN = 36, NAME_MAX_LEN = 16 };

typedef struct {
    uint16_t port;
    char id[ID_LEN + 1];
    char name[NAME_MAX_LEN + 1];
} Peer;

typedef struct {
    Peer peer;
    uint64_t account;
    uint64_t started;
} Reservation;

static const CalciteHostV1 *api;
static Reservation pending[MAX_PENDING];
static uint64_t claim;
static bool stopped;

static bool valid_id(const char *s) {
    if (strlen(s) != ID_LEN || s[14] != '4' || !strchr("89ab", s[19])) return false;
    for (size_t i = 0; i < ID_LEN; ++i) {
        if (i == 8 || i == 13 || i == 18 || i == 23) {
            if (s[i] != '-') return false;
        } else if (!strchr("0123456789abcdef", s[i])) {
            return false;
        }
    }
    return true;
}

static bool valid_name(const char *name) {
    if (name[0] != '.' || !name[1]) return false;
    for (size_t i = 1; name[i]; ++i) {
        char c = name[i];
        if (i >= NAME_MAX_LEN || !((c >= 'a' && c <= 'z') ||
            (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
            c == '.' || c == '-' || c == '_')) return false;
    }
    return true;
}

static void expire(uint64_t now) {
    for (size_t i = 0; i < MAX_PENDING; ++i) {
        Reservation *r = &pending[i];
        if (r->peer.port && now - r->started >= LIFETIME_MS) memset(r, 0, sizeof(*r));
    }
}

// Called under the same lock as take and release. Never replace an
// outstanding entry when a socket is recycled or an ID is reused.
static bool reserve(const Peer *p, uint64_t account, uint64_t now) {
    if (!claim || stopped || !account || now == UINT64_MAX) return false;
    expire(now);
    Reservation *slot = NULL;
    for (size_t i = 0; i < MAX_PENDING; ++i) {
        Reservation *r = &pending[i];
        if (!r->peer.port) {
            if (!slot) slot = r;
        } else if (p->port == r->peer.port || strcmp(p->id, r->peer.id) == 0) {
            return false;
        }
    }
    if (!slot) return false;
    slot->peer = *p;
    slot->account = account;
    slot->started = now;
    return true;
}

static Reservation *find_pending(const Peer *p) {
    for (size_t i = 0; i < MAX_PENDING; ++i) {
        Reservation *r = &pending[i];
        if (r->peer.port == p->port && strcmp(r->peer.id, p->id) == 0) return r;
    }
    return NULL;
}

static uint64_t take(const Peer *p, uint64_t target, uint64_t now) {
    if (target != claim || !claim || stopped || now == UINT64_MAX) return 0;
    Reservation *r = find_pending(p);
    if (!r) return 0;
    if (now - r->started >= LIFETIME_MS) {
        memset(r, 0, sizeof(*r));
        return 0;
    }
    if (strcmp(r->peer.name, p->name)) return 0;
    uint64_t account = r->account;
    memset(r, 0, sizeof(*r));
    return account;
}

static bool ascii_field(JNIEnv *env, jstring value, char *dest, size_t max) {
    if (!value || (*env)->ExceptionCheck(env)) return false;
    jsize n = (*env)->GetStringLength(env, value);
    if (n <= 0 || (size_t)n > max || n > ID_LEN) return false;
    jchar chars[ID_LEN];
    (*env)->GetStringRegion(env, value, 0, n, chars);
    if ((*env)->ExceptionCheck(env)) return false;
    for (jsize i = 0; i < n; ++i) {
        if (chars[i] <= 32 || chars[i] > 126) return false;
        dest[i] = (char)chars[i];
    }
    dest[n] = 0;
    return true;
}

// A session is visible only after the verified login and the matching
// player_join callback. Optional services never decide admission.
enum {
    UI_MAX_CALLERS = 32, UI_CALLER_SIZE = 64, UI_MAX_SESSIONS = 256,
    UI_TITLE = 64, UI_BODY = 512, UI_BUTTON = 64, UI_BUTTONS = 8,
    UI_CHARS = UI_TITLE + UI_BODY + UI_BUTTON * UI_BUTTONS,
    UI_REPLIES = 64, UI_BURST_MS = 1000,
    UI_STAGE_MS = 3000, UI_RESPONSE_MS = 30000, UI_PUMP_MS = 5000, UI_BATCH = 4
};

typedef struct {
    jchar chars[UI_CHARS];
    uint16_t offset[UI_BUTTONS + 3];
    unsigned fields;
} UiText;

typedef enum { UI_EMPTY, UI_STAGED, UI_QUEUED, UI_SENT } UiState;

typedef struct {
    UiState state;
    unsigned caller, buttons;
    uint64_t id, started;
    UiText text;
} UiTicket;

// Reserve space at commit so a reply never displaces another caller's result.
// No text or player identifiers are copied into the history.
typedef struct {
    uint64_t id, started;
    unsigned caller;
    int32_t choice;
} UiReply;

typedef struct {
    uint64_t connection, account, player;
    uint16_t port;
    char nonce[ID_LEN + 1];
    bool accepted;
    UiTicket ticket;
    UiReply replies[UI_REPLIES];
    unsigned first, count;
} UiSession;

typedef struct {
    unsigned count;
    char id[UI_MAX_CALLERS][UI_CALLER_SIZE + 1];
} UiCallers;

static struct {
    UiCallers callers, readers;
    UiSession sessions[UI_MAX_SESSIONS];
    uint64_t service, session_service, serial, last_pump;
    bool pumping;
    size_t cursor;
} ui;

// Zero denotes denial. IDs are the exact ASCII IDs supplied by Calcite.
static unsigned caller_id(const UiCallers *list, const uint8_t *name, size_t n) {
    if (!name || !n || n > UI_CALLER_SIZE) return 0;
    for (unsigned i = 0; i < list->count; ++i) {
        if (strlen(list->id[i]) == n && !memcmp(list->id[i], name, n)) return i + 1;
    }
    return 0;
}

// An explicit override replaces the whole list, even if empty or invalid.
// Use the decoded TOML byte length so an embedded NUL cannot grant a prefix.
static bool ui_callers(UiCallers *list, const char *key, const uint8_t *p, size_t size) {
    const char *override = getenv(key);
    if (override) {
        p = (const uint8_t *)override;
        size = strlen(override);
    }
    if (!p || size >= UI_MAX_CALLERS * (UI_CALLER_SIZE + 1)) return false;
    while (size && list->count < UI_MAX_CALLERS) {
        if (*p < 'a' || *p > 'z') return false;
        size_t n = 0;
        while (n < size && p[n] != ',') {
            uint8_t c = p[n];
            if (n == UI_CALLER_SIZE || !((c >= 'a' && c <= 'z') ||
                (c >= '0' && c <= '9') || c == '_' || c == '-')) return false;
            ++n;
        }
        if (caller_id(list, p, n)) return false;
        memcpy(list->id[list->count], p, n);
        list->id[list->count++][n] = 0;
        if (n == size) return true;
        size -= n + 1;
        p += n + 1;
    }
    return false;
}

// Caller holds the lock. Session queries must work without a form worker.
static bool tracking(void) {
    return ui.service || ui.session_service;
}

static uint64_t export_live(const CalciteHostV1 *host, uint64_t ctx, const char *name) {
    static const uint8_t version[] = "1.0.0";
    uint64_t handle = 0;
    int32_t rc = host->service_export(host->host, ctx, (const uint8_t *)name, strlen(name),
                                      version, sizeof(version) - 1, &handle);
    return rc == CALCITE_V1_STATUS_OK ? handle : 0;
}

static void load_ui(const CalciteHostV1 *host, uint64_t ctx,
                    const uint8_t *forms_ids, size_t forms_len,
                    const uint8_t *session_ids, size_t session_len) {
    UiCallers list = {0}, readers = {0};
    bool forms = host->task_schedule &&
        ui_callers(&list, "CALCITE_BEDROCK_UI_PLUGINS", forms_ids, forms_len);
    bool queries = ui_callers(&readers, "CALCITE_BEDROCK_SESSION_PLUGINS", session_ids, session_len);
    if (!forms && !queries) return;
    if (!host->event_subscribe || !host->service_export || !host->player_connection ||
        !host->player_online || !host->player_uuid || !host->invocation_output ||
        !host->has_capability || host->has_capability(host->host, ctx, CALCITE_V1_CAP_EVENTS) != 1) return;
    // Old and recording hosts decline these exports. Never retry without live:.
    // A refused service must not grant access via the other allowlist.
    uint64_t service = forms ? export_live(host, ctx, "live:bedrock_ui") : 0;
    uint64_t session = queries ? export_live(host, ctx, "live:bedrock_session") : 0;
    if (service == session) return;
    uint64_t hook = 0;
    if (host->event_subscribe(host->host, ctx, CALCITE_V1_EVENT_PLAYER_JOIN,
            CALCITE_V1_PRIORITY_OBSERVE, &hook) != CALCITE_V1_STATUS_OK || !hook) return;
    hook = 0;
    if (host->event_subscribe(host->host, ctx, CALCITE_V1_EVENT_PLAYER_QUIT,
            CALCITE_V1_PRIORITY_OBSERVE, &hook) != CALCITE_V1_STATUS_OK || !hook) return;
    lock();
    if (claim && !stopped) {
        if (service) ui.callers = list;
        if (session) ui.readers = readers;
        ui.service = service;
        ui.session_service = session;
    }
    unlock();
}

int32_t bridge_ui_enabled(void) {
    lock();
    bool enabled = ui.service != 0;
    unlock();
    return enabled;
}

int32_t bridge_ui_allowed(const uint8_t *caller, size_t n) {
    lock();
    bool allowed = caller_id(&ui.callers, caller, n) != 0;
    unlock();
    return allowed;
}

int32_t bridge_session_target(uint64_t target) {
    lock();
    bool match = target && target == ui.session_service;
    unlock();
    return match;
}

int32_t bridge_session_allowed(const uint8_t *caller, size_t n) {
    lock();
    bool allowed = caller_id(&ui.readers, caller, n) != 0;
    unlock();
    return allowed;
}

int32_t bridge_ui_event(uint64_t target) {
    return target == CALCITE_V1_EVENT_PLAYER_JOIN || target == CALCITE_V1_EVENT_PLAYER_QUIT
        ? (int32_t)target : 0;
}

static uint32_t scope(uint64_t ctx) {
    return (uint32_t)(ctx >> 56) & 15u;
}

static const CalciteHostV1 *ui_host(uint64_t ctx, uint32_t expected) {
    if (scope(ctx) != expected) return NULL;
    lock();
    const CalciteHostV1 *host = tracking() ? api : NULL;
    unlock();
    return host;
}

int32_t bridge_ui_input(uint64_t ctx, uint32_t kind, uint64_t target, uint8_t *out, size_t n) {
    bool event = kind == CALCITE_V1_CALL_KIND_EVENT && bridge_ui_event(target);
    const CalciteHostV1 *host = ui_host(ctx, event ? CALCITE_V1_SCOPE_REGION : CALCITE_V1_SCOPE_GLOBAL);
    if (!host) return CALCITE_V1_STATUS_WRONG_SCOPE;
    if (!out || !n || n > (event ? 1048576u : 4096u)) return CALCITE_V1_STATUS_BAD_ARGUMENT;
    lock();
    bool valid = (event && tracking()) ||
        (kind == CALCITE_V1_CALL_KIND_SERVICE && target &&
         (target == ui.service || target == ui.session_service)) ||
        (kind == CALCITE_V1_CALL_KIND_TASK && target == 1 && ui.service);
    unlock();
    if (!valid) return CALCITE_V1_STATUS_DENIED;
    return host->invocation_input(host->host, ctx, out, n);
}

int32_t bridge_ui_output(uint64_t ctx, const uint8_t *data, size_t n) {
    const CalciteHostV1 *host = ui_host(ctx, CALCITE_V1_SCOPE_GLOBAL);
    if (!host) return CALCITE_V1_STATUS_WRONG_SCOPE;
    if (!data || !n || n > 4096) return CALCITE_V1_STATUS_BAD_ARGUMENT;
    return host->invocation_output(host->host, ctx, data, n);
}

int32_t bridge_ui_schedule(uint64_t ctx, const uint8_t *data, size_t n) {
    const CalciteHostV1 *host = ui_host(ctx, CALCITE_V1_SCOPE_GLOBAL);
    if (!host) return CALCITE_V1_STATUS_WRONG_SCOPE;
    if (!data || !n || n > 4096) return CALCITE_V1_STATUS_BAD_ARGUMENT;
    if (!bridge_ui_enabled() || !host->task_schedule) return CALCITE_V1_STATUS_DENIED;
    uint64_t handle = 0;
    int32_t rc = host->task_schedule(host->host, ctx, CALCITE_V1_TASK_OWNER_GLOBAL,
                                    0, 1, 0, 1, data, n, &handle);
    return rc < 0 || handle ? rc : CALCITE_V1_STATUS_BAD_HANDLE;
}

// Reserve this association before auth_complete so a concurrent release
// cannot recreate a dead connection. Only successful completions may join.
static bool ui_prepare(const Peer *p, uint64_t connection, uint64_t account) {
    if (!tracking()) return false;
    UiSession *free_slot = NULL;
    for (size_t i = 0; i < UI_MAX_SESSIONS; ++i) {
        UiSession *s = &ui.sessions[i];
        if (!s->connection) {
            if (!free_slot) free_slot = s;
        } else if (s->connection == connection || !strcmp(s->nonce, p->id)) {
            // Conflicting sessions must never share a form channel.
            memset(s, 0, sizeof(*s));
            return false;
        }
    }
    if (!free_slot) return false;
    free_slot->connection = connection;
    free_slot->account = account;
    free_slot->port = p->port;
    memcpy(free_slot->nonce, p->id, sizeof(free_slot->nonce));
    return true;
}

static void ui_resolve(const Peer *p, uint64_t connection, bool accepted) {
    if (!tracking()) return;
    for (size_t i = 0; i < UI_MAX_SESSIONS; ++i) {
        UiSession *s = &ui.sessions[i];
        if (s->port == p->port && !strcmp(s->nonce, p->id) &&
            (!connection || connection == s->connection)) {
            if (accepted) s->accepted = true;
            else memset(s, 0, sizeof(*s));
            return;
        }
    }
}

static uint64_t ui_account(const CalciteHostV1 *host, uint64_t ctx, uint64_t player) {
    uint8_t uuid[16];
    if (host->player_uuid(host->host, ctx, player, uuid, sizeof(uuid)) != 16) return 0;
    uint64_t value = 0;
    for (size_t i = 0; i < 8; ++i) {
        if (uuid[i]) return 0;
        value |= (uint64_t)uuid[8 + i] << (8 * i);
    }
    return value;
}

int32_t bridge_ui_join(uint64_t ctx, uint64_t player) {
    const CalciteHostV1 *host = ui_host(ctx, CALCITE_V1_SCOPE_REGION);
    uint64_t connection = 0;
    if (!host || !player || host->player_connection(host->host, ctx, player, &connection) < 0 ||
        !connection) return 0;
    uint64_t account = ui_account(host, ctx, player);
    if (!account) return 0;
    bool joined = false;
    lock();
    for (size_t i = 0; i < UI_MAX_SESSIONS; ++i) {
        UiSession *s = &ui.sessions[i];
        if (s->connection == connection && s->account == account && s->accepted &&
            (!s->player || s->player == player)) {
            s->player = player;
            joined = true;
            break;
        }
    }
    unlock();
    return joined;
}

static UiSession *ui_player(uint64_t player) {
    if (!tracking() || !player) return NULL;
    for (size_t i = 0; i < UI_MAX_SESSIONS; ++i) {
        UiSession *s = &ui.sessions[i];
        if (s->player == player) return s;
    }
    return NULL;
}

void bridge_ui_quit(uint64_t player) {
    lock();
    UiSession *s = ui_player(player);
    if (s) memset(s, 0, sizeof(*s));
    unlock();
}

int32_t bridge_ui_online(uint64_t ctx, uint64_t player) {
    const CalciteHostV1 *host = ui_host(ctx, CALCITE_V1_SCOPE_GLOBAL);
    if (!host || !player || host->player_online(host->host, ctx, player) != 1) return 0;
    uint64_t account = ui_account(host, ctx, player);
    lock();
    UiSession *s = ui_player(player);
    bool online = s && s->accepted && account && s->account == account;
    unlock();
    return online;
}

// Length-prefixed regular UTF-8. JNI's NewStringUTF expects modified UTF-8
// and would mishandle supplementary characters, so use UTF-16 code units.
static bool ui_field(const uint8_t *p, size_t n, UiText *out) {
    unsigned field = out->fields;
    if (field >= UI_BUTTONS + 2 || (field != 1 && n == 0) ||
        n > (field == 0 ? UI_TITLE : field == 1 ? UI_BODY : UI_BUTTON)) return false;
    size_t at = out->offset[field];
    if (at + n > UI_CHARS) return false;
    const uint8_t *end = p + n;
    while (p < end) {
        uint32_t c = *p++;
        if (c >= 128) {
            if (c < 0xc2 || c > 0xf4) return false;
            unsigned more = c < 0xe0 ? 1 : c < 0xf0 ? 2 : 3;
            if ((size_t)(end - p) < more) return false;
            c &= 0x3fu >> more;
            for (unsigned i = 0; i < more; ++i) {
                if ((*p & 0xc0) != 0x80) return false;
                c = (c << 6) | (*p++ & 0x3fu);
            }
            if ((more == 2 && c < 0x800) || (more == 3 && c < 0x10000) ||
                (c >= 0xd800 && c <= 0xdfff) || c > 0x10ffff) return false;
        }
        if ((c < 32 && !(c == '\n' && field == 1)) || (c >= 127 && c <= 159) ||
            c == 0xa7 || c == 0x61c || c == 0x200e || c == 0x200f ||
            (c >= 0x202a && c <= 0x202e) || (c >= 0x2066 && c <= 0x2069)) return false;
        if (c >= 0x10000) {
            c -= 0x10000;
            out->chars[at++] = (jchar)(0xd800 + (c >> 10));
            c = 0xdc00 + (c & 1023);
        }
        out->chars[at++] = (jchar)c;
    }
    out->offset[++out->fields] = (uint16_t)at;
    return true;
}

static bool ui_decode(const uint8_t *data, size_t size, UiText *out) {
    if (!data || size > UI_CHARS + 2 * (UI_BUTTONS + 2)) return false;
    while (size) {
        if (size < 2) return false;
        size_t n = ((size_t)data[0] << 8) | data[1];
        if (n > size - 2 || !ui_field(data + 2, n, out)) return false;
        data += 2 + n;
        size -= 2 + n;
    }
    return out->fields >= 3;
}

static bool ui_expired(const UiTicket *t, uint64_t now) {
    uint64_t ttl = t->state == UI_STAGED ? UI_STAGE_MS : UI_RESPONSE_MS;
    return t->state && (now == UINT64_MAX || now - t->started >= ttl);
}

// Replies are in commit order. Both a queued request and its saved result
// expire on the original deadline, even if the caller has never polled.
static void ui_expire(UiSession *s, uint64_t now) {
    if (ui_expired(&s->ticket, now)) memset(&s->ticket, 0, sizeof(s->ticket));
    while (s->count) {
        UiReply *r = &s->replies[s->first];
        if (now != UINT64_MAX && now - r->started < UI_RESPONSE_MS) break;
        memset(r, 0, sizeof(*r));
        s->first = (s->first + 1) % UI_REPLIES;
        --s->count;
    }
}

static UiSession *ui_access(uint64_t player, unsigned owner, uint64_t now) {
    if (!owner || now == UINT64_MAX) return NULL;
    UiSession *s = ui_player(player);
    if (s) ui_expire(s, now);
    return s;
}

static UiReply *ui_reply(UiSession *s, unsigned index) {
    return &s->replies[(s->first + index) % UI_REPLIES];
}

// Allow an immediate follow-up. Two committed forms per rolling second
// require at most 60 records over the 30-second reply lifetime.
static bool ui_room(UiSession *s, uint64_t now) {
    if (s->count >= UI_REPLIES) return false;
    return s->count < 2 || now - ui_reply(s, s->count - 2)->started >= UI_BURST_MS;
}

static bool ui_available(UiSession *s, uint64_t now) {
    return s->ticket.state == UI_EMPTY && ui.pumping && now - ui.last_pump < UI_PUMP_MS &&
           ui.serial < INT64_MAX && ui_room(s, now);
}

int32_t bridge_ui_flags(uint64_t player, const uint8_t *caller, size_t n) {
    lock();
    uint64_t now = now_ms();
    UiSession *s = ui_access(player, caller_id(&ui.callers, caller, n), now);
    int32_t flags = !s ? 0 : ui_available(s, now) ? 3 : 1;
    unlock();
    return flags;
}

// A service call can roll back. Only the committed one-shot task can move a
// reservation into the dispatch queue. Abandoned reservations expire quickly.
uint64_t bridge_ui_ticket(uint64_t player, const uint8_t *caller, size_t n) {
    uint64_t id = 0;
    lock();
    unsigned owner = caller_id(&ui.callers, caller, n);
    uint64_t now = now_ms();
    UiSession *s = ui_access(player, owner, now);
    if (s && ui_available(s, now)) {
        UiTicket *t = &s->ticket;
        t->state = UI_STAGED;
        t->caller = owner;
        t->started = now;
        t->id = id = ++ui.serial;
    }
    unlock();
    return id;
}

void bridge_ui_cancel(uint64_t player, uint64_t id) {
    lock();
    UiSession *s = ui_player(player);
    if (s && s->ticket.state == UI_STAGED && s->ticket.id == id) {
        memset(&s->ticket, 0, sizeof(s->ticket));
    }
    unlock();
}

int32_t bridge_ui_commit(uint64_t player, const uint8_t *caller, size_t n, uint64_t id,
                         const uint8_t *data, size_t size) {
    UiText form = {0};
    if (!ui_decode(data, size, &form)) return 0;
    lock();
    unsigned owner = caller_id(&ui.callers, caller, n);
    uint64_t now = now_ms();
    UiSession *s = ui_access(player, owner, now);
    UiTicket *t = s ? &s->ticket : NULL;
    bool ok = t && t->state == UI_STAGED && t->caller == owner && t->id == id && ui_room(s, now);
    if (ok) {
        *ui_reply(s, s->count) = (UiReply){.id = id, .started = now, .caller = owner, .choice = -1};
        ++s->count;
        t->state = UI_QUEUED;
        t->started = now;
        t->text = form;
        t->buttons = form.fields - 2;
    }
    unlock();
    return ok;
}

int32_t bridge_ui_poll(uint64_t player, const uint8_t *caller, size_t n, uint64_t id) {
    lock();
    unsigned owner = caller_id(&ui.callers, caller, n);
    UiSession *s = ui_access(player, owner, now_ms());
    int32_t result = -2;
    if (s && id) {
        if (s->ticket.id == id && s->ticket.caller == owner) {
            result = -1;
        } else {
            for (unsigned i = s->count; i > 0; --i) {
                const UiReply *r = ui_reply(s, i - 1);
                if (r->id == id && r->caller == owner) {
                    result = r->choice;
                    break;
                }
            }
        }
    }
    unlock();
    return result;
}

JNIEXPORT jboolean JNICALL Java_org_calcite_bedrock_Identity_formsEnabled(JNIEnv *env, jclass owner) {
    (void)env;
    (void)owner;
    return bridge_ui_enabled() ? JNI_TRUE : JNI_FALSE;
}

// Geyser may join first. A zero ticket only checks for a UI seat reserved by
// ui_prepare after the verified login match. A sent form still requires
// successful authentication and the exact Calcite player_join binding.
static UiSession *ui_attached(const char *nonce, uint64_t sent) {
    if (!ui.service || stopped) return NULL;
    for (size_t i = 0; i < UI_MAX_SESSIONS; ++i) {
        UiSession *s = &ui.sessions[i];
        if (sent && (!s->accepted || !s->player || s->ticket.id != sent ||
                     s->ticket.state != UI_SENT)) continue;
        if (s->connection && s->account && !strcmp(s->nonce, nonce)) return s;
    }
    return NULL;
}

JNIEXPORT jboolean JNICALL Java_org_calcite_bedrock_Identity_hasFormSession(
        JNIEnv *env, jclass owner, jstring nonce) {
    (void)owner;
    char id[ID_LEN + 1];
    if (!ascii_field(env, nonce, id, ID_LEN) || !valid_id(id)) return JNI_FALSE;
    lock();
    bool reserved = ui_attached(id, 0) != NULL;
    unlock();
    return reserved ? JNI_TRUE : JNI_FALSE;
}

// Recheck on the player's event loop. Queue time counts against the original
// deadline, even if the pump has stalled and no other call has expired the slot.
JNIEXPORT jboolean JNICALL Java_org_calcite_bedrock_Identity_formCurrent(
        JNIEnv *env, jclass owner, jstring nonce, jlong ticket) {
    (void)owner;
    char id[ID_LEN + 1];
    if (ticket <= 0 || !ascii_field(env, nonce, id, ID_LEN) || !valid_id(id)) return JNI_FALSE;
    lock();
    const UiSession *s = ui_attached(id, (uint64_t)ticket);
    bool current = s && !ui_expired(&s->ticket, now_ms());
    unlock();
    return current ? JNI_TRUE : JNI_FALSE;
}

static void ui_answer(const char *nonce, uint64_t id, int32_t choice) {
    lock();
    UiSession *s = id ? ui_attached(nonce, id) : NULL;
    if (s) {
        UiTicket *t = &s->ticket;
        ui_expire(s, now_ms());
        if (t->state == UI_SENT && s->count) {
            // Only one request can be in flight. Its record is the newest.
            UiReply *r = ui_reply(s, s->count - 1);
            if (r->id == id && r->caller == t->caller)
                r->choice = choice >= 0 && (unsigned)choice < t->buttons ? choice : -2;
            memset(t, 0, sizeof(*t));
        }
    }
    unlock();
}

JNIEXPORT void JNICALL Java_org_calcite_bedrock_Identity_formResult(
        JNIEnv *env, jclass owner, jstring nonce, jlong ticket, jint choice) {
    (void)owner;
    char id[ID_LEN + 1];
    if (ticket > 0 && ascii_field(env, nonce, id, ID_LEN) && valid_id(id)) {
        ui_answer(id, (uint64_t)ticket, choice);
    }
}

typedef struct {
    char nonce[ID_LEN + 1];
    uint64_t id;
    UiText text;
} UiDispatch;

static bool ui_next(UiDispatch *out) {
    bool found = false;
    lock();
    if (ui.service) {
        uint64_t now = now_ms();
        for (size_t i = 0; i < UI_MAX_SESSIONS; ++i) {
            UiSession *s = &ui.sessions[ui.cursor];
            ui.cursor = (ui.cursor + 1) % UI_MAX_SESSIONS;
            UiTicket *t = &s->ticket;
            if (!t->state && !s->count) continue;
            ui_expire(s, now);
            if (t->state != UI_QUEUED) continue;
            memcpy(out->nonce, s->nonce, sizeof(out->nonce));
            out->id = t->id;
            out->text = t->text;
            memset(&t->text, 0, sizeof(t->text));
            t->state = UI_SENT;
            found = true;
            break;
        }
    }
    unlock();
    return found;
}

static jstring ui_string(JNIEnv *env, const UiText *text, unsigned i) {
    uint16_t pos = text->offset[i];
    return (*env)->NewString(env, text->chars + pos, text->offset[i + 1] - pos);
}

static bool ui_show(JNIEnv *env, jclass owner, const UiDispatch *job) {
    jmethodID show = (*env)->GetStaticMethodID(env, owner, "showForm",
        "(Ljava/lang/String;JLjava/lang/String;Ljava/lang/String;[Ljava/lang/String;)Z");
    if (!show) return false;
    jclass string_type = (*env)->FindClass(env, "java/lang/String");
    if (!string_type) return false;
    jstring nonce = (*env)->NewStringUTF(env, job->nonce);
    if (!nonce) return false;
    jstring title = ui_string(env, &job->text, 0);
    if (!title) return false;
    jstring body = ui_string(env, &job->text, 1);
    if (!body) return false;
    jsize n = (jsize)job->text.fields - 2;
    jobjectArray options = (*env)->NewObjectArray(env, n, string_type, NULL);
    if (!options) return false;
    for (jsize i = 0; i < n; ++i) {
        jstring label = ui_string(env, &job->text, (unsigned)i + 2);
        if (!label) return false;
        (*env)->SetObjectArrayElement(env, options, i, label);
        if ((*env)->ExceptionCheck(env)) return false;
    }
    return (*env)->CallStaticBooleanMethod(env, owner, show, nonce, (jlong)job->id,
                                            title, body, options) == JNI_TRUE;
}

// Called by the existing Java event loop. Do not attach Calcite threads to
// the JVM, or cross either interface while holding the registry lock.
JNIEXPORT void JNICALL Java_org_calcite_bedrock_Identity_dispatchForms(JNIEnv *env, jclass owner) {
    lock();
    ui.last_pump = now_ms();
    ui.pumping = ui.service && ui.last_pump != UINT64_MAX;
    unlock();
    UiDispatch job;
    for (unsigned i = 0; i < UI_BATCH && ui_next(&job); ++i) {
        bool frame = (*env)->PushLocalFrame(env, 24) == JNI_OK;
        bool sent = frame && ui_show(env, owner, &job);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            sent = false;
        }
        if (frame) (*env)->PopLocalFrame(env, NULL);
        if (!sent) ui_answer(job.nonce, job.id, -2);
    }
}

#ifdef __linux__
/* The Java bridge reads /proc/self/fd/N twice. Keep one anonymous file alive
 * across both opens. A timed-out unload must not close and recycle its number
 * while Geyser may still be opening the path. Linux drops it on process exit.
 * These three private JNI methods are synchronized on Identity.class. */
typedef struct {
    int fd;
    dev_t device;
    ino_t inode;
    off_t size;
} StartupFile;

static StartupFile startup_file = {.fd = -1};
static const int startup_seals = F_SEAL_SEAL | F_SEAL_WRITE | F_SEAL_GROW | F_SEAL_SHRINK;

static bool same_startup_file(int fd, const StartupFile *file) {
    struct stat st;
    return fd >= 3 && fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 0 &&
           st.st_uid == geteuid() && (st.st_mode & 07777) == 0400 && st.st_size == file->size &&
           st.st_dev == file->device && st.st_ino == file->inode;
}

static bool readable_startup_file(const StartupFile *file) {
    if (!same_startup_file(file->fd, file)) return false;
    int flags = fcntl(file->fd, F_GETFD);
    int seals = fcntl(file->fd, F_GET_SEALS);
    if (flags < 0 || !(flags & FD_CLOEXEC) || seals < 0 || (seals & startup_seals) != startup_seals)
        return false;
    // Only follow the exact procfs descriptor for our own sealed file.
    struct statfs fs;
    if (statfs("/proc/self/fd", &fs) != 0 || fs.f_type != PROC_SUPER_MAGIC) return false;
    char path[48];
    int count = snprintf(path, sizeof(path), "/proc/self/fd/%d", file->fd);
    if (count <= 0 || (size_t)count >= sizeof(path)) return false;
    int probe = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (probe < 0) return false;
    bool ok = same_startup_file(probe, file) && lseek(probe, 0, SEEK_CUR) == 0;
    return close(probe) == 0 && ok;
}

static bool fill_startup_file(JNIEnv *env, jbyteArray input, jsize n, int fd) {
    jbyte bytes[32];
    (*env)->GetByteArrayRegion(env, input, 0, n, bytes);
    if ((*env)->ExceptionCheck(env)) n = 0;
    jsize written = 0;
    while (written < n) {
        ssize_t rc = write(fd, bytes + written, (size_t)(n - written));
        if (rc < 0 && errno == EINTR) continue;
        if (rc <= 0) break;
        written += (jsize)rc;
    }
    volatile jbyte *clear = bytes;
    for (size_t i = 0; i < sizeof(bytes); ++i) clear[i] = 0;
    return n > 0 && written == n;
}

JNIEXPORT jint JNICALL Java_org_calcite_bedrock_Identity_createStartupKey(
        JNIEnv *env, jclass owner, jbyteArray input) {
    (void)owner;
    if (!input || (*env)->ExceptionCheck(env) || startup_file.fd != -1) return -1;
    jsize n = (*env)->GetArrayLength(env, input);
    if ((*env)->ExceptionCheck(env) || (n != 16 && n != 24 && n != 32)) return -1;
    lock();
    bool active = claim && !stopped;
    unlock();
    if (!active) return -1;

    int fd = memfd_create("bridge", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (fd < 0) return -1;
    struct stat st;
    if (fd < 3 || fchmod(fd, 0600) != 0 || fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) ||
        st.st_nlink || st.st_uid != geteuid() || (st.st_mode & 07777) != 0600 ||
        !fill_startup_file(env, input, n, fd) || lseek(fd, 0, SEEK_SET) != 0 ||
        fchmod(fd, 0400) != 0 || fcntl(fd, F_ADD_SEALS, startup_seals) != 0) {
        close(fd);
        return -1;
    }
    StartupFile file = {.fd = fd, .device = st.st_dev, .inode = st.st_ino, .size = n};
    if (!readable_startup_file(&file)) {
        close(fd);
        return -1;
    }
    lock();
    active = claim && !stopped;
    if (active) startup_file = file;
    unlock();
    if (active) return fd;
    close(fd);
    return -1;
}

JNIEXPORT jboolean JNICALL Java_org_calcite_bedrock_Identity_validStartupKey(
        JNIEnv *env, jclass owner, jint fd) {
    (void)env;
    (void)owner;
    lock();
    bool active = claim && !stopped;
    unlock();
    return active && fd >= 3 && fd == startup_file.fd && readable_startup_file(&startup_file)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_calcite_bedrock_Identity_closeStartupKey(
        JNIEnv *env, jclass owner, jint fd) {
    (void)env;
    (void)owner;
    if (startup_file.fd == -2) return JNI_TRUE;
    if (fd < 3 || fd != startup_file.fd) return JNI_FALSE;
    StartupFile file = startup_file;
    startup_file = (StartupFile){.fd = -2};
    // A failed close must never be retried on a possibly reused descriptor.
    return same_startup_file(fd, &file) && close(fd) == 0 ? JNI_TRUE : JNI_FALSE;
}
#endif

JNIEXPORT jboolean JNICALL Java_org_calcite_bedrock_Identity_ready(JNIEnv *env, jclass owner) {
    (void)env;
    (void)owner;
    lock();
    bool ready = claim != 0 && !stopped;
    unlock();
    return ready ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_calcite_bedrock_Identity_reserve(
        JNIEnv *env, jclass owner, jint port, jstring id, jstring name, jlong high, jlong low) {
    (void)owner;
    Peer peer = {0};
    if (port <= 0 || port > UINT16_MAX || high || !low ||
        !ascii_field(env, id, peer.id, ID_LEN) || !valid_id(peer.id) ||
        !ascii_field(env, name, peer.name, NAME_MAX_LEN) || !valid_name(peer.name)) return JNI_FALSE;
    peer.port = (uint16_t)port;
    lock();
    bool ok = reserve(&peer, (uint64_t)low, now_ms());
    unlock();
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_org_calcite_bedrock_Identity_release(
        JNIEnv *env, jclass owner, jint port, jstring id) {
    (void)owner;
    Peer peer = {0};
    if (port <= 0 || port > UINT16_MAX ||
        !ascii_field(env, id, peer.id, ID_LEN) || !valid_id(peer.id)) return;
    peer.port = (uint16_t)port;
    lock();
    Reservation *r = find_pending(&peer);
    if (r) memset(r, 0, sizeof(*r));
    ui_resolve(&peer, 0, false);
    unlock();
}

// auth.login is a little-endian operation number followed by a network
// NBT compound. Accept exactly the scalar fields of the bridge operation.
typedef struct {
    const uint8_t *next;
    const uint8_t *end;
} Input;

static bool read_number(Input *in, size_t count, uint64_t *out) {
    if (count > 8 || (size_t)(in->end - in->next) < count) return false;
    uint64_t n = 0;
    for (size_t i = 0; i < count; ++i) n = (n << 8) | *in->next++;
    *out = n;
    return true;
}

static bool read_text(Input *in, char *out, size_t capacity) {
    uint64_t n;
    if (!read_number(in, 2, &n) || n == 0 || n >= capacity ||
        n > (size_t)(in->end - in->next)) return false;
    for (size_t i = 0; i < n; ++i) {
        uint8_t c = *in->next++;
        if (c <= 32 || c > 126) return false;
        out[i] = (char)c;
    }
    out[n] = 0;
    return true;
}

static bool read_login(const uint8_t *data, size_t n, Peer *peer, uint64_t *connection) {
    static const uint8_t header[] = {0, 0, 0, 0, 10};
    if (n < sizeof(header) || memcmp(data, header, sizeof(header))) return false;
    Input in = { data + sizeof(header), data + n };
    enum { CONNECTION = 1, TOKEN = 2, NAME = 4, ADDRESS = 8, PORT = 16, ID = 32, BRIDGE = 64 };
    const unsigned all = CONNECTION | TOKEN | NAME | ADDRESS | PORT | ID | BRIDGE;
    unsigned seen = 0;
    while (in.next < in.end) {
        unsigned type = *in.next++;
        if (type == 0) return seen == all && in.next == in.end;
        char key[16];
        unsigned field;
        uint64_t v;
        if (!read_text(&in, key, sizeof(key))) return false;
        if (type == 4 && !strcmp(key, "connection")) {
            field = CONNECTION;
            if (!read_number(&in, 8, connection) || !*connection) return false;
        } else if (type == 4 && !strcmp(key, "token")) {
            field = TOKEN;
            if (!read_number(&in, 8, &v)) return false;
        } else if (type == 8 && !strcmp(key, "name")) {
            field = NAME;
            if (!read_text(&in, peer->name, sizeof(peer->name)) || !valid_name(peer->name)) return false;
        } else if (type == 8 && !strcmp(key, "address")) {
            field = ADDRESS;
            char address[48];
            if (!read_text(&in, address, sizeof(address)) ||
                (strcmp(address, "127.0.0.1") && strcmp(address, "::ffff:7f00:1") &&
                 strcmp(address, "::ffff:127.0.0.1"))) return false;
        } else if (type == 3 && !strcmp(key, "peer_port")) {
            field = PORT;
            if (!read_number(&in, 4, &v) || !v || v > UINT16_MAX) return false;
            peer->port = (uint16_t)v;
        } else if (type == 8 && !strcmp(key, "bridge_id")) {
            field = ID;
            if (!read_text(&in, peer->id, sizeof(peer->id)) || !valid_id(peer->id)) return false;
        } else if (type == 1 && !strcmp(key, "bridge")) {
            field = BRIDGE;
            if (!read_number(&in, 1, &v) || v != 1) return false;
        } else {
            return false;
        }
        if (seen & field) return false;
        seen |= field;
    }
    return false;
}

// The normal Floodgate UUID has a zero high half. The low half holds the
// verified account number in network order. The name is restricted to ASCII.
static int32_t complete(const CalciteHostV1 *host, uint64_t ctx, uint64_t connection,
                        const Peer *peer, uint64_t account) {
    static const uint8_t prefix[] = {10, 11, 0, 4, 'u','u','i','d', 0,0,0,4,
                                     0,0,0,0,0,0,0,0};
    static const uint8_t name_key[] = {8, 0, 4, 'n','a','m','e', 0};
    static const uint8_t empty_properties[] = {
        9, 0, 10, 'p','r','o','p','e','r','t','i','e','s', 10, 0,0,0,0, 0
    };
    uint8_t profile[sizeof(prefix) + 8 + sizeof(name_key) + 1 + NAME_MAX_LEN + sizeof(empty_properties)];
    size_t n = 0;
    memcpy(profile, prefix, sizeof(prefix));
    n += sizeof(prefix);
    for (size_t i = 0; i < 8; ++i) profile[n++] = (uint8_t)(account >> (56 - 8 * i));
    memcpy(profile + n, name_key, sizeof(name_key));
    n += sizeof(name_key);
    size_t length = strlen(peer->name);
    profile[n++] = (uint8_t)length;
    memcpy(profile + n, peer->name, length);
    n += length;
    memcpy(profile + n, empty_properties, sizeof(empty_properties));
    n += sizeof(empty_properties);
    return host->auth_complete(host->host, ctx, connection, 1, profile, n);
}

CALCITE_V1_EXPORT uint32_t calcite_v1_plugin_abi(void) {
    return CALCITE_V1_ABI_VERSION;
}

CALCITE_V1_EXPORT uint32_t calcite_v1_bind(const CalciteHostV1 *host) {
    if (!host || host->abi_major != CALCITE_V1_ABI_MAJOR || host->fn_count <= 134 ||
        host->struct_size < offsetof(CalciteHostV1, auth_complete) + sizeof(host->auth_complete) ||
        !host->provider_claim || !host->invocation_input || !host->auth_complete) return 0;
    lock();
    bool ok = !stopped && (!api || api == host);
    if (ok) api = host;
    unlock();
    return ok ? CALCITE_V1_ABI_VERSION : 0;
}

int32_t bridge_read_config(uint64_t ctx, const uint8_t *defaults, size_t n, uint8_t *out, size_t cap) {
    lock();
    const CalciteHostV1 *host = !claim && !stopped ? api : NULL;
    unlock();
    if (!host) return CALCITE_V1_STATUS_WRONG_PHASE;
    if (!host->config_write_default || !host->config_read) return CALCITE_V1_STATUS_UNSUPPORTED;
    if (!defaults || !n || !out || !cap) return CALCITE_V1_STATUS_BAD_ARGUMENT;
    int32_t rc = host->config_write_default(host->host, ctx, defaults, n);
    if (rc != CALCITE_V1_STATUS_OK) return rc < 0 ? rc : CALCITE_V1_STATUS_BAD_ARGUMENT;
    return host->config_read(host->host, ctx, out, cap);
}

int32_t bridge_on_load_configured(uint64_t ctx, const uint8_t *forms_ids, size_t forms_len,
                                  const uint8_t *session_ids, size_t session_len) {
    lock();
    const CalciteHostV1 *host = !claim && !stopped ? api : NULL;
    unlock();
    if (!host) return CALCITE_V1_STATUS_WRONG_PHASE;
    uint64_t provider = 0;
    static const uint8_t target[] = "local:identity";
    int32_t rc = host->provider_claim(host->host, ctx, CALCITE_V1_PROVIDER_AUTH, target, sizeof(target) - 1,
                                      CALCITE_V1_PROVIDER_MODE_REPLACE, 0, &provider);
    if (rc < 0) return rc;
    if (!provider) return CALCITE_V1_STATUS_BAD_HANDLE;
    lock();
    bool ok = !claim && !stopped;
    if (ok) claim = provider;
    unlock();
    if (ok) load_ui(host, ctx, forms_ids, forms_len, session_ids, session_len);
    return ok ? 0 : CALCITE_V1_STATUS_WRONG_PHASE;
}

int32_t bridge_on_load(uint64_t ctx) {
    return bridge_on_load_configured(ctx, NULL, 0, NULL, 0);
}

int32_t bridge_on_unload(uint64_t ctx) {
    (void)ctx;
    lock();
    stopped = true;
    claim = 0;
    memset(pending, 0, sizeof(pending));
    if (tracking()) memset(&ui, 0, sizeof(ui));
    unlock();
    return 0;
}

int32_t bridge_on_call(uint64_t ctx, uint32_t kind, uint64_t target, uint32_t input_len) {
    if (kind != CALCITE_V1_CALL_KIND_PROVIDER) return CALCITE_V1_STATUS_UNSUPPORTED;
    lock();
    const CalciteHostV1 *host = claim && claim == target && !stopped ? api : NULL;
    unlock();
    if (!host) return DENIED;
    uint8_t data[512];
    if (input_len < 6 || input_len > sizeof(data)) return DENIED;
    int32_t rc = host->invocation_input(host->host, ctx, data, input_len);
    if (rc < 0) return rc;
    if ((uint32_t)rc != input_len) return DENIED;
    Peer peer = {0};
    uint64_t connection = 0;
    if (!read_login(data, input_len, &peer, &connection)) return DENIED;
    lock();
    uint64_t account = take(&peer, target, now_ms());
    bool prepared = account && ui_prepare(&peer, connection, account);
    unlock();
    // A failed completion still consumes the one-time reservation. No host
    // call or JVM operation runs with the registry lock held.
    if (!account) return DENIED;
    int32_t result = complete(host, ctx, connection, &peer, account);
    if (prepared) {
        lock();
        ui_resolve(&peer, connection, result >= 0);
        unlock();
    }
    return result;
}
