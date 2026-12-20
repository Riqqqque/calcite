/* Offline ABI table for the compiled native guest. */
#include "calcite_v1.h"
#include <stdint.h>
#include <string.h>

typedef struct {
    int feature, lookup, status, features, lookups, calls, failure;
    size_t command_n; uint8_t command[180];
    size_t query_n; uint8_t query[180];
    size_t data_n; uint8_t data[180];
    size_t expected_n; uint8_t expected[180];
} Case;
#include "cases.h"

#define LOAD UINT64_C(0x1200000000000001)
#define GLOBAL UINT64_C(0x0200000000000001)
#define COMMAND UINT64_C(0x1000000100000001)
#define SERVICE UINT64_C(0x0d00000100000001)
#define SAME(p,n,s) ((n) == sizeof(s) - 1 && !memcmp((p), (s), (n)))
#define EXPECT(x) do { if (!(x)) { fault = __LINE__; return -1; } } while (0)
#define TICK() do { (void)host; EXPECT(ctx == GLOBAL); } while (0)

static CalciteHostV1 table;
static const Case *row;
static int features, lookups, calls, replies, registrations, fault;

static int32_t install(void *host, uint64_t ctx, const uint8_t *p, size_t n, uint64_t *out) {
    (void)host;
    EXPECT(ctx == LOAD && ++registrations == 1);
    EXPECT(n == sizeof(spec) && !memcmp(p, spec, n));
    *out = COMMAND;
    return 0;
}

static int32_t input(void *host, uint64_t ctx, uint8_t *out, size_t cap) {
    TICK();
    EXPECT(row->command_n <= cap);
    memcpy(out, row->command, row->command_n);
    return (int32_t)row->command_n;
}

static int32_t feature(void *host, uint64_t ctx, uint32_t id) {
    TICK();
    EXPECT(id == CALCITE_V1_FEATURE_SERVICES);
    ++features;
    return row->feature;
}

static int32_t lookup(void *host, uint64_t ctx, const uint8_t *p, size_t pn,
                      const uint8_t *n, size_t nn, const uint8_t *v, size_t vn, uint64_t *out) {
    TICK();
    EXPECT(SAME(p, pn, "bedrock_identity") && SAME(n, nn, "bedrock_session") && SAME(v, vn, "^1"));
    ++lookups;
    /* Error statuses must take priority over any stale output bytes. */
    *out = SERVICE;
    return row->lookup;
}

static int32_t service(void *host, uint64_t ctx, uint64_t handle, uint32_t index,
                       const uint8_t *p, size_t n, uint8_t *out, size_t cap) {
    TICK();
    EXPECT(handle == SERVICE && index == 0 && n == row->query_n && !memcmp(p, row->query, n));
    ++calls;
    EXPECT(row->data_n <= cap);
    memcpy(out, row->data, row->data_n);
    return row->status ? row->status : (int32_t)row->data_n;
}

static int32_t parse(void *host, uint64_t ctx, const uint8_t *p, size_t n, uint8_t *out, size_t cap) {
    TICK();
    EXPECT(n && n <= 255 && n + 3 <= cap);
    out[0] = 8; out[1] = 0; out[2] = (uint8_t)n;
    memcpy(out + 3, p, n);
    return (int32_t)n + 3;
}

static int32_t reply(void *host, uint64_t ctx, const uint8_t *p, size_t n, uint32_t failure) {
    TICK();
    EXPECT(n == row->expected_n && !memcmp(p, row->expected, n) && failure == (uint32_t)row->failure);
    ++replies;
    return 0;
}

typedef uint32_t (*Bind)(const CalciteHostV1 *);
typedef int32_t (*Lifecycle)(uint64_t);
typedef int32_t (*Call)(uint64_t, uint32_t, uint64_t, uint32_t);

int32_t run_cases(uint64_t bind, uint64_t load, uint64_t call, uint64_t unload) {
    table.abi_major = CALCITE_V1_ABI_MAJOR;
    table.abi_minor = CALCITE_V1_ABI_MINOR;
    table.struct_size = (uint32_t)sizeof(table);
    table.fn_count = CALCITE_V1_FN_COUNT;
    table.command_register = install;
    table.invocation_input = input;
    table.has_feature = feature;
    table.text_parse = parse;
    table.command_reply = reply;
    table.service_lookup = lookup;
    table.service_call = service;
    if (((Bind)(uintptr_t)bind)(&table) != CALCITE_V1_ABI_VERSION) return -1;
    if (((Lifecycle)(uintptr_t)load)(LOAD) || registrations != 1 || fault) return -2;
    const int count = (int)(sizeof(cases) / sizeof(cases[0]));
    for (int i = 0; i < count; ++i) {
        row = &cases[i];
        features = lookups = calls = replies = 0;
        int rc = ((Call)(uintptr_t)call)(GLOBAL, CALCITE_V1_CALL_KIND_COMMAND, COMMAND, (uint32_t)row->command_n);
        if (rc || fault || features != row->features || lookups != row->lookups ||
            calls != row->calls || replies != 1) return -10 - i;
    }
    if (((Lifecycle)(uintptr_t)unload)(LOAD) || fault) return -3;
    return count;
}

int32_t failed_line(void) { return fault; }
