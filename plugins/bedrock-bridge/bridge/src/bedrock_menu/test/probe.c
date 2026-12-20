/* Offline host for the generated command, task and message handlers. */
#include <stdint.h>
#include <string.h>
#include "calcite_v1.h"
#include "cases.h"

enum Scenario {
    FIRST, SECOND, CLOSED, INVALID_CHOICE, NO_REPLY, LEFT, LEFT_AFTER,
    NO_FEATURE, NO_SERVICE, NOT_ALLOWED, JAVA_PLAYER, BUSY, LOST_RACE,
    BAD_FLAGS, INVALID_TICKET, BAD_REPLY, CALL_FAILED, CONSOLE, TOTAL
};

#define PLAYER UINT64_C(0x010000010000002a)
#define SERVICE UINT64_C(0x0d00000100000001)
#define COMMAND UINT64_C(0x1000000100000001)
#define TASK UINT64_C(0x0700000100000001)
#define EXPECT(x) do { if (!(x) && !fault) fault = __LINE__; } while (0)
#define SAME(p,n,a) ((n) == sizeof(a) && !memcmp((p),(a),sizeof(a)))
#define STR(p,n,s) ((n) == sizeof(s)-1 && !memcmp((p),(s),sizeof(s)-1))
#define UNUSED() do { (void)host; (void)ctx; } while (0)

typedef struct {
    uint32_t kind, size;
    uint64_t target;
    uint8_t bytes[256];
} Call;

static CalciteHostV1 table;
static Call current, queued;
static int fault, mode, registrations, replies, queries, shows, polls, tasks, messages, tips;

static void queue(uint32_t kind, uint64_t target, const uint8_t *bytes, size_t n) {
    EXPECT(!queued.kind && bytes && n && n <= sizeof(queued.bytes));
    if (fault) return;
    queued.kind = kind;
    queued.target = target;
    queued.size = (uint32_t)n;
    memcpy(queued.bytes, bytes, n);
}

static int32_t feature(void *host, uint64_t ctx, uint32_t id) {
    UNUSED();
    EXPECT(id == CALCITE_V1_FEATURE_SERVICES);
    return mode != NO_FEATURE;
}

static int32_t input(void *host, uint64_t ctx, uint8_t *out, size_t cap) {
    UNUSED();
    EXPECT(out && cap >= current.size);
    if (fault) return -1;
    memcpy(out, current.bytes, current.size);
    return (int32_t)current.size;
}

static int32_t install(void *host, uint64_t ctx, const uint8_t *p, size_t n, uint64_t *out) {
    UNUSED();
    EXPECT(p && n && ++registrations == 1);
    *out = COMMAND;
    return 0;
}

static int32_t parse(void *host, uint64_t ctx, const uint8_t *p, size_t n, uint8_t *out, size_t cap) {
    UNUSED();
    EXPECT(n > 0 && n <= 255 && cap >= n + 3 && out);
    if (fault) return -1;
    out[0] = 8; out[1] = 0; out[2] = (uint8_t)n;
    memcpy(out + 3, p, n);
    return (int32_t)n + 3;
}

static int32_t reply(void *host, uint64_t ctx, const uint8_t *p, size_t n, uint32_t failure) {
    UNUSED();
    EXPECT(n > 3 && p[0] == 8 && p[1] == 0 && p[2] == n - 3);
    EXPECT(failure == (mode == CONSOLE) && ++replies == 1);
    if (fault) return -1;
    if (mode == CONSOLE) EXPECT(STR(p+3, n-3, "Run this command in game."));
    else if (mode == BUSY) EXPECT(STR(p+3, n-3, "The menu is unavailable right now. Try again shortly."));
    else if (mode <= LEFT_AFTER || mode == BAD_REPLY || mode == CALL_FAILED) {
        EXPECT(STR(p+3, n-3, "Menu requested."));
    } else {
        EXPECT(STR(p+3, n-3, "Wooden planks come from logs. Use four planks to make a crafting table."));
    }
    return 0;
}

static int32_t lookup(void *host, uint64_t ctx, const uint8_t *plugin, size_t pn,
                      const uint8_t *name, size_t nn, const uint8_t *version, size_t vn, uint64_t *out) {
    (void)host;
    EXPECT(((ctx >> 56) & 15) == 2);
    EXPECT(STR(plugin, pn, "bedrock_identity") && STR(name, nn, "bedrock_ui") && STR(version, vn, "^1"));
    if (mode == NO_SERVICE) return CALCITE_V1_STATUS_NOT_FOUND;
    *out = SERVICE;
    return 0;
}

