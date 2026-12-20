// No WASI, sockets, host filesystem handles or external services are exposed.
const fs = require("node:fs");
const assert = require("node:assert/strict");
const {spec, rows} = JSON.parse(fs.readFileSync("cases.json", "utf8"));
const moduleBytes = fs.readFileSync("bedclient.wasm");
const load = 0x1200000000000001n, globalTick = 0x0200000000000001n;
const command = 0x1000000100000001n, service = 0x0d00000100000001n;
let guest, row, counts, registered = 0;

function bytes(offset, length) {
    return Buffer.from(guest.memory.buffer, offset, length);
}
function write(offset, cap, buffer) {
    assert.ok(buffer.length <= cap);
    buffer.copy(bytes(offset, buffer.length));
    return buffer.length;
}
function unexpected() { assert.fail("unexpected guest callback"); }
function tick(ctx) { assert.equal(ctx, globalTick); }
const host = {
    command_register(ctx, ptr, size, out) {
        assert.equal(ctx, load);
        assert.equal(++registered, 1);
        assert.equal(bytes(ptr, size).toString("hex"), spec);
        bytes(out, 8).writeBigUInt64LE(command);
        return 0;
    },
    invocation_input(ctx, out, cap) {
        tick(ctx);
        return write(out, cap, Buffer.from(row.command, "hex"));
    },
    has_feature(ctx, key) {
        tick(ctx);
        assert.equal(key, 9);
        ++counts[0];
        return row.feature;
    },
    service_lookup(ctx, p, pn, n, nn, v, vn, out) {
        tick(ctx);
        assert.equal(bytes(p, pn).toString(), "bedrock_identity");
        assert.equal(bytes(n, nn).toString(), "bedrock_session");
        assert.equal(bytes(v, vn).toString(), "^1");
        ++counts[1];
        // Error statuses must take priority over any stale output bytes.
        bytes(out, 8).writeBigUInt64LE(service);
        return row.lookup;
    },
    service_call(ctx, handle, index, ptr, size, out, cap) {
        tick(ctx);
        assert.equal(handle, service);
        assert.equal(index, 0);
        assert.equal(bytes(ptr, size).toString("hex"), row.query);
        ++counts[2];
        const length = write(out, cap, Buffer.from(row.data, "hex"));
        return row.status || length;
    },
    text_parse(ctx, ptr, length, out, cap) {
        tick(ctx);
        const tag = Buffer.alloc(3 + length);
        tag[0] = 8;
        tag.writeUInt16BE(length, 1);
        bytes(ptr, length).copy(tag, 3);
        return write(out, cap, tag);
    },
    command_reply(ctx, ptr, size, failure) {
        tick(ctx);
        assert.equal(bytes(ptr, size).toString("hex"), row.expected);
        assert.equal(failure, row.flags[3]);
        ++counts[3];
        return 0;
    },
    invocation_output: unexpected, take_result: unexpected
};
const mod = new WebAssembly.Module(moduleBytes);
guest = new WebAssembly.Instance(mod, {
    env: {calx_panic: unexpected, calx_write: unexpected}, calcite_v1: host
}).exports;
assert.equal(guest.calcite_v1_plugin_abi(), 0x10001);
assert.equal(guest.calcite_v1_on_load(load), 0);
assert.equal(registered, 1);
for (row of rows) {
    counts = [0, 0, 0, 0];
    assert.equal(guest.calcite_v1_on_call(globalTick, 1, command, row.command.length / 2), 0, row.name);
    assert.deepEqual(counts, [...row.flags.slice(0, 3), 1], row.name);
}
assert.equal(guest.calcite_v1_on_unload(load), 0);
console.log(rows.length + " Wasm caller cases passed");