static int32_t service(void *host, uint64_t ctx, uint64_t handle, uint32_t op,
                       const uint8_t *p, size_t n, uint8_t *out, size_t cap) {
    (void)host;
    EXPECT(((ctx >> 56) & 15) == 2 && handle == SERVICE && op <= 2 && cap >= 9 && out);
    if (fault) return -1;
    int value;
    if (op == 0) {
        EXPECT(SAME(p, n, features_args) && ++queries == 1);
        if (mode == NOT_ALLOWED) return CALCITE_V1_STATUS_DENIED;
        value = mode == BUSY ? 1 : mode == JAVA_PLAYER ? 0 : mode == BAD_FLAGS ? 2 : 3;
    } else if (op == 1) {
        EXPECT(SAME(p, n, show_args) && ++shows == 1);
        memset(out, 0, 9);
        out[0] = 4;
        if (mode == INVALID_TICKET) out[1] = 128;
        else if (mode != LOST_RACE) out[8] = 42;
        return 9;
    } else {
        EXPECT(SAME(p, n, poll_args));
        ++polls;
        if (mode == CALL_FAILED) return CALCITE_V1_STATUS_DENIED;
        if (mode == BAD_REPLY) { out[0] = 4; return 1; }
        value = mode == CLOSED ? -2 : mode == INVALID_CHOICE ? 2 :
                mode == NO_REPLY || (mode == SECOND && polls < 3) ? -1 : mode == SECOND ? 1 : 0;
    }
    out[0] = 3;
    for (unsigned i = 0; i < 4; ++i) out[i+1] = (uint8_t)((uint32_t)value >> (24 - 8 * i));
    return 5;
}

static int32_t online(void *host, uint64_t ctx, uint64_t player) {
    UNUSED();
    EXPECT(player == PLAYER);
    return mode != LEFT && !(mode == LEFT_AFTER && current.kind == CALCITE_V1_CALL_KIND_MESSAGE);
}

static int32_t schedule(void *host, uint64_t ctx, uint32_t owner, uint64_t key,
                        uint32_t delay, uint32_t period, uint32_t callback,
                        const uint8_t *data, size_t n, uint64_t *out) {
    UNUSED();
    EXPECT(owner == CALCITE_V1_TASK_OWNER_GLOBAL && !key && !period && delay == (tasks ? 10u : 5u));
    EXPECT(++tasks <= 65);
    *out = TASK;
    queue(CALCITE_V1_CALL_KIND_TASK, callback, data, n);
    return 0;
}

static int32_t message(void *host, uint64_t ctx, uint32_t target, uint64_t key, uint32_t channel,
                       const uint8_t *data, size_t n, uint32_t flags) {
    UNUSED();
    EXPECT(target == CALCITE_V1_MESSAGE_TARGET_PLAYER && key == PLAYER && !flags && ++messages == 1);
    queue(CALCITE_V1_CALL_KIND_MESSAGE, channel, data, n);
    return 0;
}

static int32_t send_tip(void *host, uint64_t ctx, uint64_t player, const uint8_t *p, size_t n, uint32_t overlay) {
    (void)host;
    EXPECT(((ctx >> 56) & 15) == 1 && player == PLAYER && !overlay && ++tips == 1);
    EXPECT(n > 3 && p[0] == 8 && p[1] == 0 && p[2] == n - 3);
    if (fault) return -1;
    if (mode == FIRST) EXPECT(STR(p+3, n-3, "Place a log in the crafting grid to make four planks."));
    if (mode == SECOND) EXPECT(STR(p+3, n-3, "Fill a 2 by 2 crafting grid with wooden planks."));
    return 0;
}

int32_t probe_bind(void) {
    table.abi_major = CALCITE_V1_ABI_MAJOR;
    table.abi_minor = CALCITE_V1_ABI_MINOR;
    table.struct_size = (uint32_t)sizeof(table);
    table.fn_count = CALCITE_V1_FN_COUNT;
    table.has_feature = feature;
    table.invocation_input = input;
    table.command_register = install;
    table.text_parse = parse;
    table.command_reply = reply;
    table.service_lookup = lookup;
    table.service_call = service;
    table.player_online = online;
    table.task_schedule = schedule;
    table.message_send = message;
    table.player_send = send_tip;
    return calcite_v1_bind(&table) == CALCITE_V1_ABI_VERSION;
}

int32_t probe_cases(void) { return TOTAL; }

void probe_begin(int32_t which) {
    mode = which;
    replies = queries = shows = polls = tasks = messages = tips = 0;
    if (which == CONSOLE) queue(CALCITE_V1_CALL_KIND_COMMAND, COMMAND, console_command, sizeof(console_command));
    else queue(CALCITE_V1_CALL_KIND_COMMAND, COMMAND, player_command, sizeof(player_command));
}

uint32_t probe_step(void) {
    current = queued;
    queued.kind = 0;
    return current.kind;
}

uint64_t probe_target(void) { return current.target; }
uint32_t probe_size(void) { return current.size; }

int32_t probe_done(void) {
    EXPECT(registrations == 1 && !queued.kind && replies == 1);
    EXPECT(queries == !(mode == NO_FEATURE || mode == NO_SERVICE || mode == CONSOLE));
    EXPECT(shows == (mode <= LEFT_AFTER || mode == LOST_RACE || mode == INVALID_TICKET ||
                     mode == BAD_REPLY || mode == CALL_FAILED));
    EXPECT(messages == (mode == FIRST || mode == SECOND || mode == LEFT_AFTER));
    EXPECT(tips == (mode == FIRST || mode == SECOND));
    int expected = mode == NO_REPLY ? 65 : mode == SECOND ? 3 :
                   mode <= LEFT_AFTER || mode == BAD_REPLY || mode == CALL_FAILED;
    EXPECT(tasks == expected && polls == (mode == LEFT ? 0 : expected));
    return fault;
}
